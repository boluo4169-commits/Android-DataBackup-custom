# DataBackup Companion — FTP 数据服务器

[English](README.en.md) | 简体中文

Windows 上一键部署 FTP 备份服务器,配合 [DataBackup 定制版](https://github.com/boluo4169-commits/Android-DataBackup-custom) 的云备份(FTP)功能,实现「手机 → 电脑」无线中转备份:

- 不占手机存储空间,备份直接落在电脑硬盘
- Wi-Fi 6/7 无线传输(120MB/s+)远快于 USB 2.0(40MB/s)
- 适合刷机前的整机备份 / 换机迁移场景

> 原始创意与初版脚本来自酷安 **@喵脆角12448**([原帖](https://www.coolapk.com/feed/73346386)),经授权重构维护(酷安 @骏冲冲),遵循 MIT 许可证。

## 运行环境要求

- **系统**:Windows 10 / 11(64 位)
- **权限**:需要**管理员权限**(bat 版启动时会自动请求;exe 版建议右键「以管理员身份运行」,否则可能无法正常监听端口)
- **Python**:仅 bat 脚本版需要(启动时会自动检测/安装依赖 pyftpdlib);exe 版已打包 Python 运行环境,**无需安装**
- **网络**:电脑与手机需连接**同一个局域网**(同一 Wi-Fi / 路由器),FTP 为明文协议,请勿暴露到公网
- **杀毒软件**:如拦截 python.exe / 自检失败,请放行本程序(仅监听本地局域网端口 2121)

## 快速开始

**方式一（推荐，零依赖）**：从 [Releases](https://github.com/boluo4169-commits/Android-DataBackup-custom/releases) 下载 `DataBackupFTPServer.exe`，双击运行——无需安装 Python。

**方式二（透明可审）**：下载/查看本目录的 `DataBackupFTPServer.bat` 脚本版（需要联网自动安装 Python 环境）。

两者都是**图形界面**，操作一样：

1. bat 版首次运行会自动请求管理员权限（配置防火墙需要）；exe 版请右键「以管理员身份运行」，随后打开主窗口
2. 在窗口里填**用户名 / 密码 / 备份目录 / 端口**——密码可点「随机」自动生成，目录可点「浏览」选择，之后会被记住，下次打开自动带出
3. 点 **「开启」**：服务启动并自动做一次本地回环自检，通过后上方显示「● 服务运行中」
4. 上方**连接信息卡片**列出了手机端要填的全部内容，点「复制全部」可直接粘贴
5. 手机 DataBackup → 云备份 → FTP，照卡片填写
6. 用完点 **「停止」** 或直接关窗口（关窗口会先停止服务）

界面左下角有 **「切换到深色 / 切换到浅色」** 按钮，可随时在浅色/深色之间切换（零依赖实现，选择会记住）。

配置文件在 `%USERPROFILE%\.databackup_ftp_config.json`（明文，仅限可信局域网场景）。

命令行参数会**预填**到界面（不做无界面安装）：`DataBackupFTPServer.exe <用户名> <密码> <备份目录>`。

### 界面语言

界面会跟随 Windows 显示语言：中文系统显示中文，其它系统显示英文。也可以手动指定：

```bat
DataBackupFTPServer.exe --lang=zh
DataBackupFTPServer.exe --lang=en
```

或设置环境变量 `DATABACKUP_LANG=zh|en`；显式指定后会写入配置文件，否则始终跟随系统语言。

## 手机端配置对照

| 窗口卡片 | App 字段 |
|----------|----------|
| 地址 | 主机(host),通常填 `192.168.x.x` |
| 端口 | `2121` |
| 用户名 / 密码 | 对应填写 |
| 远程目录 | `/` |

传输模式保持被动(PASV);手机需与电脑连接同一个 Wi-Fi。

## 故障排查

| 现象 | 处理 |
|------|------|
| 手机连不上 | 确认同一局域网;关闭电脑端「公用网络」防火墙配置文件或改「专用网络」;点卡片「刷新地址」逐个尝试列出的 IP |
| 启动报端口占用 | 关闭其他 FTP 服务,或在界面里把端口改成别的（如 2122，手机端同步改） |
| 自检失败 | 查看防火墙放行;确认杀毒软件未拦截 python.exe / 本程序 |
| 传输中断 | 关闭电脑休眠(控制面板 → 电源选项) |

## 诊断信息导出（反馈问题时使用）

遇到「连不上 / 备份找不到 / 文件异常」等问题需要反馈维护者时，**不要只发截图**，一键导出诊断包：

- **界面里**：点左下角 **「生成诊断包」**
- **命令行**：`DataBackupFTPServer.exe --diagnose`

- 在**备份目录**生成 `DataBackup_diagnose_<时间>.zip`，包含：
  - `environment.txt`：系统 / Python 版本 / 局域网 IP / 防火墙状态 / 端口占用 / 磁盘空间
  - `ftp_status.txt`：FTP 服务配置（密码不输出）
  - `file_inventory.txt`：备份目录完整文件清单 + 按 apps/files/migration 分组统计
  - `integrity_check.txt`：完整性检查——应用配置 json 是否合法、归档与 .md5 是否配对、0 字节文件、云端迁移包列表
  - `diagnose.json`：机器可读汇总（异常列表）
- 备份目录不在默认位置时指定：`DataBackupFTPServer.exe --diagnose --backup-dir <路径>`（不带此参数时用默认目录）
- 请**配合手机端 DataBackup「设置 → 高级 → 导出日志」**一起发送，形成完整反馈材料

## 维护者说明

- 服务核心在 `src/ftp_core.py`（无 UI 依赖：凭证、启停、自检、诊断、更新检查），界面入口为 `src/DataBackupFTPServer.py`。**改逻辑改 `ftp_core.py`，两边入口同时生效。**
- 翻译在 `src/i18n.py`（零依赖；中文原文作 key，另附英文词表）。新增界面文字请用 `tr("…")` 包起来，并运行 `python tools/check_i18n.py` 检查英文词表是否缺项。
- `DataBackupFTPServer.bat` 是**自包含脚本版**，尾部内嵌了上面两个文件的副本（运行时提取到 `%TEMP%\DataBackupFTP_server` 执行）。**不要手改内嵌块**，改完 `src/` 后执行一次：

  ```
  python tools/sync_bat.py           # 重新生成 bat 并自检（逐字节比对）
  python tools/sync_bat.py --check   # 只检查是否已同步
  ```

- 无界面参数（供 CI / 自动化）：`--exit-after-selftest <用户名> <密码> <目录>` 起服务→回环自检→退出（0 通过 / 2 失败）；`--diagnose` 生成诊断包后退出。`--lang=zh|en` 指定输出语言。

## 安全提示

FTP 为明文协议,**仅限可信的家庭/办公局域网使用**,不要将端口暴露到公网;传输完成后建议直接关闭服务窗口。
