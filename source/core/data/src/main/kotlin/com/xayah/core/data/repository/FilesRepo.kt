package com.xayah.core.data.repository

import android.content.Context
import com.xayah.core.database.dao.MediaDao
import com.xayah.core.datastore.ConstantUtil
import com.xayah.core.datastore.di.DbDispatchers.Default
import com.xayah.core.datastore.di.Dispatcher
import com.xayah.core.hiddenapi.castTo
import com.xayah.core.model.CompressionType
import com.xayah.core.model.DataType
import com.xayah.core.model.File
import com.xayah.core.model.OpType
import com.xayah.core.model.database.LabelFileCrossRefEntity
import com.xayah.core.model.database.MediaEntity
import com.xayah.core.model.database.MediaExtraInfo
import com.xayah.core.model.database.MediaIndexInfo
import com.xayah.core.model.database.MediaInfo
import com.xayah.core.model.database.asExternalModel
import com.xayah.core.model.util.PreserveItem
import com.xayah.core.model.util.buildPreserveIndexMap
import com.xayah.core.rootservice.service.RemoteRootService
import com.xayah.core.util.ConfigsMediaRestoreName
import com.xayah.core.util.DateUtil
import com.xayah.core.util.LogUtil
import com.xayah.core.util.PathUtil
import com.xayah.core.util.localBackupSaveDir
import com.xayah.core.util.withLog
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import javax.inject.Inject

