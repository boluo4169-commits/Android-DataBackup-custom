# -*- coding: utf-8 -*-
"""DataBackup Companion — FTP 服务核心（无 UI 依赖）。

GUI 入口（DataBackupFTPServer.py）与 bat 内嵌副本、CI 无头冒烟共用本模块，
保证「逻辑只有一份」。本文件不含任何 print/input，输出一律通过回调或返回值交给调用方。

Original idea by Coolapk @喵脆角12448, refactored by boluo4169-commits (Coolapk @骏冲冲). MIT.
"""
import datetime
import hashlib
import json
import logging
import os
import platform
import re
import secrets
import shutil
import socket
import string
import subprocess
import sys
import tempfile
import threading
import time
import zipfile

try:
    from pyftpdlib.authorizers import DummyAuthorizer
    from pyftpdlib.handlers import FTPHandler
    from pyftpdlib.servers import FTPServer
except ImportError:  # 由调用方决定如何提示（GUI 弹窗 / 控制台打印）
    DummyAuthorizer = FTPHandler = FTPServer = None


# companion 自身的版本号（独立于 App；更新时手动 bump 这里）
COMPANION_VERSION = "v2.5"
REPO_URL = "https://github.com/boluo4169-commits/Android-DataBackup-custom"

DEFAULT_PORT = int(os.environ.get("FTP_PORT", "2121"))
PASSIVE_MIN = int(os.environ.get("FTP_PASSIVE_MIN", "60000"))
PASSIVE_COUNT = 101
PASSIVE_PORTS = range(PASSIVE_MIN, PASSIVE_MIN + PASSIVE_COUNT)
DEFAULT_USER = "databackup"
FTP_PERM = "elradfmw"  # elr 读 + adfmw 写（无 M/T：不允许改权限与文件时间）

CONFIG_PATH = os.path.join(os.path.expanduser("~"), ".databackup_ftp_config.json")
LEGACY_CRED_PATH = os.path.join(os.path.expanduser("~"), ".databackup_ftp_cred")


def dependency_ok():
    """pyftpdlib 是否可用"""
    return FTPServer is not None


def app_build_tag():
    """构建所对应的 App release tag（CI 注入 _tool_version.py；bat/源码直跑时为 dev）"""
    try:
        from _tool_version import APP_BUILD_TAG
        return APP_BUILD_TAG
    except Exception:
        return "dev"


def check_update():
    """查 GitHub 最新 release。返回 (最新 tag 或 None, 是否比本构建更新)。

    companion 跟随 App 发布节奏（exe 附加在 App release），所以这里比的是 App tag。
    """
    tag = app_build_tag()
    if tag == "dev":
        return None, False
    try:
        import urllib.request
        req = urllib.request.Request(
            REPO_URL.replace("https://", "https://api.") + "/releases/latest",
            headers={"User-Agent": "DataBackupCompanion"},
        )
        with urllib.request.urlopen(req, timeout=8) as r:
            latest = json.load(r).get("tag_name", "")
        return latest, bool(latest and latest != tag)
    except Exception:
        return None, False


def default_backup_dir():
    """默认备份目录：有 D 盘用 D:\\DataBackupFTP，否则 C:\\DataBackupFTP"""
    return r"D:\DataBackupFTP" if os.path.exists("D:\\") else r"C:\DataBackupFTP"


def gen_password(length=8):
    """生成随机密码（与旧版行为一致：大小写字母 + 数字）"""
    alphabet = string.digits + string.ascii_letters
    return "".join(secrets.choice(alphabet) for _ in range(length))


def primary_lan_ip():
    """默认路由出口 IP —— 手机要填的通常就是它。

    UDP connect 不会真的发包，只是让内核选好出接口，从而拿到本机在该路由上的地址。
    """
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            s.connect(("8.8.8.8", 80))
            return s.getsockname()[0]
        finally:
            s.close()
    except Exception:
        return ""


def list_lan_ips():
    """本机 IPv4 候选地址。

    **默认路由出口 IP 排第一位**（手机优先填它），其余的（VMware VMnet、Clash TUN
    等虚拟网卡）排在后面。旧版只是按 getaddrinfo 顺序排，导致虚拟网卡经常排在首位。
    """
    ips = []
    primary = primary_lan_ip()
    if primary and not primary.startswith("127.") and not primary.startswith("169.254."):
        ips.append(primary)
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if ip.startswith("127.") or ip.startswith("169.254."):
                continue
            if ip not in ips:
                ips.append(ip)
    except Exception:
        pass
    return ips or ["127.0.0.1"]


def port_in_use(port):
    """检查端口是否被占用（尝试绑定即知）"""
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        s.bind(("0.0.0.0", port))
        return False
    except OSError:
        return True
    finally:
        s.close()


def port_owner(port):
    """查端口占用者，返回「进程名 (PID 123)」；查不到返回空串。

    只看 LISTENING 的连接；仅 Windows 有效（netstat + tasklist），失败一律静默返回空。
    有了它才能区分「占用 2121 的是本工具」还是「别的 FTP 软件」—— 老版本只报
    「已被占用」，用户和我们都没法判断。
    """
    try:
        out = subprocess.run(
            ["netstat", "-ano", "-p", "TCP"],
            capture_output=True, text=True, timeout=10, errors="replace",
        ).stdout
    except Exception:
        return ""

    pids = set()
    for line in out.splitlines():
        parts = line.split()
        # 数据行形如: TCP  0.0.0.0:2121  0.0.0.0:0  LISTENING  9960
        if len(parts) >= 5 and parts[0].upper() == "TCP" and parts[3].upper() == "LISTENING":
            if parts[1].endswith(":%d" % port):
                pids.add(parts[4])
    if not pids:
        return ""

    owners = []
    for pid in sorted(pids):
        name = ""
        try:
            csv = subprocess.run(
                ["tasklist", "/FI", "PID eq %s" % pid, "/FO", "CSV", "/NH"],
                capture_output=True, text=True, timeout=10, errors="replace",
            ).stdout.strip()
            if csv and csv.startswith('"'):
                name = csv.split(",")[0].strip('"')
        except Exception:
            pass
        owners.append("%s (PID %s)" % (name or "未知进程", pid))
    return "、".join(owners)


