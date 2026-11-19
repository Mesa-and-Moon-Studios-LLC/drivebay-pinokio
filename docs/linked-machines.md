# Linked machines

Drivebay 3.37 can sign each machine into one Mesa and Moon account. The account is optional. Browse, the password lock, and phone-as-drive all work with nobody signed in.

From 3.38, the cloud stores an encrypted machine directory. Your devices encrypt the public key, name, addresses, port, and hidden flag before anything is uploaded. The server also keeps a last-seen time in the clear so other machines can see if one is online, plus wrapped copies of the account key that only your passphrase, passkey, or recovery key can open. Until you lock the list, 3.37 still stores those connection fields in the clear so they can be migrated. A hidden machine is left out of other machines' lists. A public address is stored only after the owner turns on direct internet and types the host. Your files never touch our servers. Folder lists, passwords, phone codes, and pair tokens are not uploaded. There is no relay. If a relay is ever added, it has to be end-to-end encrypted. This version does not have one.

## Sign in

On this PC, open Settings. **Continue with Google**, **Continue with Apple**, and email with a password use the same Firebase account as the Mesa and Moon vault games. The buttons need `mesa-firebase.json` in the Drivebay data directory. Until that file exists they do not send a token, and Drivebay keeps working.

Email can create an account, sign in, sign out, and send a password reset email. The password goes to Firebase and is not written on this machine. Drivebay stores the Firebase ID token and refresh token in `mesa-account.json`, the same file Google and Apple use. An email that already belongs to Google or Apple is not a second account. Drivebay does not add a password onto that login. It tells you to use the Google or Apple button, so My devices, registration, the hidden flag, and shared folders stay on that one uid.

