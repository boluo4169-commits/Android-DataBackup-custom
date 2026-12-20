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
import com.xayah.core.util.LogUtil
import com.xayah.core.util.PathUtil
import com.xayah.core.util.SplitUtil
import com.xayah.core.util.filesDir
import com.xayah.core.util.model.ShellResult
import com.xayah.core.util.withLog
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import java.io.File
import java.io.IOException
import java.io.PrintWriter
import java.io.StringWriter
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
    fun splitParts(client: CloudClient, src: String): List<String> = runCatching {
        val name = PathUtil.getFileName(src)
        val directory = PathUtil.getParentPath(src)
        client.listFiles(directory).files
            .filter { SplitUtil.isPartOf(it.name, name) }
            .map { "$directory/${it.name}" }
            .sorted()
    }.getOrDefault(emptyList())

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

        val checksum = File("$src.md5").takeIf { it.isFile }
        runCatching {
            if (splitBytes > 0 && srcBytes > splitBytes) {
                val splitted = SplitUtil.split(src = src, bytes = splitBytes)
                if (!splitted.isSuccess) throw IOException("Failed to split $src: ${splitted.outString}")
                parts = SplitUtil.listParts(src)
                if (parts.isEmpty() || SplitUtil.totalBytes(parts) != srcBytes) {
                    throw IOException("Split volumes do not match archive size: $src")
                }
            }
            val archives = parts.ifEmpty { listOf(src) }
            val files = archives + listOfNotNull(checksum?.path)
            CloudUploadTransaction.replace(
                client = client,
                directory = dstDir,
                archiveName = srcFile.name,
                names = files.map { File(it).name },
                upload = { staging ->
                    var uploaded = 0L
                    val ready = mutableMapOf<String, String>()
                    for (path in archives) {
                        val file = File(path)
                        val cached = if (parts.isEmpty()) null else "$dstDir/${SplitUtil.resumeName(file)}"
                        if (cached != null && client.exists(cached) && client.size(cached) == file.length()) {
                            ready[cached] = "$staging/${file.name}"
                            uploaded += file.length()
                            onUploading(uploaded, srcBytes)
                            continue
                        }
                        uploadWithRetry(client, path, staging, { read, _ -> onUploading(uploaded + read, srcBytes) }, out)
                        if (client.size("$staging/${File(path).name}") != File(path).length()) {
                            throw IOException("Uploaded file size mismatch: $path")
                        }
                        if (cached != null) {
                            // Only a completed transfer can acquire the content-specific name.
                            if (client.exists(cached)) client.deleteFile(cached)
                            client.renameTo("$staging/${file.name}", cached)
                            ready[cached] = "$staging/${file.name}"
                        }
                        uploaded += file.length()
                    }
                    if (checksum != null) {
                        uploadWithRetry(client, checksum.path, staging, { _, _ -> }, out)
                        if (client.size("$staging/${checksum.name}") != checksum.length()) {
                            throw IOException("Uploaded checksum size mismatch: ${checksum.name}")
                        }
                    }
                    for ((cached, destination) in ready) client.renameTo(cached, destination)
                },
                onCleanupFailure = { message -> out.add(log { message }) },
            )
            out.add(log { "Upload published (${archives.size} file(s))." })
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
            (parts + listOfNotNull(checksum?.path)).forEach { part ->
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
            (parts + listOf(src) + listOfNotNull(checksum?.path)).forEach { path ->
                val target = "$retryDir/${stamp}_${File(path).name}"
                if (rootService.renameTo(path, target)) kept++
                else out.add(log { "Failed to preserve $path under $retryDir" })
            }
            out.add(log { "Upload failed, kept $kept archive(s) under $retryDir for retry: $src" })
        }

        ShellResult(code = if (isSuccess) 0 else -1, input = listOf(), out = out)
    }

    suspend fun download(
        client: CloudClient,
        src: String,
        dstDir: String,
        deleteAfterDownloaded: Boolean = true,
        onDownloading: (written: Long, total: Long) -> Unit = { _, _ -> },
        onDownloaded: suspend (path: String) -> Unit,
    ): ShellResult =
        run {
            log { "Downloading..." }

            var code = 0
            val out = mutableListOf<String>()
            rootService.deleteRecursively(dstDir)
            rootService.mkdirs(dstDir)
            PathUtil.setFilesDirSELinux(context)

            val srcName = PathUtil.getFileName(src)
            runCatching {
                if (client.exists(src)) {
                    client.download(src = src, dst = dstDir, onDownloading = onDownloading)
                } else {
                    // 分卷归档：整档不存在 → 按序下载各卷再合并成完整归档。
                    // 后续 .md5 校验、解压链路完全不变（md5 一直是整档的校验值）。
                    val parts = splitParts(client = client, src = src)
                    if (parts.isEmpty())
                        throw IOException("Neither $srcName nor its volumes were found in ${PathUtil.getParentPath(src)}.")

                    log { "Found split archive $srcName in ${parts.size} volumes." }
                    val total = parts.sumOf { client.size(it) }
                    var downloaded = 0L
                    val localParts = mutableListOf<String>()
                    parts.forEach { part ->
                        client.download(
                            src = part,
                            dst = dstDir,
                            onDownloading = { read, _ -> onDownloading(downloaded + read, total) }
                        )
                        downloaded += client.size(part)
                        localParts.add("$dstDir/${PathUtil.getFileName(part)}")
                    }

                    if (SplitUtil.merge(parts = localParts, dst = "$dstDir/$srcName").not())
                        throw IOException("Failed to merge ${parts.size} volumes into $srcName.")
                    localParts.forEach { rootService.deleteRecursively(it) }
                    log { "Merged ${parts.size} volumes into $srcName." }
                }
            }.onFailure {
                code = -2
                if (it.localizedMessage != null)
                    out.add(log { it.localizedMessage!! })
            }

            if (code == 0) {
                // 云端归档的 md5 sidecar 一并下载（存在才下）：恢复侧 ChecksumUtil.verify 依赖它，
                // 没有它校验会静默跳过，损坏的归档将无告警地被恢复
                runCatching {
                    if (client.exists("$src.md5")) client.download(src = "$src.md5", dst = dstDir, onDownloading = { _, _ -> })
                }.withLog()
                onDownloaded("$dstDir/${PathUtil.getFileName(src)}")
            } else {
                out.add(log { "Failed to download $src." })
            }
            if (deleteAfterDownloaded)
                rootService.deleteRecursively(dstDir).also { result ->
                    code = if (result) code else -1
                    if (result.not()) out.add(log { "Failed to delete $dstDir." })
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
