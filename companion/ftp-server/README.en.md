# DataBackup Companion — FTP Data Server

**English** | [简体中文](README.md)

A one-click FTP backup server for Windows, designed for the **Cloud backup (FTP)** feature of [DataBackup (custom build)](https://github.com/boluo4169-commits/Android-DataBackup-custom). It turns your PC into a wireless relay between the phone and the backup drive:

- Backups go straight to the PC's disk, so they use no phone storage
- Wi-Fi 6/7 transfers (120 MB/s+) are much faster than USB 2.0 (40 MB/s)
- Great for full-device backups before flashing, or for moving to a new phone

> Original idea and first script by Coolapk **@喵脆角12448** ([original post](https://www.coolapk.com/feed/73346386)); refactored and maintained with permission by Coolapk @骏冲冲. MIT licensed.

## Requirements

- **OS**: Windows 10 / 11 (64-bit)
- **Privileges**: **Administrator rights** are required. The `.bat` version requests elevation automatically; for the exe, right-click → **Run as administrator**, otherwise the port may not open correctly.
- **Python**: only needed for the `.bat` version (it detects/installs `pyftpdlib` automatically). The exe bundles the Python runtime — **nothing to install**.
- **Network**: the PC and phone must be on the **same LAN** (same Wi-Fi/router). FTP is unencrypted; never expose it to the internet.
- **Antivirus**: if `python.exe` is blocked or the self-test fails, allow this program (it only listens on the local LAN, port 2121).

## Quick start

**Option 1 (recommended, zero dependencies)**: download `DataBackupFTPServer.exe` from [Releases](https://github.com/boluo4169-commits/Android-DataBackup-custom/releases) and double-click it — no Python installation needed.

**Option 2 (auditable)**: download `DataBackupFTPServer.bat` from this folder (it installs the Python runtime automatically when needed).

Both versions open the same **GUI**, and the workflow is identical:

1. The `.bat` version requests administrator rights automatically (needed for firewall rules); for the exe, right-click → **Run as administrator**, then the main window opens.
2. Fill in **username / password / backup folder / port** — click **Random** for a password, **Browse** to pick a folder. The values are remembered and restored next time.
3. Click **Start**. The server starts and runs a local loopback self-test; on success the header shows **● Server running**.
4. The **connection card** lists everything the phone needs; click **Copy all** and paste it wherever you like.
5. On the phone: DataBackup → Cloud backup → FTP, and enter the details from the card.
6. When done, click **Stop** or close the window (closing stops the server first).

The **Use dark theme / Use light theme** button at the bottom switches themes instantly (zero-dependency, choice remembered).

Configuration is stored in `%USERPROFILE%\.databackup_ftp_config.json` (plain text; trusted-LAN use only).

Command-line values **prefill** the GUI (nothing is installed silently): `DataBackupFTPServer.exe <username> <password> <backup_folder>`.

### Language

The UI follows the Windows display language: English on non-Chinese systems, Chinese on Chinese systems. Override it when needed:

```bat
DataBackupFTPServer.exe --lang=en
DataBackupFTPServer.exe --lang=zh
```

or set the `DATABACKUP_LANG=en|zh` environment variable. An explicit choice is saved in the config file; without one, the UI keeps following the system language.

## Phone-side settings

| Window card | App field |
|-------------|-----------|
| Address | Host, usually `192.168.x.x` |
| Port | `2121` |
| Username / Password | Same values |
| Remote folder | `/` |

Keep the transfer mode on **Passive (PASV)**; the phone must be on the same Wi-Fi as the PC.

## Troubleshooting

| Symptom | Fix |
|---------|-----|
| Phone cannot connect | Make sure both devices are on the same LAN; turn off the "Public network" firewall profile on Windows or switch it to "Private"; click **Refresh address** and try each listed IP |
| "Port in use" on start | Close other FTP servers, or change the port in the UI (e.g. 2122) and update the phone accordingly |
| Self-test failed | Check the firewall allow rules; make sure antivirus is not blocking `python.exe` / this program |
| Transfer stops | Disable PC sleep (Control Panel → Power Options) |

## Diagnostic export (for bug reports)

If you hit "cannot connect / backup missing / files look wrong", **don't just send a screenshot** — export a diagnostic package:

- **In the GUI**: click **Create diagnostic package**
- **Command line**: `DataBackupFTPServer.exe --diagnose`

The package `DataBackup_diagnose_<time>.zip` is written to the **backup folder** and contains:

- `environment.txt`: OS / Python version / LAN IPs / firewall state / port owner / disk space
- `ftp_status.txt`: FTP configuration (passwords are never written)
- `file_inventory.txt`: complete file inventory, grouped into apps/files/migration
- `integrity_check.txt`: config JSON validity, archive ↔ `.md5` pairing, zero-byte files, cloud migration packages
- `diagnose.json`: machine-readable summary (including anomalies)

If the backup folder is not in the default location: `DataBackupFTPServer.exe --diagnose --backup-dir <path>`.

Please send it **together with DataBackup's "Settings → Advanced → Export log"** for a complete report.

## Maintainer notes

- Service core: `src/ftp_core.py` (no UI dependencies: credentials, start/stop, self-test, diagnostics, update check). GUI entry point: `src/DataBackupFTPServer.py`. **Change the logic in `ftp_core.py`; both entry points use it.**
- Translations: `src/i18n.py` (zero dependencies, Chinese source strings as keys, English catalog). Add new UI text through `tr("…")` and run `python tools/check_i18n.py` to catch gaps.
- `DataBackupFTPServer.bat` is a **self-contained script** with copies of the Python sources embedded at the bottom (extracted to `%TEMP%\DataBackupFTP_server` at runtime). **Do not edit the embedded block by hand** — after changing `src/`, run:

  ```bat
  python tools/sync_bat.py           :: regenerate the bat and verify byte-for-byte
  python tools/sync_bat.py --check   :: check only, no writes
  ```

- Headless options (CI / automation): `--exit-after-selftest <user> <pass> <dir>` starts the server, runs the loopback self-test and exits (0 pass / 2 self-test failed / 1 start failed); `--diagnose` writes a package and exits. `--lang=en|zh` selects the output language.

## Security

FTP is **unencrypted**. Use it only on a trusted home/office LAN, never expose the port to the internet, and close the server window when you are done.
