package com.xayah.core.rootservice.impl

import android.annotation.TargetApi
import android.app.ActivityManagerHidden
import android.app.ActivityThread
import android.app.AppOpsManager
import android.app.AppOpsManagerHidden
import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.pm.IPackageManager
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PackageManager.PackageInfoFlags
import android.content.pm.PackageManagerHidden
import android.content.pm.PermissionInfo
import android.content.pm.UserInfo
import android.os.Build
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.ServiceManager
import android.os.StatFs
import android.os.UserHandle
import android.os.UserHandleHidden
import android.os.UserManagerHidden
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.view.SurfaceControlHidden
import androidx.core.content.pm.PermissionInfoCompat
import com.android.server.display.DisplayControl
import com.topjohnwu.superuser.ShellUtils
import com.xayah.core.datastore.ConstantUtil.DEFAULT_IDLE_TIMEOUT
import com.xayah.core.hiddenapi.castTo
import com.xayah.core.model.database.PackagePermission
import com.xayah.core.rootservice.IRemoteRootService
import com.xayah.core.rootservice.parcelables.PathParcelable
import com.xayah.core.rootservice.parcelables.SnapshotEntryParcelable
import com.xayah.core.rootservice.parcelables.StatFsParcelable
import com.xayah.core.rootservice.parcelables.StorageStatsParcelable
import com.xayah.core.rootservice.util.ExceptionUtil.tryOn
import com.xayah.core.rootservice.util.ExceptionUtil.tryWithBoolean
import com.xayah.core.rootservice.util.SsaidUtil
import com.xayah.core.util.FileSnapshotChainUtil
import com.xayah.core.util.FileUtil
import com.xayah.core.util.HashUtil
import com.xayah.core.util.PathUtil
import com.xayah.core.util.command.BaseUtil.setAllPermissions
import com.xayah.libnative.NativeLib
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import kotlin.io.path.pathString

internal class RemoteRootServiceImpl(private val context: Context) : IRemoteRootService.Stub() {
    private val lock = Any()
    private val HEX_DIGITS = "0123456789abcdef".toCharArray()
    private var systemContext: Context
    private var packageManager: PackageManager
    private var packageManagerHidden: PackageManagerHidden
    private var packageManagerService: IPackageManager
    private var userManager: UserManagerHidden
    private var activityManager: ActivityManagerHidden
    private var appOpsManager: AppOpsManagerHidden

    /**
     * 权限定义（protection / protectionFlags）与权限名到 AppOps code 的映射都是**系统级**的，
     * 对所有应用完全一致。原实现对每条 requestedPermission 都调一次
     * [PackageManager.getPermissionInfo]（外加一次 permissionToOpCode），即每个应用 M 次 IPC；
     * 实测单个应用就有 20 条权限，N 个应用 = N×M 次跨进程调用。这里按权限名缓存。
     *
     * 生命周期与 root service 进程一致（每次 bind 重建），权限定义在运行期不会变化，
     * 因此不需要失效策略。
     */
    private val permissionInfoCache = mutableMapOf<String, PermissionInfo?>()
    private val permissionOpCache = mutableMapOf<String, Int>()

    /**
     * [SsaidUtil] 的构造会新建 HandlerThread 并把整个 ssaid 文件读进来解析，
     * 原实现每次查询都 new 一个（线程不 quit、实例不复用），N 个应用就是 N 个线程 + N 次全文件解析。
     * 这里按 userId 复用单例。
     */
    private val ssaidUtilCache = mutableMapOf<Int, SsaidUtil>()

    private fun getCachedPermissionInfo(name: String): PermissionInfo? = when {
        permissionInfoCache.containsKey(name) -> permissionInfoCache[name]
        else -> runCatching { packageManager.getPermissionInfo(name, 0) }.getOrNull().also { permissionInfoCache[name] = it }
    }

    private fun getCachedOpCode(name: String): Int =
        permissionOpCache[name] ?: AppOpsManagerHidden.permissionToOpCode(name).also { permissionOpCache[name] = it }

    private fun getSsaidUtil(userId: Int): SsaidUtil = ssaidUtilCache.getOrPut(userId) { SsaidUtil(userId) }

    private fun getSystemContext(): Context = ActivityThread.systemMain().systemContext

    @TargetApi(Build.VERSION_CODES.O)
    private fun getStorageStatsManager(): StorageStatsManager = systemContext.getSystemService(Context.STORAGE_STATS_SERVICE) as StorageStatsManager

    private fun getUserManager(): UserManagerHidden = UserManagerHidden.get(systemContext).castTo()

    private fun getActivityManager(): ActivityManagerHidden = systemContext.getSystemService(Context.ACTIVITY_SERVICE).castTo()

    private fun getAppOpsManager(): AppOpsManagerHidden = systemContext.getSystemService(Context.APP_OPS_SERVICE).castTo()

    init {
        systemContext = getSystemContext()
        packageManager = systemContext.packageManager
        packageManagerHidden = packageManager.castTo()
        packageManagerService = IPackageManager.Stub.asInterface(ServiceManager.getService("package"))
        userManager = getUserManager()
        activityManager = getActivityManager()
        appOpsManager = getAppOpsManager()
    }

