package com.xayah.feature.main.list

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavHostController
import com.xayah.core.data.repository.AppsRepo
import com.xayah.core.data.repository.FilesRepo
import com.xayah.core.data.repository.ListData
import com.xayah.core.data.repository.ListDataRepo
import com.xayah.core.hiddenapi.castTo
import com.xayah.core.model.OpType
import com.xayah.core.model.Target
import com.xayah.core.model.util.of
import com.xayah.core.ui.route.MainRoutes
import com.xayah.core.util.decodeURL
import com.xayah.core.util.ifEmptyEncodeURLWithSpace
import com.xayah.core.util.launchOnDefault
import com.xayah.core.util.localBackupSaveDir
import com.xayah.core.util.navigateSingle
import com.xayah.core.work.WorkManagerInitializer
import com.xayah.feature.main.list.ListUiState.Loading
import com.xayah.feature.main.list.ListUiState.Success
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@HiltViewModel
class ListViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    savedStateHandle: SavedStateHandle,
    private val listDataRepo: ListDataRepo,
    private val appsRepo: AppsRepo,
    private val filesRepo: FilesRepo,
) : ViewModel() {
    private val target: Target = Target.valueOf(savedStateHandle.get<String>(MainRoutes.ARG_TARGET)!!.decodeURL().trim())
    private val opType: OpType = OpType.of(savedStateHandle.get<String>(MainRoutes.ARG_OP_TYPE)?.decodeURL()?.trim())
    private val cloudName: String = savedStateHandle.get<String>(MainRoutes.ARG_ACCOUNT_NAME)?.decodeURL()?.trim() ?: ""
    private val backupDir: String = savedStateHandle.get<String>(MainRoutes.ARG_ACCOUNT_REMOTE)?.decodeURL()?.trim()?.ifEmpty { context.localBackupSaveDir() } ?: context.localBackupSaveDir()

    /** 从备份引导页进入时为 true：FAB「继续」= 返回引导页（引导页重新扫描最新选择），而非进入对应处理流程。 */
    private val returnToSetup: Boolean = savedStateHandle.get<Boolean>(MainRoutes.ARG_RETURN_TO_SETUP) ?: false

    init {
        // Reset list data
        listDataRepo.initialize(target, opType, cloudName, backupDir)
    }

    val uiState: StateFlow<ListUiState> = when (target) {
        Target.Apps -> listDataRepo.getListData().map {
            val listData = it.castTo<ListData.Apps>()
            Success.Apps(
                opType = opType,
                selected = listData.selected,
                isUpdating = listData.isUpdating,
                cloudName = cloudName,
                backupDir = backupDir,
            )
        }

        Target.Files -> listDataRepo.getListData().map {
            val listData = it.castTo<ListData.Files>()
            Success.Files(
                opType = opType,
                selected = listData.selected,
                isUpdating = listData.isUpdating,
                cloudName = cloudName,
                backupDir = backupDir,
            )
        }
    }.stateIn(
        scope = viewModelScope,
        initialValue = Loading,
        started = SharingStarted.WhileSubscribed(5_000),
    )

    fun onResume() {
        viewModelScope.launchOnDefault {
            when (uiState.value) {
                is Success.Apps -> {
                    when (opType) {
                        OpType.BACKUP -> {
                            val state = uiState.value.castTo<Success.Apps>()
                            if (state.isUpdating.not()) {
                                WorkManagerInitializer.fastInitializeAndUpdateApps(context)
                            }
                        }

                        OpType.RESTORE -> {
                            // 恢复页进入时只在「当前源还没有任何记录」时自动扫一次。
                            // 此前这里每次 resume 都无条件重扫：云端备份上千条时单次扫描要十几分钟
                            // （每条 configs.json 都要下载、末尾还要逐条 exists 双探测），
                            // 于是每次进出恢复页都在重扫，既拖慢页面也把内存顶满（主线程卡在 GC）。
                            // 已有清单时交给右上角「刷新」，用户想看新备份就手点一次。
                            val state = uiState.value.castTo<Success.Apps>()
                            if (state.isUpdating.not() && appsRepo.hasRestoreRecords(cloudName, backupDir).not()) {
                                WorkManagerInitializer.loadAppBackups(context, cloudName, backupDir)
                            }
                        }
                    }
                }

                is Success.Files -> {
                    when (opType) {
                        OpType.BACKUP -> {
                            val state = uiState.value.castTo<Success.Files>()
                            if (state.isUpdating.not()) {
                                WorkManagerInitializer.fastInitializeAndUpdateFiles(context)
                            }
                        }

                        OpType.RESTORE -> {
                            // 同应用侧：只在当前源还没有文件记录时自动扫一次，已有清单交给手动「刷新」。
                            val state = uiState.value.castTo<Success.Files>()
                            if (state.isUpdating.not() && filesRepo.hasRestoreRecords(cloudName, backupDir).not()) {
                                WorkManagerInitializer.loadFileBackups(context, cloudName, backupDir)
                            }
                        }
                    }
                }

                else -> {}
            }
            // "默认全量备份"开关：进入备份页时自动 selectAll 所有应用/文件。
            // 关闭开关时此调用直接 return，不动用户已选。
            listDataRepo.autoSelectAllIfEnabled(opType = opType, target = target)
        }
    }

    fun toNextPage(navController: NavHostController) {
        if (returnToSetup) {
            // 一键备份引导页带入的列表：返回引导页重新扫描，不进入处理流程
            navController.popBackStack()
            return
        }
        when (target) {
            Target.Apps -> {
                when (opType) {
                    OpType.BACKUP -> {
                        navController.navigateSingle(MainRoutes.PackagesBackupProcessingGraph.route)
                    }

                    OpType.RESTORE -> {
                        navController.navigateSingle(
                            MainRoutes.PackagesRestoreProcessingGraph.getRoute(
                                cloudName = cloudName.ifEmptyEncodeURLWithSpace(),
                                backupDir = backupDir.ifEmptyEncodeURLWithSpace()
                            )
                        )
                    }
                }
            }

            Target.Files -> {
                when (opType) {
                    OpType.BACKUP -> {
                        navController.navigateSingle(
                            MainRoutes.MediumBackupProcessingGraph.getRoute(
                                cloudName = cloudName.ifEmptyEncodeURLWithSpace(),
                                backupDir = backupDir.ifEmptyEncodeURLWithSpace()
                            )
                        )
                    }

                    OpType.RESTORE -> {
                        navController.navigateSingle(
                            MainRoutes.MediumRestoreProcessingGraph.getRoute(
                                cloudName = cloudName.ifEmptyEncodeURLWithSpace(),
                                backupDir = backupDir.ifEmptyEncodeURLWithSpace()
                            )
                        )
                    }
                }
            }
        }
    }
}

sealed interface ListUiState {
    data object Loading : ListUiState
    sealed class Success(
        open val opType: OpType,
        open val selected: Long,
        open val isUpdating: Boolean,
        open val cloudName: String,
        open val backupDir: String,
    ) : ListUiState {
        data class Apps(
            override val opType: OpType,
            override val selected: Long,
            override val isUpdating: Boolean,
            override val cloudName: String,
            override val backupDir: String,
        ) : Success(opType, selected, isUpdating, cloudName, backupDir)

        data class Files(
            override val opType: OpType,
            override val selected: Long,
            override val isUpdating: Boolean,
            override val cloudName: String,
            override val backupDir: String,
        ) : Success(opType, selected, isUpdating, cloudName, backupDir)
    }
}