def describe_port(port, service_running=False):
    """端口状态的一句话描述，用于诊断报告"""
    if not port_in_use(port):
        return "空闲"
    owner = port_owner(port)
    if service_running:
        return "已被占用（本工具服务运行中%s）" % ("；占用进程 %s" % owner if owner else "")
    if not owner:
        return "已被占用（查不到占用进程，可能权限不足或已被其它 FTP 服务占）"
    # 无头诊断（bat --diagnose）不知道自己是否在跑，占用的也是 python/pythonw 时无法断定
    if os.path.basename(owner.split(" ")[0]).lower().startswith("python"):
        return "已被占用（占用进程 %s）—— 若界面显示「服务运行中」则属正常；否则可能是其它 FTP 软件，建议换端口" % owner
    return "已被占用（占用进程 %s）—— 不是本工具，可能是其它 FTP 软件，建议换端口" % owner


# ---------------------------------------------------------------------------
# 配置持久化：单个 json（旧版明文 cred 文件自动迁移）
# ---------------------------------------------------------------------------

DEFAULT_CONFIG = {
    "user": DEFAULT_USER,
    "password": "",
    "port": DEFAULT_PORT,
    "backup_dir": "",
    "dir_history": [],
    "theme": "light",  # light / dark
}
THEMES = ("light", "dark")


def load_config():
    """读取配置；无配置时回退旧版 cred 文件的账号密码。返回 dict（字段已归一化）。"""
    cfg = dict(DEFAULT_CONFIG)
    cfg["dir_history"] = []
    try:
        if os.path.exists(CONFIG_PATH):
            with open(CONFIG_PATH, "r", encoding="utf-8") as f:
                data = json.load(f)
            if isinstance(data, dict):
                if isinstance(data.get("user"), str):
                    cfg["user"] = data["user"]
                if isinstance(data.get("password"), str):
                    cfg["password"] = data["password"]
                if isinstance(data.get("port"), int) and 1 <= data["port"] <= 65535:
                    cfg["port"] = data["port"]
                if isinstance(data.get("backup_dir"), str):
                    cfg["backup_dir"] = data["backup_dir"]
                hist = data.get("dir_history")
                if isinstance(hist, list):
                    cfg["dir_history"] = [d for d in hist if isinstance(d, str) and d]
                if data.get("theme") in THEMES:
                    cfg["theme"] = data["theme"]
        else:
            # 旧版 cred 文件（仅账号密码）迁移，首次保存后即写入新配置文件
            if os.path.exists(LEGACY_CRED_PATH):
                with open(LEGACY_CRED_PATH, "r", encoding="utf-8") as f:
                    old = json.load(f)
                if isinstance(old, dict) and old.get("user") and old.get("password"):
                    cfg["user"] = old["user"]
                    cfg["password"] = old["password"]
    except Exception:
        pass
    if not cfg["user"]:
        cfg["user"] = DEFAULT_USER
    if not cfg["backup_dir"]:
        cfg["backup_dir"] = default_backup_dir()
    return cfg


def save_config(user, password, port, backup_dir, dir_history=None, theme="light"):
    """保存配置（明文，仅限可信局域网场景；与旧版 cred 文件同口径）"""
    data = {
        "user": user,
        "password": password,
        "port": int(port),
        "backup_dir": backup_dir,
        "dir_history": list(dir_history or [])[:10],
        "theme": theme if theme in THEMES else "light",
    }
    try:
        with open(CONFIG_PATH, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, indent=2)
        return True
    except Exception:
        return False


# ---------------------------------------------------------------------------
# FTP 服务：启停封装（GUI 的「开启 / 停止」按钮直接调它）
# ---------------------------------------------------------------------------