    override fun readStatFs(path: String): StatFsParcelable = synchronized(lock) {
        val statFs = StatFs(path)
        StatFsParcelable(statFs.availableBytes, statFs.totalBytes)
    }

    override fun mkdirs(path: String): Boolean = synchronized(lock) {
        tryOn(
            block = {
                val file = File(path)
                if (file.exists().not()) file.mkdirs() else true
            },
            onException = { false }
        )
    }

    override fun copyRecursively(path: String, targetPath: String, overwrite: Boolean): Boolean = synchronized(lock) {
        tryOn(block = { File(path).copyRecursively(target = File(targetPath), overwrite = overwrite) }, onException = { false })
    }

    override fun copyTo(path: String, targetPath: String, overwrite: Boolean): Boolean = synchronized(lock) {
        tryWithBoolean {
            File(path).copyTo(target = File(targetPath), overwrite = overwrite)
        }
    }

    override fun renameTo(src: String, dst: String): Boolean = synchronized(lock) {
        runCatching { File(src).renameTo(File(dst)) }.getOrElse { false }
    }

    override fun exists(path: String): Boolean = synchronized(lock) {
        tryOn(block = { File(path).exists() }, onException = { false })
    }

    override fun createNewFile(path: String): Boolean = synchronized(lock) {
        tryOn(block = { File(path).createNewFile() }, onException = { false })
    }

    override fun deleteRecursively(path: String): Boolean = synchronized(lock) {
        tryOn(block = { File(path).deleteRecursively() }, onException = { false })
    }

    override fun listFilePaths(path: String, listFiles: Boolean, listDirs: Boolean): List<String> = synchronized(lock) {
        FileUtil.listFilePaths(path = path, listFiles = listFiles, listDirs = listDirs)
    }

    private fun writeToParcel(block: (Parcel) -> Unit): ParcelFileDescriptor {
        val parcel = Parcel.obtain()
        parcel.setDataPosition(0)
        block(parcel)
        val tmpFile = File.createTempFile("databackup-parcel-", ".tmp", context.cacheDir)
        tmpFile.delete()
        tmpFile.createNewFile()
        tmpFile.writeBytes(parcel.marshall())
        val pfd = ParcelFileDescriptor.open(tmpFile, ParcelFileDescriptor.MODE_READ_WRITE)
        tmpFile.delete()
        parcel.recycle()
        return pfd
    }

    override fun readText(path: String): ParcelFileDescriptor = synchronized(lock) {
        writeToParcel { parcel ->
            parcel.writeString(FileUtil.readText(path))
        }
    }

    override fun readBytes(path: String): ParcelFileDescriptor =
        synchronized(lock) {
            writeToParcel { parcel ->
                val bytes = tryOn(
                    block = {
                        File(path).readBytes()
                    },
                    onException = {
                        ByteArray(0)
                    }
                )
                parcel.writeInt(bytes.size)
                parcel.writeByteArray(bytes)
            }
        }

    override fun calculateSize(path: String): Long = synchronized(lock) {
        NativeLib.calculateSize(path)
    }

