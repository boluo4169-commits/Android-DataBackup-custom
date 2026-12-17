package com.xayah.core.data.repository

import android.content.Context
import androidx.annotation.StringRes
import com.xayah.core.database.dao.CloudDao
import com.xayah.core.datastore.readCloudActivatedAccountName
import com.xayah.core.datastore.readCloudSplitSize
import com.xayah.core.model.database.CloudEntity
import com.xayah.core.network.client.CloudClient
import com.xayah.core.network.client.getCloud
import com.xayah.core.rootservice.service.RemoteRootService
import com.xayah.core.util.CloudRestoreCacheUtil
import com.xayah.core.util.LogUtil
import com.xayah.core.util.PathUtil
import com.xayah.core.util.SplitUtil
import com.xayah.core.util.filesDir
import com.xayah.core.util.model.ShellResult
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import java.io.File
import java.io.IOException
import java.io.PrintWriter
import java.io.StringWriter
import java.util.UUID
import javax.inject.Inject

class CloudRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val rootService: RemoteRootService,
    private val cloudDao: CloudDao,
) {
    companion object {
        /** 单卷上传最多尝试次数（含首次）。分卷大、链路慢，偶发断连不该让整份归档重来 */
        private const val UPLOAD_MAX_ATTEMPTS = 3

        /** 重试基础间隔：第 n 次失败后等 n 倍，即 10s / 20s */
        private const val UPLOAD_RETRY_DELAY_MS = 10_000L
    }

    /** 上传单个文件，失败重试 [UPLOAD_MAX_ATTEMPTS] 次；取消立即透传 */
    private suspend fun uploadWithRetry(client: CloudClient, src: String, dstDir: String, onUploading: (Long, Long) -> Unit, out: MutableList<String>) {
        var attempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            attempt++
            try {
                client.upload(src = src, dst = dstDir, onUploading = onUploading)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (attempt >= UPLOAD_MAX_ATTEMPTS) throw e
                val waitMs = UPLOAD_RETRY_DELAY_MS * attempt
                out.add(log { "Upload failed for ${PathUtil.getFileName(src)} (attempt $attempt/$UPLOAD_MAX_ATTEMPTS): ${e.message}, retry in ${waitMs}ms" })
                delay(waitMs)
            }
        }
    }

    private fun log(msg: () -> String): String = run {
        LogUtil.log { "CloudRepository" to msg() }
        msg()
    }

    fun getString(@StringRes resId: Int) = context.getString(resId)
    suspend fun upsert(item: CloudEntity) = cloudDao.upsert(item)
    suspend fun upsert(items: List<CloudEntity>) = cloudDao.upsert(items)
    suspend fun queryByName(name: String) = cloudDao.queryByName(name)
    suspend fun query() = cloudDao.query()

    /**
     * 归档在云端是否存在 —— **分卷形态也算存在**。
     *
     * 分卷上传后云端只有 `<归档>.part.aaa/.aab/…`，整档并不存在；恢复侧若只判断
     * `client.exists(src)` 会把分卷归档当成"没有"，直接跳过（2026-09-18 真机实测：
     * 恢复时 user.tar.zst 被跳过，日志 `Failed to connect to cloud or file not exist`）。
     * 所有恢复路径的存在性判断都应走这里。
     */
    fun exists(client: CloudClient, src: String): Boolean =
        client.exists(src) || splitParts(client = client, src = src).isNotEmpty()

    /** 该归档在云端的分卷列表（按名字排序 == 按字节顺序）；无分卷返回空列表 */
    fun splitParts(client: CloudClient, src: String): List<String> =
        try {
            splitPartsOrThrow(client = client, src = src)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }

    private fun splitPartsOrThrow(client: CloudClient, src: String): List<String> {
        val name = PathUtil.getFileName(src)
        return client.walkFileTree(PathUtil.getParentPath(src))
            .map { it.pathString }
            .filter { SplitUtil.isPartOf(PathUtil.getFileName(it), name) }
            .sorted()
    }

    /**
     * 严格存在性：分卷形态也算存在；网络/认证异常不吞掉。
     * 云端增量与迁移必须用它，避免把「连不上」误判成「不存在」而重传或漏传。
     */
    fun existsStrict(client: CloudClient, src: String): Boolean =
        client.exists(src) || splitPartsOrThrow(client = client, src = src).isNotEmpty()

    val clouds = cloudDao.queryFlow().distinctUntilChanged()

    suspend fun delete(entity: CloudEntity) = cloudDao.delete(entity)

    suspend fun upload(client: CloudClient, src: String, dstDir: String, onUploading: (read: Long, total: Long) -> Unit = { _, _ -> }): ShellResult = run {
        log { "Uploading..." }

        var isSuccess = true
        val out = mutableListOf<String>()
        PathUtil.setFilesDirSELinux(context)

        // 归档缺失/空文件绝不能上传：tar 返回 0 却没写出文件（磁盘满、重定向失败、
        // 外部 tar 被替换）时，旧值会被当成新备份传上去，而主版本目录已被 COPY 归档搬走，
        // 结果「完成页显示成功、默认恢复拿到空包/旧包」（真机第 7 轮 B2 实测 0 字节）。
        // 这里判失败会让调用方置 ERROR 并触发归档回滚，不留下残缺主版本。
        val srcFile = File(src)
        if (srcFile.exists().not() || srcFile.length() <= 0L) {
            out.add(log { "Upload aborted: archive missing or empty: $src" })
            return@run ShellResult(code = -1, input = listOf(), out = out)
        }

        // 云端分卷：只在「上传」这一层生效 —— 归档本身与本地文件都不动，
        // 所有备份（APK/USER/USER_DE/DATA/OBB/MEDIA）与迁移导出都走这里，一处改动全覆盖。
        val splitBytes = context.readCloudSplitSize().first().bytes
        val srcBytes = File(src).length()
        var parts: List<String> = emptyList()

        runCatching {
            if (splitBytes > 0 && srcBytes > splitBytes) {
                val splitted = SplitUtil.split(src = src, bytes = splitBytes)
                if (splitted.isSuccess.not()) throw IOException("Failed to split $src: ${splitted.outString}")
                parts = SplitUtil.listParts(src)
                if (parts.isEmpty()) throw IOException("Split produced no volumes for $src.")
                log { "Split $srcBytes bytes into ${parts.size} volumes ($splitBytes bytes each)." }

                var uploaded = 0L
                parts.forEachIndexed { index, part ->
                    currentCoroutineContext().ensureActive()
                    val partName = PathUtil.getFileName(part)
                    val partSize = File(part).length()
                    // 断点续传：远端已有同名且大小一致的分卷直接跳过。上次传到第 47 片断掉，
                    // 重跑只补剩下的 7 片，不再把前面 46 GB 重传一遍（2026-12-12 实测）。
                    val remoteSize = runCatching { client.size("$dstDir/$partName") }.getOrDefault(-1L)
                    if (partSize > 0L && remoteSize == partSize) {
                        uploaded += partSize
                        out.add(log { "Skip uploaded volume: $partName ($partSize bytes)" })
                        onUploading(uploaded, srcBytes)
                        return@forEachIndexed
                    }
                    log { "Uploading volume ${index + 1}/${parts.size}: $partName" }
                    uploadWithRetry(
                        client = client,
                        src = part,
                        dstDir = dstDir,
                        onUploading = { read, _ -> onUploading(uploaded + read, srcBytes) },
                        out = out,
                    )
                    uploaded += partSize
                }
                out.add(log { "Upload succeed (${parts.size} volumes)." })
            } else {
                uploadWithRetry(client = client, src = src, dstDir = dstDir, onUploading = onUploading, out = out)
                out.add("Upload succeed.")
            }
        }.onFailure {
            if (it is CancellationException) throw it
            isSuccess = false
            val stringWriter = StringWriter()
            val printWriter = PrintWriter(stringWriter)
            it.printStackTrace(printWriter)
            if (it.localizedMessage != null)
                out.add(log { stringWriter.toString() })
        }

        // 清理必须在「上传成功」之后：旧实现无条件删 src 与分卷，上传失败时本地归档也没了，
        // 既无法重试也无法排查，与注释「包已完整上传后」不符。
        // 清理动作本身与结果解耦：删不掉只是残留，不把业务判为失败。
        if (isSuccess) {
            parts.forEach { part ->
                rootService.deleteRecursively(part).also { result ->
                    if (result.not()) out.add(log { "Failed to delete $part." })
                }
            }
            rootService.deleteRecursively(src).also { result ->
                if (result.not()) out.add(log { "Failed to delete $src." })
            }
        } else {
            // 云端 Service 的 clear() 会删掉整个 mRootDir，而 mFilesDir 正是其子目录：
            // 只把归档留在原地等于没留。搬到 app 私有目录，clear() 碰不到，重试/排查才拿得到。
            val retryDir = "${context.filesDir()}/failed_uploads"
            rootService.mkdirs(retryDir)
            val stamp = System.currentTimeMillis()
            var kept = 0
            (parts + listOf(src)).forEach { path ->
                val target = "$retryDir/${stamp}_${File(path).name}"
                if (rootService.renameTo(path, target)) kept++
                else out.add(log { "Failed to preserve $path under $retryDir" })
            }
            out.add(log { "Upload failed, kept $kept archive(s) under $retryDir for retry: $src" })
        }

        ShellResult(code = if (isSuccess) 0 else -1, input = listOf(), out = out)
    }

    /** 下载远端小文本文件（.md5/.manifest）；缺失或失败返回 null，取消必须透传。 */
    suspend fun readRemoteText(client: CloudClient, src: String): String? {
        val tmpDir = File(context.filesDir(), "cloud_tmp_${UUID.randomUUID()}")
        return try {
            if (tmpDir.exists().not() && tmpDir.mkdirs().not()) return null
            client.download(src = src, dst = tmpDir.path, onDownloading = { _, _ -> })
            File(tmpDir, PathUtil.getFileName(src)).readText(Charsets.UTF_8)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    /** 从 .md5 文本中取出 32 位十六进制摘要；兼容 md5sum 的 `<hash>  <name>` 格式。 */
    private fun md5Token(text: String?): String? {
        val token = text?.trim()?.substringBefore(' ')?.substringBefore('\t')?.lowercase() ?: return null
        return token.takeIf { it.length == 32 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
    }

    private suspend fun downloadMd5Sidecar(client: CloudClient, src: String, dstDir: String) {
        try {
            if (client.exists("$src.md5")) {
                client.download(src = "$src.md5", dst = dstDir, onDownloading = { _, _ -> })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log { "Failed to download md5 sidecar for $src: ${e.message}." }
        }
    }

    private fun copyCachedArchive(cacheArchive: File, dstDir: String, srcName: String, expectedMd5: String) {
        cacheArchive.copyTo(File(dstDir, srcName), overwrite = true)
        File(dstDir, "$srcName.md5").writeText(expectedMd5, Charsets.UTF_8)
    }

    private fun directorySize(dir: File): Long = runCatching {
        if (dir.isFile) dir.length() else dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }.getOrDefault(0L)

    private data class RemoteArchiveLayout(val totalSize: Long, val split: Boolean)

    /**
     * 在决定是否写入恢复缓存前，严格探测远端对象的总大小和形态。
     * 大小未知、读取失败或分卷大小不全都返回 null，调用方必须绕过持久化缓存。
     */
    private suspend fun remoteArchiveLayout(client: CloudClient, src: String): RemoteArchiveLayout? {
        return try {
            if (client.exists(src)) {
                val size = client.size(src)
                if (size > 0L) RemoteArchiveLayout(size, split = false) else null
            } else {
                val parts = splitPartsOrThrow(client = client, src = src)
                if (parts.isEmpty()) return null
                val sizes = parts.map { client.size(it) }
                if (sizes.any { it <= 0L }) return null
                val total = sizes.sum()
                if (total > 0L) RemoteArchiveLayout(total, split = true) else null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    /** 清理超过上限的旧恢复缓存；当前正在使用的 entry 永不清理，并为即将写入的对象预留空间。 */
    private fun enforceCacheLimit(cacheRoot: File, protectedKey: String?, reserveBytes: Long = 0L) {
        runCatching {
            val entries = cacheRoot.listFiles()
                ?.filter { it.isDirectory }
                ?.map { CloudRestoreCacheUtil.Entry(it.name, directorySize(it), it.lastModified()) }
                .orEmpty()
            CloudRestoreCacheUtil.selectEvictions(
                entries = entries,
                maxBytes = CloudRestoreCacheUtil.MAX_CACHE_BYTES,
                protectedKey = protectedKey,
                reserveBytes = reserveBytes,
            ).forEach { key -> File(cacheRoot, key).deleteRecursively() }
        }
    }

    /** 下载完整归档到目标目录（兼容整档与分卷两种远端形态）。 */
    private suspend fun downloadArchiveToDir(
        client: CloudClient,
        src: String,
        dstDir: String,
        onDownloading: (written: Long, total: Long) -> Unit,
    ) {
        val srcName = PathUtil.getFileName(src)
        if (client.exists(src)) {
            client.download(src = src, dst = dstDir, onDownloading = onDownloading)
            return
        }

        val parts = splitPartsOrThrow(client = client, src = src)
        if (parts.isEmpty()) {
            throw IOException("Neither $srcName nor its volumes were found in ${PathUtil.getParentPath(src)}.")
        }

        log { "Found split archive $srcName in ${parts.size} volumes." }
        val sizes = parts.map { part ->
            try {
                client.size(part)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                -1L
            }
        }
        val total = if (sizes.all { it > 0L }) sizes.sum() else -1L
        var completed = 0L
        val localParts = mutableListOf<String>()
        parts.forEachIndexed { index, part ->
            currentCoroutineContext().ensureActive()
            val localPath = File(dstDir, PathUtil.getFileName(part)).path
            client.download(
                src = part,
                dst = dstDir,
                onDownloading = { read, _ -> onDownloading(completed + read, total) },
            )
            val actual = File(localPath).length().takeIf { it > 0L } ?: sizes[index].coerceAtLeast(0L)
            completed += actual
            localParts.add(localPath)
        }
        if (SplitUtil.merge(parts = localParts, dst = File(dstDir, srcName).path).not()) {
            throw IOException("Failed to merge ${parts.size} volumes into $srcName.")
        }
        localParts.forEach { rootService.deleteRecursively(it) }
        log { "Merged ${parts.size} volumes into $srcName." }
    }

    /** 整档下载到缓存 entry；校验失败立即删除坏归档，避免下次误命中。 */
    private suspend fun downloadWholeToCache(
        client: CloudClient,
        src: String,
        entryDir: File,
        expectedMd5: String,
        onDownloading: (written: Long, total: Long) -> Unit,
    ) {
        val archiveFile = File(entryDir, PathUtil.getFileName(src))
        archiveFile.delete()
        try {
            client.download(src = src, dst = entryDir.path, onDownloading = onDownloading)
            if (archiveFile.isFile.not() || CloudRestoreCacheUtil.verifyMd5(archiveFile, expectedMd5).not()) {
                archiveFile.delete()
                throw IOException("MD5 mismatch after downloading $src.")
            }
        } catch (e: CancellationException) {
            archiveFile.delete()
            throw e
        } catch (e: Throwable) {
            archiveFile.delete()
            throw e
        }
    }

    /**
     * 分卷下载到持久化 `entry/parts/`，支持逐卷断点续传；合并并校验 MD5 通过后才清理分卷。
     * 下载/合并失败保留已完成分卷，下一次恢复可以继续；校验失败则删除坏分卷与坏合并产物。
     */
    private suspend fun downloadSplitToCache(
        client: CloudClient,
        src: String,
        entryDir: File,
        expectedMd5: String,
        onDownloading: (written: Long, total: Long) -> Unit,
        out: MutableList<String>,
    ) {
        val srcName = PathUtil.getFileName(src)
        val parts = splitPartsOrThrow(client = client, src = src)
        if (parts.isEmpty()) {
            throw IOException("Neither $srcName nor its volumes were found in ${PathUtil.getParentPath(src)}.")
        }
        val partsDir = File(entryDir, "parts")
        if (partsDir.exists().not() && partsDir.mkdirs().not()) {
            throw IOException("Failed to create restore cache parts directory: ${partsDir.path}")
        }

        log { "Found split archive $srcName in ${parts.size} volumes." }
        val sizes = parts.map { part ->
            try {
                client.size(part)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                -1L
            }
        }
        val total = if (sizes.all { it > 0L }) sizes.sum() else -1L
        var completed = 0L
        val localParts = mutableListOf<String>()
        parts.forEachIndexed { index, part ->
            currentCoroutineContext().ensureActive()
            val localFile = File(partsDir, PathUtil.getFileName(part))
            val remoteSize = sizes[index]
            if (localFile.isFile && remoteSize > 0L && localFile.length() == remoteSize) {
                out.add(log { "Resume: skip cached volume ${localFile.name} ($remoteSize bytes)" })
                completed += localFile.length()
                onDownloading(completed, total)
                localParts.add(localFile.path)
                return@forEachIndexed
            }

            if (localFile.exists()) localFile.delete()
            client.download(
                src = part,
                dst = partsDir.path,
                onDownloading = { read, _ -> onDownloading(completed + read, total) },
            )
            val actual = localFile.length().takeIf { it > 0L } ?: remoteSize.coerceAtLeast(0L)
            completed += actual
            localParts.add(localFile.path)
        }

        val archiveFile = File(entryDir, srcName)
        archiveFile.delete()
        if (SplitUtil.merge(parts = localParts, dst = archiveFile.path).not()) {
            throw IOException("Failed to merge ${parts.size} volumes into $srcName.")
        }
        if (CloudRestoreCacheUtil.verifyMd5(archiveFile, expectedMd5).not()) {
            // 无法从合并结果定位是哪一卷损坏：保守删除全部分卷，避免下一次继续命中坏缓存。
            archiveFile.delete()
            partsDir.deleteRecursively()
            throw IOException("MD5 mismatch after merging $srcName; cached volumes discarded.")
        }
        partsDir.deleteRecursively()
        log { "Merged ${parts.size} volumes into $srcName and verified MD5." }
    }

    /**
     * 云端归档迁移：用于云端增量备份中「源未变化但 preserve 已把旧主备份改名」的场景。
     * 把保护版本里的归档与 sidecar 复制回当前主目录，避免重新打包上传。
     *
     * 失败返回 false，由调用方保守回退为完整备份；sidecar 补传失败只记日志，不影响主归档成功。
     */
    suspend fun migrateRemoteArchive(client: CloudClient, srcArchive: String, dstDir: String): Boolean {
        if (existsStrict(client = client, srcArchive).not()) return false
        val workDir = File(context.filesDir(), "cloud_migrate_${UUID.randomUUID()}")
        val archiveDir = File(workDir, "archive")
        val sidecarDir = File(workDir, "sidecars")
        try {
            if (archiveDir.mkdirs().not() || sidecarDir.mkdirs().not()) return false
            val srcName = PathUtil.getFileName(srcArchive)
            val manifestText = readRemoteText(client, "$srcArchive.manifest")
            val md5Text = readRemoteText(client, "$srcArchive.md5")

            if (client.exists(srcArchive)) {
                client.download(src = srcArchive, dst = archiveDir.path, onDownloading = { _, _ -> })
            } else {
                val parts = splitPartsOrThrow(client = client, src = srcArchive)
                if (parts.isEmpty()) return false
                val localParts = mutableListOf<String>()
                parts.forEach { part ->
                    currentCoroutineContext().ensureActive()
                    client.download(src = part, dst = archiveDir.path, onDownloading = { _, _ -> })
                    localParts.add(File(archiveDir, PathUtil.getFileName(part)).path)
                }
                if (SplitUtil.merge(parts = localParts, dst = File(archiveDir, srcName).path).not()) {
                    throw IOException("Failed to merge ${parts.size} volumes into $srcName.")
                }
                localParts.forEach { File(it).delete() }
            }

            val archiveFile = File(archiveDir, srcName)
            if (archiveFile.isFile.not() || archiveFile.length() <= 0L) return false

            // 目标目录创建失败不直接判死：部分服务端上传时会自动建父目录，让上传结果最终裁决。
            try {
                client.mkdirRecursively(dstDir)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log { "Failed to create migration destination $dstDir: ${e.message}" }
            }

            val uploadResult = upload(client = client, src = archiveFile.path, dstDir = dstDir)
            if (uploadResult.isSuccess.not()) {
                log { "Failed to migrate unchanged archive $srcArchive -> $dstDir: ${uploadResult.outString.take(300)}" }
                return false
            }

            val sidecars = mutableListOf<File>()
            md5Text?.takeIf { it.isNotBlank() }?.let { text ->
                File(sidecarDir, "$srcName.md5").apply {
                    writeText(text, Charsets.UTF_8)
                    sidecars.add(this)
                }
            }
            manifestText?.takeIf { it.isNotBlank() }?.let { text ->
                File(sidecarDir, "$srcName.manifest").apply {
                    writeText(text, Charsets.UTF_8)
                    sidecars.add(this)
                }
            }
            sidecars.forEach { sidecar ->
                try {
                    val result = upload(client = client, src = sidecar.path, dstDir = dstDir)
                    if (result.isSuccess.not()) {
                        log { "Failed to migrate sidecar ${sidecar.name}: ${result.outString.take(200)}" }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    log { "Failed to migrate sidecar ${sidecar.name}: ${e.message}" }
                }
            }
            log { "Migrated unchanged archive $srcArchive -> $dstDir." }
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log { "Failed to migrate unchanged archive $srcArchive -> $dstDir: ${e.message}" }
            return false
        } finally {
            workDir.deleteRecursively()
        }
    }

    suspend fun download(
        client: CloudClient,
        src: String,
        dstDir: String,
        deleteAfterDownloaded: Boolean = true,
        onDownloading: (written: Long, total: Long) -> Unit = { _, _ -> },
        cacheNamespace: String? = null,
        onDownloaded: suspend (path: String) -> Unit,
    ): ShellResult = run {
        log { "Downloading..." }

        var code = 0
        val out = mutableListOf<String>()
        rootService.deleteRecursively(dstDir)
        rootService.mkdirs(dstDir)
        PathUtil.setFilesDirSELinux(context)

        val srcName = PathUtil.getFileName(src)
        val cacheKey = cacheNamespace?.let { CloudRestoreCacheUtil.cacheKey(it, src) }
        val remoteMd5Text = if (cacheKey != null) readRemoteText(client, "$src.md5") else null
        val expectedMd5 = md5Token(remoteMd5Text)
        val cacheRoot = File(context.filesDir(), "cloud_restore_cache")
        val layout = if (cacheKey != null && expectedMd5 != null) remoteArchiveLayout(client, src) else null
        // 分卷缓存会同时经历“分卷 + 合并文件”，因此其峰值预算按两倍对象大小计算。
        val cacheBudget = if (layout?.split == true) CloudRestoreCacheUtil.MAX_CACHE_BYTES / 2 else CloudRestoreCacheUtil.MAX_CACHE_BYTES
        val useCache = cacheKey != null && expectedMd5 != null && layout != null &&
            CloudRestoreCacheUtil.canCache(layout.totalSize, cacheBudget) && (cacheRoot.exists() || cacheRoot.mkdirs())

        try {
            currentCoroutineContext().ensureActive()
            if (useCache) {
                val key = cacheKey!!
                val md5 = expectedMd5!!
                val entryDir = File(cacheRoot, key)
                if (entryDir.exists() && CloudRestoreCacheUtil.canCache(directorySize(entryDir), CloudRestoreCacheUtil.MAX_CACHE_BYTES).not()) {
                    entryDir.deleteRecursively()
                }
                val cachedArchive = File(entryDir, srcName)
                if (cachedArchive.isFile && CloudRestoreCacheUtil.verifyMd5(cachedArchive, md5)) {
                    log { "Restore cache hit: $srcName" }
                    copyCachedArchive(cachedArchive, dstDir, srcName, md5)
                } else {
                    // 未命中或残留不完整缓存时先移除当前 entry，再按预留空间淘汰旧项。
                    // 否则当前目录会同时被计入已用量和预留量，甚至被 protectedKey=null 误删。
                    entryDir.deleteRecursively()
                    val reserveBytes = if (layout!!.split) layout.totalSize * 2L else layout.totalSize
                    enforceCacheLimit(cacheRoot, protectedKey = key, reserveBytes = reserveBytes)
                    if (entryDir.mkdirs().not()) {
                        throw IOException("Failed to create restore cache entry: ${entryDir.path}")
                    }
                    if (client.exists(src)) {
                        downloadWholeToCache(client = client, src = src, entryDir = entryDir, expectedMd5 = md5, onDownloading = onDownloading)
                        File(entryDir, "parts").deleteRecursively()
                    } else {
                        downloadSplitToCache(
                            client = client,
                            src = src,
                            entryDir = entryDir,
                            expectedMd5 = md5,
                            onDownloading = onDownloading,
                            out = out,
                        )
                    }
                    if (CloudRestoreCacheUtil.canCache(directorySize(entryDir), CloudRestoreCacheUtil.MAX_CACHE_BYTES)) {
                        copyCachedArchive(File(entryDir, srcName), dstDir, srcName, md5)
                    } else {
                        // 远端声明的大小与实际不一致时，已下载内容绝不留在持久化缓存中；直接搬到恢复目标。
                        entryDir.deleteRecursively()
                        val downloaded = File(dstDir, srcName)
                        if (downloaded.isFile.not()) {
                            downloadArchiveToDir(client = client, src = src, dstDir = dstDir, onDownloading = onDownloading)
                        }
                        downloadMd5Sidecar(client = client, src = src, dstDir = dstDir)
                    }
                }
                if (entryDir.exists()) {
                    entryDir.setLastModified(System.currentTimeMillis())
                    enforceCacheLimit(cacheRoot, protectedKey = key)
                }
            } else {
                downloadArchiveToDir(client = client, src = src, dstDir = dstDir, onDownloading = onDownloading)
                downloadMd5Sidecar(client = client, src = src, dstDir = dstDir)
            }
            onDownloaded("$dstDir/$srcName")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            code = -2
            if (e.localizedMessage != null) out.add(log { e.localizedMessage!! })
        }

        if (code != 0) {
            out.add(log { "Failed to download $src." })
        }
        if (deleteAfterDownloaded) {
            rootService.deleteRecursively(dstDir).also { result ->
                code = if (result) code else -1
                if (result.not()) out.add(log { "Failed to delete $dstDir." })
            }
        }

        ShellResult(code = code, input = listOf(), out = out)
    }

    suspend fun getClient(name: String? = null): Pair<CloudClient, CloudEntity> {
        val entity = queryByName(name ?: context.readCloudActivatedAccountName().first())
        if (entity != null) if (entity.remote.isEmpty()) throw IllegalAccessException("${entity.name}: Remote directory is not set.")
        val client = entity?.getCloud()?.apply { connect() } ?: throw NullPointerException("Client is null.")
        return client to entity
    }

    suspend fun withClient(name: String? = null, block: suspend (client: CloudClient, entity: CloudEntity) -> Unit) = run {
        val (client, entity) = getClient(name)
        try {
            block(client, entity)
        } finally {
            // block 抛异常也必须断开，否则 FTP/SFTP/SMB 的 socket/session 泄漏
            runCatching { client.disconnect() }
        }
    }

    suspend fun withActivatedClients(block: suspend (clients: List<Pair<CloudClient, CloudEntity>>) -> Unit) = run {
        val clients: MutableList<Pair<CloudClient, CloudEntity>> = mutableListOf()
        try {
            cloudDao.queryActivated().forEach {
                if (it.remote.isEmpty()) throw IllegalAccessException("${it.name}: Remote directory is not set.")
                clients.add(it.getCloud().apply { connect() } to it)
            }
            block(clients)
        } finally {
            clients.forEach { runCatching { it.first.disconnect() } }
        }
    }
}