class FilesRepo @Inject constructor(
    @ApplicationContext private val context: Context,
    @Dispatcher(Default) private val defaultDispatcher: CoroutineDispatcher,
    private val filesDao: MediaDao,
    private val mediaRepo: MediaRepository,
    private val pathUtil: PathUtil,
    private val rootService: RemoteRootService,
    private val cloudRepo: CloudRepository,
) {
    companion object {
        private const val TAG = "FilesRepo"
    }

    private fun log(block: () -> String): String = block().also { LogUtil.log { TAG to it } }

    fun getFile(id: Long) = filesDao.queryFileFlow(id)

    fun getFiles(
        opType: OpType,
        listData: Flow<ListData>,
        refs: Flow<List<LabelFileCrossRefEntity>>,
        labels: Flow<Set<String>>,
        cloudName: String,
        backupDir: String
    ): Flow<List<File>> = combine(
        listData,
        refs,
        labels,
        when (opType) {
            OpType.BACKUP -> filesDao.queryFilesFlow(opType = opType, existed = true, blocked = false)
            OpType.RESTORE -> filesDao.queryFilesFlow(opType = opType, cloud = cloudName, backupDir = backupDir)
        }
    ) { lData, lRefs, lLabels, files ->
        val data = lData.castTo<ListData.Files>()
        files.asSequence()
            .filter(mediaRepo.getKeyPredicateNew(key = data.searchQuery))
            .filter { if (lLabels.isNotEmpty()) lRefs.find { ref -> it.path == ref.path && it.preserveId == ref.preserveId } != null else true }
            .sortedWith(mediaRepo.getSortComparatorNew(sortIndex = data.sortIndex, sortType = data.sortType))
            .sortedByDescending { p -> p.extraInfo.activated }.toList()
            .let { list ->
                // 文件侧「保护」只改写 indexInfo.preserveId，lastBackupTime 整组保持原值，
                // 因此序号按 preserveId 排而不是时间；分组把不同路径 / 不同备份源隔开。
                val indexMap = buildPreserveIndexMap(
                    list.map { entity ->
                        PreserveItem(
                            id = entity.id,
                            groupKey = listOf(
                                entity.name,
                                entity.path,
                                entity.indexInfo.cloud,
                                entity.indexInfo.backupDir,
                            ),
                            preserveId = entity.preserveId,
                        )
                    }
                )
                list.map { it.asExternalModel(preserveIndex = indexMap[it.id] ?: 0) }
            }
    }.flowOn(defaultDispatcher)

    /** 恢复页按当前备份源限定计数（与 [getFiles] 的 RESTORE 分支同口径）；备份页传 null 保持全库。 */
    fun countFiles(opType: OpType, cloud: String? = null, backupDir: String? = null): Flow<Long> =
        if (cloud != null && backupDir != null) filesDao.countFilesBySourceFlow(opType, cloud, backupDir)
        else filesDao.countFilesFlow(opType = opType, existed = true, blocked = false)

    fun countSelectedFiles(opType: OpType, cloud: String? = null, backupDir: String? = null): Flow<Long> =
        if (cloud != null && backupDir != null) filesDao.countActivatedFilesBySourceFlow(opType, cloud, backupDir)
        else filesDao.countActivatedFilesFlow(opType = opType, existed = true, blocked = false)

    /** 备份引导页用：取激活中的文件备份条目（与文件备份页全选同集合语义）。 */
    suspend fun queryActivatedBackupFiles() = filesDao.queryActivated(OpType.BACKUP).filter { it.extraInfo.existed }

    suspend fun selectFile(id: Long, selected: Boolean) {
        filesDao.activateById(id, selected)
    }

    suspend fun selectAll(ids: List<Long>) {
        filesDao.activateByIds(ids, true)
    }

    /**
     * 定时备份/一键备份用：全选文件备份列表（与文件备份页全选同集合语义：
     * BACKUP + blocked=false + existed=true，目录暂时不存在的条目跳过）。
     */
    suspend fun activateAllForBackup() {
        val files = filesDao.query(opType = OpType.BACKUP, blocked = false).filter { it.extraInfo.existed }
        filesDao.activateByIds(files.map { it.id }, true)
    }

    /** 一键恢复用：当前备份源是否已有恢复记录（没有说明云端/本地清单还没扫进数据库）。 */
    suspend fun hasRestoreRecords(cloud: String, backupDir: String): Boolean =
        filesDao.query(opType = OpType.RESTORE, blocked = false)
            .any { it.indexInfo.cloud == cloud && it.indexInfo.backupDir == backupDir }

    /**
     * 一键恢复用：全选「所选备份源」的文件目录。
     *
     * 这里刻意不过滤 `extraInfo.existed`：备份侧过滤是因为本地目录可能暂时不存在，
     * 而恢复记录来自归档扫描，existed 反映的是本机目录状态，不该决定能否从备份恢复。
     * 按 [cloud] + [backupDir] 限定是必须的：整表全选会把其它备份源的目录也勾上，
     * 而恢复服务只查当前源，结果就是「看着勾选了、实际一个都不恢复」。
     */
    suspend fun activateAllForRestore(cloud: String, backupDir: String) {
        val files = filesDao.query(opType = OpType.RESTORE, blocked = false)
            .filter { it.indexInfo.cloud == cloud && it.indexInfo.backupDir == backupDir }
        filesDao.activateByIds(files.map { it.id }, true)
    }

    /** 一键恢复按勾选重建选择前先清空，同样只作用在当前备份源。 */
    suspend fun clearAllForRestore(cloud: String, backupDir: String) {
        val files = filesDao.query(opType = OpType.RESTORE, blocked = false)
            .filter { it.indexInfo.cloud == cloud && it.indexInfo.backupDir == backupDir }
        filesDao.activateByIds(files.map { it.id }, false)
    }

    /**
     * 「全部不选」：清空该 [opType] 下整张表的勾选，不受列表页筛选影响。
     * 与 [AppsRepo.clearAllActivated] 同口径，原因见其注释：按可见集合清会留下被隐藏的
     * 已选目录，恢复时会被误恢复。
     */
    suspend fun clearAllActivated(opType: OpType) {
        filesDao.clearActivated(opType)
    }

    /** 按指定 id 局部取消勾选。批量「全部不选」请走 [clearAllActivated]。 */
    suspend fun unselectAll(ids: List<Long>) {
        filesDao.activateByIds(ids, false)
    }

    suspend fun reverseAll(ids: List<Long>) {
        filesDao.reverseActivatedByIds(ids)
    }

    suspend fun blockSelected(ids: List<Long>) {
        filesDao.blockByIds(ids)
    }

    suspend fun deleteSelected(ids: List<Long>) {
        val filesDir = pathUtil.getLocalBackupFilesDir()
        val deletedIds = mutableListOf<Long>()
        ids.forEach {
            val file = filesDao.queryById(it)
            if (file != null) {
                val isSuccess = if (file.indexInfo.cloud.isEmpty()) {
                    val src = "${filesDir}/${file.archivesRelativeDir}"
                    rootService.deleteRecursively(src)
                } else {
                    runCatching {
                        cloudRepo.withClient(file.indexInfo.cloud) { client, entity ->
                            val remote = entity.remote
                            val remoteArchivesMediumDir = pathUtil.getCloudRemoteFilesDir(remote)
                            val src = "${remoteArchivesMediumDir}/${file.archivesRelativeDir}"
                            if (client.exists(src)) client.deleteRecursively(src)
                        }
                    }.withLog().isSuccess
                }
                if (isSuccess) deletedIds.add(file.id)
            }
        }
        filesDao.deleteByIds(deletedIds)
    }

    suspend fun initialize() {
        // Add default medium for first time
        if (filesDao.count() == 0L) {
            ConstantUtil.DefaultMediaList.forEach { (name, path) ->
                filesDao.upsert(
                    MediaEntity(
                        id = 0,
                        indexInfo = MediaIndexInfo(
                            opType = OpType.BACKUP,
                            name = name,
                            compressionType = CompressionType.TAR,
                            preserveId = 0,
                            cloud = "",
                            backupDir = ""
                        ),
                        mediaInfo = MediaInfo(
                            path = path,
                            dataBytes = 0,
                            displayBytes = 0,
                        ),
                        extraInfo = MediaExtraInfo(
                            lastBackupTime = 0,
                            blocked = false,
                            activated = true,
                            existed = true,
                        ),
                    )
                )
            }
        }

        val files = filesDao.query(opType = OpType.BACKUP, blocked = false)
        files.forEach { m ->
            val size = rootService.calculateSize(m.path)
            val existed = rootService.exists(m.path)
            // 本扫描只负责 displayBytes/existed 两个字段,必须用定向 UPDATE,不能整行 upsert:
            // 快照在扫描开始时拍,若期间 autoSelectAllIfEnabled 并发 selectAll,整行回写会用快照里的
            // 旧 activated 覆盖新写入的选择(文件页"闪一下没勾上"根因,2026-08-28)。
            // selected 独立于文件存在性:existed=false 不清 activated,备份列表只显示 existed=true。
            filesDao.updateDisplayBytes(m.id, size)
            filesDao.setExisted(m.id, existed)
        }
    }

    suspend fun load(cloudName: String?, onLoad: suspend (cur: Int, max: Int, content: String) -> Unit) {
        if (cloudName.isNullOrEmpty().not()) {
            cloudName?.apply {
                loadCloudFiles(this, onLoad)
            }
        } else {
            loadLocalFiles(onLoad)
        }
    }

    private suspend fun upsertScannedFiles(
        scanned: Map<String, MediaEntity>,
        entitiesToUpsert: MutableList<MediaEntity>,
    ) {
        scanned.values.forEach { m ->
            val existing = filesDao.query(
                m.indexInfo.opType, m.preserveId, m.name,
                m.indexInfo.compressionType, m.indexInfo.cloud, m.indexInfo.backupDir
            )
            if (existing != null) {
                m.id = existing.id
                m.extraInfo.activated = existing.extraInfo.activated
                m.extraInfo.blocked = existing.extraInfo.blocked
                if (m.mediaInfo.displayBytes <= 0L && existing.mediaInfo.displayBytes > 0L) {
                    m.mediaInfo.displayBytes = existing.mediaInfo.displayBytes
                }
            }
            entitiesToUpsert.add(m)
        }
        if (entitiesToUpsert.isNotEmpty()) {
            filesDao.upsert(entitiesToUpsert)
        }
    }

    private suspend fun loadLocalFiles(onLoad: suspend (cur: Int, max: Int, content: String) -> Unit) {
        val path = pathUtil.getLocalBackupFilesDir()
        val paths = rootService.walkFileTree(path)
        val backupSaveDir = context.localBackupSaveDir()
        val seenKeys = mutableMapOf<String, MediaEntity>()
        val entitiesToUpsert = mutableListOf<MediaEntity>()

        paths.forEachIndexed { index, pathParcelable ->
            val fileName = PathUtil.getFileName(pathParcelable.pathString)
            onLoad(index, paths.size, fileName)
            if (fileName == ConfigsMediaRestoreName) {
                runCatching {
                    rootService.readJson<MediaEntity>(pathParcelable.pathString)?.let { m ->
                        m.id = 0
                        m.indexInfo.opType = OpType.RESTORE
                        m.extraInfo.existed = true
                        m.extraInfo.activated = false
                        m.indexInfo.cloud = ""
                        m.indexInfo.backupDir = backupSaveDir
                        val key = "${m.name}_${m.preserveId}_${m.indexInfo.compressionType}_${m.indexInfo.cloud}_${m.indexInfo.backupDir}"
                        val existingInScan = seenKeys[key]
                        if (existingInScan == null || m.extraInfo.lastBackupTime >= existingInScan.extraInfo.lastBackupTime) {
                            seenKeys[key] = m
                        }
                    }
                }
            }
        }

        upsertScannedFiles(seenKeys, entitiesToUpsert)

        rootService.clearEmptyDirectoriesRecursively(path)
        val idsToDelete = mutableListOf<Long>()
        filesDao.query(OpType.RESTORE, "", backupSaveDir).forEach {
            val dir = "${path}/${it.archivesRelativeDir}"
            if (rootService.exists(dir).not()) {
                idsToDelete.add(it.id)
            }
        }
        idsToDelete.distinct().chunked(500).forEach { chunk ->
            filesDao.deleteByIds(chunk)
        }
    }

    private suspend fun loadCloudFiles(cloud: String, onLoad: suspend (cur: Int, max: Int, content: String) -> Unit) = runCatching {
        cloudRepo.withClient(cloud) { client, entity ->
            val remote = entity.remote
            val src = pathUtil.getCloudRemoteFilesDir(remote)
            if (client.exists(src)) {
                val paths = client.walkFileTree(src)
                val tmpDir = pathUtil.getCloudTmpDir()
                val seenKeys = mutableMapOf<String, MediaEntity>()
                val entitiesToUpsert = mutableListOf<MediaEntity>()

                paths.forEachIndexed { index, pathParcelable ->
                    val fileName = PathUtil.getFileName(pathParcelable.pathString)
                    onLoad(index, paths.size, fileName)
                    if (fileName == ConfigsMediaRestoreName) {
                        runCatching {
                            cloudRepo.download(client = client, src = pathParcelable.pathString, dstDir = tmpDir) { path ->
                                val stored = rootService.readJson<MediaEntity>(path)
                                if (stored != null) {
                                    stored.id = 0
                                    stored.indexInfo.opType = OpType.RESTORE
                                    stored.extraInfo.existed = true
                                    stored.extraInfo.activated = false
                                    stored.indexInfo.cloud = entity.name
                                    stored.indexInfo.backupDir = remote
                                    val key = "${stored.name}_${stored.preserveId}_${stored.indexInfo.compressionType}_${stored.indexInfo.cloud}_${stored.indexInfo.backupDir}"
                                    val existingInScan = seenKeys[key]
                                    if (existingInScan == null || stored.extraInfo.lastBackupTime >= existingInScan.extraInfo.lastBackupTime) {
                                        seenKeys[key] = stored
                                    }
                                }
                            }
                        }
                    }
                }

                upsertScannedFiles(seenKeys, entitiesToUpsert)

                client.clearEmptyDirectoriesRecursively(src)
                val idsToDelete = mutableListOf<Long>()
                filesDao.query(OpType.RESTORE, entity.name, remote).forEach {
                    val remoteDir = "${src}/${it.archivesRelativeDir}"
                    if (client.exists(remoteDir).not()) {
                        idsToDelete.add(it.id)
                    }
                }
                idsToDelete.distinct().chunked(500).forEach { chunk ->
                    filesDao.deleteByIds(chunk)
                }
            }
        }
    }.withLog()

    private fun renameDuplicateFile(name: String): String {
        val nameList = name.split("_").toMutableList()
        // 只有多段且末段为无前导零的数字（"xxx_N"）才递增末段：纯数字文件名（如 "2026"）不是后缀语义，须追加 "_0" 而非改写为 "2027"；
        // 末段带前导零（如 "照片_2024_08"）属名称本身，同样追加 "_0"，不改写为 "照片_2024_9"（丢零）
        val last = nameList.last()
        val index = if (nameList.size > 1) last.toIntOrNull()?.takeIf { it.toString() == last } else null
        if (index == null) {
            nameList.add("0")
        } else {
            nameList[nameList.lastIndex] = (index + 1).toString()
        }
        return nameList.joinToString(separator = "_")
    }

    suspend fun addFiles(pathList: List<String>) {
        val files = mutableListOf<MediaEntity>()
        var failure = 0
        pathList.forEach { pathString ->
            if (pathString.isNotEmpty()) {
                var name = PathUtil.getFileName(pathString)
                filesDao.query(opType = OpType.BACKUP, preserveId = 0, cloud = "", backupDir = "").forEach {
                    if (it.name == name && it.path != pathString) name = renameDuplicateFile(name)
                }
                files.forEach {
                    if (it.name == name && it.path != pathString) name = renameDuplicateFile(name)
                }
                val exists = filesDao.query(opType = OpType.BACKUP, preserveId = 0, name = name, cloud = "", backupDir = "") != null
                if (exists) {
                    failure++
                    log { "$name:${pathString} has already existed." }
                } else files.add(
                    MediaEntity(
                        id = 0,
                        indexInfo = MediaIndexInfo(
                            opType = OpType.BACKUP,
                            name = name,
                            compressionType = CompressionType.TAR,
                            preserveId = 0,
                            cloud = "",
                            backupDir = ""
                        ),
                        mediaInfo = MediaInfo(
                            path = pathString,
                            dataBytes = 0,
                            displayBytes = 0,
                        ),
                        extraInfo = MediaExtraInfo(
                            lastBackupTime = 0,
                            activated = true,
                            blocked = false,
                            existed = true
                        ),
                    )
                )
            }
        }
        filesDao.upsert(files)
    }

    suspend fun calculateLocalFileSize(file: MediaEntity) {
        file.mediaInfo.displayBytes = rootService.calculateSize(file.path)
        filesDao.upsert(file)
    }

    private fun getArchiveSrc(dstDir: String, ct: CompressionType) = "${dstDir}/${DataType.MEDIA_MEDIA.type}.${ct.suffix}"

    suspend fun calculateLocalFileArchiveSize(file: MediaEntity) {
        // 云端备份的归档在远程 WebDAV，本地路径不存在，本地计算会得到 0 并覆盖 displayBytes。云端跳过。
        if (file.indexInfo.cloud.isNotEmpty()) return
        val src = getArchiveSrc("${pathUtil.getLocalBackupFilesDir()}/${file.archivesRelativeDir}", file.indexInfo.compressionType)
        val size = rootService.calculateSize(src)
        // 兜底：计算路径不存在（备份被移动/压缩类型不匹配等）算出 0 时，保留备份时写入的大小，避免"闪一下归零"。
        if (size > 0 || file.mediaInfo.displayBytes <= 0) {
            file.mediaInfo.displayBytes = size
            filesDao.upsert(file)
        }
    }

    suspend fun blockByIds(ids: List<Long>) {
        filesDao.blockByIds(ids)
    }

    suspend fun delete(id: Long) {
        filesDao.delete(id)
    }

    suspend fun delete(ids: List<Long>) {
        filesDao.delete(ids)
    }

    suspend fun protectFile(cloudName: String?, file: MediaEntity) {
        if (cloudName.isNullOrEmpty().not()) {
            cloudName?.apply {
                protectCloudFile(this, file)
            }
        } else {
            protectLocalFile(file)
        }
    }

    private suspend fun protectLocalFile(file: MediaEntity) {
        val fileDir = pathUtil.getLocalBackupFilesDir()
        val src = "${fileDir}/${file.archivesRelativeDir}"
        // 与应用侧 archiveMainBackup 同口径：14 位 yyyyMMddHHmmss，而不是毫秒戳。
        // 目录已存在（同一秒连续保护等）时递增，避免 rename 覆盖掉已有版本。
        var preserveId = DateUtil.getPreserveTimestamp()
        var protectedFile = file.copy(indexInfo = file.indexInfo.copy(preserveId = preserveId))
        var dst = "${fileDir}/${protectedFile.archivesRelativeDir}"
        while (rootService.exists(dst)) {
            preserveId = DateUtil.nextPreserveTimestamp(preserveId)
            protectedFile = file.copy(indexInfo = file.indexInfo.copy(preserveId = preserveId))
            dst = "${fileDir}/${protectedFile.archivesRelativeDir}"
        }
        rootService.writeJson(data = protectedFile, dst = PathUtil.getMediaRestoreConfigDst(src))
        rootService.renameTo(src, dst)
        filesDao.update(protectedFile)
    }

    private suspend fun protectCloudFile(cloudName: String, file: MediaEntity) = runCatching {
        cloudRepo.withClient(cloudName) { client, entity ->
            val remote = entity.remote
            val remoteFilesDir = pathUtil.getCloudRemoteFilesDir(remote)
            val src = "${remoteFilesDir}/${file.archivesRelativeDir}"
            var preserveId = DateUtil.getPreserveTimestamp()
            var protectedFile = file.copy(indexInfo = file.indexInfo.copy(preserveId = preserveId))
            var dst = "${remoteFilesDir}/${protectedFile.archivesRelativeDir}"
            while (client.exists(dst)) {
                preserveId = DateUtil.nextPreserveTimestamp(preserveId)
                protectedFile = file.copy(indexInfo = file.indexInfo.copy(preserveId = preserveId))
                dst = "${remoteFilesDir}/${protectedFile.archivesRelativeDir}"
            }
            val tmpDir = pathUtil.getCloudTmpDir()
            val tmpJsonPath = PathUtil.getMediaRestoreConfigDst(tmpDir)
            rootService.writeJson(data = protectedFile, dst = tmpJsonPath)
            cloudRepo.upload(client = client, src = tmpJsonPath, dstDir = src)
            rootService.deleteRecursively(tmpDir)
            client.renameTo(src, dst)
            // 云端此前只改了远端目录与 config，没同步数据库记录；下次扫描会再插一条
            // 主版本，旧记录变成「有记录但无目录」的幽灵版本，序号也会多算一个。
            filesDao.update(protectedFile)
        }
    }.withLog()

    suspend fun deleteFile(cloudName: String?, file: MediaEntity) {
        if (cloudName.isNullOrEmpty().not()) {
            cloudName?.apply {
                deleteCloudFile(this, file)
            }
        } else {
            deleteLocalFile(file)
        }
    }

    private suspend fun deleteLocalFile(file: MediaEntity) {
        val filesDir = pathUtil.getLocalBackupFilesDir()
        val src = "${filesDir}/${file.archivesRelativeDir}"
        if (rootService.deleteRecursively(src)) {
            filesDao.delete(file.id)
        }
    }

    private suspend fun deleteCloudFile(cloudName: String, file: MediaEntity) = runCatching {
        cloudRepo.withClient(cloudName) { client, entity ->
            val remote = entity.remote
            val remoteFilesDir = pathUtil.getCloudRemoteFilesDir(remote)
            val src = "${remoteFilesDir}/${file.archivesRelativeDir}"
            if (client.exists(src)) {
                client.deleteRecursively(src)
                if (client.exists(src).not()) {
                    filesDao.delete(file.id)
                }
            }
        }
    }.withLog()
}
