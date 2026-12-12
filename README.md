# ClipSync

A small, from-scratch "Phone Link" alternative for connecting a **Linux laptop** and an **Android phone** (tested on a Samsung S24+). Built as a learning project, so it uses its own protocol instead of reusing KDE Connect.

**Goals (in order):**
1. Clipboard sync between Linux and Android
2. Local file transfer
3. Wi-Fi first, Bluetooth as a later fallback

## Status

| Milestone | State |
|---|---|
| M1: plain TCP "Hello World!" | done |
| M1.5: two-way JSON `hello` / `hello_ack` | done |
| M3: TLS with certificate fingerprint pinning | done |
| M2: pairing (QR code + one-time token) | next |
| mDNS discovery | planned |
| Clipboard sync | planned |
| File transfer | planned |
| Bluetooth fallback | planned |

## How it works

```
Android app  ==== TLS over TCP :7777 ====>  Linux server (Python asyncio)
   [4-byte big-endian length][UTF-8 JSON body]
```

- **Framing:** every message is a 4-byte big-endian length followed by that many bytes of JSON. The server drops connections announcing a message over 1,000,000 bytes.
- **Messages (v1):**
    - phone sends `{"type":"hello","version":1,"name":"<phone model>"}`
    - server replies `{"type":"hello_ack","version":1,"name":"linux-laptop"}`
    - anything else gets `{"type":"error","reason":"unknown type"}`
- **Encryption:** the server presents a self-signed certificate. The phone does not trust certificate authorities. Instead it pins the **SHA-256 fingerprint** of the laptop's certificate and aborts the handshake if the certificate presented doesn't match.

### Security model

What it protects against today:
- **Eavesdropping and tampering:** the connection is encrypted and integrity-protected.
- **Server impersonation:** an attacker can't forge the laptop without its private key (`key.pem`), and a different certificate has a different fingerprint, so the phone rejects it.

What it does **not** protect against yet:
- **Unknown clients:** the laptop doesn't verify the phone, so anyone who can reach port 7777 can connect. Pairing (next milestone) fixes this.
- **A stolen `key.pem`:** keep it private (`chmod 600`, gitignored).
- **A wrongly obtained fingerprint:** only enter a fingerprint you read from your own laptop. Never paste the one from a mismatch error just to make it go away.

## Repository layout

```
ClipSync/
├── server.py            # Linux TLS server
├── cert.pem             # server certificate (public)
├── key.pem              # server private key (NEVER commit; in .gitignore)
└── android/             # Android Studio project (Kotlin, Views)
    └── app/src/main/
        ├── AndroidManifest.xml
        └── java/.../MainActivity.kt
```

## Requirements

- **Laptop:** Linux, Python 3.8+ (standard library only), `openssl`
- **Phone:** Android (tested on Android 17), debugging enabled
- **Dev machine:** Android Studio
- Laptop and phone on the **same Wi-Fi network**

## Setup

### 1. Create the server identity (once)

```bash
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 \
  -nodes -keyout key.pem -out cert.pem -days 3650 -subj "/CN=clipsync-laptop"
chmod 600 key.pem
echo "key.pem" >> .gitignore
```

Re-running this creates a brand-new identity, so the fingerprint changes and the phone must be updated.

### 2. Firewall

Only allow your phone (or home subnet) to reach the port:

```bash
sudo ufw allow from 192.168.1.5 to any port 7777 proto tcp
# or the whole subnet, if the phone's IP changes:
# sudo ufw allow from 192.168.1.0/24 to any port 7777 proto tcp
```

An IP rule is noise reduction, not authentication.

### 3. Run the server

```bash
python3 -u server.py
```

Expected startup output:

```
listening (TLS) on 0.0.0.0:7777
fingerprint: AB:CD:EF:...
```

Copy the fingerprint. Find the laptop's LAN IP with `hostname -I`.

### 4. Build the Android app

- Create the project with the **Empty Views Activity** template (Kotlin).
- Manifest permissions, above `<application>`:

```xml
<uses-permission android:name="android.permission.INTERNET" />
<uses-permission android:name="android.permission.ACCESS_LOCAL_NETWORK" />
```

- `MainActivity.kt` builds a small UI in code: a laptop IP field, a fingerprint field, a **Send hello** button, and a status line. Both fields are saved with `SharedPreferences`. The fingerprint check ignores colons, spaces and case, and complains clearly if the value isn't 64 hex characters.
- On Android 17+ (API 37) the app requests `ACCESS_LOCAL_NETWORK` at launch. Accept the prompt.

