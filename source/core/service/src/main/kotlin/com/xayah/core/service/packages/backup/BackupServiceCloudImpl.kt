package com.xayah.core.service.packages.backup

import com.xayah.core.data.repository.CloudRepository
import com.xayah.core.data.repository.PackageRepository
import com.xayah.core.data.repository.TaskRepository
import com.xayah.core.database.dao.PackageDao
import com.xayah.core.database.dao.TaskDao
import com.xayah.core.datastore.readCloudPkgOnlyDir
import com.xayah.core.model.DataType
import com.xayah.core.model.OpType
import com.xayah.core.model.OperationState
import com.xayah.core.model.TaskType
import com.xayah.core.model.database.CloudEntity
import com.xayah.core.model.database.PackageEntity
import com.xayah.core.model.database.preserveArchiveRelativeDir
import com.xayah.core.model.database.ProcessingInfoEntity
import com.xayah.core.model.database.TaskDetailPackageEntity
import com.xayah.core.model.database.TaskEntity
import com.xayah.core.model.util.get
import com.xayah.core.network.client.CloudClient
import com.xayah.core.rootservice.service.RemoteRootService
import com.xayah.core.service.util.CommonBackupUtil
import com.xayah.core.service.util.IncrementalBackupUtil
import com.xayah.core.service.util.IncrementalContext
import com.xayah.core.service.util.PackagesBackupUtil
import com.xayah.core.util.DateUtil
import com.xayah.core.util.PathUtil
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import javax.inject.Inject
import kotlin.coroutines.coroutineContext

@AndroidEntryPoint
internal class BackupServiceCloudImpl @Inject constructor() : AbstractBackupService() {
    override val mTAG: String = "BackupServiceCloudImpl"

    @Inject
    override lateinit var mRootService: RemoteRootService

    @Inject
    override lateinit var mPathUtil: PathUtil

    @Inject
    override lateinit var mCommonBackupUtil: CommonBackupUtil

    @Inject
    override lateinit var mTaskDao: TaskDao

    @Inject
    override lateinit var mTaskRepo: TaskRepository

    override val mTaskEntity by lazy {
        TaskEntity(
            id = 0,
            opType = OpType.BACKUP,
            taskType = TaskType.PACKAGE,
            startTimestamp = mStartTimestamp,
            endTimestamp = mEndTimestamp,
            backupDir = mRootDir,
            isProcessing = true,
        )
    }

    override suspend fun onTargetDirsCreated() {
        mCloudRepo.getClient().also { (c, e) ->
            mCloudEntity = e
            mClient = c
        }

        mRemotePath = mCloudEntity.remote
        mRemoteAppsDir = mPathUtil.getCloudRemoteAppsDir(mRemotePath)
        mRemoteConfigsDir = mPathUtil.getCloudRemoteConfigsDir(mRemotePath)
        mTaskEntity.update(cloud = mCloudEntity.name, backupDir = mRemotePath)
        mPkgOnlyDir = mContext.readCloudPkgOnlyDir().first()
        if (mPkgOnlyDir) log { "Cloud pkg-only dir name is enabled, uploading with legacy (package name only) directory names." }

        log { "Trying to create: $mRemoteAppsDir." }
        log { "Trying to create: $mRemoteConfigsDir." }
        mClient.mkdirRecursively(mRemoteAppsDir)
        mClient.mkdirRecursively(mRemoteConfigsDir)
    }

    private fun getRemoteAppDir(archivesRelativeDir: String) = "${mRemoteAppsDir}/${archivesRelativeDir}"

    // WebDAV 非 404 会抛异常，FTP 断连可能静默返回 false；无法确认存在时一律按不存在处理，
    // 让增量判定保守退化为全量备份，绝不因探测失败漏传。
    private fun remoteExists(path: String): Boolean =
        runCatching { mClient.exists(path) }.getOrDefault(false)

    // 「云端目录名不含中文」开关：开启后云端目录走 legacyArchivesRelativeDir（纯包名），
    // 避免不支持 UTF-8 文件名的 FTP/网盘服务器出现乱码目录甚至上传失败。本地目录名不受影响。
    override suspend fun resolveArchiveRelativeDir(p: PackageEntity): String =
        if (mPkgOnlyDir) p.legacyArchivesRelativeDir else p.archivesRelativeDir

