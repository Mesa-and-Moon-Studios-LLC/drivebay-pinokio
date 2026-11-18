# Windows startup

The standalone Drivebay app for Windows can start in two ways. Settings on this PC shows two sliders side by side:

- **Start when I sign in** — starts the tray and server after you sign in to Windows. This is the current per-user launcher behavior. It does not need administrator permission.
- **Start with Windows (service)** — installs a Windows service that starts at boot, even when no one is signed in. Windows asks for administrator permission once.

Turning one slider on turns the other off. Both can be off, and then Drivebay only starts when you open it. The tray menu has the same two choices.

macOS and Linux have the same two sliders. See [desktop-startup.md](desktop-startup.md). These options are hidden in Pinokio and in the Android app.

## Start when I sign in

This writes the existing `HKCU\Software\Microsoft\Windows\CurrentVersion\Run` entry for `DrivebayTray.exe --background`. No administrator permission is required. If you sign out, the server stops with that session.

## Start with Windows (service)

The helper `installer/windows/set-startup.ps1` installs [WinSW](https://github.com/winsw/winsw) 2.12.0 (MIT license) as `DrivebayService.exe`. The official `WinSW.NET461.exe` build is downloaded and checked against a pinned SHA-256. It needs the .NET Framework 4.6.1 that already ships with Windows 10 and 11.

The service:

- starts automatically at boot, with delayed auto-start
- runs as LocalSystem by default, or a configurable account
- sets `DRIVEBAY_HOME`, `USERPROFILE`, and `LOCALAPPDATA` to the installing user's existing Drivebay data folder (`%LOCALAPPDATA%\Drivebay`), so config, keys, the password database, and `drivebay.port` stay the same
- restarts the server if it fails (WinSW `onfailure` plus `sc failure` recovery)
- grants the installing user permission to start, stop, and restart the service without a second UAC prompt

The per-user launcher and tray detect the service and attach to it. They do not start a second server on the same port (8766 on this PC, or whatever port is saved). Quitting the tray leaves the service running. Restart from Settings writes `restart.flag` so the same launcher starts the server again.

### Mapped drives

Loopback WebDAV drive letters such as `P:` and `Q:` are created in the signed-in user's session. The service can still serve those folders over the network when no one is signed in, but the letters themselves only appear in Explorer after you sign in. The tray's phone-mount and "Show in Explorer" features stay per-user.

### Security note

The default Windows install lives under the user's profile (`%LOCALAPPDATA%\Programs\Drivebay` or `%LOCALAPPDATA%\Drivebay`). A LocalSystem service that runs program files from a user-writable folder is a tradeoff: it can see every drive, which is what Drivebay is for, but a program on that account could replace those files. Prefer a protected install folder when you can, and only turn the service on for a machine you control.

### Uninstall and updates

Uninstall stops Drivebay, removes the login startup entry, and removes the Windows service if one was installed (this may ask for administrator permission). Setup and `stop-drivebay-all.ps1` stop the service before program files are replaced so an update does not leave two servers on the port.