    override fun clearEmptyDirectoriesRecursively(path: String) = synchronized(lock) {
        tryOn {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                clearEmptyDirectoriesRecursivelyApi26(path)
            } else {
                clearEmptyDirectoriesRecursivelyApi24(path)
            }
        }
    }

    private fun clearEmptyDirectoriesRecursivelyApi24(path: String) {
        val dir = File(path)
        if (dir.isDirectory) {
            dir.listFiles()?.also { items ->
                if (items.isEmpty()) {
                    dir.delete()
                } else {
                    items.forEach {
                        clearEmptyDirectoriesRecursivelyApi24(it.absolutePath)
                    }
                }
            }
        }
    }

    @TargetApi(Build.VERSION_CODES.O)
    private fun clearEmptyDirectoriesRecursivelyApi26(path: String) {
        Files.walkFileTree(Paths.get(path), object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path?, attrs: BasicFileAttributes?): FileVisitResult {
                if (dir != null && attrs != null) {
                    if (Files.isDirectory(dir) && Files.list(dir).count() == 0L) {
                        // Empty dir
                        Files.delete(dir)
                    }
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path?, attrs: BasicFileAttributes?): FileVisitResult {
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path?, exc: IOException?): FileVisitResult {
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path?, exc: IOException?): FileVisitResult {
                return FileVisitResult.CONTINUE
            }
        })
    }

    override fun setAllPermissions(src: String): Unit = synchronized(lock) { File(src).setAllPermissions() }

    override fun getUidGid(path: String): IntArray = synchronized(lock) {
        NativeLib.getUidGid(path)
    }

    /**
     * AIDL limits transaction to 1M which means it may throw [android.os.TransactionTooLargeException]
     * when the package list is too large. So we just make it parcelable and write into tmp file to avoid that.
     */
    override fun getInstalledPackagesAsUser(flags: Int, userId: Int): ParcelFileDescriptor = synchronized(lock) {
        writeToParcel { parcel ->
            val packages = packageManagerHidden.getInstalledPackagesAsUser(flags, userId)
            parcel.writeTypedList(packages)
        }
    }

    override fun getPackageInfoAsUser(packageName: String, flags: Int, userId: Int): PackageInfo =
        synchronized(lock) { packageManagerHidden.getPackageInfoAsUser(packageName, flags, userId) }

    override fun grantRuntimePermission(packageName: String, permName: String, user: UserHandle) {
        synchronized(lock) {
            packageManagerHidden.grantRuntimePermission(packageName, permName, user)
        }
    }

    override fun revokeRuntimePermission(packageName: String, permName: String, user: UserHandle) {
        synchronized(lock) {
            packageManagerHidden.revokeRuntimePermission(packageName, permName, user)
        }
    }

    override fun getPermissionFlags(packageName: String, permName: String, user: UserHandle) =
        synchronized(lock) { packageManagerHidden.getPermissionFlags(permName, packageName, user) }

    override fun updatePermissionFlags(packageName: String, permName: String, user: UserHandle, flagMask: Int, flagValues: Int) {
        synchronized(lock) {
            packageManagerHidden.updatePermissionFlags(permName, packageName, flagMask, flagValues, user)
        }
    }

    override fun getPackageSourceDir(packageName: String, userId: Int): List<String> = synchronized(lock) {
        runCatching {
            val sourceDirList = mutableListOf<String>()
            val packageInfo = packageManagerHidden.getPackageInfoAsUser(packageName, 0, userId)
            sourceDirList.add(packageInfo.applicationInfo!!.sourceDir)
            val splitSourceDirs = packageInfo.applicationInfo!!.splitSourceDirs
            if (!splitSourceDirs.isNullOrEmpty()) for (i in splitSourceDirs) sourceDirList.add(i)
            sourceDirList
        }.getOrElse { listOf() }
    }

    override fun queryInstalled(packageName: String, userId: Int): Boolean = synchronized(lock) {
        tryWithBoolean {
            packageManagerHidden.getPackageInfoAsUser(packageName, 0, userId)
        }
    }

    override fun getPackageUid(packageName: String, userId: Int): Int = synchronized(lock) {
        runCatching {
            packageManagerHidden.getPackageInfoAsUser(packageName, 0, userId).applicationInfo!!.uid
        }.getOrElse { -1 }
    }

    override fun getUserHandle(userId: Int): UserHandle = synchronized(lock) {
        UserHandleHidden.of(userId)
    }

    private fun queryStatsForPackageApi24(packageInfo: PackageInfo, user: UserHandle): StorageStatsParcelable {
        val userHandle: UserHandleHidden = user.castTo()
        // https://cs.android.com/android/platform/superproject/+/android-8.0.0_r51:frameworks/base/services/core/java/com/android/server/pm/Installer.java;l=225
        // https://cs.android.com/android/platform/superproject/+/android-8.0.0_r51:frameworks/native/cmds/installd/InstalldNativeService.cpp;l=1340
        // https://cs.android.com/android/platform/superproject/+/android-8.0.0_r51:frameworks/base/services/usage/java/com/android/server/usage/StorageStatsService.java;l=439
        // https://cs.android.com/android/platform/superproject/+/android-8.0.0_r51:frameworks/base/core/java/android/app/usage/StorageStats.java;l=31
        val userDir = "${PathUtil.getPackageUserDir(userHandle.identifier)}/${packageInfo.packageName}"
        val userCacheDir = "$userDir/cache"
        val userCodeCacheDir = "$userDir/code_cache"
        val dataDir = "${PathUtil.getPackageDataDir(userHandle.identifier)}/${packageInfo.packageName}"
        val dataCacheDir = "$dataDir/cache"
        val dataCodeCacheDir = "$dataDir/code_cache"
        val obbDir = "${PathUtil.getPackageObbDir(userHandle.identifier)}/${packageInfo.packageName}"
        val obbCacheDir = "$obbDir/cache"
        val obbCodeCacheDir = "$obbDir/code_cache"
        val mediaDir = "${PathUtil.getPackageMediaDir(userHandle.identifier)}/${packageInfo.packageName}"
        val mediaCacheDir = "$mediaDir/cache"
        val mediaCodeCacheDir = "$mediaDir/code_cache"

        val appDirSize = runCatching { FileUtil.calculateSize(PathUtil.getParentPath(packageInfo.applicationInfo!!.sourceDir)) }.getOrElse { 0 }
        val cacheDirSize = FileUtil.calculateSize(userCacheDir) + FileUtil.calculateSize(userCodeCacheDir) +
                FileUtil.calculateSize(dataCacheDir) + FileUtil.calculateSize(dataCodeCacheDir) +
                FileUtil.calculateSize(obbCacheDir) + FileUtil.calculateSize(obbCodeCacheDir) +
                FileUtil.calculateSize(mediaCacheDir) + FileUtil.calculateSize(mediaCodeCacheDir)
        val dataDirSize = FileUtil.calculateSize(userDir) + FileUtil.calculateSize(dataDir) + FileUtil.calculateSize(obbDir) + FileUtil.calculateSize(mediaDir) - cacheDirSize
        return StorageStatsParcelable(
            appDirSize,
            cacheDirSize,
            dataDirSize,
            0,
        )
    }

    @TargetApi(Build.VERSION_CODES.O)
    fun queryStatsForPackageApi26(packageInfo: PackageInfo, user: UserHandle): StorageStatsParcelable {
        val stats = runCatching { getStorageStatsManager().queryStatsForPackage(packageInfo.applicationInfo!!.storageUuid, packageInfo.packageName, user) }.getOrNull()

        return StorageStatsParcelable(
            stats?.appBytes ?: 0,
            stats?.cacheBytes ?: 0,
            stats?.dataBytes ?: 0,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) stats?.externalCacheBytes ?: 0 else 0,
        )
    }

    override fun queryStatsForPackage(packageInfo: PackageInfo, user: UserHandle): StorageStatsParcelable? = synchronized(lock) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                queryStatsForPackageApi26(packageInfo, user)
            } else {
                queryStatsForPackageApi24(packageInfo, user)
            }
        }.getOrNull()
    }

    override fun getUsers(): List<UserInfo> = synchronized(lock) {
        tryOn(
            block = {
                userManager.users
            },
            onException = {
                listOf()
            }
        )
    }

    override fun walkFileTree(path: String): ParcelFileDescriptor = synchronized(lock) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            walkFileTreeApi26(path)
        } else {
            walkFileTreeApi24(path)
        }
    }

    private fun walkFileTreeApi24(path: String): ParcelFileDescriptor {
        fun walkFileTreeRecursively(path: String): List<PathParcelable> {
            val pathParcelableList = mutableListOf<PathParcelable>()
            val file = File(path)
            if (file.isFile) {
                pathParcelableList.add(PathParcelable(file.absolutePath))
            } else if (file.isDirectory) {
                for (item in file.listFiles()!!) {
                    pathParcelableList.addAll(walkFileTreeRecursively(item.absolutePath))
                }
            }
            return pathParcelableList
        }
        return writeToParcel { parcel ->
            parcel.writeTypedList(
                tryOn(
                    block = { walkFileTreeRecursively(path) },
                    onException = {
                        listOf()
                    },
                )
            )
        }
    }

    @TargetApi(Build.VERSION_CODES.O)
    private fun walkFileTreeApi26(path: String): ParcelFileDescriptor = writeToParcel { parcel ->
        parcel.writeTypedList(
            tryOn(
                block = {
                    val pathParcelableList = mutableListOf<PathParcelable>()
                    Files.walkFileTree(Paths.get(path), object : SimpleFileVisitor<Path>() {
                        override fun preVisitDirectory(dir: Path?, attrs: BasicFileAttributes?): FileVisitResult {
                            return FileVisitResult.CONTINUE
                        }

                        override fun visitFile(file: Path?, attrs: BasicFileAttributes?): FileVisitResult {
                            if (file != null && attrs != null) {
                                pathParcelableList.add(PathParcelable(file.pathString))
                            }
                            return FileVisitResult.CONTINUE
                        }

                        override fun visitFileFailed(file: Path?, exc: IOException?): FileVisitResult {
                            return FileVisitResult.CONTINUE
                        }

                        override fun postVisitDirectory(dir: Path?, exc: IOException?): FileVisitResult {
                            return FileVisitResult.CONTINUE
                        }
                    })
                    pathParcelableList
                },
                onException = {
                    listOf()
                }
            )
        )
    }

    /**
     * 严格扫描：任何目录读取、lstat、readlink 或非法条目类型都会使整次扫描失败，
     * 返回 Parcel 中先写成功标志和错误信息，再写条目列表。不会把异常伪装成空目录。
     */
    override fun scanFileTreeStrict(path: String): ParcelFileDescriptor =
        scanFileTreeStrictWithFilters(path, emptyArray(), emptyArray())

    override fun scanFileTreeStrictWithFilters(
        path: String,
        prunedRelativeDirs: Array<String>?,
        excludedPatterns: Array<String>?,
    ): ParcelFileDescriptor = synchronized(lock) {
        var ok = true
        var error: String? = null
        var entries: List<SnapshotEntryParcelable> = emptyList()
        try {
            entries = scanFileTreeStrictInternal(
                path = path,
                prunedRelativeDirs = prunedRelativeDirs?.toList().orEmpty(),
                excludedPatterns = excludedPatterns?.toList().orEmpty(),
            )
        } catch (t: Throwable) {
            ok = false
            error = t.message ?: t.javaClass.simpleName
        }
        writeToParcel { parcel ->
            parcel.writeBoolean(ok)
            parcel.writeString(error)
            parcel.writeTypedList(entries)
        }
    }

    private data class CompiledGlob(
        val regex: Regex,
        val basenameOnly: Boolean,
    )

    private fun normalizeRelativeFilter(path: String): String? {
        val normalized = path.replace('\\', '/').trim().trim('/')
        if (normalized.isEmpty()) return null
        val parts = normalized.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty() || parts.any { it == ".." }) return null
        return parts.joinToString("/")
    }

    private fun compileSnapshotGlob(pattern: String): CompiledGlob? {
        val normalized = normalizeRelativeFilter(pattern) ?: return null
        val body = StringBuilder()
        var index = 0
        while (index < normalized.length) {
            val c = normalized[index]
            when (c) {
                '*' -> {
                    while (index + 1 < normalized.length && normalized[index + 1] == '*') index++
                    body.append(".*")
                }
                '?' -> body.append('.')
                '[' -> {
                    val close = normalized.indexOf(']', index + 1)
                    if (close < 0) {
                        body.append("\\[")
                    } else {
                        val content = normalized.substring(index + 1, close)
                        if (content.isEmpty()) {
                            body.append("\\[\\]")
                        } else {
                            body.append('[')
                            var i = 0
                            if (content[0] == '!' || content[0] == '^') {
                                body.append('^')
                                i = 1
                            }
                            while (i < content.length) {
                                when (val ch = content[i]) {
                                    '\\' -> body.append("\\\\")
                                    ']' -> body.append("\\]")
                                    '[' -> body.append("\\[")
                                    '^' -> if (i == 0) body.append("\\^") else body.append('^')
                                    else -> body.append(ch)
                                }
                                i++
                            }
                            body.append(']')
                        }
                        index = close
                    }
                }
                else -> {
                    if (c in "\\.^$|(){}+") body.append('\\')
                    body.append(c)
                }
            }
            index++
        }
        val basenameOnly = '/' !in normalized
        return CompiledGlob(Regex("^$body$"), basenameOnly)
    }

    private fun isPrunedDirectory(relative: String, prunedRelativeDirs: Set<String>): Boolean =
        prunedRelativeDirs.any { dir -> relative == dir || relative.startsWith("$dir/") }

    private fun isExcludedByGlob(relative: String, basename: String, globs: List<CompiledGlob>): Boolean =
        globs.any { glob ->
            glob.regex.matches(relative) || (glob.basenameOnly && glob.regex.matches(basename))
        }

    private fun scanFileTreeStrictInternal(
        path: String,
        prunedRelativeDirs: List<String> = emptyList(),
        excludedPatterns: List<String> = emptyList(),
    ): List<SnapshotEntryParcelable> {
        if (path.isBlank()) throw IOException("Empty scan root")
        val root = File(path)
        val rootStat = Os.lstat(root.absolutePath)
        if (!OsConstants.S_ISDIR(rootStat.st_mode)) {
            throw IOException("Scan root is not a directory: ${root.absolutePath}")
        }
        val pruned = prunedRelativeDirs.mapNotNull(::normalizeRelativeFilter).toSet()
        val globs = excludedPatterns.mapNotNull(::compileSnapshotGlob)
        val result = mutableListOf<SnapshotEntryParcelable>()
        scanDirectoryStrict(root, prefix = "", result = result, prunedRelativeDirs = pruned, excludedGlobs = globs)
        return result.sortedBy { it.path }
    }

    private fun scanDirectoryStrict(
        dir: File,
        prefix: String,
        result: MutableList<SnapshotEntryParcelable>,
        prunedRelativeDirs: Set<String>,
        excludedGlobs: List<CompiledGlob>,
    ) {
        val children = dir.listFiles() ?: throw IOException("Failed to list directory: ${dir.absolutePath}")
        children.sortedBy { it.name }.forEach { child ->
            val relative = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
            if (!FileSnapshotChainUtil.isSafeRelativePath(relative)) {
                throw IOException("Unsupported file name for snapshot: ${child.absolutePath}")
            }
            val absPath = child.absolutePath
            val stat = Os.lstat(absPath)
            val isDirectory = OsConstants.S_ISDIR(stat.st_mode)
            if (isDirectory && isPrunedDirectory(relative, prunedRelativeDirs)) return@forEach
            if (isExcludedByGlob(relative, child.name, excludedGlobs)) return@forEach
            val mode = stat.st_mode and 0xFFF
            when {
                OsConstants.S_ISLNK(stat.st_mode) -> {
                    val target = Os.readlink(absPath) ?: throw IOException("readlink returned null: $absPath")
                    result += SnapshotEntryParcelable(
                        path = relative,
                        type = SnapshotEntryParcelable.TYPE_SYMLINK,
                        size = stat.st_size,
                        mtime = stat.st_mtime,
                        mode = mode,
                        uid = stat.st_uid,
                        gid = stat.st_gid,
                        symlinkTarget = target,
                        dev = stat.st_dev,
                        inode = stat.st_ino,
                    )
                }

                isDirectory -> {
                    result += SnapshotEntryParcelable(
                        path = relative,
                        type = SnapshotEntryParcelable.TYPE_DIR,
                        size = stat.st_size,
                        mtime = stat.st_mtime,
                        mode = mode,
                        uid = stat.st_uid,
                        gid = stat.st_gid,
                        dev = stat.st_dev,
                        inode = stat.st_ino,
                    )
                    scanDirectoryStrict(
                        dir = child,
                        prefix = relative,
                        result = result,
                        prunedRelativeDirs = prunedRelativeDirs,
                        excludedGlobs = excludedGlobs,
                    )
                }

                OsConstants.S_ISREG(stat.st_mode) -> {
                    val sha256 = sha256FileStrict(
                        file = child,
                        expectedSize = stat.st_size,
                        expectedMtime = stat.st_mtime,
                        expectedDev = stat.st_dev,
                        expectedInode = stat.st_ino,
                    )
                    result += SnapshotEntryParcelable(
                        path = relative,
                        type = SnapshotEntryParcelable.TYPE_FILE,
                        size = stat.st_size,
                        mtime = stat.st_mtime,
                        mode = mode,
                        uid = stat.st_uid,
                        gid = stat.st_gid,
                        contentSha256 = sha256,
                        dev = stat.st_dev,
                        inode = stat.st_ino,
                    )
                }

                else -> throw IOException("Unsupported file type for snapshot: $absPath")
            }
        }
    }

    /**
     * 流式计算普通文件 SHA-256，并验证读取期间文件身份、大小和 mtime 未变化。
     * 使用 O_NOFOLLOW 打开，避免扫描与打开之间被替换为符号链接；异常一律向上抛出，
     * 由整次严格扫描标记失败，绝不生成不完整的内容指纹。
     */
    private fun sha256FileStrict(
        file: File,
        expectedSize: Long,
        expectedMtime: Long,
        expectedDev: Long,
        expectedInode: Long,
    ): String {
        val path = file.absolutePath
        val fd = Os.open(path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
        var input: FileInputStream? = null
        try {
            val opened = Os.fstat(fd)
            if (!OsConstants.S_ISREG(opened.st_mode) ||
                opened.st_size != expectedSize ||
                opened.st_mtime != expectedMtime ||
                opened.st_dev != expectedDev ||
                opened.st_ino != expectedInode
            ) {
                throw IOException("File changed before content scan: $path")
            }
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            input = FileInputStream(fd)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                digest.update(buffer, 0, read)
                total += read
            }
            val after = Os.fstat(fd)
            if (total != expectedSize ||
                after.st_size != expectedSize ||
                after.st_mtime != expectedMtime ||
                after.st_dev != expectedDev ||
                after.st_ino != expectedInode
            ) {
                throw IOException("File changed during content scan: $path")
            }
            val bytes = digest.digest()
            val hex = StringBuilder(bytes.size * 2)
            bytes.forEach { b ->
                val value = b.toInt() and 0xFF
                hex.append(HEX_DIGITS[value ushr 4])
                hex.append(HEX_DIGITS[value and 0x0F])
            }
            return hex.toString()
        } finally {
            if (input != null) input.close() else Os.close(fd)
        }
    }

    /**
     * 批量恢复元数据。调用方按“文件/软链接 → 目录（深到浅）”分块传入，
     * 避免先把父目录改成不可遍历权限后无法处理子项。任何一项失败都立即返回 false。
     */
    override fun applySnapshotMetadata(entries: Array<SnapshotEntryParcelable>?): Boolean = synchronized(lock) {
        if (entries == null) return@synchronized false
        try {
            entries.forEach { entry ->
                if (entry.path.isBlank() || !File(entry.path).isAbsolute) {
                    throw IOException("Invalid metadata path: ${entry.path}")
                }
                if (entry.uid >= 0 && entry.gid >= 0) {
                    Os.lchown(entry.path, entry.uid, entry.gid)
                }
                if (entry.type != SnapshotEntryParcelable.TYPE_SYMLINK && entry.mode >= 0) {
                    Os.chmod(entry.path, entry.mode and 0xFFF)
                }
                if (entry.mtime > 0L) {
                    applyFileMtime(entry.path, entry.mtime, symlink = entry.type == SnapshotEntryParcelable.TYPE_SYMLINK)
                }
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun isValidAbsolutePath(path: String): Boolean =
        path.isNotBlank() && path.startsWith('/') && '\u0000' !in path

    private fun normalizeAbsolutePath(path: String): String? {
        if (!isValidAbsolutePath(path)) return null
        val parts = ArrayDeque<String>()
        path.split('/').forEach { part ->
            when (part) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeLast()
                else -> parts.addLast(part)
            }
        }
        return "/" + parts.joinToString("/")
    }

    private fun mkdirsStrictInternal(path: String): Boolean {
        val normalized = normalizeAbsolutePath(path) ?: return false
        fun ensureDirectory(target: String): Boolean {
            if (target == "/") return true
            try {
                val stat = Os.lstat(target)
                return OsConstants.S_ISDIR(stat.st_mode)
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.ENOENT) return false
            }
            val parent = File(target).parent ?: return false
            if (!ensureDirectory(parent)) return false
            try {
                Os.mkdir(target, 0x1ED)
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.EEXIST) return false
            }
            return runCatching {
                val stat = Os.lstat(target)
                OsConstants.S_ISDIR(stat.st_mode)
            }.getOrDefault(false)
        }
        return runCatching { ensureDirectory(normalized) }.getOrDefault(false)
    }

    override fun mkdirsStrict(path: String): Boolean = synchronized(lock) {
        mkdirsStrictInternal(path)
    }

    override fun movePathStrict(src: String, dst: String): Boolean = synchronized(lock) {
        if (!isValidAbsolutePath(src) || !isValidAbsolutePath(dst)) return@synchronized false
        val source = File(src).path
        val target = File(dst).path
        if (source == "/" || target == "/") return@synchronized false
        try {
            Os.lstat(source)
            val parent = File(target).parent ?: return@synchronized false
            if (!OsConstants.S_ISDIR(Os.lstat(parent).st_mode)) return@synchronized false
            val targetExists = try {
                Os.lstat(target)
                true
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.ENOENT) return@synchronized false
                false
            }
            if (targetExists) return@synchronized false
            Os.rename(source, target)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun deletePathStrictInternal(path: String): Boolean {
        if (!isValidAbsolutePath(path)) return false
        val file = File(path)
        if (file.path == "/") return false
        val stat = try {
            Os.lstat(file.path)
        } catch (e: ErrnoException) {
            return e.errno == OsConstants.ENOENT
        } catch (_: Throwable) {
            return false
        }
        return try {
            if (OsConstants.S_ISDIR(stat.st_mode)) {
                val children = file.listFiles() ?: return false
                children.forEach { child ->
                    if (!deletePathStrictInternal(child.absolutePath)) return false
                }
            }
            Os.remove(file.path)
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun deletePathStrict(path: String): Boolean = synchronized(lock) {
        deletePathStrictInternal(path)
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"

    override fun extractSnapshotStream(
        input: ParcelFileDescriptor?,
        dstDir: String,
        compressionType: String,
    ): Boolean = synchronized(lock) {
        if (input == null || !isValidAbsolutePath(dstDir)) return@synchronized false
        val normalizedDst = normalizeAbsolutePath(dstDir) ?: return@synchronized false
        if (!mkdirsStrictInternal(normalizedDst)) return@synchronized false
        val command = when (compressionType) {
            "TAR" -> "exec tar -xpf - -C ${shellQuote(normalizedDst)}"
            "ZSTD", "LZ4" -> "set -o pipefail; zstd -d -c | tar -xpf - -C ${shellQuote(normalizedDst)}"
            else -> return@synchronized false
        }
        val path = buildList {
            add(context.filesDir.absolutePath + "/bin")
            add("/system/bin")
            add("/system/xbin")
            add("/vendor/bin")
            System.getenv("PATH")?.split(':')?.forEach { if (it.isNotBlank()) add(it) }
        }.distinct().joinToString(":")
        val process = try {
            ProcessBuilder("/system/bin/sh", "-c", command)
                .redirectErrorStream(true)
                .apply {
                    environment()["PATH"] = path
                    environment()["HOME"] = context.filesDir.absolutePath
                }
                .start()
        } catch (_: Throwable) {
            runCatching { input.close() }
            return@synchronized false
        }

        val output = StringBuilder()
        val drainer = Thread {
            runCatching {
                process.inputStream.bufferedReader().use { reader ->
                    val buffer = CharArray(4096)
                    while (true) {
                        val count = reader.read(buffer)
                        if (count < 0) break
                        if (output.length < 8192) output.append(buffer, 0, count)
                    }
                }
            }
        }.apply {
            isDaemon = true
            name = "snapshot-extract-drain"
            start()
        }

        var copyFailed = false
        try {
            ParcelFileDescriptor.AutoCloseInputStream(input).use { source ->
                process.outputStream.use { sink ->
                    source.copyTo(sink, 64 * 1024)
                }
            }
        } catch (_: Throwable) {
            copyFailed = true
            runCatching { process.outputStream.close() }
        }

        val exitCode = try {
            process.waitFor()
        } catch (_: Throwable) {
            process.destroyForcibly()
            -1
        }
        runCatching { drainer.join(5000) }
        exitCode == 0 && !copyFailed
    }

    private fun applyFileMtime(path: String, epochSeconds: Long, symlink: Boolean) {
        val command = if (symlink) {
            listOf("/system/bin/touch", "-h", "-d", "@$epochSeconds", path)
        } else {
            listOf("/system/bin/touch", "-d", "@$epochSeconds", path)
        }
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val exitCode = process.waitFor()
        if (exitCode != 0) {
            throw IOException("Failed to restore mtime for $path (exit=$exitCode): ${output.take(200)}")
        }
    }
    override fun getPackageArchiveInfo(path: String): PackageInfo? = synchronized(lock) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            systemContext.packageManager.getPackageArchiveInfo(path, PackageInfoFlags.of(PackageManager.GET_ACTIVITIES.toLong()))?.apply {
                applicationInfo?.sourceDir = path
                applicationInfo?.publicSourceDir = path
            }
        } else {
            systemContext.packageManager.getPackageArchiveInfo(path, PackageManager.GET_ACTIVITIES)?.apply {
                applicationInfo?.sourceDir = path
                applicationInfo?.publicSourceDir = path
            }
        }
    }

    override fun getPackageSsaidAsUser(packageName: String, uid: Int, userId: Int): String? =
        synchronized(lock) { getSsaidUtil(userId).getSsaid(packageName, uid) }

    override fun setPackageSsaidAsUser(packageName: String, uid: Int, userId: Int, ssaid: String) {
        synchronized(lock) { getSsaidUtil(userId).setSsaid(packageName, uid, ssaid) }
    }

    override fun randomizeGaid(): Boolean = synchronized(lock) {
        runCatching {
            // 删除 GMS 的广告 ID 配置文件，GMS 下次访问时会自动重新生成新的 GAID
            ShellUtils.fastCmd("rm -f /data/data/com.google.android.gms/shared_prefs/adid_settings.xml")
            // 删除 GSF 的 Android ID 配置文件，GSF 下次访问时会自动重新生成新的 GSF ID
            ShellUtils.fastCmd("rm -f /data/data/com.google.android.gsf/shared_prefs/google_services.xml")
            true
        }.getOrElse { false }
    }

    override fun setDisplayPowerMode(mode: Int) {
        synchronized(lock) {
            val physicalDisplayIds: LongArray = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                DisplayControl.getPhysicalDisplayIds()
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                SurfaceControlHidden.getPhysicalDisplayIds()
            } else {
                LongArray(1) { 0L }
            }
            physicalDisplayIds.forEach { id ->
                val token = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    DisplayControl.getPhysicalDisplayToken(id)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    SurfaceControlHidden.getPhysicalDisplayToken(id)
                } else {
                    SurfaceControlHidden.getBuiltInDisplay(id.toInt())
                }
                SurfaceControlHidden.setDisplayPowerMode(token, mode)
            }
        }
    }

    override fun getScreenOffTimeout(): Int = synchronized(lock) {
        ShellUtils.fastCmd("settings get system screen_off_timeout").toIntOrNull() ?: DEFAULT_IDLE_TIMEOUT
    }

    override fun setScreenOffTimeout(timeout: Int): Unit = synchronized(lock) {
        ShellUtils.fastCmd("settings put system screen_off_timeout $timeout")
    }

    override fun forceStopPackageAsUser(packageName: String, userId: Int) = synchronized(lock) {
        activityManager.forceStopPackageAsUser(packageName, userId)
    }

    override fun setApplicationEnabledSetting(packageName: String, newState: Int, flags: Int, userId: Int, callingPackage: String?) = synchronized(lock) {
        packageManagerService.setApplicationEnabledSetting(packageName, newState, flags, userId, callingPackage)
    }

    override fun getApplicationEnabledSetting(packageName: String, userId: Int): Int = synchronized(lock) {
        packageManagerService.getApplicationEnabledSetting(packageName, userId)
    }

    override fun getPermissions(packageInfo: PackageInfo): List<PackagePermission> = synchronized(lock) {
        val permissions = mutableListOf<PackagePermission>()
        val uid = packageInfo.applicationInfo?.uid ?: -1
        val packageName = packageInfo.packageName
        val requestedPermissions = packageInfo.requestedPermissions?.toList() ?: listOf()
        val requestedPermissionsFlags = packageInfo.requestedPermissionsFlags?.toList() ?: listOf()
        val ops = runCatching {
            appOpsManager.getOpsForPackage(uid, packageName, null).getOrNull(0)?.ops?.associate {
                it.op to it.mode
            }
        }.getOrNull()
        requestedPermissions.forEachIndexed { i, name ->
            runCatching {
                val permissionInfo = getCachedPermissionInfo(name) ?: return@runCatching
                val protection = PermissionInfoCompat.getProtection(permissionInfo)
                val protectionFlags = PermissionInfoCompat.getProtectionFlags(permissionInfo)
                val isGranted = (requestedPermissionsFlags[i] and PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0
                val op = getCachedOpCode(name)
                val mode = ops?.get(op) ?: AppOpsManager.MODE_IGNORED
                if ((op != AppOpsManagerHidden.OP_NONE)
                    || (protection == PermissionInfo.PROTECTION_DANGEROUS || (protectionFlags and PermissionInfo.PROTECTION_FLAG_DEVELOPMENT) != 0)
                ) {
                    permissions.add(PackagePermission(name, isGranted, op, mode))
                }
            }
        }
        permissions
    }

    override fun setOpsMode(code: Int, uid: Int, packageName: String?, mode: Int) = synchronized(lock) {
        appOpsManager.setMode(code, uid, packageName, mode)
    }

    override fun calculateMD5(src: String): String = synchronized(lock) { HashUtil.calculateMD5(src) }
}