    override suspend fun onAppDirCreated(archivesRelativeDir: String): Boolean = runCatchingOnService {
        mClient.mkdirRecursively(getRemoteAppDir(archivesRelativeDir))
    }

    /**
     * 云端同样支持增量，但必须基于远端 manifest 判定（[mRemoteIncremental] = true）。
     * 未变化类型若已随 preserve 归档，则从远端保护版本迁回新主目录，不重新打包上传。
     */
    override val mIncrementalEnabled: Boolean = true
    override val mRemoteIncremental: Boolean = true

    override suspend fun resolveMainBackupDir(existingMain: PackageEntity): String? {
        val srcNew = "${mRemoteAppsDir}/${existingMain.archivesRelativeDir}"
        val srcLegacy = "${mRemoteAppsDir}/${existingMain.legacyArchivesRelativeDir}"
        return if (remoteExists(srcNew)) srcNew
        else if (remoteExists(srcLegacy)) srcLegacy
        else null
    }

    override suspend fun resolveCurrentRemoteMainDir(p: PackageEntity): String? {
        val dir = getRemoteAppDir(resolveArchiveRelativeDir(p))
        return dir.takeIf { remoteExists(it) }
    }

    override suspend fun computeRemoteUnchangedTypes(
        p: PackageEntity,
        decisions: Map<DataType, IncrementalBackupUtil.SourceState>,
        mainDir: String,
    ): Set<DataType> = mPackagesBackupUtil.computeRemoteUnchanged(
        p = p,
        decisions = decisions,
        client = mClient,
        mainDir = mainDir,
    )

    override suspend fun buildIncrementalContext(
        decisions: Map<DataType, IncrementalBackupUtil.SourceState>,
        refDir: String?,
        remoteUnchanged: Set<DataType>,
    ): IncrementalContext = IncrementalContext(
        enabled = true,
        refDir = refDir,
        decisions = decisions,
        remoteClient = mClient,
        remoteRefDir = refDir,
        remoteUnchanged = remoteUnchanged,
    )

    override suspend fun backup(type: DataType, p: PackageEntity, r: PackageEntity?, t: TaskDetailPackageEntity, dstDir: String, ctx: IncrementalContext) {
        val remoteAppDir = getRemoteAppDir(resolveArchiveRelativeDir(p))
        if (type in ctx.remoteUnchanged) {
            val remoteRefDir = ctx.remoteRefDir
            if (remoteRefDir == null) {
                // 远端主目录中的归档与当前源一致，原地保留即可。
                t.update(dataType = type, state = OperationState.SKIP, progress = 1f)
                t.update(processingIndex = t.processingIndex + 1)
                return
            }
            val srcArchive = mPackagesBackupUtil.archiveDstIn(remoteRefDir, type, p)
            if (mCloudRepo.migrateRemoteArchive(client = mClient, srcArchive = srcArchive, dstDir = remoteAppDir)) {
                t.update(dataType = type, state = OperationState.SKIP, progress = 1f)
                t.update(processingIndex = t.processingIndex + 1)
                return
            }
            log { "Failed to migrate unchanged archive for $type, fallback to full backup." }
        }
        // 迁移失败的类型必须从 remoteUnchanged 移除，否则 backupApk/backupData 会再次直接 SKIP。
        val effectiveCtx = if (type in ctx.remoteUnchanged) {
            ctx.copy(remoteUnchanged = ctx.remoteUnchanged - type)
        } else {
            ctx
        }
        val result = if (type == DataType.PACKAGE_APK) {
            mPackagesBackupUtil.backupApk(p = p, t = t, r = r, dstDir = dstDir, ctx = effectiveCtx)
        } else {
            mPackagesBackupUtil.backupData(p = p, t = t, r = r, dataType = type, dstDir = dstDir, ctx = effectiveCtx)
        }
        if (result.isSuccess && t.get(type).state != OperationState.SKIP) {
            mPackagesBackupUtil.upload(client = mClient, p = p, t = t, dataType = type, srcDir = dstDir, dstDir = remoteAppDir)
        }
        t.update(dataType = type, progress = 1f)
        t.update(processingIndex = t.processingIndex + 1)
    }

    override suspend fun onConfigSaved(path: String, archivesRelativeDir: String) {
        mCloudRepo.upload(client = mClient, src = path, dstDir = getRemoteAppDir(archivesRelativeDir))
    }

