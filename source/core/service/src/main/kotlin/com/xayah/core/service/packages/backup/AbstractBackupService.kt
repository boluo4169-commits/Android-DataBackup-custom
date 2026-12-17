package com.xayah.core.service.packages.backup

import android.annotation.SuppressLint
import android.os.Build
import com.xayah.core.common.util.toLineString
import com.xayah.core.datastore.readBackupConfigs
import com.xayah.core.datastore.readBackupItself
import com.xayah.core.datastore.readKillAppOption
import com.xayah.core.datastore.readMaxPreserveCount
import com.xayah.core.datastore.readPreserveBackups
import com.xayah.core.datastore.readResetBackupList
import com.xayah.core.datastore.saveLastBackupTime
import com.xayah.core.model.DataType
import com.xayah.core.model.OpType
import com.xayah.core.model.OperationState
import com.xayah.core.model.ProcessingInfoType
import com.xayah.core.model.ProcessingType
import com.xayah.core.model.TaskType
import com.xayah.core.model.database.Info
import com.xayah.core.model.database.PackageEntity
import com.xayah.core.model.database.preserveArchiveRelativeDir
import com.xayah.core.model.database.ProcessingInfoEntity
import com.xayah.core.model.database.TaskDetailPackageEntity
import com.xayah.core.model.util.set
import com.xayah.core.service.R
import com.xayah.core.service.model.NecessaryInfo
import com.xayah.core.service.packages.AbstractPackagesService
import com.xayah.core.service.util.IncrementalBackupUtil
import com.xayah.core.service.util.IncrementalContext
import com.xayah.core.service.util.PackagesBackupUtil
import com.xayah.core.util.DateUtil
import com.xayah.core.util.NotificationUtil
import com.xayah.core.util.PathUtil
import com.xayah.core.util.command.PreparationUtil
import kotlinx.coroutines.flow.first

internal abstract class AbstractBackupService : AbstractPackagesService() {
    override suspend fun onInitializingPreprocessingEntities(entities: MutableList<ProcessingInfoEntity>) {
        entities.apply {
            add(ProcessingInfoEntity(
                taskId = mTaskEntity.id,
                title = mContext.getString(R.string.necessary_preparations),
                type = ProcessingType.PREPROCESSING,
                infoType = ProcessingInfoType.NECESSARY_PREPARATIONS
            ).apply {
                id = mTaskDao.upsert(this)
            })
        }
    }

    override suspend fun onInitializingPostProcessingEntities(entities: MutableList<ProcessingInfoEntity>) {
        entities.apply {
            add(ProcessingInfoEntity(
                taskId = mTaskEntity.id,
                title = mContext.getString(R.string.backup_itself),
                type = ProcessingType.POST_PROCESSING,
                infoType = ProcessingInfoType.BACKUP_ITSELF
            ).apply {
                id = mTaskDao.upsert(this)
            })
            add(ProcessingInfoEntity(
                taskId = mTaskEntity.id,
                title = mContext.getString(R.string.save_icons),
                type = ProcessingType.POST_PROCESSING,
                infoType = ProcessingInfoType.SAVE_ICONS
            ).apply {
                id = mTaskDao.upsert(this)
            })
            add(ProcessingInfoEntity(
                taskId = mTaskEntity.id,
                title = mContext.getString(R.string.necessary_remaining_data_processing),
                type = ProcessingType.POST_PROCESSING,
                infoType = ProcessingInfoType.NECESSARY_REMAINING_DATA_PROCESSING
            ).apply {
                id = mTaskDao.upsert(this)
            })
        }
    }

    @SuppressLint("StringFormatInvalid")
    override suspend fun onInitializing() {
        val packages = mPackageRepo.queryActivated(OpType.BACKUP)
        packages.forEach { pkg ->
            mPkgEntities.add(
                TaskDetailPackageEntity(
                    taskId = mTaskEntity.id,
                    packageEntity = pkg,
                    apkInfo = Info(title = mContext.getString(com.xayah.core.data.R.string.args_backup, DataType.PACKAGE_APK.type.uppercase())),
                    userInfo = Info(title = mContext.getString(com.xayah.core.data.R.string.args_backup, DataType.PACKAGE_USER.type.uppercase())),
                    userDeInfo = Info(title = mContext.getString(com.xayah.core.data.R.string.args_backup, DataType.PACKAGE_USER_DE.type.uppercase())),
                    dataInfo = Info(title = mContext.getString(com.xayah.core.data.R.string.args_backup, DataType.PACKAGE_DATA.type.uppercase())),
                    obbInfo = Info(title = mContext.getString(com.xayah.core.data.R.string.args_backup, DataType.PACKAGE_OBB.type.uppercase())),
                    mediaInfo = Info(title = mContext.getString(com.xayah.core.data.R.string.args_backup, DataType.PACKAGE_MEDIA.type.uppercase())),
                ).apply {
                    id = mTaskDao.upsert(this)
                }
            )
        }
    }

