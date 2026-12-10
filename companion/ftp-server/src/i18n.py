# -*- coding: utf-8 -*-
"""DataBackup Companion — tiny zero-dependency translation layer.

The Chinese source strings double as translation keys (gettext style), so the
existing Chinese UI keeps working byte-for-byte while an English catalog is
layered on top. A missing entry falls back to the Chinese source text instead
of crashing; ``tools/check_i18n.py`` reports such gaps for literal ``tr()``
calls.

Language resolution order (first hit wins):
    --lang=<code> / DATABACKUP_LANG env  ->  saved config  ->  system UI language

Only "en" and "zh" are supported. Non-Chinese systems default to English.
"""
import locale
import os

LANGUAGES = ("en", "zh")
DEFAULT_LANGUAGE = "en"

_current = DEFAULT_LANGUAGE


def normalize(code):
    """Map user/system language codes (en-US, zh_CN, ...) to a supported code."""
    if not code:
        return None
    code = str(code).strip().lower().replace("_", "-")
    if not code or code == "auto":
        return None
    if code.startswith("zh"):
        return "zh"
    if code.startswith("en"):
        return "en"
    return None


def system_language():
    """Best-effort UI language of the operating system (English elsewhere)."""
    if os.name == "nt":
        try:
            import ctypes

            langid = ctypes.windll.kernel32.GetUserDefaultUILanguage()
            if (langid & 0x3FF) == 0x04:  # LANG_CHINESE
                return "zh"
            return "en"
        except Exception:
            pass
    try:
        loc = locale.getlocale()[0] or ""
    except Exception:
        loc = ""
    return normalize(loc) or DEFAULT_LANGUAGE


def resolve(language=None):
    """Resolve a language code without changing global state."""
    explicit = normalize(language)
    if explicit:
        return explicit
    env = normalize(os.environ.get("DATABACKUP_LANG"))
    if env:
        return env
    syslang = system_language()
    return syslang if syslang in LANGUAGES else DEFAULT_LANGUAGE


def set_language(language=None):
    """Set the process-wide language and return the effective code."""
    global _current
    _current = resolve(language)
    return _current


def language():
    return _current


def tr(text):
    """Translate a Chinese source string to the current language."""
    if _current == "zh":
        return text
    return _EN.get(text, text)


def list_sep():
    return "、" if _current == "zh" else ", "


def or_sep():
    return " 或 " if _current == "zh" else " or "