    override suspend fun onItselfSaved(path: String, entity: ProcessingInfoEntity) {
        entity.update(state = OperationState.UPLOADING)
        var flag = true
        var progress = 0f
        with(CoroutineScope(coroutineContext)) {
            launch {
                while (flag) {
                    entity.update(content = "${(progress * 100).toInt()}%")
                    delay(500)
                }
            }
        }
        mCloudRepo.upload(client = mClient, src = path, dstDir = mRemotePath, onUploading = { read, total -> progress = read.toFloat() / total }).apply {
            entity.update(state = if (isSuccess) OperationState.DONE else OperationState.ERROR, log = if (isSuccess) null else outString, content = "100%")
        }
        flag = false
    }

    override suspend fun onIconsSaved(path: String, entity: ProcessingInfoEntity) {
        entity.update(state = OperationState.UPLOADING)
        var flag = true
        var progress = 0f
        with(CoroutineScope(coroutineContext)) {
            launch {
                while (flag) {
                    entity.update(content = "${(progress * 100).toInt()}%")
                    delay(500)
                }
            }
        }
        mCloudRepo.upload(client = mClient, src = path, dstDir = mRemoteConfigsDir, onUploading = { read, total -> progress = read.toFloat() / total }).apply {
            entity.update(state = if (isSuccess) OperationState.DONE else OperationState.ERROR, log = if (isSuccess) null else outString, content = "100%")
        }
        flag = false
    }

    override suspend fun onConfigsSaved(path: String, entity: ProcessingInfoEntity) {
        entity.update(state = OperationState.UPLOADING)
        var flag = true
        var progress = 0f
        with(CoroutineScope(coroutineContext)) {
            launch {
                while (flag) {
                    entity.update(content = "${(progress * 100).toInt()}%")
                    delay(500)
                }
            }
        }
        mCloudRepo.upload(client = mClient, src = path, dstDir = mRemoteConfigsDir, onUploading = { read, total -> progress = read.toFloat() / total }).apply {
            entity.update(state = if (isSuccess) OperationState.DONE else OperationState.ERROR, log = if (isSuccess) null else outString, content = "100%")
        }
        flag = false
    }

    override suspend fun clear() {
        mRootService.deleteRecursively(mRootDir)
        mClient.disconnect()
    }

