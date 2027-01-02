# Changelog

All user-facing Drivebay versions. Newest first.

## 3.40.9 (not released)

- Optional remote desktop, off by default, ported onto 3.40.8 so the 3.40 Nearby work stays. Turn it on in Settings on this PC. Viewers use the existing Drivebay sign-in and a 60-second one-time token. The browser viewer is at /remote. The Android app shows Desktop only while the PC has remote desktop on.
- On Windows, when Drivebay runs as the LocalSystem service, screen capture and input go through the tray app in the signed-in session. The tray helper listens on 127.0.0.1 only and requires a local secret. A failed Windows capture is not replaced with the placeholder frame.
- Desktop 3.40.9. Android 3.40.9 (versionCode 34010), so it installs over both 3.39.4 (34009) and 3.40.8 (34008).

## 3.40.2 (not released)

- Android 3.40.2 (versionCode 34002). When the host phone denies a join request (from the notification's Deny or from My devices), the phone that asked now stops waiting. Before, the joining phone kept showing "Waiting for a trusted device ... tap Approve" until it timed out. The host phone now remembers a denied request for about 10 minutes (saved with its join requests, across restarts), and the joining phone's poll gets "403 <host name> denied this request." The waiting box closes and a message says the request was denied.
- The joining phone also stops waiting when the poll says the request is gone (409, missing: true), which is what a computer host answers after Deny, or after a request expires or is removed. It shows "That request expired or was removed. Ask again." This applies to joining from My devices, invited-user joins, assigned-machine auto joins, and Nearby joins over Bluetooth.
- A denied request can no longer be approved afterwards. Asking again sends a new request, which waits for approval as usual.

## 3.40.1 (not released)

- Android 3.40.1 (versionCode 34001). Phone rows in My devices now show "Open drives" and "Forget" after a phone-to-phone join or reciprocal full grant, matching desktop rows every time the list is opened (and refreshing immediately when a join completes). Fixed a check in `hasOpenGrant` that previously returned false for all phone-type devices.
- When joining a host that already trusts this phone (`granted: true`), Drivebay now shows a brief "Connecting…" dialog and opens drives right away instead of flashing the "Waiting for a trusted device ... tap Approve" message. That approval-wait message now appears only when `granted: false`.
- Added "Remove access" on My devices rows for any device that holds inbound access to this phone, plus a "Has access to this phone" section for paired devices not in the account machine list. Removing access revokes the device's pair/token on this phone and notifies the peer via `/api/link/forget` (which now accepts a matching pair token, matching outbound link token, or Ed25519-signed forget request) so both sides drop trust and the next Join triggers the approval notification (Deny, Approve, Review) again.

## 3.40.0 (not released)

- Nearby (AirDrop-style). A new Nearby button in Settings finds Drivebay phones next to you over Bluetooth LE, with no Wi-Fi or internet. Both phones advertise and scan the Drivebay service. They exchange a hello (machine id, name, device key, a fresh X25519 key), derive one session key, and seal every later message with AES-256-GCM.
- Nearby Join sends the same join request as before: the join-password proof and the device-key signature, plus a device-key signature bound to this Bluetooth link. On an Android host the request is stored by the existing phone join code, so the usual "<device> is trying to join your network." notification with Deny, Approve, Review appears. The joiner polls over Bluetooth and gets the token sealed with the session key, plus the host's signature.
- Nearby Send file: Android to Android uses Google Nearby Connections after the Bluetooth handshake. To an Android phone on the same Wi-Fi or hotspot it uses the existing LAN WebDAV upload when this device has that phone's token. Otherwise it falls back to encrypted Bluetooth chunks, with a warning above 4 MB and a 25 MB limit. The receiving Android phone gets a notification "<device> wants to send <file>" with Decline and Accept. Received files go to Downloads/Drivebay.
- Permissions: BLUETOOTH_SCAN/ADVERTISE/CONNECT (Android 12+), NEARBY_WIFI_DEVICES (13+), location on Android 11 and older. The mesa-firebase.json assets file is included.
- iOS viewer app: a Nearby screen with the same Bluetooth handshake and join, approval in the app, MultipeerConnectivity for iPhone to iPhone, LAN WebDAV to an Android phone, and Bluetooth fallback. Received files go to Files, On My iPhone, Drivebay, Nearby.

## 3.39.3 (not released)

- Phone hosts now keep join requests. When one phone asks to join another phone, the request is saved on the host phone (10 minutes, like a computer) and listed under My devices, Join requests, with Approve and Deny. Approving issues the full-access token that the joining phone collects by polling. While a saved request waits, polling says "not approved yet" instead of "That approval request is gone." A newer request from the same device replaces its earlier waiting one. Requests survive the phone share restarting.
- A phone can now ask to join another phone from My devices (the old "Join this phone from that phone" block is removed). The join password proof is still required, and the device key is checked when the host phone knows the joiner's registered key. A joiner that a trusted computer already approved still joins through the sponsored path without a second approval.
- Join-request notification. When a new join request arrives, the phone shows a notification in the notification shade: "<device name> is trying to join your network." with Deny, Approve, and Review, in that order. Deny and Approve act from the notification without opening the app, then the notification shows the result. Review opens My devices, where the Join requests are at the top. Android 13+ uses the existing notification permission, and there is a "Join requests" notification channel. No pop-up dialog.
- Windows tray: the tray checks this computer's own join requests and shows a Windows notification with the same text and Deny, Approve, Review buttons. Deny and Approve answer from the notification; Review opens Settings. The tray uses loopback-only endpoints `/api/link/tray/pending`, `/api/link/tray/approve`, and `/api/link/tray/deny`. Approve does the same as the Settings Approve button.

## 3.39.2 (not released)

- Invited people can now be given access on more than one of your machines. Default: a person's device is trusted only on the machine that approved it. In Settings, My devices, People, each person has "Machines this person can use": the approving machine shows as locked, and you can tick other machines to trust that person there too, with the same folders (Shared read-only, their own folder, anything you granted), and untick to take it away. Android has the same under People, "Machines this person can use".
- An assigned machine accepts the person's device without a second approval, but only when the cloud says that machine is assigned, the person is active, the device was already approved on some machine, and the device key matches the key registered with the account. It is always the user role. Unassigning, removing the person, revoking the device, or a changed device key ends access on that machine's next request. If the cloud cannot be reached nothing changes. Machines that are not assigned keep asking for a human approval, as before.
- Folder grants can be for all machines the person can use (`*`) or for one machine (the Grant folder row has a machine picker; the list shows which machine each folder is on).
- The invited person's own desktop and Android app list the assigned machines by their display name and connect to them on their own once their device has been approved somewhere.
- Server (`members.php`): new `drivebay_member_machines` table (created automatically) and owner-only actions `set-member-machines`, `note-machine-approved`, `note-machine-forgotten`; each person's `machines` list comes back from `list`, from the host lookup and to the person.
- Main device (Settings, My devices, People; Android: People, "Change main device"). One computer holds the Shared folder and each person's private folder. It is never a phone, and the server refuses a phone, a person's device, or a machine that is not yours. The first computer to send an invite becomes the main device; until one is chosen the cloud offers a default (the computer that approved the first person, else the first computer). People you invite are trusted on the main device by default (their device still needs one approval first); every other machine is an opt-in assignment.
- Per-machine Shared and private folder switches. Each machine a person can use (the main device included) has "Shared folder" and "Their private folder" switches. Off hides the folder on that machine only and deletes nothing; both default on. Stored as machine-specific grant rows with access "none" and enforced by each host.
- Changing the main device, on the new computer: "Move folders here" copies the Shared folder and every private folder from the old main device over the admin link, checks every file's size and SHA-256, switches the main device, and only then asks the old device to delete its copy (it refuses if anything there changed after the check). Any failure before the switch leaves the old copy untouched and the old main device in place; a retry resumes. "Start with empty folders" creates empty Shared and private folders on the new computer and switches, leaving the old folders where they are.
- Only the owner's phones and invited people's devices are never offered as machines; the person's devices appear as read-only "Their devices".
- Hosts also refresh a hand-approved person's folders (including the per-machine switches) from the cloud every ~15 seconds on requests, so changes reach the approving machine without a new join.
- Desktop and Android 3.39.2 (versionCode 33902).

## 3.39.1 (not released)

- Android 3.39.1 (versionCode 33901). Fix: tapping Request to join on an invitation failed with "device key invalid". The phone looked for its device public key in a vault entry nothing ever wrote, so it sent a blank key to the member directory (and to the owner's machine). It now sends the phone's real key, creating it if needed.
- The My devices note "No join password is set yet" is reworded. It is about your own login, not the login that invited you.
- Server (deployed): the members API now refuses inviting your own account, never treats an owner as a member of their own network, and a missing device key now says "This device did not send a device key. Update DriveBay, sign in again, and retry."
- Desktop: a join that has no registered public key stops with a clear message. Desktop stays 3.39.0.

## 3.39.0 (not released)

- Editions licensing is merged into this branch (Free, Pro, Elite, Enterprise; signed license keys, purchase codes, seat receipts, offline Enterprise files). Remote access, public access and shared-folder counts follow the edition. Nothing else changes for Free users.
- Licenses can now follow the signed-in Mesa and Moon account (Firebase uid). Sign in, enter a purchase code or key once and choose to link it, and every other device you sign in on picks the license up by itself, with no code to type. Linking only happens when the person presents the code or key; Drivebay never guesses a license from an email address. Unlink releases it so it can move to another account. Offline Enterprise files are not linked.
- The invited-user and device caps (Pro 3, Elite 15, Enterprise 25+) now count a linked account's devices against its linked license. Accounts with no linked license stay unlimited, exactly as before. Owner and lifetime codes stay unlimited.
- Desktop: Settings, Edition and license shows Link to my account, This account's licenses and Unlink, and restores the account license after sign in. Android: the Edition and license dialog has the same actions, and restores quietly after sign in.
- Sign in with Apple was already on both clients next to Google and email. It uses the same Firebase Apple provider and the same backend token check. No code change was needed. See docs/linked-machines.md for the Apple setup facts.
- Server (not deployed by the app): new `license_accounts` table and `link`, `account`, `unlink` actions on `license.php` (Firebase bearer token required), link/unlink in `license-admin.php` and `license-admin.mjs`. See server/cloud-api/DEPLOY.md section 8.
- Desktop 3.39.0, Android 3.39.0 (versionCode 33900). The Windows installer, Linux archive and install script now report 3.39.0 (VERSION.txt, version manifest, install.ps1).
- Windows installer fix: an update (silent or not) is now recognised as an update. Before, the check was cut off by NSIS's 1024-character command limit, so an update acted like a fresh install, showed "Username is required" and did not restart Drivebay. The check is now a script (`windows/detect-update.ps1`). A fresh install still requires a username and password. The free-port search and the router-address lookup are scripts too (`suggest-port.ps1`, `router-addresses.ps1`); both were over the same limit. A CI test (`installer/nsis-limits.test.mjs`) now fails if any NSIS string goes over 1024 characters.
- macOS and Linux installer fix: `install.sh` stops a running copy before it replaces files. On a Mac the login item stays loaded but stopped (KeepAlive is off), and the script treated "loaded" as "running", so an update left Drivebay down until the next login. It now starts the loaded login item again (launchctl kickstart), and on Linux starts a stopped systemd user unit. Covered by tests with fake launchctl and systemctl.

## 3.38.18 (not released)

- Android 3.38.18 (versionCode 33818). The in-app explorer's action bar says Move (it was labeled Cut) for one or many selected items. Move works inside one machine (the host's own MOVE), between machines, and to or from this phone. Between machines it copies first, checks every file and folder landed with the same size, and only then removes the original; if the check or the removal fails the original stays.
- The paste box now goes away as soon as a paste finishes (copy or move) or is cancelled. Before, a finished copy left it on screen. A paste that fails before anything transfers keeps it so you can try another folder.
- The desktop web explorer already clears its paste bar when a paste starts and was left unchanged. Desktop is still 3.38.16.

## 3.38.17 (not released)

- Android 3.38.17 (versionCode 33817). The Open my devices dialog uses Close instead of Cancel, and so do other info-only dialogs (Downloads and Error log) where nothing is being canceled. Each machine's Forget and Remote access buttons sit side by side as half-width outlined buttons, with Open drives still full width.

## 3.38.16 (not released)

- Invited people can see pending invitations for the Google or Apple account they signed in with, enter the user join password, request to join, and see a waiting-for-owner-approval state. After approval, the owner's machines appear in My devices and the explorer, limited to the Shared folder, that person's private folder, and any extra grants.
- Owner machines publish a member-visible (UJK-encrypted) directory on each heartbeat so approved users see those machines automatically.
- The desktop app version string is 3.38.16 (it no longer reports 3.38.1). Android is 3.38.16 (versionCode 33816).
- The live license cap is documented rather than guessed: live licenses are key- and machine-hash-based in a separate store, not Firebase-uid-linked. Owner and lifetime codes stay unlimited. User devices will count toward Pro 3 / Elite 15 / Enterprise 25+ once a uid-linked license record exists.

## 3.38.15 (not released)
- Invited users (members): the owner invites someone by their Google or Apple email. That person signs in with that exact account, enters a separate user join password, and still has to be accepted on a trusted admin device. They cannot approve joins or invite anyone.
- New users start with a network Shared folder (read-only) and their own private folder (read and write). Nothing else is visible until the owner grants a specific folder or drive, read-only by default, with write and remote access optional. Removing a person asks whether to keep or delete their folder.
- Enforcement is on the machine's file server (WebDAV, explorer, copy/move) and in the cloud API, not only in the Settings UI. User devices count toward the owner's plan cap (Pro 3, Elite 15, Enterprise 25+; owner and lifetime codes stay unlimited).
- Settings > My devices has a People section on the desktop app. The Android app (3.38.15, versionCode 33815) can approve joins and grant or revoke access from My devices.

## 3.38.14 (not released)
- On the Windows, Mac, and Linux desktop apps, Settings has two sliders side by side: Start when I sign in, and Start with the computer (service) (on Windows, Start with Windows). Turning one on turns the other off. Both can be off. The sliders are hidden in Pinokio and in the Android app.
- Start when I sign in does not need administrator permission. On Windows it is the current per-user launcher and tray. On a Mac it is a LaunchAgent. On Linux it is a systemd user service, or a desktop autostart entry if a user systemd session is not available.
- Start with the computer starts at boot, even when no one is signed in, and asks for administrator permission once. On Windows it installs a Windows service (WinSW, MIT license). On a Mac it installs a LaunchDaemon that runs as your user. On Linux it installs a systemd system unit that runs as your user (pkexec, with a sudo fallback). The service uses the same config, keys, and data folder as the existing install, with restart on failure. The tray and launcher attach to that server instead of starting a second copy on the same port. Mapped drive letters and Finder or desktop mounts only appear after you sign in.
- Uninstall removes the login entry and the boot service if one was installed.

## 3.38.1
- The remote-access banner is titled "Unprotected port forward on — reachable from the internet, outside Tailscale," with the mode, time left, and an Off now button. The description says the open port uses plain HTTP, so traffic is not encrypted, and that opening files still takes a signed-in DriveBay account, a paired device, or an API token. Mesa and Moon cannot see your transfers or your devices.
- A signed-in session can read that banner status without being the PC's own browser, so a phone opening the computer in the web UI can see it. WebDAV and `/api/link` refuse public-internet requests while the toggle is off in Both mode, even if direct internet sharing is on.
- Android 3.38.1 (versionCode 33801). The Windows installer, the macOS disk image, and the Linux archive report 3.38.1.

## 3.38.0
- The signed-in machine list is encrypted on your devices. Each device creates a key and locks public keys, names, addresses, ports, and the hidden flag with AES-256-GCM. Mesa and Moon's server only stores the Firebase account id, an opaque machine id, ciphertext, a nonce, last-seen (so others can see if a machine is online), and wrapped copies of that key. A recovery passphrase (Argon2id) is required. You can also save a passkey (WebAuthn PRF). A one-time recovery key is shown once. Mesa and Moon cannot recover the list if those are lost. Existing plaintext rows are rewritten the first time you lock the list.
- From a signed-in device already on your Tailscale network, turn another computer's regular internet / port-forward path on or off, with a 15 minute, 1 hour, 4 hour, or 24 hour time limit and read-only or read-and-write. Both devices show a "Remote access is on" banner with a countdown. Pairing is still required. Tailscale-only computers stay Tailscale-only until they are set to Both.
- Android 3.38.0 (versionCode 33800) generates a real Ed25519 keypair and keeps the private key on the phone. The PHP API and the Firebase passkey page are staged in the repo and are not deployed until you say so. The Windows installer, the macOS disk image, and the Linux archive report 3.38.0.

## 3.37.2
- Google and Apple sign-in go through an https page on the Firebase project's own domain (`https://<authDomain>/drivebay-signin.html`), which runs Firebase's handler at `/__/auth/handler`. Android no longer sends Google a `drivebay://` return address (Google answered Error 400 invalid_request), and the Mac no longer gives Apple a plain http return address. The page hands the session back to the Android app or to Settings on this computer only. Email sign-in is unchanged.
- The file browser has a menu bar with File, Edit, View and Organize dropdowns. The main bar and the menu bar stay pinned at the top on phones and computers. Only the file list scrolls.
- Long press a file or folder on a phone, or right-click it on a computer, for Open, Select, Cut, Copy, Paste, Rename, Delete (it asks first) and Send to. Ctrl or Cmd click selects more than one. Ctrl X, Ctrl C and Ctrl V work too.
- After Cut or Copy, a paste bar stays under the menu bar while you open other folders. It shows what is waiting, such as 2 items cut, with Paste here and Cancel. It goes away after you paste or cancel. Paste never overwrites: a name that is taken gets " (copy)". Cut follows the rename and move switches in Settings. Copy follows the upload switches.
- Send to opens the Android share sheet in the app, the system share sheet in browsers that have one, and otherwise downloads the file.
- Android 3.37.2 (versionCode 33702). The Windows installer, the macOS disk image, and the Linux archive report 3.37.2.

## 3.37.1
- Settings can sign in with email and a password, next to Continue with Google and Continue with Apple. Create account, sign in, sign out, and the password reset email use Firebase email/password. The password is not stored. Drivebay stores the Firebase ID token and refresh token the same way it stores Google and Apple. An email that already belongs to Google or Apple is not given a second user and is not given a password from this screen. Drivebay tells you to use that button, so it stays one Mesa and Moon account and the same machine list.
- A mounted machine or phone is named from that computer's display name, such as Aaron's Mac Mini. The name stays short. A second machine with the same name gets a number. Windows still chooses a drive letter for net use. Drivebay does not show the letter. Explorer shows the computer name in `_LabelFromReg`. macOS uses that name with `mount_webdav -v` or rclone `--volname`, in `~/Drivebay/<name>`. Linux gio shows the WebDAV display name, which is the computer name. rclone uses the same folder name.
- Windows cannot hide the letter on one drive. `ShowDriveLettersFirst` is a setting for every drive, including C:, so Drivebay does not change it. Explorer shows the computer name and then the letter in parentheses.
- Android 3.37.1 (versionCode 33701) adds email sign-in and sign out. The phone sends its name on `X-Drivebay-Phone-Name` so the PC can label the drive. Phone-as-drive from 3.36.6 and 3.36.7 is otherwise unchanged.
- The Windows installer, the macOS disk image, and the Linux archive report 3.37.1. `/api/health` returns `version` 3.37.1. The PHP API is still not deployed.

## 3.37.0
- Optional Mesa and Moon sign-in from Settings (Google and Apple, same Firebase style as the vault games). Drivebay still works with nobody signed in. Each machine registers itself. The cloud stores connection info only: machine id, name, type, Tailscale or LAN address, port, public key, and last seen. Files, folder lists, passwords, phone codes, and pair tokens stay on the machine. There is no relay.
- Settings shows My machines with online status and Connect. Tailscale is the path. A public address is used only after that machine turns on direct internet, and Connect shows the risk warning.
- Shared folders start empty. Each folder is read-only or read-write. Hidden keeps a machine off the other machines' lists. WebDAV on `/dav/` enforces that list.
- Opening another machine needs a 6-digit code or an approval on that machine. The pair token stays in a local file.
- Other machines mount as their own network drive: Windows `net use` with a label, macOS `mount_webdav` or rclone, Linux `gio` or rclone using the 3.36.7 desktop check.
- Android 3.37.0 (versionCode 33700) adds the same sign-in, hidden switch, per-folder access, and My machines list. The phone shows a PC's shared folders in the app. It does not create an OS drive letter.
- The PHP and MySQL API is in `server/cloud-api/` with `schema.sql` and deploy notes. It is not deployed.
- The Windows installer and the server report 3.37.0. `/api/health` returns `version` 3.37.0.

## 3.36.7
- On Linux and macOS, Mount phone as drive picks the mount from the session. A desktop session with the native tool uses that tool and passes the 6-digit code or token without asking again: `gio` when `DISPLAY` or `WAYLAND_DISPLAY` is set and a D-Bus session is up, and `mount_webdav` on a Mac that is not an SSH login. Otherwise Drivebay runs `rclone mount` with `--webdav-user drivebay`, an obscured password, `--vfs-cache-mode writes`, and `--daemon`. If rclone or FUSE is missing, the error says how to install them. Windows still uses `net use`. Unmount matches the method (`net use /delete`, `gio mount -u`, `umount`, or `fusermount -u`). The PC name is still sent with `PROPFIND` and the code is still saved in `phone-tokens.json`.
- The Windows installer and the server report 3.36.7. `/api/health` returns `version` 3.36.7. Android stays 3.34.5 (versionCode 33405).

## 3.36.6
- Settings can name the mounted phone in File Explorer. Leave it blank and Drivebay uses the name the phone sends back on `X-Drivebay-Phone-Name`. The name is stored as the Explorer `_LabelFromReg` value. Forgetting the phone clears that label. A dismissable support banner sits on the file browser and on Settings, with Ko-fi and PayPal. Settings can show the banner again after it is closed.
- The Windows installer and the server report 3.36.6. `/api/health` returns `version` 3.36.6. Android stays 3.34.5 (versionCode 33405).

## 3.36.5
- Settings → Mount phone as drive accepts the phone's 6-digit code or the longer token. Either one is the WebDAV password for user `drivebay`. The address still has to be a Tailscale, LAN, or loopback address. The code is saved in `phone-tokens.json` on this PC.
- The Windows installer and the server report 3.36.5. `/api/health` returns `version` 3.36.5. Android stays 3.34.5 (versionCode 33405).

## 3.36.4
- Desktop servers check the latest GitHub release at most once every 12 hours. Settings has Check for updates. The page says Update available when a newer release is published.
- On Windows, Update downloads the setup exe and runs it silently. The installer keeps the account, port, and settings, then restarts the server. The tray shows Update available and a notification. A version below `minimum` in version-manifest.json still must update. If the check cannot reach GitHub, Drivebay keeps running.
- On macOS and Linux, Update downloads the matching server tarball, replaces the program files, and restarts the service. Config stays.
- The Windows installer and the server report 3.36.4. `/api/health` returns `version` 3.36.4. Android stays 3.34.5 (versionCode 33405).
- Phone as a drive can pair more than one PC. Pairing adds a PC and keeps the ones already paired. The phone asks for an owner password (stored as a hash) before sharing is turned on or a PC is paired, renamed, or revoked. Each PC gets its own 6-digit code and token. Name a pairing when you add it, or leave the name blank and the phone uses that PC's hostname. Rename it later. The name is shown in the paired list and in the phone notification. Several PCs can use the share at the same time. Revoke drops that PC immediately. A phone that already had one token keeps it as the first paired PC. The PC stores that phone's token for itself and still reconnects with the saved pairing. On the share screen, Paired PCs sits under the banner and lists each PC as connected now or last seen, with rename, revoke, and Add PC (a new 6-digit code). Settings has a Phone-as-drive section with Owner password (the current password is required to change it) and Paired PCs.

## 3.36.3
- Android: the green "This phone is shared as a drive" banner sits above the file browser, under the status bar, so the toolbar and the first file row are visible and the list scrolls.
- Android: Open on a finished download opens the file. The saved URI and MIME type are both kept, the file is shared with a FileProvider content URI and read permission, and a chooser picks the app. If none can open it, a toast says so.
- Phone as a drive reconnects after the phone app or the PC tray is closed or restarted. The phone keeps the token hash and folders and starts the share again (including after reboot). The PC keeps the token in Credential Manager and the last address, retries with backoff, and looks up the phone's current Tailscale or LAN address. The banner and the tray say Reconnecting... or Connected. A new token is only needed when the phone refuses the saved one.
- Android app 3.34.5 (versionCode 33405). This includes the 3.34.1 crash fix (background startup, try/catch, error log), the 3.34.2 6-digit code, the 3.34.3 whole-phone storage option, and the 3.34.4 banner, reconnect, and Open fixes. The Windows installer and the server report 3.36.3. `/api/health` returns `version` 3.36.3.
- Android: Update available. A Play install checks Google Play on launch and when you return to the app, at most once every 12 hours. Update starts a flexible download, or an immediate one when the Play release priority is 4 or 5. When the download finishes, the app asks you to restart. An install that did not come from Play checks the latest GitHub release for an APK with a higher versionCode, using version-manifest.json when that release includes Android version fields, then downloads the APK and opens the package installer. Settings has Check for updates, which checks immediately.

## 3.36.2
- macOS and Linux installers ship on the release: `drivebay-server-linux-x64.tar.gz`, `drivebay-server-linux-arm64.tar.gz`, `drivebay-server-darwin-arm64.tar.gz`, `drivebay-server-darwin-x64.tar.gz`, and `version-manifest.json`. Unpack and run `bash unix/install.sh`. The Mac build is unsigned.
- `unix/install.sh` reads x.y.z versions, stops a running copy before an update, records the new version, returns after setup instead of holding the terminal, does not start a second copy next to the login item, and does not open a browser without a desktop session. `drivebay --stop` and `unix/uninstall.sh` now also end a server that closed its port on SIGTERM but kept running.
- Desktop update checks read `version-manifest.json` from the latest GitHub release. A version below `minimum` must update. A missing file or a failed request leaves Drivebay running. The Windows tray adds Check for updates.
- The Windows installer and the server report 3.36.2. `/api/health` returns `version` 3.36.2. Windows behavior is the same as 3.36.1.

## 3.36.1
- New in the Windows tray: Connect my phone. Type the 6-digit code from the Android app once; Drivebay finds the phone over Tailscale (online Android peers answering WebDAV on port 8780), checks the code with one request, keeps it only in Windows Credential Manager, and maps the phone with WNetAddConnection2 as "Drivebay Phone" on P: or the next free letter. It rechecks every 30 seconds (backing off to 5 minutes while the phone is away) and reconnects. A refused code stops all retries, removes the mapping and saved code, and asks for a new code. "Unmount and forget phone" removes the drive, label, and saved code. Advanced lets you set the address and drive letter. Logs go to `%LOCALAPPDATA%\Drivebay\phone-mount.log` with secrets masked.
- The installer stops every running Drivebay tray, launcher, and server for the user, including older copies in `%LOCALAPPDATA%\Drivebay`, before it chooses a port, and keeps a saved port. An old copy left running could make setup move to another port.
- The Windows installer and the server report 3.36.1. `/api/health` returns `version` 3.36.1. The release files are `Drivebay-Setup-3.36.1.exe` and `drivebay-server-win-x64.zip`.

## 3.36 (not released; folded into 3.36.2)
- The Windows installer and the server report 3.36. `/api/health` returns `version` 3.36. The release files are `Drivebay-Setup-3.36.exe`, `drivebay-server-win-x64.zip`, and the macOS and Linux tarballs `drivebay-server-darwin-arm64.tar.gz`, `drivebay-server-darwin-x64.tar.gz`, `drivebay-server-linux-x64.tar.gz`, and `drivebay-server-linux-arm64.tar.gz`.
- macOS and Linux use `installer/unix/install.sh` for the first-run mode, port, and password, a login item (LaunchAgent or systemd user service), and `uninstall.sh`. The Mac archive is unsigned. `sign-mac.sh` signs only when `DRIVEBAY_CODESIGN_IDENTITY` is set.
- Desktop update checks read `version-manifest.json` from the latest GitHub release. A running version below `minimum` is required to update. A missing file or a failed request leaves Drivebay running.
- Android app 3.34.0 (versionCode 33400). The repo was 3.33.0. Google Play 3.33.4 (versionCode 33304) added the in-app update gate outside this repo; that gate is now in the tree, with the upload fix, the paused-downloads list, edge-to-edge insets, and phone-as-drive. Release signing stays on Aaron's PC. No APK is attached.
- Android app 3.34.1 (versionCode 33401) fixes a crash right after choosing a phone-as-drive folder. 3.34.0 queried the picker's tree URI directly, which Android rejects with `UnsupportedOperationException`. Starting the share is now guarded end to end: the WebDAV server opens folders and binds port 8780 off the main thread, connection handlers can't crash the app, and a failure shows a message and turns sharing off. The last crash or handled error is saved on the phone and can be viewed or shared from Settings › Error log. The service keeps the `specialUse` foreground type.
- Android app 3.34.2 (versionCode 33402) adds a 6-digit code for phone-as-drive. New token shows the db_ token and a random 6-digit code; on the PC, sign in as `drivebay` with either one as the password. Only a salted PBKDF2-SHA256 hash of the code is stored. The code is accepted only from Tailscale (100.64.0.0/10, fd7a:115c:a1e0::/48) and private LAN, link-local, or loopback addresses; the token still works as before. Five wrong codes in total lock the code (the count survives restarts) until New token is tapped, and the settings screen shows "Code locked, tap New token". Turning sharing off or making a new token clears the code.
- Android app 3.34.3 (versionCode 33403) adds an opt-in "Share whole phone storage" option for phone-as-drive on Android 11+. It asks for All files access (`MANAGE_EXTERNAL_STORAGE`) through the system settings screen and then serves internal storage (`/storage/emulated/0`), including the root and Download, which the folder picker can't share. Picked folders stay the default. Android/data and Android/obb are hidden and refused, standard top-level folders (DCIM, Download, and so on) can't be deleted or moved from the PC, paths can't escape storage through `..` or symlinks, and uploads are written to a temp file first. If All files access is revoked, requests fail cleanly and sharing stops; the app turns the option off next time it opens. Auth, the 6-digit code rules, the lockout, and off-by-default are unchanged.

## 3.35
- The web UI makes no third-party requests. Instrument Sans and IBM Plex Mono are self-hosted under `app/public/fonts/` (SIL OFL), replacing the Google Fonts stylesheet. The `og.grok.me` card meta and the injected `grok.com/grok-app-builder/extensions.js` script are removed.
- The Windows installer and the server report 3.35. `/api/health` returns `version` 3.35. The release files are `Drivebay-Setup-3.35.exe` and `drivebay-server-win-x64.zip`.
- The Android app is unchanged at 3.33.0.

## 3.34
- Fix: opening a folder or file in the file browser no longer jumps back to the start folder a few seconds later. The start-folder load re-ran on every render (it depended on a user object that was rebuilt each render), which also sent a steady stream of listing requests to the server. It now runs only when the signed-in account or the hidden-files toggle changes.
- The Windows installer and the server report 3.34. `/api/health` returns `version` 3.34. The release files are `Drivebay-Setup-3.34.exe` and `drivebay-server-win-x64.zip`.
- The Android app is unchanged at 3.33.0.

## 3.33
- The Windows installer and the server report 3.33. `/api/health` returns `version` 3.33. The release files are `Drivebay-Setup-3.33.exe` and `drivebay-server-win-x64.zip`.
- Server settings stay on the PC that runs Drivebay. The web UI hides drives, port, mode, API tokens, donate, password, updates, and Tailscale or server setup when the request is not loopback or when the page is inside the Android app. Those admin calls return 403 from any other device.
- Settings on this PC has Allow delete from other devices and Allow upload/rename from other devices. Both default to on. Turning one off makes the server reject that action from other devices with 403, and the file browser hides the button. This PC can still delete, upload, and rename. Rename covers moving a file to a new name.
- Android app 3.33.0 (versionCode 33) blocks `/settings` and opens an app settings screen for the server address and Wi-Fi-only downloads. The release does not attach an APK.

## 3.32
- The Windows installer and the server report 3.32. `/api/health` returns `version` 3.32. The release files are `Drivebay-Setup-3.32.exe` and `drivebay-server-win-x64.zip`.
- A forgotten password can be reset on this PC only. Right-click the Drivebay tray icon and choose Reset password, or run `drivebay reset-password` in PowerShell. The new password is typed locally, masked, twice. It is not printed or logged. Drivebay updates the Better Auth credential hash for the saved account and deletes its sessions. Settings, drives, and API tokens stay. The login page has Forgot password? and explains that a phone or another computer cannot reset it.

## 3.31
- The Windows installer and the server report 3.31. `/api/health` returns `version` 3.31. The release files are `Drivebay-Setup-3.31.exe` and `drivebay-server-win-x64.zip`.
- Android app 3.30.0 (versionCode 30) lives in `android/`. A download from the phone saves into Downloads/Drivebay with a progress notification (speed and time left), then offers Open and Share. Large files download in 8 MB ranges, can pause, resume, and cancel, retry with backoff, and continue after the connection drops or the app restarts. Files of 50 MB and up can stay on Wi-Fi. The session cookie from the WebView is sent with each request.
- If Tailscale is not installed, the app offers Download (Play Store) or Skip. The hardware back button moves to the parent folder before it leaves the app. Connecting opens the file browser home. The address hint uses port 8765, and a saved port from 42000–42999 asks before it is kept. 8766 is noted as a common port.
- `GET` and `HEAD /api/download` send `Accept-Ranges: bytes` and an ETag from the file size and mtime. A valid `Range` returns 206 with `Content-Range`. A bad range returns 416. `If-Range` sends the slice only when the ETag or modification time still matches.

## 3.30
- The repository is `https://github.com/Mesa-and-Moon-Studios-LLC/drivebay-pinokio`. Install, uninstall, update checks, and the settings feature-request link use that path. The Windows installer is `Drivebay-Setup-3.30.exe`.

## 3.29
- The Donate menu includes Ko-fi: `https://ko-fi.com/mesaandmoonstudios`. `.github/FUNDING.yml` lists `ko_fi: mesaandmoonstudios`. PayPal stays in the menu. GitHub Sponsors stays blank, so that choice stays out of the menu.

## 3.28
- The Donate menu includes PayPal: `https://www.paypal.com/donate/?business=AAGD9Q6BU4WCE&currency_code=USD&item_name=Support%20Drivebay%20-%20Mesa%20and%20Moon%20Studios`. `.github/FUNDING.yml` lists that same link under `custom`. GitHub Sponsors and Ko-fi stay blank, so those choices stay out of the menu.

## 3.27
- Settings has a Donate button. It opens a menu of GitHub Sponsors, PayPal, and Ko-fi. The addresses are `DONATE_GITHUB_SPONSORS_URL`, `DONATE_PAYPAL_URL`, and `DONATE_KOFI_URL` in `app/src/lib/donate.mjs`. A blank address hides that choice. With every address blank, the button stays off the page.
- `.github/FUNDING.yml` keeps those links as comments. `github: lordstryfe` stays commented until GitHub Sponsors is approved.

## 3.26
- The suggested port is 8765. Setup skips 42000-42999, the range Pinokio's Caddy (`z:\pinokio\bin\miniforge\Library\bin\caddy.exe`) claims while Pinokio is running, and picks the next free port outside that range when 8765 is taken.
- An update keeps a saved port outside that range. A saved port from 42000 to 42999 moves automatically. Setup prints the new address and updates the firewall rule and the shortcut.
- When a port is already in use, setup names the program. If it is Pinokio's Caddy, the message says so and asks for a port outside 42000-42999.

## 3.25
- `skills/drivebay` is an OpenClaw skill with `SKILL.md` and `scripts/drivebay.js`. It uses Node.js only, with no packages. It needs `DRIVEBAY_URL` and `DRIVEBAY_TOKEN`. Commands are `roots`, `ls`, `stat`, `find`, `get`, `put`, `mkdir`, `mv`, and `rm`.
- The script's only network call is to `DRIVEBAY_URL`. It does not print the token. It does not overwrite a file, and it does not download a file larger than `DRIVEBAY_GET_CONFIRM_BYTES` (default 20 MB), unless `--yes` is passed. A write outside the open window prints `Waiting for approval on Drivebay` and polls until this PC approves, denies, or the request expires.
- Publish the skill from the repository root after `clawhub login`: `clawhub skill publish ./skills/drivebay --slug drivebay --name "Drivebay" --version 1.0.0`. Do not include the token in that publish.

## 3.24
- If a token writes while its window is closed, Drivebay does not perform the write. It returns 403 with `approval_request_id` and keeps a pending request with the token name, action, path, and size. This PC's settings page shows a yes or no card and a live count of waiting requests.
- Yes grants that one action. The card can also open a write window of 15 minutes, 1 hour, or 4 hours. The client polls `GET /api/v1/approvals/<id>` or sends the id in `X-Drivebay-Approval` or the `approval` query. Pending requests expire after about 10 minutes. A server-lock refusal stays 403 with no approval id. A later Android build can show the same card.

## 3.23
- This PC, or a signed-in Tailscale device, can open a write window on a token for 15 minutes, 1 hour, or 4 hours. During the window, `PUT /api/v1/upload`, `POST /api/v1/mkdir`, `POST /api/v1/rename`, and `POST /api/v1/delete` accept the bearer token. When the window ends, the token is read-only again and a write is not performed.
- Those writes still obey the server lock toggles on this PC. A locked action is refused. Upload will not follow a symlink, and deleting a symlink removes the link rather than the target. A new folder is one level, and the parent has to exist.

## 3.22
- Settings on this PC can create, list, and revoke a read-only API token. The secret is shown once, as `db_` plus 32 random bytes, and the file stores only a SHA-256 hash plus a short prefix. Each token has a name, a read scope (roots, list, stat, search, download with Range, and thumbnails), an optional folder allowlist, an expiry, and a last-used time.
- Clients send `Authorization: Bearer` to `GET /api/v1/roots`, `/api/v1/list`, `/api/v1/stat`, `/api/v1/search`, `/api/v1/download`, and `/api/v1/thumb`. A path is refused when its real path leaves the allowed folders, including through a symlink. Calls are rate limited. This PC's settings page shows an audit log. Creating, listing, and revoking a token stays on this PC.

## 3.21
- Settings on this PC has a How-to guide. Each part is collapsed until you open it. It covers the Android app, Tailscale sign-in, the three modes, public access and its timer, router forwarding, server lock, the port, update and uninstall, and common problems. The same words are in the README.
- The mode choice recommends Tailscale and selects it by default. The note says Tailscale is safer because nothing is opened to the internet and only signed-in devices can reach Drivebay, while Regular mode exposes the port publicly. Tailscale + Local (Both) is the third choice. It keeps Tailscale on and adds a public path that starts off. `DRIVEBAY_SETUP_MODE=both` selects it without prompts. The router steps show for Both and for Regular.
- In Both mode, settings shows **Public access: On** or **Off**. This PC and a signed-in device on the tailnet (`100.64.0.0/10` or `fd7a:115c:a1e0::/48`) can change it. A public or other LAN address cannot. The other server lock settings stay on this PC only. While public access is off, a browser on a public or LAN address gets a refusal page and no sign-in form. While it is on, that address gets the normal sign-in. Turn on can also set a timer of 1 hour, 4 hours, or 24 hours. A later Android build can show this state.
- No Tailscale (Regular mode) stays on the first install choice. After the port, setup prints this PC's local IP and public IP, then the router steps: log in (usually 192.168.0.1 or 192.168.1.1), forward TCP that port, reserve the PC in DHCP, and open `http://<public-ip>:<port>/` from outside. It notes that CGNAT can block this and that Tailscale is the easy fallback, and it says to use a strong password. The same steps show on this PC's settings page while Regular mode is on.
- Running the Windows install again updates Drivebay. The command-line script and the .exe stop the running copy, replace the program files, and keep the account, password, port, mode, and settings. They do not ask for a port, username, password, or Tailscale. The port check on an update ignores this Drivebay when it still holds its own port. After restart, setup calls `/api/health`. The script's last line is `Drivebay updated to 3.21`.
- A first-time Tailscale install asks "Do you already have Tailscale?" and selects Yes when Tailscale is already installed. Yes goes to the port, username, and password. No can download the official Windows installer (quiet MSI) and then walks through sign-in or creating a free account, or skip Tailscale and set it up later. Regular mode is unchanged. `DRIVEBAY_TAILSCALE=have`, `install`, or `skip` selects that step without prompts.
- Setup checks the chosen port before it saves. If Pinokio, Caddy, or any other program is already listening, it names that program and asks for another port. A scripted install stops with that same message. After start, setup calls `/api/health` and prints the ready line only when this Drivebay server answers. Uninstall says when a Pinokio copy is still running and leaves that copy running.
- Settings on this PC includes Get the Android app, with a link to the latest APK at https://github.com/lordstryfe/drivebay/releases/latest. The Google Play button stays hidden until `PLAY_STORE_URL` is set.
- Command-line uninstall: `irm https://raw.githubusercontent.com/Mesa-and-Moon-Studios-LLC/drivebay-pinokio/main/uninstall.ps1 | iex`. It stops Drivebay, removes shortcuts and startup entries, and deletes the program files. It asks before deleting the saved account. `-KeepData` keeps that account. `-Force` deletes it. Installing again runs this uninstall first and keeps the account.
- Opening `/` in a browser on this PC shows sign-in when you are signed out, and settings after you sign in. A Tailscale or LAN address shows the file browser sign-in. Those pages are HTML. JSON errors stay on API calls.
- Settings on this PC can change Server lock: port, delete, rename, new folder, upload, max upload, and which drives or folders are allowed. The save is UTF-8 and takes effect immediately. Other devices can read the lock and cannot change it.
- Command-line setup no longer prints an error or stops when DrivebayTray.exe is not already running. If the tray cannot be built, the launcher starts instead and this PC still opens settings.
- The command-line install on main downloads the latest release server archive (`drivebay-server-win-x64.zip`). If that archive is missing, it downloads main. A checkout uses the files in that checkout. Opening `/` on this PC goes to settings, so the file list is not shown here.
- After the Windows .exe or command-line install, the first page asks you to sign in with the username and password from setup. It does not ask you to create the account again. Pinokio still creates the account on the first visit, because that install does not write a setup account file.
- Command-line Windows install (`install.ps1`). No installer and no Pinokio. It downloads the latest release server archive, or main when that archive is not published, installs a portable Node under `%LOCALAPPDATA%\Drivebay` when Node is missing, and runs the same Tailscale or Regular setup as the .exe installer. Regular mode requires a typed YES before it will continue, and tells you to forward the port. Tailscale skips that notice and can install Tailscale. A Start menu shortcut and `uninstall.ps1` are created. The password file is UTF-8.
- On this PC, Pinokio, the .exe installer, and the command-line install open the settings page when Drivebay starts. They do not open the file browser. The tray icon stays. Other devices still open the file browser at the shared address.

## 3.20
- Windows setup writes the username and password as UTF-16. Version 3.19 wrote them as ANSI, so an 8-character password looked too short and was not saved. A failed save now shows the reason.
- The standalone install adds a notification-area icon with Open, Copy address, Start, Stop, Restart, logs, Start with Windows, and Quit. The Start menu and sign-in startup open that icon instead of a console window. Uninstall stops it.
- Pinokio install and start behavior is unchanged.

## 3.19
- Installer strings are plain ASCII, so the Tailscale and Regular choices no longer show mojibake.
- Password confirmation compares the two fields. Matching passwords are saved and used for the web login.
- Tailscale mode skips the router port-forward page and checkbox. Regular mode still requires that acknowledgement. Both modes still choose a local port.

## 3.18
- Standalone Windows installer. No Pinokio, Node.js, or git required.
- Setup asks for Tailscale or regular mode, a free port, and the account password.
- Both modes show the chosen port and require you to forward it on your router.
- Tailscale mode can download the official Tailscale installer and launch Tailscale.
- Start menu, desktop shortcut, uninstaller, and optional start with Windows.
- Login from a Tailscale or LAN address uses the same plain-HTTP cookie rules as Pinokio.

## 3.17
- Settings **Drive access**: scan all drives on load; toggle any drive off; saved in `data/drive-access.json`.
- Disabled drives hidden from sidebar and blocked for browse/download/upload/search.
- Android APK: downloads go to phone **Downloads** via DownloadManager (with session cookies).

## 3.16
- Server-lock policy (`data/server-lock.json` on host only): delete/rename/mkdir/upload/port/max upload/allowed roots.
- Settings shows live lock status (read-only from web/APK).
- File APIs enforce lock server-side; browser toolbar disables locked actions.
- Download route honors `allowedRoots`.

## 3.15
- Large files download via streaming `/api/download` (no more 24 MB base64 ceiling).
- Sort toolbar: name, type, size, date.
- Group by type (folders, images, videos, archives, etc.).
- Upload size ceiling raised to 512 MB (still base64-bound).

## 3.14
- Search walks subfolders.
- Hidden folders (`.` names) are included when the eye is on.
- Toggling the eye re-runs the current search.

## 3.13
- Opens on Home instead of Workspace.
- Settings shows the version number.
- Request a feature in Settings opens a GitHub issue.

## 3.12
- Home page no longer loads the file-browser module on the server (Windows 500).
- Update force-resets to GitHub main.

## 3.11
- Removed leftover file-list code that crashed the home page.

## 3.10
- Fixed vite.config.ts typo that blocked Start.

## 3.9
- Stopped a Windows database crash from returning JSON 500.

## 3.8
- Search this folder (Enter or Ctrl/Cmd+K).

## 3.7
- Settings page (password + port).
- Login lock stored in `data/` so Update does not wipe it.

## 3.6
- Random or static port at Install / Set port.

## 3.5
- Static port picker for router forwarding.

## 3.4
- Login works from public / Tailscale / phone addresses.

## 3.3
- Pinokio package, X: and Z: drives, password lock, file browser.
