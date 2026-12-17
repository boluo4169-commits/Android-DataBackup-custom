# WebDAV + packages 第一阶段目标与当前进度

> 更新时间：2026-12-17  
> 当前分支：`publish/webdav-volume-retry`  
> 当前 HEAD：`1726e7f`（本轮暂停开发并上传当前工作区快照）  
> 当前状态：**已暂停；第一阶段未完成，尚未产出 APK，尚未真机验收。**

## 1. 第一阶段目标

第一阶段只做 **WebDAV + packages 应用备份/恢复**，用一条可验收的最小链路证明文件级增量方案可行：

1. 微信首次全量备份。
2. 修改几个文件后执行第二次备份。
3. 第二次只上传变化文件对应的新对象，不重复上传未变化对象。
4. 能基于完整快照链恢复出与备份时一致的应用数据。
5. 提供 APK 并在真机上完成上述验收。

### 1.1 范围

- 协议：仅 `WebDAV`。
- 数据：仅 `packages` 应用备份/恢复（APK 继续走旧逻辑，非 APK 数据走快照）。
- 增量模型：文件级增量链，允许链持续增长。
- 提交模型：对象不可变；先上传对象和校验，再提交 manifest，最后切换 head。

### 1.2 明确不在第一阶段范围

- FTP / SMB / SFTP 的快照接入（保持旧逻辑或明确报错，后续阶段处理）。
- `medium` 快照（不改 medium 业务，后续阶段处理）。
- GC / rebase / 增量链合并（第二阶段再讨论）。
- 第一阶段之外的性能优化、协议统一和 UI 改造。

### 1.3 每个里程碑的交付要求

每个阶段结束都必须单独给出：

- diff 摘要；
- 编译结果；
- 测试结果；
- 如已到验收阶段，附 APK 和真机验证结果。

不能把多个阶段攒到最后一起汇报。

## 2. 当前进度

### 2.1 已完成 / 已具备的基础能力

以下内容已经在当前工作区实现（尚未随本进度文档单独提交为最终交付）：

- **快照核心模型与算法**：`core/util/.../FileSnapshotChainUtil.kt`
  - `SnapshotEntry`、`SnapshotObject`、`ObjectPart`、`DeltaStep`、`SnapshotManifest`、`SnapshotHead`、`SnapshotDiff`；
  - manifest/head 序列化、严格解析和校验；
  - `diff()`：内容变化、类型变化、删除、改名、仅元数据变化分类；
  - 累计 delta 链、对象/快照相对路径、MD5 token 等工具。
- **远端提交协调器**：`core/util/.../SnapshotCommitCoordinator.kt`
  - 固定提交顺序：分卷上传 → `.md5` sidecar → 远端分卷/大小/MD5 严格校验 → manifest → head；
  - 已引用对象只校验复用，不覆盖不可变对象；
  - 支持读取 head、manifest、完整链并校验对象和链。
- **远端存储抽象与 WebDAV 实现**：
  - `SnapshotRemoteStore.kt`；
  - `WebDAVClientImpl` 已实现 `SnapshotRemoteStore`，仅 WebDAV 分支可进入快照存储逻辑。
- **RootService 严格文件操作接口**：
  - AIDL、`RemoteRootService`、`RemoteRootServiceImpl` 已增加严格扫描、move、delete、mkdirs、流式解压、元数据恢复等接口；
  - `SnapshotEntryParcelable` 已增加；
  - 严格扫描返回相对扫描根路径，失败时不能当空目录。
- **相关单元测试**：
  - `FileSnapshotChainUtilTest`；
  - `SnapshotCommitCoordinatorTest`；
  - `CloudRestoreCacheUtilTest`。
- **前序基线编译**：
  - 曾执行并通过：
    ```powershell
    .\gradlew.bat :core:rootservice:compileDebugKotlin :core:util:testDebugUnitTest :core:service:compileDebugKotlin --console=plain
    ```
  - 本轮暂停时未重新执行编译/测试；上述结果属于前序基线，不代表当前未提交代码已经重新验证。

### 2.2 正在进行 / 尚未完成

#### 里程碑 2：WebDAV packages 快照备份接入（未完成）

当前状态：已有旧 packages 增量代码和云端服务接入点，但还没有完成快照备份分支。

尚未完成的关键项：