# ---------------------------------------------------------------------------
# English catalog. Keys are the exact Chinese source strings used by tr().
# ---------------------------------------------------------------------------
_EN = {
    # ---- GUI shell ----
    "DataBackup Companion — FTP 数据服务器 %s": "DataBackup Companion — FTP Data Server %s",
    "[无头]": "[headless]",
    "● 未启动": "● Stopped",
    "● 服务运行中": "● Server running",
    "● 服务运行中 · 当前连接 %d": "● Server running · %d connected",
    "停止": "Stop",
    "开启": "Start",
    "用户名": "Username",
    "密码": "Password",
    "监听端口": "Port",
    "密码（手机端需填写此密码）": "Password (enter this in the phone app)",
    "随机": "Random",
    "显示": "Show",
    "备份保存目录（备份直接落在电脑硬盘）": "Backup folder (backups are written directly to this PC)",
    "选择备份保存目录": "Choose backup folder",
    "浏览": "Browse",
    "手机端照此填写（DataBackup → 云备份 → FTP）": "Enter these in the phone app (DataBackup → Cloud backup → FTP)",
    "复制全部": "Copy all",
    "刷新地址": "Refresh address",
    "运行日志": "Activity log",
    "[界面] 连接信息已复制到剪贴板": "[UI] Connection details copied to the clipboard",
    "[界面] 日志已复制（%d 行）": "[UI] Log copied (%d lines)",
    "[界面] 日志已清空（磁盘日志仍保留在 %s）": "[UI] Log view cleared (log files are kept in %s)",
    "DataBackup_日志_%s.txt": "DataBackup_log_%s.txt",
    "保存运行日志": "Save activity log",
    "[界面] 日志已保存: %s": "[UI] Log saved: %s",
    "保存失败": "Save failed",
    "复制选中（未选中则复制全部）": "Copy selection (or everything if nothing is selected)",
    "保存到文件…": "Save to file…",
    "清空日志区": "Clear log view",
    "提示": "Notice",
    "目录不存在：%s": "Folder does not exist: %s",
    "打开失败": "Could not open",
    "[诊断] 正在收集环境与文件信息...": "[Diagnose] Collecting environment and file information...",
    "[诊断] 诊断包已生成: %s（异常 %d 条）": "[Diagnose] Diagnostic package created: %s (%d anomalies)",
    "诊断包已生成": "Diagnostic package created",
    "已生成：\n%s\n\n异常 %d 条\n\n是否打开所在文件夹？": "Created:\n%s\n\nAnomalies: %d\n\nOpen the containing folder?",
    "[诊断] 生成失败: %s: %s": "[Diagnose] Failed: %s: %s",
    "生成诊断包": "Create diagnostic package",
    "打开备份目录": "Open backup folder",
    "项目主页": "Project page",
    "切换到深色": "Use dark theme",
    "切换到浅色": "Use light theme",
    "FTP 为明文协议，仅限可信局域网内使用": "FTP is unencrypted — use only on a trusted LAN",
    "[界面] 已切换到%s模式": "[UI] Switched to %s mode",
    "深色": "dark",
    "浅色": "light",
    "[服务] 启动失败: %s（端口 %d %s）": "[Server] Failed to start: %s (port %d %s)",
    "无法启动": "Cannot start",
    "%s\n\n端口 %d：%s": "%s\n\nPort %d: %s",
    "[服务] %s": "[Server] %s",
    "[自检] %s": "[Self-test] %s",
    "通过（写入/列出/删除均正常）": "passed (write, list and delete all work)",
    "失败，请检查防火墙或杀毒软件": "failed — check your firewall and antivirus",
    "[自检] 手机端若连不上：确认同一局域网、放行 python/本程序 的入站规则": "[Self-test] If the phone cannot connect: make sure both devices are on the same LAN and allow inbound connections for python/this app",
    "退出": "Exit",
    "FTP 服务正在运行，退出将停止服务。确定退出吗？": "The FTP server is running. Quitting will stop it. Quit anyway?",
    "[依赖] 未安装 pyftpdlib，请执行:  pip install pyftpdlib  （exe 版已内置，无需安装）": "[Dependency] pyftpdlib is not installed. Run:  pip install pyftpdlib  (the exe bundles it; no install needed)",
    "[提示] 端口 %d 已被占用，可能是其它 FTP 服务正在运行": "[Notice] Port %d is already in use; another FTP service may be running",
    "[更新] 配套 DataBackup 已更新到 %s（本工具构建基于 %s），最新配套工具请到项目 Releases 下载": "[Update] DataBackup has been updated to %s (this tool was built from %s). Download the latest companion from the project's Releases page",
    "[界面] 已按命令行参数预填账号密码与目录": "[UI] Prefilled credentials and folder from command-line arguments",
    "[界面] 填好账号密码与目录后点「开启」；手机端按上方卡片填写": "[UI] Fill in the credentials and folder, then click Start; enter the same details in the phone app",
    "缺少依赖: 请执行  pip install pyftpdlib": "Missing dependency: run  pip install pyftpdlib",
    "[错误] 图形界面启动失败: %s": "[Error] Failed to start the GUI: %s",

    # ---- Headless diagnose / selftest ----
    "[诊断] 写入诊断包失败: %s": "[Diagnose] Failed to write the diagnostic package: %s",
    "[诊断] 完成": "[Diagnose] Done",
    "  诊断包: %s": "  Package: %s",
    "  异常数: %d": "  Anomalies: %d",
    "    ... 共 %d 条，详见 integrity_check.txt": "    ... %d total; see integrity_check.txt",
    "  请将该 zip 发给维护者，配合手机端「导出日志」使用。": "  Send this zip to the maintainer together with the log exported by the phone app.",
    "  启动     : %s": "  Start    : %s",
    "  自检测试 : %s": "  Self-test: %s",
    "通过": "passed",
    "失败": "failed",

    # ---- FtpService ----
    "未知进程": "unknown process",
    "空闲": "free",
    "已被占用（本工具服务运行中%s）": "in use (this tool's server is running%s)",
    "；占用进程 %s": "; process: %s",
    "已被占用（查不到占用进程，可能权限不足或已被其它 FTP 服务占）": "in use (could not identify the process; try running as administrator, or another FTP service may own it)",
    "已被占用（占用进程 %s）—— 若界面显示「服务运行中」则属正常；否则可能是其它 FTP 软件，建议换端口": "in use (process: %s) — normal if the UI shows 'Server running'; otherwise another FTP app may own it, so try a different port",
    "已被占用（占用进程 %s）—— 不是本工具，可能是其它 FTP 软件，建议换端口": "in use (process: %s) — not this tool; another FTP app may own it, so try a different port",
    "服务已在运行": "The server is already running",
    "缺少依赖 pyftpdlib，请先执行  pip install pyftpdlib": "Missing dependency pyftpdlib. Run  pip install pyftpdlib first",
    "用户名不能为空": "Username cannot be empty",
    "密码不能为空（可点「随机」生成）": "Password cannot be empty (click Random to generate one)",
    "请先选择备份保存目录": "Choose a backup folder first",
    "端口需为 1 ~ 65535": "Port must be between 1 and 65535",
    "目录不存在且无法创建: %s (%s)": "Folder does not exist and could not be created: %s (%s)",
    "端口 %d 已被占用（可能已有 FTP 服务在运行）": "Port %d is already in use (another FTP server may be running)",
    "启动失败: %s": "Failed to start: %s",
    "服务已启动": "Server started",
    "服务已启动，监听 0.0.0.0:%d，根目录 %s": "Server started, listening on 0.0.0.0:%d, root folder %s",
    "停止服务时出现异常: %s": "Error while stopping the server: %s",
    "服务已停止": "Server stopped",
    "上传完成": "Upload complete",
    "下载完成": "Download complete",
    "追加完成": "Append complete",
    "传输完成": "Transfer complete",
    "%s: %s（%s 字节）": "%s: %s (%s bytes)",
    "删除文件": "Delete file",
    "删除目录": "Delete folder",
    "新建目录": "Create folder",
    "重命名": "Rename",
    "重命名为": "Rename to",
    "切换目录": "Change folder",
    "%s [错误] %s": "%s [error] %s",
    "通信正常: 账号 %s 登录成功（来自 %s）": "Connection OK: user %s logged in (from %s)",
    "登录失败: 账号 %s（来自 %s）": "Login failed: user %s (from %s)",
    "(空)": "(empty)",
    "客户端已连接: %s": "Client connected: %s",
    "客户端已断开: %s": "Client disconnected: %s",
    "地址": "Address",
    "%s（推荐）": "%s (recommended)",
    "备用地址": "Alternate address",
    "（多半是虚拟网卡，手机连不上）": " (usually a virtual adapter the phone cannot reach)",
    "端口": "Port",
    "远程目录": "Remote folder",
    "传输模式": "Transfer mode",
    "被动(PASV)": "Passive (PASV)",

    # ---- Diagnostics: shared ----
    "# 日志目录: %s": "# Log folder: %s",
    "# 文件: %s": "# File: %s",
    "# 共 %d 行，以下为后 %d 行%s": "# %d lines total; showing the last %d%s",
    "（已截断）": " (truncated)",
    "exe（PyInstaller 打包）": "exe (PyInstaller bundle)",
    "源码/脚本": "source/script",
    "（未采集到日志：本机尚未运行过服务，或日志目录不可写）": "(no log collected: the server has not run on this machine, or the log folder is not writable)",

    # ---- Diagnostics: environment ----
    "DataBackup Companion 诊断报告": "DataBackup Companion diagnostic report",
    "生成时间: %s": "Generated: %s",
    "[环境]": "[Environment]",
    "系统: %s": "OS: %s",
    "主机名: %s": "Hostname: %s",
    "局域网 IP: %s": "LAN IPs: %s",
    "  网卡: %s/%s 网关 %s [%s]  %s": "  NIC: %s/%s gateway %s [%s]  %s",
    "无": "none",
    "虚拟网卡·不要填": "virtual adapter - do not use",
    "真实网卡·手机填这个": "physical adapter - use this on the phone",
    "备份目录: %s": "Backup folder: %s",
    "备份目录可写: %s": "Backup folder writable: %s",
    "是": "yes",
    "否": "no",
    "否（%s）": "no (%s)",
    "磁盘空间: 总 %s / 剩余 %s": "Disk space: %s total / %s free",
    "磁盘空间: 读取失败 (%s)": "Disk space: read failed (%s)",
    "端口 %d: %s": "Port %d: %s",
    "端口 %d 的 FTP 问候语: %s": "FTP banner on port %d: %s",
    "是否本工具的服务: %s": "Belongs to this tool: %s",
    "否（问候语不匹配，占端口的是其它 FTP 软件）": "no (banner does not match; another FTP app owns the port)",
    "端口 %d 的 FTP 问候语: 连上了但没吐数据 —— 多半不是 FTP 服务（或不是本工具）": "FTP banner on port %d: connected but sent no data - probably not an FTP server (or not this tool)",
    "被动端口段: %d ~ %d": "Passive port range: %d-%d",
    "被动端口抽查: %s": "Passive port sample: %s",
    "被占用 %s": "in use: %s",
    "抽查端口均空闲": "all sampled ports are free",
    "工具版本: %s（构建 tag %s）": "Tool version: %s (build tag %s)",
    "运行方式: %s": "Running as: %s",
    "管理员权限: %s": "Administrator: %s",
    "未知": "unknown",
    "可写": "writable",
    "防火墙(当前配置): %s": "Firewall (current profile): %s",
    "无输出": "no output",
    "防火墙规则[%s]: %s": "Firewall rule [%s]: %s",
    "缺失": "missing",
    "已启用": "enabled",
    "存在但未启用": "present but disabled",
    "!! 检测到程序级阻止规则（用它起服务会收不到任何连接，建议用 bat/exe 的 pythonw 启动）：": "!! Program-level block rules detected (a server started with that program receives no connections; launch via the bat/exe pythonw instead):",
    "%s | 程序 %s | 配置文件 %s": "%s | program %s | profiles %s",

    # ---- Diagnostics: FTP status ----
    "[FTP 服务]": "[FTP server]",
    "用户名: %s": "Username: %s",
    "密码: %s": "Password: %s",
    "未设置（空）": "not set (empty)",
    "已设置，长度 %d（不输出内容）": "set, %d characters (value never written)",
    "监听端口: %d": "Listening port: %d",
    "端口状态: %s": "Port status: %s",
    "已被占用": "in use",
    "服务状态: %s": "Server status: %s",
    "运行中": "running",
    "未运行（诊断模式不会启动服务）": "not running (diagnose mode does not start the server)",
    "界面主题: %s": "UI theme: %s",
    "自检: 诊断模式未启动服务，跳过（正常启动时会自动自检）": "Self-test: skipped (diagnose mode does not start the server; a normal start runs it automatically)",

    # ---- Diagnostics: inventory / integrity ----
    "[备份文件清单]": "[Backup file inventory]",
    "%s/: %d 个文件, 共 %s": "%s/: %d files, %s total",
    "[目录树]": "[Directory tree]",
    "  [目录] %s": "  [dir] %s",
    "[0 字节文件]": "[Zero-byte files]",
    "  无": "  none",
    "[完整性检查]": "[Integrity check]",
    "应用备份（apps/）: %d 个应用": "App backups (apps/): %d apps",
    "config 缺失": "config missing",
    "归档缺 md5: %s": "archive missing md5: %s",
    "md5 无对应归档: %s": "md5 without a matching archive: %s",
    "0 字节: %s": "zero-byte: %s",
    "config 不是合法 JSON": "config is not valid JSON",
    "  - %s/%s: %d 归档, md5 配对 OK": "  - %s/%s: %d archives, md5 pairs OK",
    "应用备份（apps/）: 目录不存在（可能从未备份应用）": "App backups (apps/): folder not found (no app backups yet)",
    "[云端迁移包（migration/）]": "[Cloud migration packages (migration/)]",
    "  目录为空": "  folder is empty",
    "  目录不存在（尚未导出过云端迁移包）": "  folder not found (no cloud migration package exported yet)",
    "[异常汇总]": "[Anomaly summary]",
    "（根目录）": "(root)",
    "(根目录)": "(root)",
}


