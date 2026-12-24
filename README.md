# ClipSync

A small, from-scratch "Phone Link" alternative for connecting a **Linux laptop** and an **Android phone** (tested on a Samsung S24+ running Android 17 and Ubuntu with GNOME Shell 50 on Wayland). Built as a learning project, so it uses its own protocol instead of reusing KDE Connect.

**Goals (in order):**
1. Clipboard sync between Linux and Android
2. Local file transfer
3. Wi-Fi first, Bluetooth as a later fallback

**GNOME Shell Extension:** _[Install ClipSync on extensions.gnome.org (link coming soon)](https://extensions.gnome.org/)_ <!-- TODO: replace with published ClipSync extension URL -->
**Android App:** _[Download APK from Releases (link coming soon)](../../releases)_ <!-- TODO: replace with published release APK URL -->

---

## Quick start

> On GNOME, you do **not** need to run any Python commands manually — the GNOME Shell extension starts and manages the background server automatically. *(Non-GNOME users can still run `server/server.py` directly; see [Running without GNOME](#running-without-gnome-optional-cli) below.)*

### 1. Install the GNOME Shell extension (Linux laptop)

- **From GNOME Extensions (recommended):** _[Install ClipSync on extensions.gnome.org (link coming soon)](https://extensions.gnome.org/)_ <!-- TODO: replace with published ClipSync extension URL -->
- **Make sure system packages are installed:**
  ```bash
  sudo apt install openssl avahi-utils wl-clipboard   # use xclip instead of wl-clipboard on X11
  ```
- **Allow ClipSync through the firewall (if using `ufw`):**
  ```bash
  sudo ufw allow from 192.168.1.0/24 to any port 7777 proto tcp
  sudo ufw allow 5353/udp
  ```
- *(Manual install from source: copy `server/server_extension.js` as `extension.js` and `server/server.py` into `~/.local/share/gnome-shell/extensions/clipsync@shaeshanth2004.github.io/` alongside a `metadata.json` with `"shell-version": ["50"]`, log out and back in, then run `gnome-extensions enable clipsync@shaeshanth2004.github.io`.)*

### 2. Install the Android app (APK)

- Download the latest ClipSync APK from _[Releases (link coming soon)](../../releases)_ <!-- TODO: replace with published release APK URL --> and install it on your phone (you may need to allow "Install unknown apps" for your browser or file manager).
- Make sure your phone and laptop are on the **same Wi-Fi network**.
- On Android 17+ (API 37), allow **Local network** (`ACCESS_LOCAL_NETWORK`) when prompted, otherwise LAN connections and discovery are blocked.
- On Android 13+, allow **Notifications** (`POST_NOTIFICATIONS`) for the connection status and **Connected / File transferred** popup alerts.

---

## Usage guide

### Pairing a phone (first time)
1. **On the laptop:** click the ClipSync icon in the top bar → **Pair new phone…**. Pairing stays open for 120 seconds.
2. **On the phone:** open ClipSync, tap your laptop under **Nearby laptops** (or type its LAN IP), and tap **Pair new laptop**.
3. A 6-digit code (`XXX XXX`) appears on both screens. Tap **Yes, it matches** on the phone first, then click **Match — Pair** in the laptop dialog.
4. Once paired, the laptop appears under **Your laptops** and its IP updates automatically via mDNS.

### Connecting and disconnecting
- Tap the large circle button in the Android app to connect — it turns green when live and pops up a **Connected** notification. Tap it again (or tap **Disconnect** in the ongoing notification) to disconnect.
- While connected, ClipSync stays alive in the background and reconnects automatically after Wi-Fi drops or laptop restarts.

### Syncing the clipboard
- **Laptop → Phone (automatic):** copy text anywhere on your laptop while **Sync clipboard** is enabled in the top-bar menu — it is pushed straight to your phone's clipboard. You can also click **Send clipboard now** in the menu.
- **Phone → Laptop (one tap):** Android restricts background clipboard reads, so trigger a send using any of these:
  - **Quick Settings tile:** add the **Send clipboard** tile to Quick Settings and tap it from any app.
  - **Notification action:** pull down the notification shade and tap **Send clipboard** on the ClipSync notification.
  - **Share sheet:** select text in any app → **Share → Send to laptop**.
  - **In-app button:** open ClipSync and tap **Send clipboard to laptop**.
- Items marked sensitive by Android (such as passwords from supported password managers on Android 13+) are skipped automatically.

### Transferring files
- **Phone → Laptop** (saved to `~/Downloads/ClipSync/`):
  - **In-app:** tap **Send file to laptop** and pick one or more files.
  - **Share sheet:** select one or more photos, videos, or documents in Gallery / My Files → **Share → Send to laptop**.
  - You get a **File transferred** popup on the phone and a desktop notification on the laptop when done.
- **Laptop → Phone** (saved to `Downloads/ClipSync/` on the phone):
  - Make sure the phone is connected (green circle).
  - Click the ClipSync top-bar icon → **Send file…** and choose one or more files.
  - Tap the **File transferred** popup on your phone to open the saved file immediately.
- Existing files are never overwritten (collisions auto-rename like `photo (1).jpg`), and every transfer is SHA-256 verified before saving.

### Managing or removing devices
- **Switch laptops:** tap any laptop under **Your laptops** on the phone to select it.
- **Forget from phone:** tap **Forget** next to a laptop to remove it from both devices (if the laptop is offline, the app offers local removal).
- **Revoke from laptop:** open ClipSync top-bar menu → **Paired devices** → select the phone → **Revoke device**.

---

## Status

| Milestone | State |
|---|---|
| Plain TCP & two-way JSON `hello` / `hello_ack` | done |
| TLS with certificate fingerprint pinning | done |
| Pairing (6-digit SAS code, commit-then-reveal, two-sided confirmation), auth, forget, auto-generated identity | done |
| mDNS discovery (`_clipsync._tcp` via Avahi + Android `NsdManager`) | done |
| Persistent session (`ping`/`pong`, `connectedDevice` foreground service, backoff reconnect) | done |
| Two-way clipboard sync (GNOME Shell 50 extension, Quick Settings tile, notification action, Share sheet, in-app button) | done |
| Two-way local file transfer (Phone ↔ Laptop, raw binary streaming + SHA-256 verification) | done |
| Bluetooth fallback | planned |
| Keystore-backed phone secret / mutual TLS hardening | planned |

---

## How it works

```
Android app  ==== Persistent TLS session (:7777) ====>  Linux server (Python asyncio, stdlib only)
   [4-byte big-endian length][UTF-8 JSON body]
   • ping / pong keepalive, clipboard push/pull, file_offer announcements

Android app  ==== Dedicated TLS transfer (:7777) ====>  Linux server
   [JSON control envelopes] + [exact `size` raw binary bytes] + [file_done SHA-256]
   • role="transfer" leaves the persistent session untouched

GNOME Shell extension / CLI  ==== Unix socket ($XDG_RUNTIME_DIR/clipsync.sock, 0600) ====>  Linux server
   [newline-delimited JSON: clipboard changes & file offers]

mDNS discovery  <==== _clipsync._tcp (UDP 5353, Avahi ↔ Android NsdManager) ====>  LAN
```

- **Framing:** every JSON control message on TCP is a 4-byte big-endian length followed by that many bytes of UTF-8 JSON (max 1,000,000 bytes). File payloads stream as raw binary bytes (64 KiB chunks) between JSON envelopes — no Base64 overhead.
- **Identity of the laptop:** a self-signed EC certificate (`cert.pem`/`key.pem`, stored in `~/.local/share/clipsync/`). The phone doesn't trust certificate authorities — it pins the **SHA-256 fingerprint** during pairing and refuses to talk to any other certificate afterwards.
- **Identity of the phone:** a random device ID (UUID, created on first launch) plus a 256-bit secret issued by the laptop during pairing. The laptop stores only `sha256(secret)` in `~/.local/share/clipsync/paired.json` (mode `0600`).
- **Persistent session:** the phone keeps a foreground service (`connectedDevice`) open with 15 s `ping` / 10 s `pong` keepalives (45 s server idle timeout), exponential backoff reconnect (1 s → 30 s), and instant wake-up on network recovery.
- **Local control socket:** `server.py` opens an owner-only (`0600`) Unix socket at `$XDG_RUNTIME_DIR/clipsync.sock`. Echo suppression (`last_from_phone_hash`) stops phone-originated clipboard updates from bouncing back.

### Protocol

Every connection must start with `pair_request` or `auth` within 10 seconds, or it is dropped.

| Message | Direction | Purpose |
|---|---|---|
| `pair_request` `{device_id, name, commit}` | phone → laptop | Start pairing. `commit` is lowercase hex SHA-256 of the phone's nonce |
| `pair_challenge` `{nonce}` | laptop → phone | Laptop's 16-byte hex nonce |
| `pair_reveal` `{nonce}` | phone → laptop | Phone reveals its nonce (laptop checks against `commit`) |
| `pair_confirm` `{match}` | phone → laptop | Phone user's Yes/No answer to "does the code match?" |
| `pair_ok` `{secret, server_name}` / `pair_denied` | laptop → phone | Final result after the laptop user also confirms |
| `auth` `{device_id, secret, role?}` | phone → laptop | Starts every later connection. `role: "transfer"` runs a file transfer without replacing the persistent session |
| `auth_ok` `{name}` / `auth_failed` | laptop → phone | Auth result (`auth_failed` is delayed 1 s) |
| `ping` → `pong` | phone ↔ laptop | Session keepalive (also checks revocation) |
| `hello` → `hello_ack` | phone ↔ laptop | Basic liveness check |
| `clipboard` `{id?, text}` → `clipboard_ok` `{id?}` | both | Clipboard text sync (max 200,000 chars; laptop → phone is pushed over the open session) |
| `file_offer` `{id, name, size, mime}` | both | Phone → laptop on a transfer connection (answered with `file_accept` / `file_reject`), or laptop → phone on the persistent session |
| `file_pull` `{id}` → `file_data` `{id, name, size, mime}` | phone ↔ laptop | Phone opens a transfer connection to pull an offered laptop file |
| *(raw binary stream)* | sender → receiver | Exact `size` bytes streamed directly over TLS in 64 KiB chunks |
| `file_done` `{id, sha256}` → `file_ok` `{id, saved_as?, size?}` | sender ↔ receiver | End-to-end SHA-256 verification before committing `.part` / `IS_PENDING` to final destination |
| `forget` → `forget_ok` | phone ↔ laptop | Deletes the phone from `paired.json` |
| `error` `{id?, reason}` | laptop → phone | Anything refused or failed |

### Pairing and the 6-digit code

1. The phone connects over TLS without a pinned fingerprint and records the presented certificate (no secrets are sent yet).
2. Commit, challenge, reveal: the phone commits to a random 16-byte hex nonce first, the laptop answers with its own, then the phone reveals. Committing first stops a man-in-the-middle from grinding for a matching code.
3. Both sides compute the same 6-digit code:
   `SHA-256("<server fingerprint>|<phone nonce>|<laptop nonce>|<device id>")`, take the first 4 bytes as a big-endian unsigned integer, mod 1,000,000, zero-padded to 6 digits (`XXX XXX`).
   The fingerprint is 64 uppercase hex characters without colons, and nonces are lowercase hex strings exactly as sent.
4. **Phone confirms first** ("Does this match the code on your laptop?") and sends `pair_confirm`.
5. Only after the phone says yes does the **laptop** prompt to confirm.
6. On both yes, the laptop generates a 256-bit secret, stores its SHA-256 hash, closes the pairing window, and replies `pair_ok` with its hostname (`socket.gethostname()`). The phone saves `{name, ip, fingerprint, secret}`.

### Security model

**Protected today:**
- **Eavesdropping and tampering:** TLS 1.2+ encrypts and integrity-protects all control messages, clipboard text, and file bytes.
- **Server impersonation:** the phone pins the laptop's certificate SHA-256 fingerprint and warns instead of connecting if it ever changes.
- **Unknown clients:** pairing is closed by default (opens for 120 s when requested, closes after one success, one pairing at a time). All other traffic requires a paired `device_id` + secret checked in constant time (`hmac.compare_digest`), with a 1 s delay on failure.
- **Man-in-the-middle during pairing:** prevented by commit-then-reveal + two-sided 6-digit confirmation code.
- **File transfer safety:** filenames are sanitized to basenames (no `../../` path traversal, no hidden dotfiles, no control characters), existing files are never overwritten (`file (1).ext`), transfers write to hidden `.part` files (Linux) or `MediaStore` `IS_PENDING=1` entries (Android) and are deleted on any error or SHA-256 mismatch, and size is capped at 2 GiB with free-space checks on Linux. Outbound laptop files can only be registered via the owner-only (`0600`) local Unix socket and pulled once within 5 minutes by the connected device(s) they were offered to.
- **Sensitive clipboard items (Android 13+):** skips reading clipboard items marked `ClipDescription.EXTRA_IS_SENSITIVE`. Clipboard contents are never logged (sizes only).
- **Local storage hygiene:** `cert.pem`, `key.pem`, and `paired.json` live in `~/.local/share/clipsync/` (mode `0700` dir, `0600` files) — outside the repo and outside the GNOME extension folder so extension updates never wipe pairings.

**Not covered yet:**
- The phone stores its pairing secret in app-private `SharedPreferences`, not the Android Keystore.
- Paired devices auto-accept incoming files into `Downloads/ClipSync/` (never executed, non-executable `0644` on Linux).
- No rate limiting beyond the 1 s delay on `auth_failed`, and no mutual TLS yet.
- A stolen `key.pem` lets someone impersonate the laptop — keep `~/.local/share/clipsync/key.pem` private.

---

## Repository layout

```
ClipSync/
├── server/
│   ├── server.py              # Linux TLS server, mDNS (Avahi), Unix socket, CLI, file transfer
│   ├── server_extension.js    # GNOME Shell 50 extension source (install as extension.js)
│   └── test_client.py         # Python test client (pair, hello, clipboard, send-file, listen, forget)
├── app/
│   └── src/main/
│       ├── AndroidManifest.xml
│       └── java/com/example/clipsync/
│           ├── MainActivity.kt             # UI: device list, pairing, Connect toggle, send clipboard/file
│           ├── Net.kt                      # TLS pinning, SAS pairing, streaming file upload/download
│           ├── DeviceStore.kt              # device ID + saved laptops (SharedPreferences)
│           ├── Discovery.kt                # Android NSD mDNS discovery with LAN IPv4 subnet ranking
│           ├── ClipSyncService.kt          # Foreground service: persistent TLS session, alerts, file receive
│           ├── ClipboardSendActivity.kt    # Invisible focus-acquiring trampoline for clipboard reads
│           ├── SendClipboardTileService.kt # Quick Settings tile ("Send clipboard")
│           ├── ShareActivity.kt            # Share-sheet target (text → clipboard, files → ~/Downloads/ClipSync)
│           ├── UiKit.kt                    # Shared UI helpers and dark theme palette
│           └── ConnectButton.kt            # Circular Connect / Disconnect status button
├── README.md
└── .gitignore
```

Runtime files on Linux live in `~/.local/share/clipsync/` (`cert.pem`, `key.pem`, `paired.json`) and `$XDG_RUNTIME_DIR/clipsync.sock`.

## Requirements

- **Laptop:** Linux (GNOME Shell 50 for the extension), Python 3.8+ (standard library only), `openssl`, `avahi-utils` (`avahi-publish-service` for mDNS discovery), `wl-clipboard` (Wayland) or `xclip` (X11)
- **Phone:** Android (tested on Samsung S24+, Android 17 / API 37)
- Laptop and phone on the **same Wi-Fi network**

---

## Running without GNOME (optional CLI)

If you're not on GNOME (or want to run/test from a terminal), you can run `server/server.py` directly from your normal desktop session (not `sudo`, so `wl-copy` can access Wayland):

| Command | What it does |
|---|---|
| `python3 -u server/server.py` | Run the server (pairing closed) |
| `python3 -u server/server.py --pair` | Run with pairing open for 120 seconds |
| `python3 server/server.py --send` | Push current laptop clipboard to connected phones |
| `python3 server/server.py --send-file <path>` | Send a file to connected phones |
| `python3 server/server.py --list` | List paired devices with last-seen times |
| `python3 server/server.py --revoke <id or prefix>` | Remove a paired device |

Testing the server without a phone:

```bash
python3 -u server/server.py --pair                 # terminal A
python3 server/test_client.py pair                 # terminal B: confirm code on both sides
python3 server/test_client.py hello                # auth_ok, then hello_ack
python3 server/test_client.py clipboard hi         # sets laptop clipboard
python3 server/test_client.py send-file README.md  # uploads to ~/Downloads/ClipSync/
python3 server/test_client.py listen               # stays connected; receives clipboard & --send-file into ./received/
python3 server/server.py --list                    # shows the device
python3 server/test_client.py forget               # forget_ok, entry removed
```

To reset your server identity completely: stop the server, delete `~/.local/share/clipsync/{cert.pem,key.pem,paired.json}`, and restart. Paired phones will show the identity-changed warning until you forget and pair again.

## Troubleshooting

| Symptom | Likely cause / fix |
|---|---|
| App times out, server prints nothing | Check `ACCESS_LOCAL_NETWORK` on Android 17+, `sudo ufw status verbose`, and router client isolation |
| Nearby laptops stays empty | Check `sudo ufw allow 5353/udp` and `avahi-browse -rt _clipsync._tcp`. Note: already-paired laptops are intentionally hidden from "Nearby laptops" (their IP still refreshes automatically) |
| `Connection refused` | Server isn't running, or wrong IP/port |
| `pairing is closed` | Open pairing via **Pair new phone…** in the GNOME extension (or `server.py --pair` in CLI mode) |
| App: identity-changed warning | Laptop's `cert.pem` changed. Forget and pair again only if you trust the network |
| App: "no longer recognizes this phone" | Revoked or `paired.json` reset. Forget and pair again |
| `Address already in use` | Another process owns 7777: `sudo ss -tlnp \| grep 7777` |
| Stale mDNS announcers after a hard kill | `pkill avahi-publish-service` |

## License

MIT License

Copyright (c) 2026 Shaeshanth (@shaeshanth2004)

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
