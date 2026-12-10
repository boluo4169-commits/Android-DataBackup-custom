# -*- coding: utf-8 -*-
"""Guard the companion's English catalog.

Fails (exit 1) when:
  * a literal ``tr("...")`` call has no entry in i18n._EN (would fall back to
    Chinese in the English UI), or
  * a Chinese string literal is neither passed to ``tr()`` nor explicitly
    allow-listed as internal (parser/label/docstring data).

Run: python companion/ftp-server/tools/check_i18n.py
"""
import ast
import io
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
SRC_DIR = os.path.join(os.path.dirname(HERE), "src")
sys.path.insert(0, SRC_DIR)

import i18n  # noqa: E402

FILES = ("ftp_core.py", "DataBackupFTPServer.py")

# Chinese literals that are data, not UI text.
ALLOW = {
    # netsh parsing: localized field labels and values from the OS
    r"(?:Rule Name|规则名称)",
    r"(?:Enabled|已启用)",
    r"(?:Action|操作)",
    r"(?:Program|程序)",
    r"(?:Profiles|配置文件)",
    "规则名称",
    "已启用",
    "操作",
    "程序",
    "配置文件",
    "阻止",
    "是",
    # resolved through tr() at call time (constant kept outside the call)
    "DataBackup Companion — FTP 数据服务器 %s",
}


def docstring_ids(tree):
    ids = set()
    for node in ast.walk(tree):
        if isinstance(node, (ast.Module, ast.ClassDef, ast.FunctionDef, ast.AsyncFunctionDef)):
            if node.body and isinstance(node.body[0], ast.Expr):
                value = node.body[0].value
                if isinstance(value, ast.Constant) and isinstance(value.value, str):
                    ids.add(id(value))
    return ids


def main():
    missing = []
    unwrapped = []
    for name in FILES:
        path = os.path.join(SRC_DIR, name)
        tree = ast.parse(io.open(path, encoding="utf-8").read())
        docs = docstring_ids(tree)
        keys = set()
        for node in ast.walk(tree):
            if (
                isinstance(node, ast.Call)
                and isinstance(node.func, ast.Name)
                and node.func.id == "tr"
            ):
                for arg in node.args:
                    if isinstance(arg, ast.Constant) and isinstance(arg.value, str):
                        keys.add(arg.value)
        for key in sorted(keys):
            if key not in i18n._EN:
                missing.append("%s: tr(%r)" % (name, key))
        for node in ast.walk(tree):
            if not isinstance(node, ast.Constant) or not isinstance(node.value, str):
                continue
            text = node.value
            if id(node) in docs or node.value in keys or node.value in ALLOW:
                continue
            if any("\u4e00" <= ch <= "\u9fff" for ch in text):
                unwrapped.append("%s:%d: %r" % (name, getattr(node, "lineno", 0), text))

    for label, items in (("missing English translation", missing), ("Chinese literal not wrapped in tr()", unwrapped)):
        if items:
            print("[%s] %d" % (label, len(items)))
            for item in items:
                print("  " + item)
    if missing or unwrapped:
        return 1
    print("[OK] every literal tr() key has an English translation (%d keys)" % len(i18n._EN))
    return 0


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    sys.exit(main())
