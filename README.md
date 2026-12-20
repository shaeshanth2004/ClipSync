# ClipSync

A small, from-scratch "Phone Link" alternative for connecting a **Linux laptop** and an **Android phone** (tested on a Samsung S24+). Built as a learning project, so it uses its own protocol instead of reusing KDE Connect.

**Goals (in order):**
1. Clipboard sync between Linux and Android
2. Local file transfer
3. Wi-Fi first, Bluetooth as a later fallback

## Status

| Milestone | State |
|---|---|
| Plain TCP "Hello World!" | done |
| Two-way JSON `hello` / `hello_ack` | done |
| TLS with certificate fingerprint pinning | done |
| Server: pairing, authe-ntication, forget, auto-generated identity | done, tested with `test_client.py` |
| Android: device list, pairing screen, Connect, Forget | done, verified on device |
| mDNS discovery | done |
| Clipboard sync | planned |
| File transfer | planned |
| Bluetooth fallback | planned |

## How it works

```
Android app  ==== TLS over TCP :7777 ====>  Linux server (Python asyncio)
   [4-byte big-endian length][UTF-8 JSON body]

GNOME Shell extension / --send  ==== Unix socket ($XDG_RUNTIME_DIR/clipsync.sock, 0600) ====>  Linux server
   [newline-delimited JSON]
```

- **Framing:** every TCP message is a 4-byte big-endian length followed by that many bytes of JSON. Messages over 1,000,000 bytes are rejected.
- **Identity of the laptop:** a self-signed certificate. The phone doesn't trust certificate authorities. It saves the certificate's **SHA-256 fingerprint** during pairing and refuses to talk to any other certificate afterwards.
- **Identity of the phone:** a random device ID (created on first launch) plus a secret issued by the laptop during pairing. The laptop stores only a **hash** of the secret.
- **Persistent session:** the phone keeps a foreground service (`connectedDevice`) open with 15 s `ping`/`pong` keepalives, exponential backoff reconnect (1 s → 30 s), and instant wake-up when the default network returns.
- **Local control socket:** `server.py` opens an owner-only (`0600`) Unix socket at `$XDG_RUNTIME_DIR/clipsync.sock`. Both `python3 server.py --send` and the GNOME Shell extension push clipboard changes here, and the server broadcasts them to connected phones with echo suppression (`last_from_phone_hash`).

### Protocol

Every connection must start with `pair_request` or `auth`, or it is dropped (10 second limit for the first message).

| Message | Direction | Purpose |
|---|---|---|
| `pair_request` `{device_id, name, commit}` | phone → laptop | Start pairing. `commit` is SHA-256 (hex) of the phone's nonce |
| `pair_challenge` `{nonce}` | laptop → phone | Laptop's nonce |
| `pair_reveal` `{nonce}` | phone → laptop | Phone reveals its nonce (laptop checks it against `commit`) |
| `pair_ok` `{secret, server_name}` / `pair_denied` | laptop → phone | Result after the user confirms the code on the laptop |
| `auth` `{device_id, secret}` | phone → laptop | Every later connection starts with this |
| `auth_ok` / `auth_failed` | laptop → phone | Result |
| `hello` → `hello_ack` | phone → laptop | Basic liveness exchange (needs auth) |
| `forget` → `forget_ok` | phone → laptop | Removes this phone from the laptop (needs auth) |
| `error` `{reason}` | laptop → phone | Anything refused |

### Pairing and the 6-digit code

1. The phone connects over TLS and records the fingerprint the laptop presents (no secrets are sent at this point).
2. Commit, challenge, reveal: the phone commits to a random nonce first, the laptop answers with its own, then the phone reveals. Committing first stops a man-in-the-middle from grinding for a matching code.
3. Both sides compute the same code:
   `SHA-256("<server fingerprint>|<phone nonce>|<laptop nonce>|<device id>")`, take the first 4 bytes as a big-endian number, mod 1,000,000, zero-padded to 6 digits.
   The fingerprint is 64 uppercase hex characters without colons, and nonces are the lowercase hex strings exactly as sent.
4. The phone shows the code, the laptop terminal shows it too. If they match, type `y` on the laptop.
5. The laptop creates a 256-bit secret, stores its hash, and sends the secret to the phone once. The phone saves the fingerprint, IP and secret. From then on it connects automatically with no typing.

If someone sits between the phone and the laptop during pairing, the two sides see different fingerprints and therefore different codes. Answer `N`.

### Security model