**Apple.** Continue with Apple goes through the same Firebase page as Google (`drivebay-signin.html` on the project's firebaseapp.com domain), on desktop and Android. The server accepts the `apple.com` provider next to `google.com` and password. Setup that only the Apple Developer account owner can do: the Services ID `com.mesaandmoon.drivebay.signin` with the Return URL `https://mesa-and-moon-drivebay.firebaseapp.com/__/auth/handler`, and a Sign in with Apple key whose Team ID, Key ID and private key are entered in Firebase, Authentication, Sign-in method, Apple. Hide My Email: if a person chooses it, Apple gives Firebase a private relay address, so an invitation sent to their real address will not match. Ask them to choose Share My Email when they sign in with Apple. Licenses are linked by uid and are not affected.

**Licenses.** Signed in, Settings, Edition and license can link a purchase code to the account so it follows you to your other devices; see docs/editions-licensing.md section 6b.

Signing in registers this machine. It repeats about once a minute while Drivebay is running so the others can see it as online (last seen within two minutes).

## My devices

Settings lists every machine on the login, with online or offline, Join, Connect, and Forget. The address is the Tailscale address when the machine has one, then the LAN address. The public address is used only when that machine turned on direct internet. Connect over the public internet shows this warning and waits for a separate click:

Direct internet opens this port on the public network. Anyone who can reach that port can try to connect. Your files stay on this machine and do not pass through Mesa and Moon servers. This is less safe than Tailscale. Turn it on only if you forwarded the port yourself.

## Join password and trusted machines

Your own machines on the same login see each other's whole drives, the same drives the local file browser shows (and honoring Drive access and the server lock). Getting there takes two things at once:

1. **The join password.** Set it once on the first trusted device (Settings, My devices, Set a join password). It is the account passphrase that already encrypts the machine list. It is never stored or sent in plaintext. A new device unlocks the account key with it, then proves it holds that key with an HMAC bound to the host machine, its own machine id, and a one-time request secret. It also signs the request with its own device key, and the host checks that signature against the public key in the account directory.
2. **An approval on a trusted device.** The host shows "<name> wants to join" under Join requests. Nothing is granted until someone on that machine clicks Approve.

After that the new device holds a durable trusted-device grant on that host. The grant is tied to the device key, a pair token whose hash the host keeps in `pair-state.json`, and the host checks it on every WebDAV request, only for Tailscale or LAN peers. Settings lists trusted devices under My devices. **Forget** deletes the grant and the next request is refused.

A device that joined only with a 6-digit code, or from outside Tailscale and the LAN, gets the shared folders and nothing else.

## Invited users

The owner can invite another person by their Google or Apple email (Settings, My devices, People). Sign in with Apple is supported in the account model even if a client button ships later. The invited person must sign in with that exact account, enter a **user join password** that is separate from the admin join password, and still be accepted on a trusted admin device. The user password can only ever create a user-role device. User devices cannot approve joins, invite anyone, or change grants.

Each network has a Shared folder that invited users see, read-only by default, and each user gets a private folder that only they and the owner can see (read and write for that user). Nothing else is visible until the owner grants a specific folder or drive. Extra grants start read-only; write and remote access are optional. When removing a person, the owner chooses whether to keep or delete that person's folder.

User devices are counted together with the owner's own machines when a uid-linked license record is available (Pro 3, Elite 15, Enterprise 25 or more). Owner and lifetime codes stay unlimited.

The live license store cannot be applied automatically today. Licenses live in a separate database (`license.sqlite`) and are keyed by license key and machine-id activations, not by the owner's Firebase uid. Guessing a mapping from email or machine hash would risk applying the wrong plan, so the cloud API leaves the cap unlimited unless a `drivebay_licenses` row (or a future `firebase_uid` / `account_uid` column on `licenses`) is explicitly linked to that owner. Until that link exists, device-count enforcement stays in the hook and is not tied to the current key-based license file.

**More than one machine (3.39.2).** A person's device is trusted only on the machine whose owner approved it. In Settings, My devices, People, the owner can also assign the person to other machines ("Machines this person can use"). The cloud stores the assignment per person (`drivebay_member_machines`). An assigned machine accepts that person's already-approved devices without a second approval: it asks the cloud, checks that the person is active, the device is registered to that person and approved, its key matches the registered key, and this machine is assigned. It always grants the user role with the owner's folders. On every later request the machine re-checks (about every 15 seconds) and drops the grant as soon as the assignment, the person, or the device is gone. Machines that are not assigned keep asking for an approval. Folder grants use machine `*` (all machines the person can use) or one machine id.

**Main device and per-machine folders (3.39.2).** The owner has one main device (a computer, never a phone; `drivebay_network_settings`, action `set-main-device`). It holds the Shared folder and each person's private folder, and it trusts a person's approved devices by default (the host sees it as a `main` machine row). Other machines are opt-in assignments. Shared and the private folder can be switched off per machine with a machine-specific grant row whose access is `none` (data is kept). Moving the main device: on the new computer, `Move folders here` pulls `/api/link/network-folders/{manifest,chunk,retire}` from the old main device (owner admin token only), verifies sizes and SHA-256, switches the main device, then retires the old copy only if it still matches what was verified; `Start with empty folders` just creates empty folders and switches.

The cloud API (`api/members.php`) stores invites, membership, user-join wraps (not the password), grants, and member devices. File access is enforced on each DriveBay machine's WebDAV and explorer routes.

## Shared folders (for everyone else)

Nothing is shared with people who are not your own trusted machines until you add a folder. Each folder is read-only or read-write. **Hide this machine** keeps it off the other machines' lists. The WebDAV server on this PC (`/dav/`) checks the list itself. A folder that is not on the list is not listed and is not readable. A read-only folder rejects upload, delete, and rename. Remote access (port forward, read-only or read-and-write, time limit) is unchanged.

## 6-digit code

The code still works for sharing the shared folders with someone else's device. It expires in 10 minutes and locks after five wrong tries. It never grants whole-drive access.

## Mounts

Each other machine becomes its own network drive. The name the person sees is that computer's display name, for example Aaron's Mac Mini. It is kept short. If two machines share a name, the second becomes Aaron's Mac Mini 2. A phone uses the name it sends on `X-Drivebay-Phone-Name`, unless you typed a drive name. Drivebay does not show a drive letter in Settings or the tray.

- Windows: `net use` still needs a letter. The first linked machine uses P. The next machine uses the next free letter. C is never used. The letter is not shown in Drivebay. Explorer shows the computer name from `_LabelFromReg` on that drive's MountPoints2 key. Explorer also draws the letter in parentheses, as in Aaron's Mac Mini (P:). `ShowDriveLettersFirst` can hide letters, but it hides them for every drive on the PC, including C:. Drivebay does not set it. There is no per-drive switch that removes the letter from Explorer.
- macOS: `mount_webdav -v` uses the computer name when this is a desktop session and `mount_webdav` is installed. Otherwise `rclone mount --volname` uses that name. The folder is `~/Drivebay/<computer name>`.
- Linux: `gio mount` when `DISPLAY` or `WAYLAND_DISPLAY` is set and a D-Bus session is up. The file manager name is the WebDAV display name, which is the computer name. Otherwise `rclone mount --volname`, same desktop check as phone-as-drive in 3.36.7, and the folder is `~/Drivebay/<computer name>`.

Phone-as-drive from 3.36.6 and 3.36.7 is unchanged aside from this name. The code or token is still the WebDAV password, and a blank drive name still uses the name the phone sends.

## Phones

The Android app in this repo has the same account buttons, a hidden switch, per-folder read-only or read-write, and My devices. Connect asks for the code, then lists that PC's shared folders inside the app. Android does not create an operating-system drive letter. PCs mount the phone with the existing phone-as-drive WebDAV port.

## Cloud API

`server/cloud-api/` is the PHP and MySQL API for HostGator. See `server/cloud-api/DEPLOY.md`. It is not deployed from this repository.
