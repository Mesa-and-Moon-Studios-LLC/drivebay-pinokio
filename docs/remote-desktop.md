# Remote desktop add-on

Optional. Off by default. Drivebay's file browser does not load this path, start a VNC listener, or open a new port unless this PC turns **Remote desktop** on in Settings.

This is a prototype for Windows first. macOS and Linux notes are at the end.

## Components

| Piece | Role |
| --- | --- |
| Settings flag `data/remote-desktop.json` | `{ "enabled": false }` until this PC turns it on |
| Drivebay session (Better Auth cookie) | Same lock as the file browser. One username and password. |
| Short-lived tunnel token | 60 seconds, one use, bound to that session. Hash kept in memory. |
| Authenticated WebSocket `/api/remote-desktop/ws` | Carries RFB on Drivebay's existing port |
| Localhost RFB server | Binds `127.0.0.1` only, and only while a viewer is connected |
| noVNC 1.7.0 viewer at `/remote` | Browser view, skinned with Drivebay's chrome |
| Host indicator and kill switch | Settings banner, Windows tray balloon and **End remote session** |

The Android app (`com.mesaandmoon.drivebay`) is a WebView of this same web UI. After sign-in, **Desktop** opens `/remote` when the feature is on. A later native build can use the same HTTP and WebSocket interface. The iOS app is not in this repo; it should use that interface too.

## Data flow

1. This PC turns remote desktop on. No RFB port opens yet.
2. A signed-in client opens `/remote` and asks `POST /api/remote-desktop/session`.
3. Drivebay mints a one-time token.
4. The browser opens `ws(s)://<same Drivebay host>/api/remote-desktop/ws?token=…` with the session cookie.
5. Drivebay checks the session, consumes the token, starts RFB on `127.0.0.1` with a random port, and pipes bytes.
6. noVNC draws the framebuffer and sends pointer and key events back through the same tunnel.
7. Disconnect, idle timeout (15 minutes), max session (4 hours), turning the feature off, or the kill switch stops RFB and closes the localhost port.

Connections use the address the user already uses for Drivebay: Tailscale, LAN, or a router forward of the Drivebay port. There is no Mesa and Moon relay.

## Auth and threat model

Drivebay file access already requires the one owner account. Remote desktop reuses that session and adds a tighter gate:

- Feature off: session, token, and tunnel calls return 403. RFB is not listening.
- Every status, session, and tunnel call needs a signed-in Drivebay session.
- File API tokens (`db_…`) cannot open remote desktop.
- Tunnel tokens expire in 60 seconds and work once.
- Enabling, disabling, and the Settings kill switch stay on this PC (`assertPcAdmin`: loopback, not the Android app).
- The tray kill switch writes a local file and calls the kill route on loopback.
- RFB listens on localhost only. Windows Firewall does not get a new VNC port.
- Public-access rules still apply: in Both mode a public address never reaches sign-in while public access is off.
- A remote session shows **Remote session active** on Settings and on the Windows tray.

What this prototype does not claim:

- Drivebay still serves plain HTTP on the LAN or Tailscale, same as the file browser today. Tailscale encrypts the tailnet hop. A public port-forward is only as safe as that existing Drivebay password lock.
- The localhost RFB hop uses security type None because only the Drivebay process can reach it.
- Capture is the primary display. Multi-monitor, clipboard, and audio are later work.
- The prototype sends raw frames. On a fast link that can be tens of megabytes per second. Tight or ZRLE encoding is later work.
- If screen capture fails, the prototype falls back to a stub framebuffer so the tunnel can still be tested. Set `DRIVEBAY_REMOTE_CAPTURE=strict` to fail instead.

## Licensing

No AGPL or GPL code is added. RustDesk is not used.

| Dependency | License | How it is used |
| --- | --- | --- |
| noVNC 1.7.0 `core/` and `vendor/pako` | MPL-2.0 (core), MIT (pako) | Unmodified files in `app/public/novnc/` |
| Drivebay RFB server, tunnel, capture, input | Same as this repo | First-party Node modules |
| Node.js `net`, `crypto`, `http` | MIT-style Node license | Runtime already shipped with Drivebay |
| ffmpeg / xdotool (Linux prototype host) | Optional host tools, not bundled | Used only when present |
| Windows GDI / user32 via PowerShell | OS APIs | Windows capture and input |

Vendored noVNC files must stay unmodified. Drivebay's viewer chrome lives in `app/src/routes/remote.tsx`.

## Windows, Mac, Linux

**Windows (first).** Settings and the tray icon are the host controls. Capture uses GDI `CopyFromScreen`. Input uses `SetCursorPos` and `mouse_event`. The tray shows **Remote session active** and **End remote session**.

**Linux.** Capture uses `ffmpeg` `x11grab` when `DISPLAY` is set. Input uses `xdotool`. A systemd user service has no tray; Settings on that machine is the kill switch.

**macOS (plan).** Capture can use `screencapture` after Screen Recording permission. Input needs Accessibility permission and a small helper. The menu-bar extra should show the same active indicator and kill switch. Until that helper ships, treat Mac control as incomplete.

## How to test

On the PC that runs Drivebay:

1. Sign in and open Settings. Confirm **Remote desktop: Off**.
2. From another device, open `/remote`. Connect stays disabled.
3. Turn remote desktop on. Confirm no new listening port besides Drivebay's own port (`netstat` / `ss`).
4. On a signed-in phone or browser, open **Desktop**, then **Connect**. The host should show **Remote session active**.
5. Move the pointer and type. Use **End remote session** on the PC. The viewer should drop.
6. Turn remote desktop off. `/remote` should refuse a new session.

Auth tests:

```
node --test installer/remote-desktop.test.mjs
```

## Mobile interface

| Call | Auth | Result |
| --- | --- | --- |
| `GET /api/remote-desktop/status` | Session cookie | `{ enabled, active, viewers, canEdit }` |
| `POST /api/remote-desktop/session` | Session cookie | `{ token, expiresAt, path }` |
| `WS /api/remote-desktop/ws?token=` | Session cookie + token | RFB tunnel |
| `POST /api/remote-desktop/kill` | This PC | Ends the session |

A native client should sign in the same way the file browser does, then open `/remote` or speak this interface. It must not open a raw VNC port.