    override suspend fun beforePreprocessing() {
        NotificationUtil.notify(mContext, mNotificationBuilder, mContext.getString(R.string.backing_up), mContext.getString(R.string.preprocessing))
    }

    protected open suspend fun onTargetDirsCreated() {}

    /**
     * 归档目录相对路径。云场景可在设置中切换为纯包名目录（避免服务器对中文/非 ASCII 目录名
     * 兼容性差导致的乱码与上传失败）；本地场景恒为 archivesRelativeDir，行为不变。
     */
    protected open suspend fun resolveArchiveRelativeDir(p: PackageEntity): String = p.archivesRelativeDir
    protected open suspend fun onAppDirCreated(archivesRelativeDir: String): Boolean = true

    /**
     * 本次任务是否参与增量（跳过重打 / 借用保护版本）。
     * 云端同样支持增量，但必须基于远端 manifest 判定（见 [mRemoteIncremental]），
     * 不能拿本地暂存归档判断，否则可能跳过上传导致远端缺件。
     */
    protected open val mIncrementalEnabled: Boolean = true

    /** 是否以远端 manifest 作为增量判定依据（云端实现为 true）。 */
    protected open val mRemoteIncremental: Boolean = false

    /** 计算远端主目录中与当前源一致的类型集合；本地实现恒为空。 */
    protected open suspend fun computeRemoteUnchangedTypes(
        p: PackageEntity,
        decisions: Map<DataType, IncrementalBackupUtil.SourceState>,
        mainDir: String,
    ): Set<DataType> = emptySet()

    /** 解析当前远端主目录（preserve 关闭 / 无主记录时用于远端增量判定）。 */
    protected open suspend fun resolveCurrentRemoteMainDir(p: PackageEntity): String? = null

    /** 构造传给各类型备份的增量上下文。 */
    protected open suspend fun buildIncrementalContext(
        decisions: Map<DataType, IncrementalBackupUtil.SourceState>,
        refDir: String?,
        remoteUnchanged: Set<DataType>,
    ): IncrementalContext = IncrementalContext(
        enabled = true,
        refDir = refDir,
        decisions = decisions,
    )

    abstract suspend fun backup(type: DataType, p: PackageEntity, r: PackageEntity?, t: TaskDetailPackageEntity, dstDir: String, ctx: IncrementalContext)
    protected open suspend fun onConfigSaved(path: String, archivesRelativeDir: String) {}
    protected open suspend fun onItselfSaved(path: String, entity: ProcessingInfoEntity) {}
    protected open suspend fun onConfigsSaved(path: String, entity: ProcessingInfoEntity) {}
    protected open suspend fun onIconsSaved(path: String, entity: ProcessingInfoEntity) {}
    protected open suspend fun clear() {}

    /**
     * 现存主备份目录的真实路径：先按新（应用名_包名）路径找，再回退旧（纯包名）路径，
     * 这样无论云端仅用包名开关处于哪种状态都能命中现有目录。不存在返回 null。
     */
    protected open suspend fun resolveMainBackupDir(existingMain: PackageEntity): String? {
        val srcNew = "${mAppsDir}/${existingMain.archivesRelativeDir}"
        val srcLegacy = "${mAppsDir}/${existingMain.legacyArchivesRelativeDir}"
        return if (mRootService.exists(srcNew)) srcNew
        else if (mRootService.exists(srcLegacy)) srcLegacy
        else null
    }