class FtpService:
    """FTP 服务生命周期封装。

    on_log(text)   : 运行日志（连接、命令、传输），由调用方决定写到哪
    on_conn(delta) : 在线连接数变化（+1 / -1），失败不影响服务
    """

    def __init__(self, on_log=None, on_conn=None):
        self._on_log = on_log
        self._on_conn = on_conn
        self._server = None
        self._thread = None
        self.user = ""
        self.password = ""
        self.backup_dir = ""
        self.port = DEFAULT_PORT
        self.lan_ips = []
        self.connections = 0
        if on_log is not None:
            self._silence_library_logger()

    @staticmethod
    def _silence_library_logger():
        """日志统一走 on_log 回调，关掉 pyftpdlib 自带的 stderr 输出，避免重复刷屏。

        要点：pyftpdlib 的 is_logging_configured() 只看「logger 有没有 handler」，
        没有就自己挂一个 StreamHandler 到 stderr。所以这里挂一个 NullHandler 顶替，
        否则 FTPServer 构造时会重配 logger（level 拉回 INFO）并重新开始打印。
        """
        try:
            lib_logger = logging.getLogger("pyftpdlib")
            lib_logger.handlers.clear()
            lib_logger.addHandler(logging.NullHandler())
            lib_logger.propagate = False
            lib_logger.setLevel(logging.CRITICAL)
        except Exception:
            pass

    # -- 内部 ---------------------------------------------------------------
    def _log(self, msg):
        if self._on_log is not None:
            try:
                self._on_log(str(msg).rstrip())
            except Exception:
                pass

    def _make_handler(self):
        """动态生成 handler 子类：日志外抛 + 连接计数，其余照抄原参数"""
        service = self

        def _prefix(handler):
            """与 pyftpdlib 默认 log_prefix 对齐的前缀：用户名@IP"""
            ip = getattr(handler, "remote_ip", "") or ""
            name = getattr(handler, "username", "") or "-"
            return ("%s@%s" % (name, ip)) if ip else ""

        class CompanionFTPHandler(FTPHandler):
            # 日志区只给「人看得懂的中文」：pyftpdlib 原始 log()/logline() 里的命令流
            # （ready / FEAT / USER / PASS / TYPE / PASV / Goodbye…）全部丢弃，
            # 关键节点改由下面的回调输出；传输结果从 log() 的 "completed=1" 行里解析。
            # pyftpdlib 2.2.0 签名: log(msg, logfun=logger.info) / logerror(msg)
            _login_user = ""

            def log(self, msg, logfun=None):
                text = str(msg)
                if "completed=1" in text:
                    head, _, tail = text.partition(" completed=1 bytes=")
                    size = tail.split(" ", 1)[0] if tail else "?"
                    verb = {"STOR": "上传完成", "RETR": "下载完成", "APPE": "追加完成"}.get(
                        head.split(" ", 1)[0], "传输完成"
                    )
                    path = head.split(" ", 1)[1] if " " in head else head
                    service._log("%s: %s（%s 字节）" % (verb, path, size))
                    return
                # 文件/目录类命令翻译成中文，其余（握手、编码、被动模式、退出等）不显示
                for cmd, label in (
                    ("DELE", "删除文件"),
                    ("RMD", "删除目录"),
                    ("MKD", "新建目录"),
                    ("RNFR", "重命名"),
                    ("RNTO", "重命名为"),
                    ("CWD", "切换目录"),
                ):
                    if text.startswith(cmd + " "):
                        # pyftpdlib 的消息尾部会带 FTP 状态码（如 "DELE <path> 250"），去掉
                        detail = text[len(cmd) + 1:].rstrip()
                        if detail.rsplit(" ", 1)[-1].isdigit():
                            detail = detail.rsplit(" ", 1)[0]
                        service._log("%s: %s" % (label, detail))
                        return

            def logerror(self, msg):
                service._log("%s [错误] %s" % (_prefix(self), msg))

            def on_login(self, username):
                self._login_user = username or ""
                # 手机端点「测试通信」就是连接 + 登录，走到这里即可确认链路通
                service._log("通信正常: 账号 %s 登录成功（来自 %s）" % (username, self.remote_ip))

            def on_login_failed(self, username, password):
                service._log("登录失败: 账号 %s（来自 %s）" % (username or "(空)", self.remote_ip))

            def on_connect(self):
                service.connections += 1
                service._log("客户端已连接: %s" % self.remote_ip)
                if service._on_conn is not None:
                    try:
                        service._on_conn(service.connections)
                    except Exception:
                        pass

            def on_disconnect(self):
                service.connections = max(0, service.connections - 1)
                service._log("客户端已断开: %s" % self.remote_ip)
                if service._on_conn is not None:
                    try:
                        service._on_conn(service.connections)
                    except Exception:
                        pass

        authorizer = DummyAuthorizer()
        authorizer.add_user(
            self.user, self.password, self.backup_dir, perm=FTP_PERM
        )
        CompanionFTPHandler.authorizer = authorizer
        # 不要设 masquerade_address！pyftpdlib 默认用「客户端连进来的那个本机地址」
        # （dispatchers.py: local_ip = cmd_channel.socket.getsockname()[0]）作为 PASV 地址，
        # 多网卡机器上这才是对的。旧版硬设成 lan_ips[0]（虚拟机网卡常排首位）→ 手机填
        # 真实网卡地址连进来后，PASV 阶段被指向虚拟网卡地址，传输必失败。
        CompanionFTPHandler.masquerade_address = None
        CompanionFTPHandler.passive_ports = PASSIVE_PORTS
        CompanionFTPHandler.banner = "DataBackup Companion FTP server ready."
        # pyftpdlib 默认 300s 控制连接空闲超时：备份大应用（微信 user 等数 GB）上传期间
        # 控制连接长时间无命令，会被服务器主动断开 → 客户端报 "Software caused connection abort"。
        # 禁用空闲超时（0 = 不超时），由客户端超时兜底。
        CompanionFTPHandler.timeout = 0
        return CompanionFTPHandler

    # -- 对外 ---------------------------------------------------------------
    @property
    def is_running(self):
        return self._server is not None

    def start(self, user, password, backup_dir, port):
        """启动服务。返回 (是否成功, 提示文本)；异常一律转成文本，不抛出。"""
        if self.is_running:
            return False, "服务已在运行"
        if not dependency_ok():
            return False, "缺少依赖 pyftpdlib，请先执行  pip install pyftpdlib"
        if not user:
            return False, "用户名不能为空"
        if not password:
            return False, "密码不能为空（可点「随机」生成）"
        if not backup_dir:
            return False, "请先选择备份保存目录"
        if not (isinstance(port, int) and 1 <= port <= 65535):
            return False, "端口需为 1 ~ 65535"
        if not os.path.isdir(backup_dir):
            try:
                os.makedirs(backup_dir, exist_ok=True)
            except Exception as e:
                return False, "目录不存在且无法创建: %s (%s)" % (backup_dir, e)
        if port_in_use(port):
            return False, "端口 %d 已被占用（可能已有 FTP 服务在运行）" % port

        self.user = user
        self.password = password
        self.backup_dir = backup_dir
        self.port = port
        self.lan_ips = list_lan_ips()
        self.connections = 0

        try:
            handler = self._make_handler()
            server = FTPServer(("0.0.0.0", port), handler)
        except Exception as e:
            self._server = None
            return False, "启动失败: %s" % e

        if self._on_log is not None:
            self._silence_library_logger()  # 兜底再压一次（构造过程可能重配过 logger）

        self._server = server
        self._thread = threading.Thread(target=server.serve_forever, daemon=True)
        self._thread.start()
        self._log("服务已启动，监听 0.0.0.0:%d，根目录 %s" % (port, backup_dir))
        return True, "服务已启动"

    def stop(self, wait=True):
        """停止服务。返回是否确实执行了停止。"""
        if not self.is_running:
            return False
        try:
            self._server.close_all()
        except Exception as e:
            self._log("停止服务时出现异常: %s" % e)
        if wait and self._thread is not None:
            try:
                self._thread.join(timeout=5)
            except Exception:
                pass
        self._server = None
        self._thread = None
        self.connections = 0
        self._log("服务已停止")
        return True

    def connection_card(self):
        """手机端填写用的连接信息（列表形式，每行一项）"""
        ips = self.lan_ips or list_lan_ips()
        primary = ips[0]
        others = ips[1:]
        rows = [("地址", "%s（推荐）" % primary)]
        if others:
            rows.append(
                ("备用地址", " 或 ".join(others) + "（多半是虚拟网卡，手机连不上）")
            )
        rows += [
            ("端口", str(self.port)),
            ("用户名", self.user),
            ("密码", self.password),
            ("远程目录", "/"),
            ("传输模式", "被动(PASV)"),
        ]
        return rows

    def connection_card_text(self):
        return "\n".join("%s: %s" % (k, v) for k, v in self.connection_card())