Protected today:
- **Eavesdropping and tampering:** the connection is encrypted and integrity-protected.
- **Server impersonation:** the phone pins the saved fingerprint. If it ever changes, the app shows a warning instead of connecting (like SSH's "host key changed").
- **Unknown clients:** nothing works until a device pairs or authenticates. Pairing is closed by default, opens only for 120 seconds with `--pair`, closes again after one success, and handles one request at a time.
- **Man-in-the-middle during pairing:** defeated by the confirmation code with commit-then-reveal (about a 1 in 1,000,000 chance per attempt).
- **Stolen server data:** `paired.json` holds only secret hashes, is created owner-only (`600`), and is written atomically. Secrets are compared in constant time, and failed auth costs a 1 second delay.

Not covered yet:
- The phone stores its secret in app-private storage, not in the Android Keystore.
- No rate limiting beyond the 1 second delay, and no multi-user permissions.
- A stolen `key.pem` lets someone impersonate the laptop. Keep it private.
- Devices are found by typing an IP (mDNS discovery is next).

## Repository layout

```
ClipSync/
├── server.py                  # Linux TLS server, mDNS, Unix control socket, --send CLI
├── test_client.py             # Python stand-in for the phone, for testing the server
├── cert.pem, key.pem          # generated on first run (key.pem is secret)
├── paired.json                # generated: paired devices (secret hashes only)
├── client_state.json          # generated by test_client.py
├── gnome-extension/           # GNOME Shell extension (metadata.json, extension.js)
└── android/                   # Android Studio project (Kotlin, Views)
    └── app/src/main/java/com/example/clipsync/
        ├── MainActivity.kt             # UI: device list, pairing screen, Connect, Forget
        ├── Net.kt                      # TLS + pinning, pairing code, ClipSyncClient
        ├── DeviceStore.kt              # device ID + saved laptops (SharedPreferences)
        ├── Discovery.kt                # Android NSD mDNS discovery
        ├── UiKit.kt                    # Shared UI helpers and dark theme palette
        ├── ConnectButton.kt            # Circular Connect / Disconnect button
        ├── ClipSyncService.kt          # Foreground service holding the persistent TLS session
        ├── ClipboardSendActivity.kt    # Invisible focus-acquiring trampoline for clipboard reads
        ├── SendClipboardTileService.kt # Quick Settings tile launching ClipboardSendActivity
        └── ShareActivity.kt            # Android ACTION_SEND share-sheet target
```

`.gitignore` should contain `key.pem`, `cert.pem`, `paired.json` and `client_state.json`.

## Requirements

- **Laptop:** Linux, Python 3.8+ (standard library only), `openssl` (used once to create the certificate)
- **Phone:** Android (tested on Android 17), debugging enabled
- **Dev machine:** Android Studio
- Laptop and phone on the **same Wi-Fi network**

## Quick start

### 1. Run the server

```bash
python3 -u server.py --pair
```

On the first run it creates `cert.pem` and `key.pem` itself and prints:

```
No server identity found, generating a new one...
pairing is OPEN for 120 seconds
listening (TLS) on 0.0.0.0:7777
fingerprint: AB:CD:EF:...
```

Find the laptop's LAN IP with `hostname -I`, and allow the phone through the firewall:

```bash
sudo ufw allow from 192.168.1.5 to any port 7777 proto tcp
# or the whole subnet if the phone's IP changes:
# sudo ufw allow from 192.168.1.0/24 to any port 7777 proto tcp
```

An IP rule only reduces noise, it is not authentication.

### 2. Build and run the Android app

- Template: **Empty Views Activity** (Kotlin).
- Manifest permissions, above `<application>`:

```xml
<uses-permission android:name="android.permission.INTERNET" />
<uses-permission android:name="android.permission.ACCESS_LOCAL_NETWORK" />
```

- On Android 17+ (API 37) the app asks for `ACCESS_LOCAL_NETWORK` at launch. Accept it, otherwise LAN connections just time out.

### 3. Pair

1. In the app, enter the laptop IP and tap **Pair new laptop**.
2. A 6-digit code appears on the phone and in the server terminal.
3. If they match, type `y` on the laptop. The laptop appears in the app's list.

### 4. Use it

- **Connect** authenticates with the saved fingerprint and secret and sends a `hello`.
- **Forget** removes the phone from the laptop (the entry in `paired.json` is deleted) and then from the phone. If the laptop is offline, the app offers to remove it locally and shows the `--revoke` command to run later.

### Server commands

| Command | What it does |
|---|---|
| `python3 -u server.py` | Run the server (pairing closed) |
| `python3 -u server.py --pair` | Run with pairing open for 120 seconds |
| `python3 server.py --list` | List paired devices with last-seen times |
| `python3 server.py --revoke <id or prefix>` | Remove a paired device |

To start over completely: stop the server, delete `cert.pem key.pem paired.json`, and start it again. Every phone must then pair again, and old pairings will show the identity-changed warning.

## Testing the server without a phone

```bash
python3 -u server.py --pair        # terminal A
python3 test_client.py pair        # terminal B: compare codes, type y in terminal A
python3 test_client.py hello       # auth_ok, then hello_ack
python3 server.py --list           # shows the device
python3 test_client.py forget      # forget_ok, entry removed
```

Other checks: restart the server without `--pair` (pairing should be refused), run `--revoke` and then `hello` (should get `auth_failed`), and edit `fp` in `client_state.json` (should print `SERVER IDENTITY CHANGED!`).

## Android test checklist

1. Pair from the app, compare the codes, type `y`. The laptop shows up in the list.
2. **Connect** shows `Connected to linux-laptop`, and `--list` shows the phone.
3. **Forget** empties the list and `--list` shows nothing.
4. Pair again, run `--revoke <id>` on the laptop, tap **Connect**: the app says the laptop no longer recognizes the phone.
5. Pair again, then delete `cert.pem key.pem paired.json` and restart the server: **Connect** shows the identity-changed warning.

## Troubleshooting

| Symptom | Likely cause / fix |
|---|---|
| App times out, server prints nothing | Packets aren't arriving. On Android 17 check the `ACCESS_LOCAL_NETWORK` permission, then firewall and router (below) |
| `Connection refused` | Server isn't running, or wrong IP/port |
| `pairing is closed` | Start the server with `--pair` (the window lasts 120 seconds) |
| Server log: `message too large (369295618)` | A TLS client reached a plain-TCP server: an old server instance is still running. `pkill -f server.py` and restart |
| App: identity-changed warning, or test client: `SERVER IDENTITY CHANGED!` | The laptop's certificate is different from the one saved. Expected after regenerating `cert.pem`. Forget the laptop and pair again, but only if you trust the network |
| App: "no longer recognizes this phone" | The laptop's entry was revoked or `paired.json` was reset. Forget and pair again |
| `test_client.py`: `FileNotFoundError: client_state.json` | Not paired yet. Run `python3 test_client.py pair` first |
| Server seems silent | Output is in another terminal. Run `tty`, or restart it in the window you're watching |
| Pairing hangs on the laptop | The server waits at `[y/N]`. If the phone gave up, press Enter once to clear it |
| `openssl not found` on first run | `sudo apt install openssl` |
| `Address already in use` | Another process owns 7777: `sudo ss -tlnp \| grep 7777` |

**If the phone times out, in order:**
1. **Android local network permission** (API 37 blocks LAN access without it, and TCP just times out). Or temporarily set `targetSdk = 36`.
2. **Firewall:** `sudo ufw status verbose`, and `sudo dmesg | grep -i "UFW BLOCK" | tail`.
3. **Do packets arrive?** `sudo tcpdump -ni any port 7777` while tapping the button.
4. **Router client isolation:** try the phone's hotspot with the laptop connected to it.
5. **Rule out the app:** run `python3 -m http.server 7777` and open `http://<laptop-ip>:7777` in the phone browser.

Notes:
- `nc -zv <ip> 7777` from the laptop only proves something is listening locally (it skips the firewall).
- Wireless debugging working only proves laptop-to-phone connectivity.
- `openssl s_client -connect <ip>:7777 </dev/null` shows the certificate and confirms the server speaks TLS.


## Design notes

- **Linux clipboard:** X11 is simple. Wayland needs a data-control protocol that GNOME doesn't implement. Plan: one clipboard interface with several backends (X11, wlroots/KDE data-control, a small GNOME Shell extension over D-Bus, and a manual "send clipboard" mode that works everywhere), chosen at runtime from `XDG_SESSION_TYPE` and `XDG_CURRENT_DESKTOP`.
- **Android clipboard:** background reads are blocked since Android 10, and One UI battery management may kill background services.
- **Local network access:** Android 17 gates LAN access behind a runtime permission. `NsdManager` also offers a system picker as an alternative for discovery.
- **Message evolution:** future types include `ping`/`pong`, `clipboard`, `file_offer`, `file_accept`, `file_reject`, with file bytes on a separate connection.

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