    /**
     * 归档旧主备份为保护版本（preserveId 从 0 改为时间戳，目录加 @时间戳 后缀）。
     * 本地默认实现操作本地目录；云子类 override 用远程客户端操作，否则远程旧备份会被新备份覆盖。
     *
     * @return 归档后的目录绝对路径（本地可作增量「借用来源」）；未归档或不适用返回 null。
     *
     * 注意：**归档到的路径必须与源路径同一父目录**（即在源目录后追加 @preserveId），
     * 不能跳到"以 archivesRelativeDir 算出的新父目录"——云端目录仅用包名开关可能在两次
     * 备份间翻转（旧的走 legacy 父目录，新的走 archivesRelativeDir 父目录），跨父目录
     * rename 在 FTP 等不支持自动建父目录的服务上会 IOException 崩溃。
     */
    protected open suspend fun archiveMainBackup(existingMain: PackageEntity): String? {
        // 定位现存主备份的真实路径（新路径优先，回退旧路径）
        val srcNew = "${mAppsDir}/${existingMain.archivesRelativeDir}"
        val src = resolveMainBackupDir(existingMain) ?: return null
        val isLegacy = src != srcNew

        // 在源目录的父目录下追加 @preserveId（preserveId 形如 /user_X@ts），
        // 保证归档与源同父目录、rename 安全；entity 自身仍用 archivesRelativeDir（恢复侧双探测兼容）。
        val srcRel = if (isLegacy) existingMain.legacyArchivesRelativeDir else existingMain.archivesRelativeDir
        var preserveId = DateUtil.getPreserveTimestamp()
        var archived = existingMain.copy(indexInfo = existingMain.indexInfo.copy(preserveId = preserveId))
        var dst = "${mAppsDir}/${preserveArchiveRelativeDir(srcRel, preserveId)}"
        while (mRootService.exists(dst)) {
            preserveId = DateUtil.nextPreserveTimestamp(preserveId)
            archived = existingMain.copy(indexInfo = existingMain.indexInfo.copy(preserveId = preserveId))
            dst = "${mAppsDir}/${preserveArchiveRelativeDir(srcRel, preserveId)}"
        }

        mRootService.writeJson(data = archived, dst = PathUtil.getPackageRestoreConfigDst(src))
        if (mRootService.renameTo(src, dst).not()) {
            // 归档失败：旧主备份仍在原位，逐类型仍走「主目录 manifest」判定，安全
            log { "Failed to archive main backup: $src -> $dst" }
            return null
        }
        mPackageDao.upsert(archived)
        return dst
    }

    /**
     * 删除旧归档目录（保留历史备份超出上限时清理）。本地默认实现操作本地目录；
     * 云子类 override 用远程客户端操作，否则远程旧版本不会被真正删除。
     */
    protected open suspend fun deleteArchiveDir(old: PackageEntity) {
        val dirNew = "${mAppsDir}/${old.archivesRelativeDir}"
        val dir = if (mRootService.exists(dirNew)) dirNew else "${mAppsDir}/${old.legacyArchivesRelativeDir}"
        // 删除失败时保留 DB 记录，否则目录还在、记录先没了，下次扫描会把它读回成新版本。
        if (mRootService.deleteRecursively(dir)) {
            mPackageDao.delete(old.id)
        } else {
            log { "Failed to delete preserved backup dir, keeping DB record: $dir" }
        }
    }

    protected abstract val mPackagesBackupUtil: PackagesBackupUtil

    private lateinit var necessaryInfo: NecessaryInfo

    override suspend fun onPreprocessing(entity: ProcessingInfoEntity) {
        when (entity.infoType) {
            ProcessingInfoType.NECESSARY_PREPARATIONS -> {
                /**
                 * Somehow the input methods and accessibility services
                 * will be changed after backing up on some devices,
                 * so we restore them manually.
                 */
                necessaryInfo = NecessaryInfo(inputMethods = PreparationUtil.getInputMethods().outString.trim(), accessibilityServices = PreparationUtil.getAccessibilityServices().outString.trim())
                log { "InputMethods: ${necessaryInfo.inputMethods}." }
                log { "AccessibilityServices: ${necessaryInfo.accessibilityServices}." }

                log { "Trying to create: $mAppsDir." }
                log { "Trying to create: $mConfigsDir." }
                mRootService.mkdirs(mAppsDir)
                mRootService.mkdirs(mConfigsDir)
                val isSuccess = runCatchingOnService { onTargetDirsCreated() }
                entity.update(progress = 1f, state = if (isSuccess) OperationState.DONE else OperationState.ERROR)
            }

            else -> {}
        }
    }