def run_selftest(user, password, port):
    """仅在本次成功创建的独立目录内读写，不能覆盖用户文件。"""
    import ftplib
    import io
    from contextlib import suppress

    folder = ".selftest-" + secrets.token_hex(16)
    pending = folder + "/probe.tmp"
    final = folder + "/probe.txt"
    data = b"DataBackup selftest OK"
    for _ in range(10):
        ftp = ftplib.FTP()
        try:
            ftp.connect("127.0.0.1", port, timeout=5)
            ftp.login(user, password)
            break
        except Exception:
            ftp.close()
            time.sleep(0.5)
    else:
        return False

    try:
        ftp.mkd(folder)
        try:
            ftp.storbinary("STOR " + pending, io.BytesIO(data))
            ftp.rename(pending, final)
            listed = ftp.nlst(folder)
            result = io.BytesIO()
            ftp.retrbinary("RETR " + final, result.write)
            ftp.delete(final)
        except Exception:
            for path in (pending, final):
                with suppress(Exception):
                    ftp.delete(path)
            raise
        finally:
            ftp.rmd(folder)
        return any(n.split("/")[-1] == "probe.txt" for n in listed) and result.getvalue() == data
    except Exception:
        return False
    finally:
        ftp.close()



# ---------------------------------------------------------------------------
# 诊断模式（--diagnose）：
# 一键导出「环境信息 + FTP 状态 + 备份文件清单 + 完整性检查」，与手机端
# 「导出日志」组成双向反馈材料。用户反馈问题时运行一次，把生成的 zip 发来即可。
# ---------------------------------------------------------------------------

def human_size(num):
    """字节数转可读大小"""
    try:
        num = float(num)
    except Exception:
        return "?"
    for unit in ("B", "KiB", "MiB", "GiB", "TiB"):
        if abs(num) < 1024.0 or unit == "TiB":
            return "%.1f %s" % (num, unit)
        num /= 1024.0
    return "%.1f B" % num


# ---------------------------------------------------------------------------
# 日志落盘（对标手机端 LogUtil：日志常驻磁盘 + 滚动保留 + 一键打包）
#   以前日志只留在界面文本框里，进程一退就没了，诊断包里一条日志都没有 ——
#   「手机到底连没连上、被拒了几次」全靠用户口述，定位成本高。
# ---------------------------------------------------------------------------
LOG_DIR_NAME = "DataBackupFTP"
LOG_MAX_FILES = 5  # 滚动保留的日志文件个数
LOG_TAIL_LINES = 300  # 诊断包里最多带多少行

_log_path = None
_log_lock = threading.Lock()


def log_dir():
    """日志目录：固定在临时目录下，**绝不写进用户的备份目录**（避免污染备份数据）"""
    return os.path.join(tempfile.gettempdir(), LOG_DIR_NAME, "logs")


def _open_log():
    global _log_path
    os.makedirs(log_dir(), exist_ok=True)
    _log_path = os.path.join(
        log_dir(), "log_%s.txt" % datetime.datetime.now().strftime("%Y%m%d_%H%M%S")
    )


def _prune_logs():
    """只保留最近 LOG_MAX_FILES 个日志文件"""
    try:
        names = sorted(
            n for n in os.listdir(log_dir()) if n.startswith("log_") and n.endswith(".txt")
        )
        for name in names[:-LOG_MAX_FILES]:
            try:
                os.remove(os.path.join(log_dir(), name))
            except OSError:
                pass
    except Exception:
        pass


def log_to_file(text, tag=""):
    """追加一行日志（带时间戳）。日志出错绝不能影响主流程，一律静默。"""
    global _log_path
    if not text:
        return
    try:
        with _log_lock:
            if _log_path is None:
                _open_log()
                _prune_logs()
            line = "[%s]%s %s\n" % (
                datetime.datetime.now().strftime("%H:%M:%S"),
                (" %s" % tag if tag else ""),
                str(text).rstrip(),
            )
            with open(_log_path, "a", encoding="utf-8", errors="replace") as f:
                f.write(line)
    except Exception:
        pass


def recent_log_text(max_lines=LOG_TAIL_LINES):
    """诊断包用：返回最近一个日志文件的末尾若干行（含来源说明）"""
    try:
        d = log_dir()
        names = sorted(n for n in os.listdir(d) if n.startswith("log_") and n.endswith(".txt"))
        if not names:
            return ""
        path = os.path.join(d, names[-1])
        with open(path, encoding="utf-8", errors="replace") as f:
            lines = f.read().splitlines()
        tail = lines[-max_lines:]
        header = [
            "# 日志目录: %s" % d,
            "# 文件: %s" % names[-1],
            "# 共 %d 行，以下为后 %d 行%s" % (len(lines), len(tail), "（已截断）" if len(lines) > max_lines else ""),
            "",
        ]
        return "\n".join(header + tail)
    except Exception:
        return ""


