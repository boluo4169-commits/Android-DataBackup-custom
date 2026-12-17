package com.xayah.core.service.util

import android.content.Context
import com.xayah.core.common.util.toLineString
import com.xayah.core.data.repository.CloudRepository
import com.xayah.core.data.repository.MediaRepository
import com.xayah.core.database.dao.TaskDao
import com.xayah.core.datastore.readCompressionLevel
import com.xayah.core.datastore.readCompressionThreads
import com.xayah.core.datastore.readFollowSymlinks
import com.xayah.core.service.R
import com.xayah.core.model.DataType
import com.xayah.core.model.OperationState
import com.xayah.core.model.database.MediaEntity
import com.xayah.core.model.database.TaskDetailMediaEntity
import com.xayah.core.model.util.getCompressPara
import com.xayah.core.network.client.CloudClient
import com.xayah.core.rootservice.service.RemoteRootService
import com.xayah.core.util.LogUtil
import com.xayah.core.util.PathUtil
import com.xayah.core.util.TrashedFilePatterns
import com.xayah.core.util.command.StorageLimit
import com.xayah.core.util.command.Tar
import com.xayah.core.util.command.TrashedUtil
import com.xayah.core.util.model.ShellResult
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.coroutines.coroutineContext
import com.xayah.core.datastore.readCloudSplitSize
import com.xayah.core.model.util.cloudSplitSuggestion
import com.xayah.core.model.util.formatSize
import com.xayah.core.model.util.shouldSuggestCloudSplit
import com.xayah.core.model.util.CLOUD_SPLIT_HINT_MARK

