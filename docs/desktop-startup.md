# Desktop startup

The standalone Drivebay app for Windows, macOS, and Linux can start in two ways. Settings on this computer shows two sliders side by side:

- **Start when I sign in** — starts Drivebay after you sign in. This does not need administrator permission.
- **Start with the computer (service)** — on Windows the label is **Start with Windows (service)**. Installs a boot service that starts even when no one is signed in. The computer asks for administrator permission once.

Turning one slider on turns the other off. Both can be off, and then Drivebay only starts when you open it. The Windows tray menu has the same two choices.

These options are only on the desktop app. They are hidden in Pinokio and in the Android app.

## Start when I sign in

- **Windows** — writes the existing `HKCU\Software\Microsoft\Windows\CurrentVersion\Run` entry for `DrivebayTray.exe --background`. If you sign out, the server stops with that session.
- **macOS** — installs a per-user LaunchAgent at `~/Library/LaunchAgents/com.mesaandmoon.drivebay.plist`.
- **Linux** — installs a systemd user unit at `~/.config/systemd/user/drivebay.service`. If a user systemd session is not available, it falls back to an XDG autostart entry at `~/.config/autostart/drivebay.desktop`.

## Start with the computer (service)

The service uses the same config, keys, password database, and `drivebay.port` as the existing install. It sets `DRIVEBAY_HOME` and `DRIVEBAY_SERVICE=1`, and restarts the server if it fails. The per-user launcher and tray detect that server and attach to it. They do not start a second copy on the same port. Quitting the tray leaves the service running. Restart from Settings writes `restart.flag` so the same launcher starts the server again.

### Windows

The helper `installer/windows/set-startup.ps1` installs [WinSW](https://github.com/winsw/winsw) 2.12.0 (MIT license) as `DrivebayService.exe`. See [windows-startup.md](windows-startup.md).

### macOS

The helper `installer/unix/set-startup.sh` installs a LaunchDaemon at `/Library/LaunchDaemons/com.mesaandmoon.drivebay.daemon.plist` through `osascript` `with administrator privileges`. The daemon has a `UserName` key set to the installing user so it uses that user's data directory, `RunAtLoad`, and `KeepAlive`.

### Linux

The same helper installs a systemd system unit at `/etc/systemd/system/drivebay.service` with `User=` set to the installing user and `Restart=on-failure`. It asks for permission with `pkexec`, and falls back to `sudo` if `pkexec` is not available.

If systemd is installed but is not PID 1 (for example some containers), the helper can still write the unit file, but it cannot enable or start it. The ordinary launcher still starts Drivebay so the server does not stay down.

### Mounts

Loopback WebDAV drive letters such as `P:` and `Q:` on Windows, and Finder or desktop mounts on macOS and Linux, are created in the signed-in user's session. The service can still serve those folders over the network when no one is signed in, but the letters and mounts themselves only appear after you sign in. The tray's phone-mount and "Show in Explorer" features stay per-user.

### Security note

A boot service that runs program files from a user-writable folder is a tradeoff: it can see every drive, which is what Drivebay is for, but a program on that account could replace those files. Prefer a protected install folder when you can, and only turn the service on for a machine you control.

### Uninstall and updates

Uninstall stops Drivebay, removes the login startup entry, and removes the boot service if one was installed (this may ask for administrator permission). Setup stops the service before program files are replaced so an update does not leave two servers on the port. An update keeps the user's off / login / service choice.
