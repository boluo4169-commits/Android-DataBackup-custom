import hashlib
import sys
import tempfile
import threading
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "src"))
import DataBackupFTPServer as gui
import ftp_core as core


class CompanionTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)

    def test_write_probe_preserves_existing_file(self):
        old = self.root / "__write_test__"
        old.write_bytes(b"keep")
        self.assertTrue(core.dir_writable(self.root)[0])
        self.assertEqual(old.read_bytes(), b"keep")
        self.assertEqual(list(self.root.iterdir()), [old])

    @unittest.skipUnless(core.dependency_ok(), "requires pyftpdlib")
    def test_loopback_and_mkdir_collision(self):
        old = self.root / "__selftest__.txt"
        old.write_bytes(b"keep")
        service = core.FtpService(on_log=lambda _: None)
        service.user, service.password, service.backup_dir = "test", "test", str(self.root)
        server = core.FTPServer(("127.0.0.1", 0), service._make_handler())
        port = server.socket.getsockname()[1]
        stop = threading.Event()

        def serve():
            while not stop.is_set():
                server.serve_forever(timeout=0.05, blocking=False)

        worker = threading.Thread(target=serve, daemon=True)
        worker.start()
        try:
            self.assertTrue(core.run_selftest("test", "test", port))
            self.assertEqual(old.read_bytes(), b"keep")
            self.assertEqual(list(self.root.iterdir()), [old])
            collision = self.root / ".selftest-fixed"
            collision.mkdir()
            probe = collision / "probe.tmp"
            probe.write_bytes(b"existing")
            with mock.patch.object(core.secrets, "token_hex", return_value="fixed"):
                self.assertFalse(core.run_selftest("test", "test", port))
            self.assertEqual(probe.read_bytes(), b"existing")
        finally:
            stop.set()
            worker.join()
            server.close_all()

    def test_integrity(self):
        version = self.root / "apps/example/v1"
        version.mkdir(parents=True)
        (version / "package_restore_config.json").write_text("{}")

        def report():
            return str(core.collect_integrity(self.root)[1])

        self.assertIn("未找到归档", report())
        part = version / "user.tar.part.aab"
        part.write_bytes(b"b")
        self.assertIn("不连续", report())
        (version / "user.tar.part.aaa").write_bytes(b"a")
        self.assertIn("缺 md5", report())
        checksum = version / "user.tar.md5"
        checksum.write_text(hashlib.md5(b"ab").hexdigest())
        self.assertEqual(report(), "[]")
        part.rename(version / "user.tar.part.aac")
        self.assertIn("不连续", report())
        (version / "user.tar.part.aac").unlink()
        self.assertIn("不匹配", report())
        whole = version / "user.tar"
        whole.write_bytes(b"ab")
        self.assertIn("并存", report())
        (version / "user.tar.part.aaa").unlink()
        self.assertEqual(report(), "[]")
        checksum.write_text("invalid")
        self.assertIn("格式错误", report())

    def test_status_survives_connection_updates(self):
        for count in (0, 1, 3):
            self.assertIn("自检中", gui.service_status(True, None, count)[0])
            self.assertIn("自检失败", gui.service_status(True, False, count)[0])
            self.assertEqual(gui.service_status(True, True, count)[1], "ok")
            self.assertEqual(gui.service_status(False, True, count)[0], "未启动")

    def test_diagnose_paths(self):
        path = "D:/My Backup"
        for args in (["--backup-dir", path], ["--backup-dir=" + path], [path]):
            with mock.patch.object(sys, "argv", ["ftp", "--diagnose"] + args), \
                    mock.patch.object(gui, "attach_parent_console"), \
                    mock.patch.object(gui, "headless_diagnose", return_value=0) as run:
                with self.assertRaises(SystemExit) as exit_info:
                    gui.main()
                self.assertEqual(exit_info.exception.code, 0)
                run.assert_called_once_with(path, core.DEFAULT_PORT)

    @mock.patch.object(core.os, "name", "nt")
    @mock.patch.object(core, "PASSIVE_MIN", 51000)
    @mock.patch.object(core, "is_admin", return_value=True)
    @mock.patch.object(core, "firewall_rule_state", return_value=(False, None))
    @mock.patch.object(core.subprocess, "run")
    def test_firewall(self, run, state, admin):
        core.configure_firewall(3321)
        self.assertEqual(run.call_count, 2)
        for call, ports in zip(run.call_args_list, ["3321", "51000-51100"]):
            for arg in ("localport=" + ports, "profile=private", "remoteip=localsubnet",
                        "program=" + sys.executable):
                self.assertIn(arg, call.args[0])
        run.reset_mock()
        state.return_value = (True, False)
        self.assertTrue(core.configure_firewall(3321))
        state.return_value = (False, None)
        admin.return_value = False
        self.assertTrue(core.configure_firewall(3321))
        run.assert_not_called()