DIAGNOSE_README_EN = """DataBackup Companion diagnostic package
================================================
Send this together with the log exported from the DataBackup phone app
("Settings -> Advanced -> Export log") for the fastest diagnosis.

Files
------------------------------------------------
  README.txt          This file
  environment.txt     OS / network / port / firewall / version details
  ftp_status.txt      Account and port state (passwords are NEVER written;
                      only whether one is set and its length)
  file_inventory.txt  File inventory of the backup folder
  integrity_check.txt Archive / .md5 / config JSON integrity checks
  session_logs.txt    Recent activity log (connections and logins)
  diagnose.json       Structured version of the data above, easy to script

Self-check order (most problems show up in the first two steps)
------------------------------------------------
  1. The "Port N" line in environment.txt
       - "in use (process xxx) - not this tool" -> change the port or close that app
       - "in use (this tool's server is running)" -> normal, go to step 2
  2. session_logs.txt
       - "Client connected" + "Connection OK: user xxx" -> the phone connected;
         the problem is further along
       - "Login failed: user xxx" -> username/password on the phone does not match
       - NOTHING new after tapping "Test connection" on the phone -> the phone
         is not reaching this tool; another app probably owns the port
  3. "Firewall rule [...]" and "Program-level block rules" in environment.txt
       - rule "missing" or a Block rule detected -> run this tool as administrator
         again (the bat adds the rules automatically)
  4. The "NIC" lines in environment.txt
       - enter the address marked "physical adapter - use this on the phone";
         do not use virtual adapters (VMware/Clash/VPN)

Privacy
------------------------------------------------
  The package contains no password, but logs may contain LAN IP addresses and
  account names. Make sure that is acceptable before sharing.
"""