def is_admin():
    """当前进程是否管理员（非管理员时防火墙相关探测可能静默失败）"""
    if os.name != "nt":
        return None
    try:
        import ctypes

        return bool(ctypes.windll.shell32.IsUserAnAdmin())
    except Exception:
        return None


def running_mode():
    """运行方式：打包 exe / 源码，供诊断判断"""
    return "exe（PyInstaller 打包）" if getattr(sys, "frozen", False) else "源码/脚本"


def probe_port_banner(port, host="127.0.0.1", timeout=2.0):
    """连上端口读一行问候语 —— 用来判断「占着端口的是不是本工具」。

    只读不登录，避免往日志里塞测试用的登录记录。连不上/无响应返回空串。
    """
    try:
        s = socket.create_connection((host, port), timeout=timeout)
        s.settimeout(timeout)
        try:
            data = s.recv(256)
        finally:
            s.close()
        if not data:
            return ""
        return data.decode("utf-8", errors="replace").strip().splitlines()[0]
    except Exception:
        return ""


def _decode_console(raw):
    """按控制台编码解码系统命令的字节输出。

    中文 Windows 上 `netsh` 输出的是 **GBK** 字节；若按 UTF-8 解会得到一片乱码，
    导致按英文字段名（Enabled/Program）匹配全部失效 —— 2026-09-17 实测踩到。
    另外字段名与取值本身也会本地化（`已启用: 是` / `操作: 阻止`），所以统一用
    「英文 or 中文」两套标签来识别。
    """
    best = ""
    for enc in ("utf-8", "gbk", "cp936"):
        try:
            text = raw.decode(enc)
        except (UnicodeDecodeError, LookupError):
            continue
        if any(k in text for k in ("Rule Name", "规则名称", "Enabled", "已启用", "程序")):
            return text
        if not best:
            best = text
    return best or raw.decode("utf-8", errors="replace")


def _run_console(args, timeout=25):
    """跑系统命令并返回解码后的文本（失败返回空串）"""
    try:
        raw = subprocess.run(args, capture_output=True, timeout=timeout).stdout
    except Exception:
        return ""
    return _decode_console(raw or b"")


# netsh 字段标签（英文 / 中文两套）
_NETSH_LABELS = {
    "name": r"(?:Rule Name|规则名称)",
    "enabled": r"(?:Enabled|已启用)",
    "action": r"(?:Action|操作)",
    "program": r"(?:Program|程序)",
    "profiles": r"(?:Profiles|配置文件)",
}
_YES_WORDS = ("yes", "true", "是")


def _netsh_field(text, key):
    m = re.search(r"%s\s*:\s*(.*)" % _NETSH_LABELS[key], text)
    return m.group(1).strip() if m else ""


def firewall_rules(port):
    passive = "%d-%d" % (PASSIVE_MIN, PASSIVE_MIN + PASSIVE_COUNT - 1)
    # BAT 使用 pythonw，EXE 则指向自身，不能复用其它程序的规则。
    tag = hashlib.sha256(os.fsencode(sys.executable)).hexdigest()[:12]
    return [("DataBackup FTP %d %s" % (port, tag), str(port)),
            ("DataBackup FTP Passive %s %s" % (passive, tag), passive)]


def configure_firewall(port):
    """仅在 Windows GUI 成功启动监听后调用，保留已有规则。"""
    if os.name != "nt":
        return []
    messages = []
    for name, ports in firewall_rules(port):
        exists, enabled = firewall_rule_state(name)
        if exists and enabled:
            continue
        hint = "[防火墙] 请检查专用网络入站 TCP " + ports
        if exists or not is_admin():
            messages.append(hint + ("（已有规则未确认启用）" if exists else "（无管理员权限）"))
            continue
        try:
            subprocess.run(
                ["netsh", "advfirewall", "firewall", "add", "rule", "name=" + name,
                 "dir=in", "action=allow", "protocol=TCP", "localport=" + ports,
                 "profile=private", "remoteip=localsubnet", "program=" + sys.executable],
                capture_output=True, timeout=15, check=True,
            )
            messages.append("[防火墙] 已新增专用网络本地子网规则 TCP " + ports)
        except (OSError, subprocess.SubprocessError) as exc:
            messages.append(hint + "（添加失败：%s）" % exc)
    return messages


def firewall_rule_state(name):
    """查某条入站规则：(是否存在, 是否启用)。查不到返回 (False, None)"""
    text = _run_console(
        ["netsh", "advfirewall", "firewall", "show", "rule", "name=%s" % name], timeout=15
    )
    if not text.strip():
        return (False, None)
    if not _netsh_field(text, "name"):
        # 没有「规则名称」字段 = 规则不存在（各语言的提示语不同，不靠提示语判断）
        return (False, None)
    enabled = _netsh_field(text, "enabled").lower()
    return (True, (enabled in _YES_WORDS) if enabled else None)


def blocked_programs(keywords=("python",)):
    """扫入站规则里「针对某程序的 Block 规则」。

    踩过的坑：Windows 防火墙里若存在 `python.exe` 的 Block 规则，用 python.exe 起的服务
    **收不到任何连接**（netstat 看不到、服务端无日志），而 bat/GUI 走 pythonw.exe 不受影响。
    ★ 必须带 verbose，否则 netsh 不输出「程序」字段（2026-09-17 实测）。
    返回给人读的字符串列表。
    """
    text = _run_console(
        ["netsh", "advfirewall", "firewall", "show", "rule", "name=all", "dir=in", "verbose"],
        timeout=30,
    )
    if not text:
        return []

    hits = []
    cur = []

    def flush(block):
        if not block:
            return
        body = "\n".join(block)
        action = _netsh_field(body, "action").lower()
        if action not in ("block", "阻止"):
            return
        program = _netsh_field(body, "program")
        if not program or not any(k.lower() in program.lower() for k in keywords):
            return
        hits.append(
            "%s | 程序 %s | 配置文件 %s"
            % (
                _netsh_field(body, "name") or "?",
                program,
                _netsh_field(body, "profiles") or "?",
            )
        )

    for line in text.splitlines():
        if re.match(r"^\s*%s\s*:" % _NETSH_LABELS["name"], line) and cur:
            flush(cur)
            cur = [line]
        else:
            cur.append(line)
    flush(cur)
    return hits