### 5. Test

1. Paste the server's fingerprint into the app (send it to yourself, don't type it) and tap **Send hello**.
2. Expected app status: `Reply: {"type":"hello_ack","version":1,"name":"linux-laptop"}`
3. Negative test: change one character of the fingerprint. You should get `fingerprint mismatch`, which is the pinning working.

## Troubleshooting

| Symptom | Likely cause / fix |
|---|---|
| App times out (`failed to connect ... after 3000ms`), server prints nothing | Packets aren't arriving. On Android 17, check the `ACCESS_LOCAL_NETWORK` permission, then firewall and router (below) |
| `Connection refused` | Server isn't running, or the IP/port is wrong |
| Server log: `bad message: message too large (369295618)` | The client is doing TLS but the server is plain TCP. An old server instance is running or `ssl=ctx` is missing. `pkill -f server.py`, restart |
| App: `fingerprint mismatch: AB:CD...` | The pinned value doesn't match the certificate the server presents. Re-copy the server's `fingerprint:` line, or check that `cert.pem` wasn't regenerated |
| App: `entered fingerprint is not valid` | The field is empty or isn't 64 hex characters |
| Server seems silent | Its output is in another terminal. Run `tty`, or restart it in the window you're watching |
| `Address already in use` | Another process owns 7777: `sudo ss -tlnp \| grep 7777` |

**If the phone times out, in order:**
1. **Android local network permission.** Apps targeting API 37 are blocked from LAN access without `ACCESS_LOCAL_NETWORK`, and TCP just times out. Declare and request it (or temporarily set `targetSdk = 36`).
2. **Firewall.** `sudo ufw status verbose`, and `sudo dmesg | grep -i "UFW BLOCK" | tail`.
3. **Do packets arrive at all?** `sudo tcpdump -ni any port 7777` while tapping the button.
4. **Router client isolation.** Try the phone's hotspot with the laptop connected to it.
5. **Rule out the app.** Run `python3 -m http.server 7777` and open `http://<laptop-ip>:7777` in the phone browser.

Notes:
- `nc -zv <ip> 7777` from the laptop only proves something is listening locally. It skips the firewall.
- Wireless debugging working only proves laptop-to-phone connectivity.
- `openssl s_client -connect <ip>:7777 </dev/null` is a quick way to see the certificate and confirm the server speaks TLS.

## Roadmap

- [x] **M1:** plain TCP "Hello World!"
- [x] **M1.5:** two-way JSON `hello` / `hello_ack`
- [x] **M3:** TLS with fingerprint pinning
- [ ] **M2: pairing:**
    - `server.py --pair` shows a QR code with fingerprint, IP, port and a one-time token (expires in about two minutes, single use)
    - the phone scans it, connects over pinned TLS, and sends the token
    - the server stores a **hash** of a new long-term secret per device and returns the secret once
    - every later connection starts by authenticating with device ID and secret (constant-time comparison); unauthenticated connections are dropped before any other message is processed
    - later option: Keystore-backed mutual TLS instead of a shared secret
- [ ] **mDNS discovery** (`_clipsync._tcp`) so the phone finds the laptop without typing an IP
- [ ] **Clipboard, Linux to phone** (writing the clipboard from the background is allowed on Android)
- [ ] **Clipboard, phone to Linux** (background reads are blocked since Android 10, so start with a share sheet or Quick Settings tile)
- [ ] **File transfer** on a separate connection with progress
- [ ] **Bluetooth fallback** (RFCOMM for small messages, BLE for discovery)

## Design notes

- **Linux clipboard:** X11 is simple. Wayland needs a data-control protocol that GNOME doesn't implement. Plan: one clipboard interface with several backends (X11, wlroots/KDE data-control, a small GNOME Shell extension over D-Bus, and a manual "send clipboard" mode that works everywhere), picked at runtime from `XDG_SESSION_TYPE` and `XDG_CURRENT_DESKTOP`.
- **Android clipboard:** background reads are blocked since Android 10, and One UI battery management may kill background services.
- **Local network access:** Android 17 gates LAN access behind a runtime permission. `NsdManager` offers a system picker as an alternative for discovery.
- **Message evolution:** future types include `ping`/`pong`, `clipboard`, `file_offer`, `file_accept`, `file_reject`, with file bytes on a separate connection.

## License

TBD