def diagnose_readme():
    """Localized README.txt embedded in diagnostic packages."""
    return DIAGNOSE_README_EN if _current == "en" else _DIAGNOSE_README_ZH


_DIAGNOSE_README_ZH = """DataBackup Companion 诊断包
================================================
配合手机端 DataBackup 的「导出日志」一起发来，定位效率最高。

文件说明
------------------------------------------------
  README.txt          本说明
  environment.txt     系统/网络/端口/防火墙/版本等环境信息
  ftp_status.txt      账号与端口状态（**密码永不写入**，只记录是否为空与长度）
  file_inventory.txt  备份目录的文件清单
  integrity_check.txt 归档与 .md5 / config json 的完整性检查
  session_logs.txt    本工具的运行日志（最近若干行，含连接与登录记录）
  diagnose.json       以上信息的结构化版本，便于脚本比对

自查顺序（多数问题在前两步就能看出来）
------------------------------------------------
  1. environment.txt 里「端口 N」那一行
       - 「已被占用（占用进程 xxx）—— 不是本工具」→ 换端口或关掉那个程序
       - 「已被占用（本工具服务运行中）」→ 正常，看第 2 步
  2. session_logs.txt
       - 有「客户端已连接」+「通信正常: 账号 xxx」→ 手机连上了，问题在后面
       - 有「登录失败: 账号 xxx」→ 手机端填的用户名/密码与电脑不一致
       - 手机点测试通信后**完全没有任何新行** → 手机连的不是本工具，多半是端口被别的软件占了
  3. environment.txt 里「防火墙规则[...]」与「程序级阻止规则」
       - 规则「缺失」或检测到 Block 规则 → 以管理员身份重新运行一次本工具（bat 会自动加规则）
  4. environment.txt 里「网卡」各行
       - 手机要填标着「真实网卡·手机填这个」的那个地址；虚拟网卡（VMware/Clash/VPN）不要填

隐私提示
------------------------------------------------
  诊断包不含密码；但日志里可能包含内网 IP 与账号名，转发前请确认可接受。
"""