- 抽取并统一备份/恢复共享排除规则（`PackagesSnapshotRules`）。
- 新增 `PackagesSnapshotBackupUtil`：
  - 严格扫描当前完整文件树；
  - 首次生成 base 对象；
  - 后续读取最新 manifest、计算 diff，只打包变化条目；
  - 分卷、MD5、对象上传与 `SnapshotCommitCoordinator.commit()`；
  - 处理空目录、压缩格式变化、源文件二次校验、任务状态更新；
  - 快照根目录固定为
    `${remotePath}/.databackup/packages/${packageName}/${userId}`。
- 在 `BackupServiceCloudImpl` 中收窄快照入口：
  - 仅 WebDAV 且非 `PACKAGE_APK` 走快照；
  - APK 保持旧逻辑；
  - 其他协议保持旧逻辑或明确报错；
  - 避免 WebDAV 非 APK 被旧 `.manifest` / `remoteUnchanged` 逻辑错误跳过。
- 处理 `PackagesBackupUtil` 私有 helper 的可见性，供快照流程复用任务更新逻辑。
- 编译并运行 packages 相关单测，产出里程碑 2 的 diff/编译/测试汇报。

#### 里程碑 3：WebDAV packages 快照恢复（未完成）

尚未完成的关键项：

- 新增 `PackagesSnapshotRestoreUtil`：
  - 探测 head；无 head 回退旧恢复，head 损坏明确失败；
  - 校验完整远端链/对象；
  - 流式读取对象分卷，不落地完整合并归档；
  - 按 base + delta steps 执行 move/tombstone/解压；
  - 恢复目录、空目录和最终元数据；
  - 复用现有 SELinux、ownership、权限等恢复后处理。
- 接入 `RestoreServiceCloudImpl`：
  - 仅 WebDAV 非 APK 走快照；
  - 必须在旧 `download()` 之前拦截；
  - 无对应 snapshotId 时回退旧恢复。
- **补 tar 路径穿越安全校验**：当前 `extractSnapshotStream` 仍直接执行 tar 解压，必须拒绝绝对路径、`..`、越界条目后再恢复。
- 编译并运行恢复相关单测，产出里程碑 3 的 diff/编译/测试汇报。

#### 里程碑 4：APK 构建与真机验收（未完成）

- 尚未构建 APK。
- 尚未在真机执行微信首次全量备份、修改文件、二次增量备份和完整恢复。
- 真机验收通过后才进入第二阶段（其他协议、medium、GC/rebase）。

## 3. 当前工作区状态

- 仓库根目录：`D:\Codex\DataBackup-20261215\work\databackup`
- 当前分支：`publish/webdav-volume-retry`
- 当前 HEAD：`1726e7f`
- 工作区有未提交改动：
  - 18 个已跟踪文件修改；
  - 9 个新增文件（快照核心、RootService parcelable、相关测试）。
- `medium` 相关文件存在既有改动；第一阶段暂停期间未修改、未回退这些文件。
- 本轮未新增业务代码；仅补充本进度文档并上传当前源码快照。

## 4. 关键风险与待确认项

1. **tar 路径穿越校验尚未实现**：恢复前必须补齐，不能依赖 tar 默认行为。
2. **备份/恢复排除规则目前不一致**：需要先抽共享规则，避免快照恢复后与备份口径不一致。
3. **`SnapshotCommitCoordinator` 会校验父链和链内所有对象**：第一阶段优先保证正确性；微信大目录后续备份的耗时需要在真机观察。
4. **空应用目录/空 tar**：`SnapshotObject.totalSize` 必须大于 0，需要验证并处理合法空归档。
5. **压缩格式中途变化**：同一链的压缩类型固定，变化时应重新开链，不能混用旧链。
6. **非 WebDAV 协议范围**：必须确认 FTP/SMB/SFTP 仍走旧逻辑或明确报错，不能误入快照路径。

## 5. 建议的恢复开发顺序

1. 完成 `PackagesSnapshotRules` 并让旧备份/恢复共用。
2. 完成 `PackagesSnapshotBackupUtil` 与 `BackupServiceCloudImpl` 接入。
3. 编译并运行 packages 测试，单独汇报里程碑 2。
4. 完成 `PackagesSnapshotRestoreUtil`、恢复接入和 tar 路径安全校验。
5. 编译并运行测试，单独汇报里程碑 3。
6. 构建 APK，在真机完成微信场景验收，单独汇报里程碑 4。
7. 验收通过后再讨论第二阶段范围。