    override suspend fun onProcessing() {
        // createTargetDirs() before readStatFs().
        mTaskEntity.update(rawBytes = mTaskRepo.getRawBytes(TaskType.PACKAGE), availableBytes = mTaskRepo.getAvailableBytes(OpType.BACKUP), totalBytes = mTaskRepo.getTotalBytes(OpType.BACKUP), totalCount = mPkgEntities.size)
        log { "Task count: ${mPkgEntities.size}." }

        val killAppOption = mContext.readKillAppOption().first()
        log { "Kill app option: $killAppOption" }

        val preserveBackups = mContext.readPreserveBackups().first()
        log { "Preserve backups: $preserveBackups" }

        mPkgEntities.forEachIndexed { index, pkg ->
            executeAtLeast {
                NotificationUtil.notify(
                    mContext,
                    mNotificationBuilder,
                    mContext.getString(R.string.backing_up),
                    pkg.packageEntity.packageInfo.label,
                    mPkgEntities.size,
                    index
                )
                log { "Current package: ${pkg.packageEntity}" }

                killApp(killAppOption, pkg)

                pkg.update(state = OperationState.PROCESSING)
                // BACKUP 实体 preserveId 恒为 0；新备份始终作为「正常版本」（preserveId=0，无盾牌）
                val cleanP = pkg.packageEntity.copy(indexInfo = pkg.packageEntity.indexInfo.copy(preserveId = 0L))
                // 重新查询设备上当前安装的版本，避免数据库缓存过期导致备份记录版本错误
                val p = runCatching {
                    val info = mContext.packageManager.getPackageInfo(cleanP.packageName, 0)
                    cleanP.copy(
                        packageInfo = cleanP.packageInfo.copy(
                            versionName = info.versionName ?: cleanP.packageInfo.versionName,
                            versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                info.longVersionCode
                            } else {
                                info.versionCode.toLong()
                            },
                        )
                    )
                }.getOrDefault(cleanP)
                val dstDir = "${mAppsDir}/${p.archivesRelativeDir}"

                // 保留历史备份 + 增量协同：
                //  - 全部选中类型都没变 → 连归档都不做，逐类型直接命中主目录 manifest 走 SKIP
                //  - 有变化 → 归档旧主备份，并把归档目录作为「借用来源」：未变化的类型从保护版本继承归档，只有变化的类型重打
                //  - 云端基于远端 manifest 判定，本地暂存残留不会影响跳过判定；云端未变化类型从远端保护版本迁移回新主目录
                val decisions = if (mIncrementalEnabled) mPackagesBackupUtil.evaluateIncremental(p) else emptyMap()
                var remoteUnchanged = emptySet<DataType>()
                var refDir: String? = null
                val existingMain = if (preserveBackups) {
                    mPackageDao.query(p.packageName, OpType.RESTORE, p.userId, 0L, p.indexInfo.compressionType, mTaskEntity.cloud, mTaskEntity.backupDir)
                } else {
                    null
                }
                if (existingMain != null) {
                    val mainDir = resolveMainBackupDir(existingMain)
                    if (mainDir != null && mRemoteIncremental) {
                        remoteUnchanged = computeRemoteUnchangedTypes(p, decisions, mainDir)
                    }
                    val unchanged = when {
                        mRemoteIncremental -> mPackagesBackupUtil.allRemoteTypesUnchanged(p, remoteUnchanged)
                        mainDir != null -> runCatching { mPackagesBackupUtil.allTypesUnchanged(p, decisions, mainDir) }.getOrDefault(false)
                        else -> false
                    }
                    if (unchanged.not()) {
                        refDir = archiveMainBackup(existingMain)
                        // 云端归档结果不明确时不能假设新主目录已有归档，保守回退为全量备份。
                        if (mRemoteIncremental && refDir == null) remoteUnchanged = emptySet()
                    }
                    log { "Preserve: allTypesUnchanged=$unchanged, reuse source=$refDir" }
                } else if (mRemoteIncremental) {
                    val mainDir = resolveCurrentRemoteMainDir(p)
                    if (mainDir != null) {
                        remoteUnchanged = computeRemoteUnchangedTypes(p, decisions, mainDir)
                    }
                }
                val ctx = if (mIncrementalEnabled) {
                    buildIncrementalContext(decisions = decisions, refDir = refDir, remoteUnchanged = remoteUnchanged)
                } else {
                    IncrementalContext.DISABLED
                }

                var restoreEntity = mPackageDao.query(p.packageName, OpType.RESTORE, p.userId, p.preserveId, p.indexInfo.compressionType, mTaskEntity.cloud, mTaskEntity.backupDir)
                mRootService.mkdirs(dstDir)
                if (onAppDirCreated(archivesRelativeDir = resolveArchiveRelativeDir(p))) {
                    backup(type = DataType.PACKAGE_APK, p = p, r = restoreEntity, t = pkg, dstDir = dstDir, ctx = ctx)
                    backup(type = DataType.PACKAGE_USER, p = p, r = restoreEntity, t = pkg, dstDir = dstDir, ctx = ctx)
                    backup(type = DataType.PACKAGE_USER_DE, p = p, r = restoreEntity, t = pkg, dstDir = dstDir, ctx = ctx)
                    backup(type = DataType.PACKAGE_DATA, p = p, r = restoreEntity, t = pkg, dstDir = dstDir, ctx = ctx)
                    backup(type = DataType.PACKAGE_OBB, p = p, r = restoreEntity, t = pkg, dstDir = dstDir, ctx = ctx)
                    backup(type = DataType.PACKAGE_MEDIA, p = p, r = restoreEntity, t = pkg, dstDir = dstDir, ctx = ctx)
                    mPackagesBackupUtil.backupPermissions(p = p)
                    mPackagesBackupUtil.backupSsaid(p = p)

                    if (pkg.isSuccess) {
                        // Save config
                        p.extraInfo.lastBackupTime = DateUtil.getTimestamp()
                        val id = restoreEntity?.id ?: 0
                        restoreEntity = p.copy(
                            id = id,
                            indexInfo = p.indexInfo.copy(opType = OpType.RESTORE, cloud = mTaskEntity.cloud, backupDir = mTaskEntity.backupDir),
                            extraInfo = p.extraInfo.copy(activated = false)
                        )
                        val configDst = PathUtil.getPackageRestoreConfigDst(dstDir = dstDir)
                        mRootService.writeJson(data = restoreEntity, dst = configDst)
                        onConfigSaved(path = configDst, archivesRelativeDir = resolveArchiveRelativeDir(p))
                        mPackageDao.upsert(restoreEntity)
                        mPackageDao.upsert(cleanP)
                        pkg.update(packageEntity = cleanP)
                        mTaskEntity.update(successCount = mTaskEntity.successCount + 1)
                    } else {
                        mTaskEntity.update(failureCount = mTaskEntity.failureCount + 1)
                    }
                } else {
                    pkg.update(dataType = DataType.PACKAGE_APK, state = OperationState.ERROR)
                    pkg.update(dataType = DataType.PACKAGE_USER, state = OperationState.ERROR)
                    pkg.update(dataType = DataType.PACKAGE_USER_DE, state = OperationState.ERROR)
                    pkg.update(dataType = DataType.PACKAGE_DATA, state = OperationState.ERROR)
                    pkg.update(dataType = DataType.PACKAGE_OBB, state = OperationState.ERROR)
                    pkg.update(dataType = DataType.PACKAGE_MEDIA, state = OperationState.ERROR)
                }
                pkg.update(state = if (pkg.isSuccess) OperationState.DONE else OperationState.ERROR)
            }
            mTaskEntity.update(processingIndex = mTaskEntity.processingIndex + 1)
        }
    }

    override suspend fun onPostProcessing(entity: ProcessingInfoEntity) {
        when (entity.infoType) {
            ProcessingInfoType.BACKUP_ITSELF -> {
                NotificationUtil.notify(
                    mContext,
                    mNotificationBuilder,
                    mContext.getString(R.string.backing_up),
                    mContext.getString(R.string.backup_itself)
                )
                if (mContext.readBackupItself().first()) {
                    log { "Backup itself enabled." }
                    mCommonBackupUtil.backupItself(dstDir = mRootDir).apply {
                        entity.set(state = if (isSuccess) OperationState.DONE else OperationState.ERROR, log = outString)
                        if (isSuccess) {
                            onItselfSaved(path = mCommonBackupUtil.getItselfDst(mRootDir), entity = entity)
                        }
                    }
                    entity.update(progress = 1f)
                } else {
                    entity.update(progress = 1f, state = OperationState.SKIP)
                }
            }

            ProcessingInfoType.SAVE_ICONS -> {
                NotificationUtil.notify(
                    mContext,
                    mNotificationBuilder,
                    mContext.getString(R.string.backing_up),
                    mContext.getString(R.string.save_icons)
                )
                mPackagesBackupUtil.backupIcons(dstDir = mConfigsDir).apply {
                    entity.set(state = if (isSuccess) OperationState.DONE else OperationState.ERROR, log = outString)
                    if (isSuccess) {
                        onIconsSaved(path = mPackagesBackupUtil.getIconsDst(mConfigsDir), entity = entity)
                    }
                }
                entity.update(progress = 1f)
            }

            ProcessingInfoType.NECESSARY_REMAINING_DATA_PROCESSING -> {
                NotificationUtil.notify(
                    mContext,
                    mNotificationBuilder,
                    mContext.getString(R.string.backing_up),
                    mContext.getString(R.string.wait_for_remaining_data_processing)
                )

                var isSuccess = true
                val out = mutableListOf<String>()
                if (mContext.readBackupConfigs().first()) {
                    log { "Backup configs enabled." }
                    mCommonBackupUtil.backupConfigs(dstDir = mConfigsDir).also { result ->
                        if (result.isSuccess.not()) {
                            isSuccess = false
                        }
                        out.add(result.outString)
                        if (result.isSuccess) {
                            onConfigsSaved(path = mCommonBackupUtil.getConfigsDst(mConfigsDir), entity = entity)
                        }
                    }
                }
                entity.update(progress = 0.5f)

                // Restore keyboard and services.
                if (necessaryInfo.inputMethods.isNotEmpty()) {
                    PreparationUtil.setInputMethods(inputMethods = necessaryInfo.inputMethods)
                    log { "InputMethods restored: ${necessaryInfo.inputMethods}." }
                } else {
                    log { "InputMethods is empty, skip restoring." }
                }
                if (necessaryInfo.accessibilityServices.isNotEmpty()) {
                    PreparationUtil.setAccessibilityServices(accessibilityServices = necessaryInfo.accessibilityServices)
                    log { "AccessibilityServices restored: ${necessaryInfo.accessibilityServices}." }
                } else {
                    log { "AccessibilityServices is empty, skip restoring." }
                }
                // D(备份侧对齐)：开关文案即「备份完成后取消勾选所选项」。原实现额外要求
                // failureCount == 0，只要有任何一条失败（例如已删除用户残留的幽灵条目）就永远清不掉勾选。
                if (mContext.readResetBackupList().first()) {
                    mPackageDao.clearActivated(OpType.BACKUP)
                }
                if (runCatchingOnService { clear() }.not()) {
                    isSuccess = false
                }
                entity.set(progress = 1f, state = if (isSuccess) OperationState.DONE else OperationState.ERROR, log = out.toLineString())
            }

            else -> {}
        }
    }

    override suspend fun afterPostProcessing() {
        // 保留历史备份：清理超出最大版本数的旧版本
        if (mContext.readPreserveBackups().first()) {
            val maxPreserveCount = mContext.readMaxPreserveCount().first().coerceAtLeast(1)
            mPkgEntities.forEach { pkg ->
                val p = pkg.packageEntity
                runCatching {
                    val allVersions = mPackageDao.query(p.packageName, OpType.RESTORE, p.userId, mTaskEntity.cloud, mTaskEntity.backupDir)
                    val preserved = allVersions.filter { it.preserveId != 0L }.sortedByDescending { it.preserveId }
                    if (preserved.size > maxPreserveCount) {
                        preserved.drop(maxPreserveCount).forEach { old ->
                            log { "Cleaning old preserved backup: ${old.archivesRelativeDir}" }
                            deleteArchiveDir(old)
                        }
                    }
                }.onFailure {
                    log { "Failed to clean preserved backups for ${p.packageName}: ${it.message}" }
                }
            }
        }
        mContext.saveLastBackupTime(mEndTimestamp)
        val time = DateUtil.getShortRelativeTimeSpanString(context = mContext, time1 = mStartTimestamp, time2 = mEndTimestamp)
        NotificationUtil.notify(
            mContext,
            mNotificationBuilder,
            mContext.getString(R.string.backup_completed),
            "${time}, ${mTaskEntity.successCount} ${mContext.getString(R.string.succeed)}, ${mTaskEntity.failureCount} ${mContext.getString(R.string.failed)}",
            ongoing = false
        )
    }
}
