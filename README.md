# ClipSync

A lightweight, from-scratch local **Linux ↔ Android** companion app for **clipboard sync** and **file transfer** over your own Wi-Fi network — no cloud, no account, and its own encrypted protocol built with Python's standard library, a GNOME Shell 50 extension, and native Kotlin.

- **GNOME Shell Extension:** Awaiting review on [extensions.gnome.org](https://extensions.gnome.org/) *(install with the 1-line command below in the meantime)* <!-- TODO: replace with published ClipSync extension URL -->
- **Android App (APK):** [Download from GitHub Releases](https://github.com/shaeshanth2004/ClipSync/releases)

---

## Quick start

> On GNOME, you don't need to run any Python commands manually — the extension starts and manages the background server automatically. *(Not on GNOME? See [Running without GNOME](#running-without-gnome-optional-cli).)*

### 1. Laptop (Linux + GNOME 50)

1. Install the **ClipSync** GNOME Shell extension *(Awaiting review on extensions.gnome.org)*:
   ```bash
   curl -fsSL -o /tmp/clipsync.zip https://github.com/shaeshanth2004/ClipSync/releases/latest/download/clipsync@shaeshanth2004.github.io.shell-extension.zip && gnome-extensions install --force /tmp/clipsync.zip && rm -f /tmp/clipsync.zip
   ```
2. **Log out and log back in** (required on Wayland so GNOME loads the new extension), then enable it via the **Extensions** app or:
   ```bash
   gnome-extensions enable clipsync@shaeshanth2004.github.io
   ```
3. Install required system tools (Python 3.8+ stdlib only, no `pip` packages):
   ```bash
   sudo apt install openssl avahi-utils wl-clipboard   # use xclip instead of wl-clipboard on X11
   ```
4. Allow ClipSync through the firewall (if using `ufw`):
   ```bash
   sudo ufw allow 7777/tcp    # TLS sync & file transfers
   sudo ufw allow 5353/udp    # mDNS local discovery
   ```

### 2. Phone (Android)

1. Download and install the latest **APK** from [GitHub Releases](https://github.com/shaeshanth2004/ClipSync/releases).
2. Connect your phone and laptop to the **same Wi-Fi network**.
3. Allow **Local network** (`ACCESS_LOCAL_NETWORK` on Android 17+) and **Notifications** (`POST_NOTIFICATIONS` on Android 13+) when prompted.

---

## Usage guide

### Pair (one-time setup)
1. **Laptop:** click the ClipSync top-bar icon → **Pair new phone…** (stays open for 120 s).
2. **Phone:** open ClipSync, tap your laptop under **Nearby laptops** (or enter its LAN IP), and tap **Pair new laptop**.
3. Confirm the 6-digit code (`XXX XXX`) matches on the **phone first**, then click **Match — Pair** on the **laptop**.

### Connect
- Tap the circular button in ClipSync to connect — it turns green and pops up a **Connected** notification. Tap again (or **Disconnect** in the ongoing notification) to stop.
- Reconnects automatically after Wi-Fi switches or laptop restarts, and refreshes the laptop's IP via mDNS.

### Clipboard sync
- **Laptop → Phone (automatic):** copy text anywhere on your laptop while **Sync clipboard** is on in the top-bar menu, or click **Send clipboard now**.
- **Phone → Laptop (one tap):** since Android blocks background clipboard reads, send via any of:
  - **Quick Settings tile:** add **Send clipboard** to Quick Settings and tap it from any app.
  - **Notification action:** tap **Send clipboard** on the ongoing ClipSync notification.
  - **Share sheet:** select text → **Share → Send to laptop**.
  - **In-app:** tap **Send clipboard to laptop**.
- Clips marked sensitive by Android (e.g. passwords on Android 13+) are skipped automatically.

### File transfer
- **Phone → Laptop** *(saved to `~/Downloads/ClipSync/`)*:
  - Tap **Send file to laptop** in the app, or select one or more files in Gallery / My Files → **Share → Send to laptop**.
- **Laptop → Phone** *(saved to `Downloads/ClipSync/`)*:
  - With the phone connected, click ClipSync in the top bar → **Send file…** and pick one or more files.
  - Tap the **File transferred** popup notification on your phone to open the file.
- Files stream as raw binary bytes (64 KiB chunks, up to 2 GiB), auto-rename on collision (`photo (1).jpg`), and are SHA-256 verified before saving.

### Manage devices
- **Switch laptops:** tap a laptop in **Your laptops** on the phone.
- **Forget:** tap **Forget** on the phone (removes from both devices), or **Paired devices → Revoke device** from the GNOME top-bar menu.

---

## Features & roadmap

- [x] Self-signed TLS 1.2+ with certificate fingerprint pinning (no CAs)
- [x] Two-sided 6-digit SAS pairing (commit-then-reveal) + hashed per-device secrets
- [x] Automatic LAN discovery (`_clipsync._tcp` via Avahi & Android `NsdManager`)
- [x] Persistent background session (`ping`/`pong`, exponential backoff reconnect)
- [x] Two-way clipboard sync (GNOME Shell 50 extension, Quick Settings tile, notification action, Share sheet)
- [x] Two-way file transfer (raw binary streaming, SHA-256 verification, popup notifications)
- [ ] Bluetooth fallback (RFCOMM + BLE discovery)
- [ ] Android Keystore secret storage & mutual TLS

---

## Architecture & security

```text
Android app  ==== Persistent TLS session (:7777) ====>  Linux server (Python asyncio)
   [4-byte length][UTF-8 JSON]  •  ping/pong, clipboard, file_offer

Android app  ==== Dedicated TLS transfer (:7777) ====>  Linux server
   [JSON control] + [exact `size` raw bytes] + [file_done SHA-256]  (role="transfer")

GNOME extension / CLI  ==== Unix socket ($XDG_RUNTIME_DIR/clipsync.sock, 0600) ====>  Linux server

mDNS discovery  <==== _clipsync._tcp (UDP 5353, Avahi ↔ Android NsdManager) ====>  LAN
```

**Protected today:**
- **In-transit encryption & integrity:** TLS 1.2+ with pinned laptop certificate SHA-256 fingerprint (warns on identity change like SSH).
- **Authentication & pairing:** pairing is closed by default (120 s window, single-use, commit-then-reveal 6-digit SAS code confirmed on both sides). All subsequent connections authenticate with `device_id` + 256-bit secret checked via `hmac.compare_digest` (1 s delay on failure).
- **File safety:** filenames sanitized to basenames (no path traversal or dotfiles), never overwrites existing files, writes to hidden `.part` / `MediaStore` `IS_PENDING=1` and deletes on any error or SHA-256 mismatch, 2 GiB cap + free-space check. Outbound laptop files can only be registered over the owner-only (`0600`) Unix socket and pulled once within 5 minutes by the connected device(s) offered to.
- **Local hygiene:** `cert.pem`, `key.pem`, and `paired.json` live in `~/.local/share/clipsync/` (`0700` dir, `0600` files) — outside the repo and outside the GNOME extension folder so extension updates never wipe pairings. Clipboard contents are never logged.

**Not covered yet:**
- The phone stores its pairing secret in app-private `SharedPreferences` rather than the Android Keystore.
- Paired devices auto-accept incoming files into `Downloads/ClipSync/` (saved non-executable, never auto-opened).
- No rate limiting beyond the 1 s delay on failed auth, and no mutual TLS yet. Keep `~/.local/share/clipsync/key.pem` private.

<details>
<summary><strong>Wire protocol &amp; 6-digit code details</strong></summary>

Every TCP connection must send `pair_request` or `auth` within 10 s (max JSON frame size: 1,000,000 bytes).

| Message | Direction | Purpose |
|---|---|---|
| `pair_request` `{device_id, name, commit}` | phone → laptop | Start pairing (`commit` = lowercase hex SHA-256 of phone nonce) |
| `pair_challenge` `{nonce}` | laptop → phone | Laptop's 16-byte hex nonce |
| `pair_reveal` `{nonce}` | phone → laptop | Phone reveals nonce (verified against `commit`) |
| `pair_confirm` `{match}` | phone → laptop | Phone user confirms the 6-digit code |
| `pair_ok` `{secret, server_name}` / `pair_denied` | laptop → phone | Result after laptop user also confirms |
| `auth` `{device_id, secret, role?}` | phone → laptop | Authenticate session, or `role: "transfer"` for a separate file stream |
| `auth_ok` `{name}` / `auth_failed` | laptop → phone | Auth result (`auth_failed` delayed 1 s) |
| `ping` → `pong` | phone ↔ laptop | 15 s keepalive + revocation check (45 s idle timeout) |
| `hello` → `hello_ack` | phone ↔ laptop | Basic liveness check |
| `clipboard` `{id?, text}` → `clipboard_ok` `{id?}` | both | Clipboard text sync (max 200,000 chars) |
| `file_offer` `{id, name, size, mime}` | both | Phone → laptop (answered `file_accept` / `file_reject`), or laptop → phone on session |
| `file_pull` `{id}` → `file_data` `{id, name, size, mime}` | phone ↔ laptop | Pull an offered laptop file on a transfer connection |
| *(raw binary stream)* | sender → receiver | Exact `size` bytes streamed in 64 KiB chunks |
| `file_done` `{id, sha256}` → `file_ok` `{id, saved_as?, size?}` | sender ↔ receiver | SHA-256 verification before atomic commit |
| `forget` → `forget_ok` | phone ↔ laptop | Remove phone from `paired.json` |
| `error` `{id?, reason}` | laptop → phone | Refused or failed request |

**6-digit SAS code:**
`SHA-256("<SERVER_FP>|<nonce_p>|<nonce_s>|<device_id>")` → first 4 bytes as big-endian unsigned int mod `1,000,000`, zero-padded (`XXX XXX`). `SERVER_FP` is 64 uppercase hex chars without colons; nonces are lowercase hex as sent.

</details>

<details>
<summary><strong>Repository layout</strong></summary>

```text
ClipSync/
├── server/
│   ├── server.py              # Linux TLS server, mDNS (Avahi), Unix socket, CLI, file transfer
│   ├── server_extension.js    # GNOME Shell 50 extension source (packaged as extension.js)
│   └── test_client.py         # Standalone Python test client
└── app/src/main/
    ├── AndroidManifest.xml
    └── java/com/example/clipsync/
        ├── MainActivity.kt             # UI: device list, pairing, Connect toggle, send clipboard/file
        ├── Net.kt                      # TLS pinning, SAS pairing, streaming file upload/download
        ├── DeviceStore.kt              # Device ID & paired laptops (SharedPreferences)
        ├── Discovery.kt                # Android NSD mDNS discovery with LAN IPv4 subnet ranking
        ├── ClipSyncService.kt          # Foreground service: persistent session, alerts, file receiver
        ├── ClipboardSendActivity.kt    # Focus-acquiring trampoline for clipboard reads
        ├── SendClipboardTileService.kt # Quick Settings tile ("Send clipboard")
        ├── ShareActivity.kt            # Share-sheet target (text & single/multiple files)
        ├── UiKit.kt                    # Shared UI helpers & dark palette
        └── ConnectButton.kt            # Circular Connect / Disconnect button
```

</details>

---

## Running without GNOME (optional CLI)

If you're not on GNOME (or want to test from a terminal), run `server/server.py` from your normal desktop session (not `sudo`):

| Command | Action |
|---|---|
| `python3 -u server/server.py` | Start server (pairing closed) |
| `python3 -u server/server.py --pair` | Start server with pairing open for 120 s |
| `python3 server/server.py --send` | Push laptop clipboard to connected phones |
| `python3 server/server.py --send-file <path>` | Send a file to connected phones |
| `python3 server/server.py --list` | List paired devices |
| `python3 server/server.py --revoke <id>` | Revoke a paired device (ID or unique prefix) |

<details>
<summary><strong>Manual extension install &amp; local CLI testing</strong></summary>

**Manual GNOME extension install:** copy `server/server_extension.js` (as `extension.js`) and `server/server.py` into `~/.local/share/gnome-shell/extensions/clipsync@shaeshanth2004.github.io/` with a `metadata.json` (`"shell-version": ["50"]`), log out and back in, then run `gnome-extensions enable clipsync@shaeshanth2004.github.io`.

**Test without a phone:**
```bash
python3 -u server/server.py --pair                 # terminal A
python3 server/test_client.py pair                 # terminal B
python3 server/test_client.py clipboard "hello"
python3 server/test_client.py send-file README.md
python3 server/test_client.py listen               # receives clipboard & --send-file into ./received/
python3 server/test_client.py forget
```

**Reset identity completely:** stop the server, delete `~/.local/share/clipsync/{cert.pem,key.pem,paired.json}`, and restart.

</details>

---

## Troubleshooting

| Symptom | Likely cause / fix |
|---|---|
| App times out, server prints nothing | Check **Local network** permission on Android 17+, `sudo ufw status verbose`, and router client isolation |
| Nearby laptops stays empty | Allow `sudo ufw allow 5353/udp` and verify `avahi-browse -rt _clipsync._tcp`. Already-paired laptops are hidden here (their IP refreshes automatically) |
| `Connection refused` | Server isn't running, or wrong IP/port |
| `pairing is closed` | Open pairing via **Pair new phone…** in the GNOME extension (or `--pair` in CLI mode) |
| Identity-changed warning | Laptop's `cert.pem` changed — forget and pair again only if you trust the network |
| "No longer recognizes this phone" | Revoked or `paired.json` reset — forget and pair again |
| `Address already in use` | Another process owns 7777: `sudo ss -tlnp \| grep 7777` |
| Stale mDNS announcers after a hard kill | `pkill avahi-publish-service` |

---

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