class MediumBackupUtil @Inject constructor(
    @ApplicationContext val context: Context,
    private val rootService: RemoteRootService,
    private val taskDao: TaskDao,
    private val mediaRepository: MediaRepository,
    private val commonBackupUtil: CommonBackupUtil,
    private val cloudRepository: CloudRepository,
) {
    companion object {
        private const val TAG = "MediumBackupUtil"
    }

    private fun log(onMsg: () -> String): String = run {
        val msg = onMsg()
        LogUtil.log { TAG to msg }
        msg
    }

    private fun MediaEntity.getDataBytes() = mediaInfo.dataBytes

    private fun MediaEntity.setDataBytes(sizeBytes: Long) = run { mediaInfo.dataBytes = sizeBytes }
    private fun MediaEntity.setDisplayBytes(sizeBytes: Long) = run { mediaInfo.displayBytes = sizeBytes }

    private fun TaskDetailMediaEntity.getLog() = mediaInfo.log

    private suspend fun TaskDetailMediaEntity.updateInfo(
        state: OperationState? = null,
        bytes: Long? = null,
        log: String? = null,
        content: String? = null,
    ) = run {
        mediaInfo.also {
            if (state != null) it.state = state
            if (bytes != null) it.bytes = bytes
            if (log != null) it.log = log
            if (content != null) it.content = content
        }
        taskDao.upsert(this)
    }

    /**
     * @param allowIncremental false = 不参与增量：既不判「未变化」也不写清单。
     * @param remoteClient / @param remoteArchive 云端增量判定：两者非空时读远端 `.manifest` 与当前源清单比对，
     *   命中「未变化」直接 SKIP（不归档旧主版本、不执行 tar、不上传）；云端绝不用本地暂存归档判增量
     *   （暂存目录可能残留上次中断的旧归档，拿它判会漏传 → 远端主备份缺该类型）。
     * @param beforeCompress 只在「确实要重打」时调用（「保留历史备份」在此归档旧主版本）。
     *   放在这里而不是 Service 层，是为了让归档与增量判定天然同步：内容没变走 SKIP 时
     *   绝不归档，否则 `.manifest` 被搬走，下次必然全量重打。
     */
    suspend fun backupMedia(
        m: MediaEntity,
        t: TaskDetailMediaEntity,
        r: MediaEntity?,
        dstDir: String,
        allowIncremental: Boolean = true,
        remoteClient: CloudClient? = null,
        remoteArchive: String? = null,
        beforeCompress: suspend () -> Unit = {},
    ): ShellResult = run {
        log { "Backing up ${DataType.MEDIA_MEDIA.type}..." }

        val name = m.name
        val ct = m.indexInfo.compressionType
        val dst = mediaRepository.getArchiveDst(dstDir = dstDir, ct = ct)
        var isSuccess = true
        val out = mutableListOf<String>()
        val src = m.path
        val srcDir = PathUtil.getParentPath(src)

        // Check the existence of origin path.
        rootService.exists(src).also {
            if (it.not()) {
                isSuccess = false
                out.add(log { "Not exist: $src" })
                t.updateInfo(state = OperationState.ERROR, log = out.toLineString())
                return@run ShellResult(code = -1, input = listOf(), out = out)
            }
        }

        val level = context.readCompressionLevel().first()
        val threads = context.readCompressionThreads().first()
        val followSymlinks = context.readFollowSymlinks().first()
        val params = IncrementalBackupUtil.ArchiveParams(
            compressionType = ct.name,
            level = level,
            threads = threads,
            followSymlinks = followSymlinks,
            // glob 排除项只进指纹、不进 walk：walk 是 tar 打包集合的超集，
            // 回收站文件被系统真删之类只会让本次跳过失效，绝不会漏掉真实变化。
            exclusionList = TrashedFilePatterns,
        )
        // 云端增量同样需要源清单哈希：用于和远端 `.manifest` 比对，命中即可跳过 tar 与上传。
        val srcHash = if (allowIncremental) IncrementalBackupUtil.computeSourceHash(srcAbs = src, pruneDirs = listOf(), followSymlinks = followSymlinks) else null

        // 云端增量：远端归档确实存在且其 `.manifest` 与当前源清单一致 → 直接 SKIP。
        // 必须先于 beforeCompress() 判定：命中时绝不归档旧主版本、也不执行 tar。
        // 网络/解析异常一律按「已变化」处理（保守），取消异常必须透传。
        val remoteUnchanged = remoteClient != null &&
            remoteArchive != null &&
            srcHash != null &&
            try {
                cloudRepository.existsStrict(client = remoteClient, src = remoteArchive) &&
                    cloudRepository.readRemoteText(
                        client = remoteClient,
                        src = IncrementalBackupUtil.manifestPath(remoteArchive)
                    )?.let {
                        IncrementalBackupUtil.matches(it, srcHash, params)
                    } == true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                false
            }

        val sizeBytes = rootService.calculateSize(src)
        // 同 packages 侧：FAT32 目标分区装不下 4 GiB 以上的单文件，提前拦下并说明原因
        if (StorageLimit.isBlockedByFat32(dst, sizeBytes)) {
            out.add(log { context.getString(R.string.fat32_archive_skipped, StorageLimit.formatGb(sizeBytes)) })
            t.updateInfo(state = OperationState.ERROR, log = out.toLineString())
            return@run ShellResult(code = -1, input = listOf(), out = out)
        }
        t.updateInfo(state = OperationState.PROCESSING, bytes = sizeBytes)
        // 云端只用远端 `.manifest` 判定；本地备份才用本地暂存归档旁的 `.manifest`
        // （云端暂存目录可能残留上次中断的旧归档，拿它判会跳过打包+上传 → 远端缺件）。
        val localUnchanged = remoteClient == null &&
            allowIncremental &&
            srcHash != null &&
            rootService.exists(dst) &&
            IncrementalBackupUtil.isUnchanged(rootService, dst, params, srcHash)
        var skipped = false
        if (remoteUnchanged || localUnchanged) {
            skipped = true
            t.updateInfo(state = OperationState.SKIP)
            out.add(log { "Data has not changed." })
        } else {
            // 归档失败不能阻断备份：旧主备份仍在原位，新包照常覆盖它即可（安全降级）。
            // CancellationException 必须透传，不能被 runCatching 吞掉。
            try {
                beforeCompress()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                out.add(log { "Failed to archive previous media backup: ${e.message}" })
            }
            // 「保留历史备份」会把主目录 rename 成 name@ts，而 Service 层的 mkdirs(dstDir)
            // 发生在归档之前。这里必须重建主目录，否则 Tar.compress 无目录可写、整项备份失败。
            // 云端归档动的是远端目录（子类已自行 mkdirRecursively），这里重建的是本地暂存目录，
            // 两条链路都需要，互不冲突。
            rootService.mkdirs(dstDir)
            // Compress and test.
            log { "ExclusionList: $TrashedFilePatterns." }
            // 光报模式用户看不出跳了哪些文件（一个相册目录实测几百个），顺手把命中项捞出来报一下
            TrashedUtil.logExcluded(scene = " from backup", paths = TrashedUtil.scanDir(src))
            Tar.compress(
                // 跳过媒体库回收站/写入中的文件（.trashed-* / .pending-*）。
                // 判据见 TrashedFilePatterns —— 这类文件还在目录里，但 MediaStore 标了
                // is_trashed/is_pending：相册看不见、到期被真删，打进归档只会变成一批
                // 「存在却不可见」的死文件。
                exclusionList = TrashedFilePatterns,
                h = if (followSymlinks) "-h" else "",
                srcDir = srcDir,
                src = PathUtil.getFileName(src),// the name is not always the actual file name of the source,but the src does contain
                dst = dst,
                extra = ct.getCompressPara(level, threads)
            ).also { result ->
                // tar 的非 0 退出码有两类，归档本身都可能已完整写出，故不在此处判失败，
                // 统一交给紧随其后的 testArchive 裁定（能被 tar -tf 完整列出即算成功）：
                //  1 = 读取期间源有变动（措辞有多种：file changed / file removed before we read it /
                //      file shrank 等），不逐条枚举警告文案（枚举必漏，实测抖音 btm_scope_config 翻车）；
                //  2 = 个别条目无法读取（实测 DCIM/.tmfs 这类隐藏目录连 root 都 Permission denied）。
                // 归档真损坏（如磁盘写满）时 testArchive 会失败、最终仍判失败，所以不存在放行坏归档的风险。
                if (result.isSuccess.not()) {
                    log { "tar exited with code ${result.code}; archive kept, verdict by testArchive." }
                }
                if (StorageLimit.isTooLargeError(result.code, result.out)) {
                    out.add(log { context.getString(R.string.fat32_archive_aborted) })
                }
                out.addAll(result.out)
            }
            commonBackupUtil.testArchive(src = dst, ct = ct).also { result ->
                isSuccess = isSuccess && result.isSuccess
                out.addAll(result.out)
                if (result.isSuccess) {
                    // testArchive 只判 tar -tf 的退出码：tar 返回 0 却没写出归档时会误判成功
                    // （真机第 7 轮 B2 抓到 0 字节主版本 + 完成页谎报成功）。必须再校验
                    // 归档真实存在且非空，判失败才能让 COPY 归档回滚、不留下残缺主版本。
                    val archiveBytes = if (rootService.exists(dst)) rootService.calculateSize(dst) else 0L
                    if (archiveBytes <= 0L) {
                        isSuccess = false
                        out.add(log { "Archive is empty after compression: $dst" })
                    } else {
                        m.setDataBytes(sizeBytes)
                        m.setDisplayBytes(archiveBytes)
                        ChecksumUtil.write(rootService = rootService, src = dst)?.let { md5 ->
                            out.add(log { "Checksum: $md5" })
                        }
                        // 增量清单随归档落盘：下次备份据此判定「未变化」跳过 tar。
                        if (allowIncremental && srcHash != null) IncrementalBackupUtil.write(rootService, dst, srcHash, params)
                    }
                }
            }
        }

        t.updateInfo(
            state = if (skipped) null else if (isSuccess) OperationState.DONE else OperationState.ERROR,
            log = out.toLineString()
        )

        ShellResult(code = if (isSuccess) 0 else -1, input = listOf(), out = out)
    }

    suspend fun upload(client: CloudClient, m: MediaEntity, t: TaskDetailMediaEntity, srcDir: String, dstDir: String) = run {
        val ct = m.indexInfo.compressionType
        val src = mediaRepository.getArchiveDst(dstDir = srcDir, ct = ct)
        t.updateInfo(state = OperationState.UPLOADING)

        // 归档较大且未开分卷：提示用户开分卷（阈值见 CLOUD_SPLIT_SUGGEST_BYTES）。
        // 同一次任务只提示一次 —— 日志里已含标记就不再追加，避免每个大文件刷一遍。
        runCatching {
            val archiveBytes = java.io.File(src).length()
            if (shouldSuggestCloudSplit(cloudSplitSize = context.readCloudSplitSize().first(), archiveBytes = archiveBytes)) {
                val hint = cloudSplitSuggestion(archiveBytes.toDouble().formatSize())
                if (t.getLog().contains(CLOUD_SPLIT_HINT_MARK).not()) {
                    t.updateInfo(log = (t.getLog() + "\n" + hint).trim())
                }
            }
        }

        var flag = true
        var progress = 0f
        with(CoroutineScope(coroutineContext)) {
            launch {
                while (flag) {
                    t.updateInfo(content = "${(progress * 100).toInt()}%")
                    delay(500)
                }
            }
        }

        var uploadSuccess = false
        val uploadResult = cloudRepository.upload(client = client, src = src, dstDir = dstDir, onUploading = { read, total -> progress = read.toFloat() / total }).apply {
            uploadSuccess = isSuccess
            flag = false
            t.updateInfo(state = if (isSuccess) OperationState.DONE else OperationState.ERROR, log = t.getLog() + "\n${outString}", content = "100%")
        }
        if (uploadResult.isSuccess.not()) {
            log { "Cloud upload failed: ${uploadResult.outString.take(500)}" }
        }

        // sidecar 跟随归档上传：md5 供云端恢复完整性校验，manifest 供下次云端增量判定「未变化」。
        // 主归档上传成功后 CloudRepository.upload 会删掉本地归档本体，但两个 sidecar 仍在本地，可独立补传；
        // sidecar 自身失败只记日志不阻断（恢复校验退化为跳过 / 下次增量退化为全量重传，无正确性影响）。
        if (uploadSuccess) {
            listOf("$src.md5", IncrementalBackupUtil.manifestPath(src)).forEach { sidecar ->
                try {
                    if (java.io.File(sidecar).exists()) {
                        cloudRepository.upload(client = client, src = sidecar, dstDir = dstDir).also { result ->
                            if (result.isSuccess.not()) log { "Failed to upload sidecar $sidecar: ${result.outString.take(200)}" }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    log { "Failed to upload sidecar $sidecar: ${e.message}." }
                }
            }
        }
    }
}