def network_details():
    """网卡明细（地址/掩码/网关/是否虚拟网卡）。用 CIM 查询，失败返回空列表。"""
    ps = (
        "Get-CimInstance Win32_NetworkAdapterConfiguration -Filter \"IPEnabled=True\" | "
        "ForEach-Object { '{0}|{1}|{2}|{3}' -f $_.Description, ($_.IPAddress -join ','), "
        "($_.IPSubnet -join ','), (($_.DefaultIPGateway | ForEach-Object { $_ }) -join ',') }"
    )
    try:
        text = subprocess.run(
            ["powershell", "-NoProfile", "-Command", ps],
            capture_output=True, text=True, timeout=20, errors="replace",
        ).stdout
    except Exception:
        return []

    out = []
    for line in text.splitlines():
        parts = [p.strip() for p in line.split("|")]
        if len(parts) < 4:
            continue
        desc, ips, masks, gws = parts[0], parts[1], parts[2], parts[3]
        lowered = desc.lower()
        virtual = any(
            k in lowered
            for k in ("vmware", "virtualbox", "tap-", "hyper-v", "wintun", "tun", "radmin", "vpn", "clash")
        )
        for ip in [x for x in ips.split(",") if x and ":" not in x]:
            out.append(
                {
                    "desc": desc,
                    "ip": ip,
                    "mask": (masks.split(",")[0] if masks else ""),
                    "gateway": (gws.split(",")[0] if gws else ""),
                    "virtual": virtual,
                }
            )
    return out


def dir_writable(path):
    """备份目录可写测试（写临时文件再删），返回 (是否可写, 说明)"""
    try:
        os.makedirs(path, exist_ok=True)
        with tempfile.NamedTemporaryFile(dir=path) as probe:
            probe.write(b"x")
        return (True, "可写")
    except Exception as e:
        return (False, str(e))


