# ClipSync

A small, from-scratch "Phone Link" alternative for connecting a **Linux laptop** and an **Android phone** (tested on a Samsung S24+). Built as a learning project.

**Goals (in order):**
1. Clipboard sync between Linux and Android
2. Local file transfer
3. Connection over Wi-Fi first, Bluetooth as a later fallback

## Status

**Milestone 1 (in progress):** an Android test app sends a fixed `Hello World!` message to a Linux server over plain TCP. No TLS, discovery, or pairing yet.

## How it works (v0)

```
Android app  ──── TCP :7777 ────▶  Linux server
   [4-byte big-endian length][UTF-8 message body]
```

- **Framing:** every message is a 4-byte big-endian length followed by that many bytes of body.
- **Port:** `7777`
- **Safety limit:** the server drops connections that announce a message over 1,000,000 bytes.

## Repository layout

```
ClipSync/
├── server.py            # Linux listener
└── android/             # Android Studio project (Kotlin, Views)
    └── app/src/main/
        ├── AndroidManifest.xml
        └── java/.../MainActivity.kt
```

## Requirements

- **Laptop:** Linux, Python 3.8+ (standard library only)
- **Phone:** Android, USB or wireless debugging enabled
- **Dev machine:** Android Studio
- Laptop and phone on the **same Wi-Fi network**

## Setup

### 1. Run the server

```bash
python3 -u server.py
```

The `-u` flag disables output buffering so messages show up immediately. Find the laptop's LAN IP and open the port if you use `ufw`:

```bash
hostname -I
sudo ufw allow 7777/tcp
```

### 2. Build the Android app

- Create the project with the **Empty Views Activity** template (Kotlin).
- Add to `AndroidManifest.xml`, above `<application>`:

```xml
<uses-permission android:name="android.permission.INTERNET" />
<uses-permission android:name="android.permission.ACCESS_LOCAL_NETWORK" />
```

- `MainActivity.kt` builds a minimal UI in code (IP field, button, status text). On button tap, it opens a socket to `<laptop-ip>:7777`, sends `Hello World!` with the length prefix, and shows `Sent!` or the error.
- On Android 17+ (API 37), the app requests the `ACCESS_LOCAL_NETWORK` permission at launch. Accept the prompt.

### 3. Test

1. Start `server.py` and keep its terminal visible.
2. Run the app on the phone, enter the laptop IP, tap **Send Hello World!**
3. Expected server output:

```
connection from ('192.168.1.x', 12345)
received: Hello World!
disconnected
```

## Troubleshooting

| Symptom | Likely cause / fix |
|---|---|
| App says `failed to connect ... after 3000ms` and the server prints nothing | The packets aren't arriving. See the checks below. |
| `Connection refused` | Server isn't running, or the IP/port is wrong |
| Server seems silent but `nc -zv` succeeds | The server is printing in a different terminal window. Run `tty` to check, or restart it in the terminal you're watching |
| `Address already in use` | Another process owns port 7777. Check with `sudo ss -tlnp \| grep 7777` |

**If the phone times out, check in this order:**

1. **Android local network permission.** On Android 17+, apps targeting API 37 are blocked from LAN access by default and TCP just times out. Declare and request `ACCESS_LOCAL_NETWORK`, or temporarily set `targetSdk = 36`.
2. **Firewall.** `sudo ufw status verbose` should show `7777/tcp ALLOW`. Check for drops with `sudo dmesg | grep -i "UFW BLOCK" | tail`.
3. **See if packets arrive at all:** `sudo tcpdump -ni any port 7777` while tapping the button. Nothing shown means they never reach the laptop.
4. **Router client isolation** (AP isolation) can block device-to-device traffic. Try the phone's hotspot with the laptop connected to it.
5. **Rule out the app:** stop the server, run `python3 -m http.server 7777`, and open `http://<laptop-ip>:7777` in the phone browser.

Notes:
- `nc -zv <ip> 7777` from the laptop only proves something is listening. A local connection skips the firewall, so it doesn't prove the phone can reach it.
- Wireless debugging working only proves laptop → phone connectivity, not phone → laptop.

## Roadmap

- [x] **M0:** Choose stack and protocol framing
- [ ] **M1:** Plain TCP "Hello World!" from the phone to the laptop
- [ ] **M1.5:** Server sends an ack back so the app can display it (two-way messaging)
- [ ] **M2:** mDNS discovery (`_clipsync._tcp`) and pairing with pinned certificate fingerprints
- [ ] **M3:** TLS (mutual, self-signed certs)
- [ ] **M4:** Clipboard sync, Linux → phone
- [ ] **M5:** Clipboard sync, phone → Linux (share sheet or Quick Settings tile first; background reading is restricted since Android 10)
- [ ] **M6:** File transfer on a separate connection with progress
- [ ] **M7:** Bluetooth fallback (RFCOMM for small messages, BLE for discovery)

## Design notes

- **Message format:** JSON with a `type` and `version` field is planned for v1 (e.g. `hello`, `ping`/`pong`, `clipboard`, `file_offer`).
- **Identity:** each device will generate a self-signed certificate on first run. Its SHA-256 fingerprint is the device ID.
- **Pairing:** the Linux side shows a QR code or PIN, and both sides pin each other's fingerprint.
- **Linux clipboard:** X11 is simple. Wayland needs `wl-clipboard` or `wlr-data-control`, and GNOME may need a Shell extension.
- **Android clipboard:** background reads are blocked since Android 10, and One UI's battery management may kill the background service.
- **Local network access:** Android 17 gates LAN access behind a runtime permission. A system picker via `NsdManager` is an alternative for discovery.

## License

TBD