    // 修复：保留历史备份在云场景失效。归档旧主备份需在远程执行 rename，否则旧备份被新备份上传覆盖。
    // 返回归档后的远端目录：未变化类型据此从保护版本迁移回新主目录；失败返回 null，由调用方回退全量。
    override suspend fun archiveMainBackup(existingMain: PackageEntity): String? {
        // 定位现存主备份的真实路径：先按新（应用名_包名）找，再回退旧（纯包名），
        // 这样无论「云端目录仅用包名」开关处于哪种状态都能命中现有目录。
        val srcNew = "${mRemoteAppsDir}/${existingMain.archivesRelativeDir}"
        val srcLegacy = "${mRemoteAppsDir}/${existingMain.legacyArchivesRelativeDir}"
        val isLegacy = !remoteExists(srcNew) && remoteExists(srcLegacy)
        val src = if (isLegacy) srcLegacy else srcNew
        if (!remoteExists(src)) return null

        // 归档必须落在**源目录自身的父目录**下（即 src 后追加 @preserveId）。
        // 若按 archivesRelativeDir 算目标，开关在两次备份间翻转时会变成跨父目录 rename，
        // FTP 等不支持自动建父目录的服务会抛 IOException 并崩溃（用户实测复现）。
        val srcRel = if (isLegacy) existingMain.legacyArchivesRelativeDir else existingMain.archivesRelativeDir
        var preserveId = DateUtil.getPreserveTimestamp()
        var archived = existingMain.copy(indexInfo = existingMain.indexInfo.copy(preserveId = preserveId))
        var dst = "${mRemoteAppsDir}/${preserveArchiveRelativeDir(srcRel, preserveId)}"
        while (remoteExists(dst)) {
            preserveId = DateUtil.nextPreserveTimestamp(preserveId)
            archived = existingMain.copy(indexInfo = existingMain.indexInfo.copy(preserveId = preserveId))
            dst = "${mRemoteAppsDir}/${preserveArchiveRelativeDir(srcRel, preserveId)}"
        }

        // 使用本任务独占的临时目录：绝不复用/删除整个云端暂存目录，避免并发或失败时误删其他暂存文件。
        val tmpDir = File(
            mContext.cacheDir,
            "preserve_${System.currentTimeMillis()}_${UUID.randomUUID()}",
        )
        try {
            if (tmpDir.mkdirs().not()) {
                log { "Failed to create preserve temp dir: ${tmpDir.path}" }
                return null
            }
            val tmpJsonPath = PathUtil.getPackageRestoreConfigDst(tmpDir.path)
            val writeResult = mRootService.writeJson(data = archived, dst = tmpJsonPath)
            if (writeResult.isSuccess.not()) {
                log { "Failed to write archived config for $src: ${writeResult.outString}" }
                return null
            }
            val uploadResult = mCloudRepo.upload(client = mClient, src = tmpJsonPath, dstDir = src)
            if (uploadResult.isSuccess.not()) {
                log { "Failed to upload archived config to $src: ${uploadResult.outString.take(300)}" }
                return null
            }

            var renamed = false
            try {
                mClient.renameTo(src, dst)
                renamed = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log { "Failed to rename archived cloud backup: $src -> $dst: ${e.message}" }
            }
            if (renamed.not()) {
                // rename 失败：src 仍在原位，但 config 已被改成 archived；尽量写回原记录，
                // 避免主目录被扫描成 preserveId 非 0 的幽灵历史版本。
                try {
                    val restoreWrite = mRootService.writeJson(data = existingMain, dst = tmpJsonPath)
                    if (restoreWrite.isSuccess) {
                        val restoreUpload = mCloudRepo.upload(client = mClient, src = tmpJsonPath, dstDir = src)
                        if (restoreUpload.isSuccess.not()) {
                            log { "Failed to restore config for $src: ${restoreUpload.outString.take(300)}" }
                        }
                    } else {
                        log { "Failed to write original config for $src: ${restoreWrite.outString}" }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    log { "Failed to restore config for $src: ${e.message}" }
                }
                return null
            }
            mPackageDao.upsert(archived)
            return dst
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log { "Failed to archive main cloud backup $src: ${e.message}" }
            return null
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    // 修复：清理超量旧归档需在远程执行删除，否则远程旧版本不会被真正删除
    override suspend fun deleteArchiveDir(old: PackageEntity) {
        val dirNew = "${mRemoteAppsDir}/${old.archivesRelativeDir}"
        // 同 medium 侧：afterPostProcessing() 在 clear() 之后执行，mClient 已 disconnect，
        // FTP 的 exists() 断连时静默返回 false 会让远端旧目录变成幽灵。重建短连接再删。
        var removed = false
        mCloudRepo.withClient(name = mCloudEntity.name) { client, _ ->
            val dir = if (runCatching { client.exists(dirNew) }.getOrDefault(false)) dirNew
            else "${mRemoteAppsDir}/${old.legacyArchivesRelativeDir}"
            if (runCatching { client.exists(dir) }.getOrDefault(false)) client.deleteRecursively(dir)
            // 删除后的复查无法确认时按「仍存在」处理，保留 DB 记录，避免产生幽灵版本。
            removed = runCatching { client.exists(dir) }.getOrDefault(true).not()
        }
        if (removed) {
            mPackageDao.delete(old.id)
        } else {
            log { "Failed to delete preserved cloud backup, keeping DB record: $dirNew" }
        }
    }

    @Inject
    override lateinit var mPackageDao: PackageDao

    @Inject
    override lateinit var mPackageRepo: PackageRepository

    @Inject
    override lateinit var mPackagesBackupUtil: PackagesBackupUtil

    override val mRootDir by lazy { mPathUtil.getCloudTmpDir() }
    override val mAppsDir by lazy { mPathUtil.getCloudTmpAppsDir() }
    override val mConfigsDir by lazy { mPathUtil.getCloudTmpConfigsDir() }

    @Inject
    lateinit var mCloudRepo: CloudRepository

    private lateinit var mCloudEntity: CloudEntity
    private lateinit var mClient: CloudClient
    private lateinit var mRemotePath: String
    private lateinit var mRemoteAppsDir: String
    private lateinit var mRemoteConfigsDir: String
    private var mPkgOnlyDir = false
}