def passive_ports_occupied(sample=5):
    """被动端口段抽查：返回被占用的端口列表（传文件失败的常见原因之一）"""
    if PASSIVE_COUNT <= 0:
        return []
    step = max(1, PASSIVE_COUNT // sample)
    ports = [PASSIVE_MIN + i * step for i in range(sample) if PASSIVE_MIN + i * step < PASSIVE_MIN + PASSIVE_COUNT]
    busy = []
    for p in ports:
        try:
            if port_in_use(p):
                busy.append(p)
        except Exception:
            pass
    return busy


def collect_environment(backup_dir, port, service_running=False, password="", extra=None):
    """环境信息文本"""
    lines = []
    lines.append("DataBackup Companion 诊断报告")
    lines.append("生成时间: %s" % datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S"))
    lines.append("=" * 56)
    lines.append("[环境]")
    lines.append("系统: %s" % platform.platform())
    lines.append("Python: %s" % sys.version.replace("\n", " "))
    lines.append("主机名: %s" % socket.gethostname())
    lines.append("局域网 IP: %s" % (" 或 ".join(list_lan_ips())))
    # 网卡明细：掩码/网关/是否虚拟网卡 —— 用户常常不知道该填哪个地址
    for nic in network_details():
        lines.append(
            "  网卡: %s/%s 网关 %s [%s]  %s"
            % (
                nic["ip"], nic["mask"] or "?", nic["gateway"] or "无",
                "虚拟网卡·不要填" if nic["virtual"] else "真实网卡·手机填这个",
                nic["desc"],
            )
        )
    lines.append("备份目录: %s" % backup_dir)
    writable, why = dir_writable(backup_dir)
    lines.append("备份目录可写: %s" % ("是" if writable else "否（%s）" % why))
    try:
        usage = shutil.disk_usage(os.path.abspath(backup_dir) if os.path.exists(backup_dir) else ".")
        lines.append("磁盘空间: 总 %s / 剩余 %s" % (human_size(usage.total), human_size(usage.free)))
    except Exception as e:
        lines.append("磁盘空间: 读取失败 (%s)" % e)
    lines.append("端口 %d: %s" % (port, describe_port(port, service_running)))
    banner = probe_port_banner(port)
    if banner:
        lines.append("端口 %d 的 FTP 问候语: %s" % (port, banner))
        lines.append(
            "是否本工具的服务: %s"
            % ("是" if "DataBackup Companion" in banner else "否（问候语不匹配，占端口的是其它 FTP 软件）")
        )
    elif port_in_use(port):
        lines.append("端口 %d 的 FTP 问候语: 连上了但没吐数据 —— 多半不是 FTP 服务（或不是本工具）" % port)
    lines.append("被动端口段: %d ~ %d" % (PASSIVE_MIN, PASSIVE_MIN + PASSIVE_COUNT - 1))
    busy = passive_ports_occupied()
    lines.append("被动端口抽查: %s" % ("被占用 %s" % busy if busy else "抽查端口均空闲"))
    # 本工具自身信息
    lines.append("工具版本: %s（构建 tag %s）" % (COMPANION_VERSION, app_build_tag()))
    lines.append("运行方式: %s" % running_mode())
    admin = is_admin()
    lines.append("管理员权限: %s" % ("是" if admin else ("否" if admin is False else "未知")))
    # 防火墙当前配置文件状态（可能需管理员，失败则记录）
    profile_text = _run_console(["netsh", "advfirewall", "show", "currentprofile"], timeout=15)
    lines.append(
        "防火墙(当前配置): %s" % (" ".join(profile_text.split()) if profile_text.strip() else "无输出")
    )
    # 我们自己的两条规则是否真的生效
    for name, _ in firewall_rules(port):
        exists, enabled = firewall_rule_state(name)
        lines.append(
            "防火墙规则[%s]: %s" % (name, "缺失" if not exists else ("已启用" if enabled else "存在但未启用"))
        )
    # 程序级 Block 规则（用 python.exe 起服务会被它拦，且表现是「毫无反应」）
    blocked = blocked_programs()
    if blocked:
        lines.append("!! 检测到程序级阻止规则（用它起服务会收不到任何连接，建议用 bat/exe 的 pythonw 启动）：")
        for b in blocked:
            lines.append("   %s" % b)
    return "\n".join(lines) + "\n"


def collect_ftp_status(user, port, password="", service_running=False, backup_dir="", theme=""):
    """FTP 服务状态文本（密码永不输出，只记是否为空与长度）"""
    lines = []
    lines.append("[FTP 服务]")
    lines.append("用户名: %s" % (user or DEFAULT_USER))
    lines.append("密码: %s" % ("未设置（空）" if not password else "已设置，长度 %d（不输出内容）" % len(password)))
    lines.append("监听端口: %d" % port)
    lines.append("端口状态: %s" % ("已被占用" if port_in_use(port) else "空闲"))
    lines.append("服务状态: %s" % ("运行中" if service_running else "未运行（诊断模式不会启动服务）"))
    lines.append("备份目录: %s" % (backup_dir or ""))
    if theme:
        lines.append("界面主题: %s" % theme)
    lines.append("自检: 诊断模式未启动服务，跳过（正常启动时会自动自检）")
    return "\n".join(lines) + "\n"


def walk_entries(root):
    """遍历目录，返回 (相对路径, 是否目录, 大小) 列表，按路径排序。
    跳过历史诊断包（DataBackup_diagnose_*.zip），避免诊断包互相包含。"""
    entries = []
    if not os.path.isdir(root):
        return entries
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames.sort()
        rel = os.path.relpath(dirpath, root)
        for d in sorted(dirnames):
            entries.append((os.path.join(rel, d) if rel != "." else d, True, 0))
        for f in sorted(filenames):
            if f.startswith("DataBackup_diagnose_") and f.endswith(".zip"):
                continue
            full = os.path.join(dirpath, f)
            try:
                size = os.path.getsize(full)
            except OSError:
                size = -1
            entries.append((os.path.join(rel, f) if rel != "." else f, False, size))
    return entries


def group_stats(entries):
    """按顶级目录分组统计：返回 {group: (count_files, total_size)}"""
    stats = {}
    for rel, is_dir, size in entries:
        if is_dir:
            continue
        group = rel.split(os.sep)[0] if os.sep in rel else "(根目录)"
        cnt, total = stats.get(group, (0, 0))
        stats[group] = (cnt + 1, total + max(size, 0))
    return stats


def collect_file_inventory(backup_dir):
    """文件清单 + 分组统计 + 0 字节文件"""
    entries = walk_entries(backup_dir)
    lines = []
    lines.append("[备份文件清单]")
    stats = group_stats(entries)
    for group in sorted(stats):
        cnt, total = stats[group]
        lines.append("%s/: %d 个文件, 共 %s" % (group, cnt, human_size(total)))
    lines.append("")
    lines.append("[目录树]")
    for rel, is_dir, size in entries:
        if is_dir:
            lines.append("  [目录] %s" % rel)
        else:
            lines.append("  %s  (%s)" % (rel, human_size(size)))
    zero_files = [rel for rel, is_dir, size in entries if not is_dir and size == 0]
    lines.append("")
    lines.append("[0 字节文件]")
    if zero_files:
        for f in zero_files:
            lines.append("  %s" % f)
    else:
        lines.append("  无")
    return "\n".join(lines) + "\n"


def is_valid_json(path):
    try:
        # utf-8-sig 兼容带 BOM 的 json（部分工具写入会带 BOM）
        with open(path, "r", encoding="utf-8-sig") as fh:
            json.load(fh)
        return True
    except Exception:
        return False


def consecutive_parts(names):
    for index, name in enumerate(names):
        x, y, z = (ord(c) - ord("a") for c in name[-3:])
        if (x * 26 + y) * 26 + z != index:
            return False
    return True


def check_archives(directory, files):
    """每组分卷对应整档的一份 md5，按分卷名顺序流式校验。"""
    issues = []
    archives = {}
    for name in sorted(files):
        match = re.fullmatch(r"(.+\.(?:tar|zst))(?:\.part\.([a-z]{3}))?", name)
        if match:
            archives.setdefault(match[1], []).append(name)
    if not archives:
        issues.append("未找到归档")
    for name in files:
        if name.endswith(".md5") and name[:-4] not in archives:
            issues.append("md5 无对应归档: " + name)
    for base, names in archives.items():
        if base in names and len(names) > 1:
            issues.append("整档与分卷并存: " + base)
            continue
        if base not in names and not consecutive_parts(names):
            issues.append("分卷起始错误或不连续: " + base)
            continue
        if base + ".md5" not in files:
            issues.append("归档缺 md5: " + base)
            continue
        try:
            with open(os.path.join(directory, base + ".md5"), encoding="utf-8") as f:
                fields = f.read(4096).split()
            if not fields or not re.fullmatch("[A-Fa-f0-9]{32}", fields[0]):
                issues.append("md5 格式错误: " + base)
                continue
            digest = hashlib.md5()
            for name in names:
                with open(os.path.join(directory, name), "rb") as f:
                    for chunk in iter(lambda: f.read(1024 * 1024), b""):
                        digest.update(chunk)
            if digest.hexdigest() != fields[0].lower():
                issues.append("md5 不匹配: " + base)
        except (OSError, ValueError) as exc:
            issues.append("无法校验 %s: %s" % (base, exc))
    return len(archives), issues


def collect_integrity(backup_dir):
    """深度完整性检查：config json 合法性 + .md5 与归档配对 + 迁移包清单。
    返回 (文本, 异常列表)"""
    lines = []
    anomalies = []
    lines.append("[完整性检查]")

    apps_root = os.path.join(backup_dir, "apps")
    if os.path.isdir(apps_root):
        app_dirs = sorted(
            d for d in os.listdir(apps_root)
            if os.path.isdir(os.path.join(apps_root, d))
        )
        lines.append("应用备份（apps/）: %d 个应用" % len(app_dirs))
        for app in app_dirs:
            app_path = os.path.join(apps_root, app)
            version_dirs = sorted(
                d for d in os.listdir(app_path)
                if os.path.isdir(os.path.join(app_path, d))
            )
            for ver in version_dirs:
                ver_path = os.path.join(app_path, ver)
                files = [f for f in os.listdir(ver_path) if os.path.isfile(os.path.join(ver_path, f))]
                config_ok = os.path.exists(os.path.join(ver_path, "package_restore_config.json"))
                count, issues = check_archives(ver_path, files)
                zero = [f for f in files if os.path.getsize(os.path.join(ver_path, f)) == 0]
                if not config_ok:
                    issues.append("config 缺失")
                if zero:
                    issues.append("0 字节: %s" % ",".join(zero))
                cfg_path = os.path.join(ver_path, "package_restore_config.json")
                if config_ok and not is_valid_json(cfg_path):
                    issues.append("config 不是合法 JSON")
                if issues:
                    lines.append("  x %s/%s: %s" % (app, ver, "; ".join(issues)))
                    anomalies.append("%s/%s: %s" % (app, ver, "; ".join(issues)))
                else:
                    lines.append("  - %s/%s: %d 归档, md5 校验 OK" % (app, ver, count))
    else:
        lines.append("应用备份（apps/）: 目录不存在（可能从未备份应用）")

    migration_dir = os.path.join(backup_dir, "migration")
    lines.append("")
    lines.append("[云端迁移包（migration/）]")
    if os.path.isdir(migration_dir):
        pkgs = sorted(
            f for f in os.listdir(migration_dir)
            if os.path.isfile(os.path.join(migration_dir, f))
        )
        if pkgs:
            for f in pkgs:
                size = os.path.getsize(os.path.join(migration_dir, f))
                lines.append("  %s  (%s)" % (f, human_size(size)))
        else:
            lines.append("  目录为空")
    else:
        lines.append("  目录不存在（尚未导出过云端迁移包）")

    lines.append("")
    lines.append("[异常汇总]")
    if anomalies:
        for a in anomalies:
            lines.append("  x %s" % a)
    else:
        lines.append("  无")

    return "\n".join(lines) + "\n", anomalies


def collect_summary_json(backup_dir, anomalies, port):
    """机器可读汇总（便于程序解析/快速核对）"""
    entries = walk_entries(backup_dir)
    stats = group_stats(entries)
    return {
        "generated_at": datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S"),
        "platform": platform.platform(),
        "backup_dir": backup_dir,
        "lan_ips": list_lan_ips(),
        "port": port,
        "port_in_use": port_in_use(port),
        "groups": {k: {"files": v[0], "total_bytes": v[1]} for k, v in stats.items()},
        "anomalies": anomalies,
    }


DIAGNOSE_README = """DataBackup Companion 诊断包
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


def create_diagnose_zip(user, backup_dir, port, service_running=False, password="", theme=""):
    """生成诊断 zip，返回 (zip 路径, 异常条数)；失败抛异常由调用方处理。
    注意：诊断包不再打印任何东西——GUI 与控制台各自决定怎么展示。
    service_running 由调用方告知（GUI 知道自己的服务状态），用于区分「端口是本工具占的」
    还是「被别的软件占了」。"""
    backup_dir = backup_dir or default_backup_dir()
    os.makedirs(backup_dir, exist_ok=True)

    env_text = collect_environment(backup_dir, port, service_running)
    ftp_text = collect_ftp_status(user, port, password, service_running, backup_dir, theme)
    inv_text = collect_file_inventory(backup_dir)
    integrity_text, anomalies = collect_integrity(backup_dir)
    summary = collect_summary_json(backup_dir, anomalies, port)
    summary["port_owner"] = port_owner(port) if port_in_use(port) else ""
    summary["service_running"] = bool(service_running)
    summary["version"] = COMPANION_VERSION
    summary["build_tag"] = app_build_tag()
    summary["running_mode"] = running_mode()
    summary["admin"] = is_admin()
    summary["port_banner"] = probe_port_banner(port)
    summary["nics"] = network_details()

    ts = datetime.datetime.now().strftime("%Y%m%d_%H%M%S")
    zip_path = os.path.join(backup_dir, "DataBackup_diagnose_%s.zip" % ts)

    with zipfile.ZipFile(zip_path, "w", zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("README.txt", DIAGNOSE_README, compress_type=zipfile.ZIP_DEFLATED)
        zf.writestr("environment.txt", env_text, compress_type=zipfile.ZIP_DEFLATED)
        zf.writestr("ftp_status.txt", ftp_text, compress_type=zipfile.ZIP_DEFLATED)
        zf.writestr("file_inventory.txt", inv_text, compress_type=zipfile.ZIP_DEFLATED)
        zf.writestr("integrity_check.txt", integrity_text, compress_type=zipfile.ZIP_DEFLATED)
        # 会话日志：判断「手机连没连上 / 登录被拒几次」的关键材料
        log_text = recent_log_text()
        zf.writestr(
            "session_logs.txt",
            log_text or "（未采集到日志：本机尚未运行过服务，或日志目录不可写）",
            compress_type=zipfile.ZIP_DEFLATED,
        )
        zf.writestr(
            "diagnose.json",
            json.dumps(summary, ensure_ascii=False, indent=2),
            compress_type=zipfile.ZIP_DEFLATED,
        )
    return zip_path, anomalies
