import argparse, asyncio, hashlib, hmac, json, os, secrets, shutil, socket, ssl, struct, subprocess, time
from datetime import datetime, timezone

MAX_CLIPBOARD_CHARS = 200_000
PHONE_CONFIRM_TIMEOUT = 90   # seconds the phone user has to answer
MAX_MSG = 1_000_000
CERT, KEY = "cert.pem", "key.pem"
DB_PATH = "paired.json"
PORT = 7777
SERVICE_TYPE = "_clipsync._tcp"
SERVER_NAME = socket.gethostname()   # was "linux-laptop": now each laptop has a recognizable name
FIRST_MSG_TIMEOUT = 10   # seconds a new connection has to send its first message
PAIRING_WINDOW = 120     # seconds pairing stays open after --pair

pairing_open_until = 0.0
pair_lock = None         # created in main() (needs the running event loop)
SERVER_FP = ""           # 64 uppercase hex chars, set in main()


# ---------- framing ----------
async def read_msg(reader):
    (length,) = struct.unpack(">I", await reader.readexactly(4))
    if length > MAX_MSG:
        raise ValueError(f"message too large ({length})")
    obj = json.loads((await reader.readexactly(length)).decode("utf-8"))
    if not isinstance(obj, dict):
        raise ValueError("message must be a JSON object")
    return obj

def write_msg(writer, obj):
    body = json.dumps(obj).encode("utf-8")
    writer.write(struct.pack(">I", len(body)) + body)

async def reply(writer, obj):
    write_msg(writer, obj)
    await writer.drain()


# ---------- helpers ----------
def now():
    return datetime.now(timezone.utc).isoformat(timespec="seconds")

def sha256_hex(s):
    return hashlib.sha256(s.encode("utf-8")).hexdigest()

def cert_fp_hex(path):
    der = ssl.PEM_cert_to_DER_cert(open(path).read())
    return hashlib.sha256(der).hexdigest().upper()

def pretty(fp):
    return ":".join(fp[i:i + 2] for i in range(0, len(fp), 2))

def sas_code(server_fp, nonce_p, nonce_s, device_id):
    # The phone must build this EXACT string to get the same code
    digest = hashlib.sha256(f"{server_fp}|{nonce_p}|{nonce_s}|{device_id}".encode()).digest()
    return f"{int.from_bytes(digest[:4], 'big') % 1_000_000:06d}"


# ---------- paired-device storage ----------
def load_db():
    try:
        with open(DB_PATH) as f:
            return json.load(f)
    except FileNotFoundError:
        return {}

def save_db(db):
    tmp = DB_PATH + ".tmp"
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)  # owner-only
    with os.fdopen(fd, "w") as f:
        json.dump(db, f, indent=2)
    os.replace(tmp, DB_PATH)  # atomic swap, never a half-written file


# ---------- mDNS advertisement ----------
def start_advertising():
    """Announce the server on the local network (mDNS) through Avahi."""
    exe = shutil.which("avahi-publish-service")
    if not exe:
        print("discovery is OFF: avahi-publish-service not found (sudo apt install avahi-utils)")
        return None
    proc = subprocess.Popen(
        [exe, f"ClipSync on {SERVER_NAME}", SERVICE_TYPE, str(PORT),
         "v=1", f"name={SERVER_NAME}", f"fp={SERVER_FP[:16]}"],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    time.sleep(0.5)
    if proc.poll() is not None:
        print("discovery is OFF: avahi-publish-service exited (is avahi-daemon running?)")
        return None
    print(f"announcing {SERVICE_TYPE} on the local network")
    return proc


# ---------- pairing ----------
async def do_pairing(reader, writer, req):
    global pairing_open_until
    if time.time() > pairing_open_until:
        await reply(writer, {"type": "error", "reason": "pairing is closed"})
        return None

    device_id = str(req.get("device_id", ""))
    name = str(req.get("name", "unknown"))[:64]
    commit = str(req.get("commit", ""))
    if not device_id or len(commit) != 64:
        await reply(writer, {"type": "error", "reason": "bad pair_request"})
        return None

    async with pair_lock:  # one pairing prompt at a time
        nonce_s = secrets.token_hex(16)
        await reply(writer, {"type": "pair_challenge", "nonce": nonce_s})

        rev = await asyncio.wait_for(read_msg(reader), 30)
        nonce_p = str(rev.get("nonce", ""))
        if rev.get("type") != "pair_reveal" or sha256_hex(nonce_p) != commit:
            await reply(writer, {"type": "error", "reason": "commitment mismatch"})
            return None

        code = sas_code(SERVER_FP, nonce_p, nonce_s, device_id)
        print(f"\n=== Pair request from '{name}' (id {device_id[:8]}) ===")
        print(f"=== Code: {code[:3]} {code[3:]} ===")
        print("Waiting for the phone user to confirm the code...")

        # Step 1: the person holding the phone confirms the code on the phone
        try:
            confirm = await asyncio.wait_for(read_msg(reader), PHONE_CONFIRM_TIMEOUT)
        except asyncio.TimeoutError:
            print("pairing timed out: the phone never confirmed")
            return None
        if confirm.get("type") != "pair_confirm" or confirm.get("match") is not True:
            await reply(writer, {"type": "pair_denied"})
            print("pairing denied: the phone user said the code does not match")
            return None

        # Step 2: only now ask on the laptop
        loop = asyncio.get_running_loop()
        answer = await loop.run_in_executor(
            None, input, "Phone confirmed. Does the code match what the phone shows? [y/N] ")
        if answer.strip().lower() != "y":
            await reply(writer, {"type": "pair_denied"})
            print("pairing denied")
            return None

        secret = secrets.token_hex(32)           # 256-bit random secret
        db = load_db()
        db[device_id] = {
            "name": name,
            "secret_hash": sha256_hex(secret),   # we never store the secret itself
            "paired_at": now(),
            "last_seen": now(),
        }
        save_db(db)
        pairing_open_until = 0.0                 # close the window after one success
        await reply(writer, {"type": "pair_ok", "secret": secret, "server_name": SERVER_NAME})
        print(f"paired with '{name}'")
        return device_id


# ---------- authentication ----------
async def do_auth(writer, req):
    device_id = str(req.get("device_id", ""))
    db = load_db()
    entry = db.get(device_id)
    given = sha256_hex(str(req.get("secret", "")))
    expected = entry["secret_hash"] if entry else "0" * 64
    ok = hmac.compare_digest(given, expected) and entry is not None  # constant-time compare
    if ok:
        entry["last_seen"] = now()
        save_db(db)
        await reply(writer, {"type": "auth_ok", "name": SERVER_NAME})
        return device_id
    await asyncio.sleep(1)  # slow down guessing
    await reply(writer, {"type": "auth_failed"})
    return None


# ---------- connection handler ----------
async def handle(reader, writer):
    peer = writer.get_extra_info("peername")
    print(f"connection from {peer}")
    try:
        first = await asyncio.wait_for(read_msg(reader), FIRST_MSG_TIMEOUT)
        kind = first.get("type")
        if kind == "pair_request":
            device_id = await do_pairing(reader, writer, first)
        elif kind == "auth":
            device_id = await do_auth(writer, first)
        else:
            await reply(writer, {"type": "error", "reason": "authenticate first"})
            device_id = None
        if device_id is None:
            return

        # Authenticated from here on
        # Authenticated from here on
        while True:
            msg = await read_msg(reader)
            kind = msg.get("type")
            if kind == "hello":
                await reply(writer, {"type": "hello_ack", "version": 1, "name": SERVER_NAME})
            elif kind == "clipboard":
                text = msg.get("text")
                if not isinstance(text, str) or len(text) > MAX_CLIPBOARD_CHARS:
                    await reply(writer, {"type": "error", "reason": "bad clipboard text"})
                else:
                    err = await set_laptop_clipboard(text)
                    if err:
                        await reply(writer, {"type": "error", "reason": err})
                    else:
                        # log only the size, never the content
                        print(f"clipboard set by {device_id[:8]} ({len(text)} chars)")
                        await reply(writer, {"type": "clipboard_ok"})
            elif kind == "forget":
                db = load_db()
                db.pop(device_id, None)
                save_db(db)
                await reply(writer, {"type": "forget_ok"})
                print(f"device {device_id[:8]} forgot itself")
                return
            else:
                await reply(writer, {"type": "error", "reason": "unknown type"})

    except (asyncio.IncompleteReadError, ConnectionError, asyncio.TimeoutError, ssl.SSLError):
        pass
    except ValueError as e:  # includes bad JSON
        print("bad message:", e)
    finally:
        writer.close()
        print(f"{peer} disconnected")


# ---------- startup ----------
async def main(open_pairing):
    global pair_lock, pairing_open_until, SERVER_FP
    pair_lock = asyncio.Lock()
    SERVER_FP = cert_fp_hex(CERT)
    if open_pairing:
        pairing_open_until = time.time() + PAIRING_WINDOW
        print(f"pairing is OPEN for {PAIRING_WINDOW} seconds")

    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(CERT, KEY)

    server = await asyncio.start_server(handle, "0.0.0.0", PORT, ssl=ctx)
    print(f"listening (TLS) on 0.0.0.0:{PORT}")
    print("fingerprint:", pretty(SERVER_FP))

    advertiser = start_advertising()
    try:
        async with server:
            await server.serve_forever()
    finally:
        if advertiser:
            advertiser.terminate()   # stop announcing when the server stops

def ensure_identity():
    """Create cert.pem / key.pem on first run."""
    have_cert, have_key = os.path.exists(CERT), os.path.exists(KEY)
    if have_cert and have_key:
        return
    if have_cert != have_key:
        raise SystemExit(f"Only one of {CERT} / {KEY} exists. Delete both to regenerate.")

    print("No server identity found, generating a new one...")
    old_umask = os.umask(0o077)  # key file is created owner-only from the start
    try:
        subprocess.run(
            ["openssl", "req", "-x509", "-newkey", "ec",
             "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes",
             "-keyout", KEY, "-out", CERT, "-days", "3650",
             "-subj", "/CN=clipsync-laptop"],
            check=True, capture_output=True)
    except FileNotFoundError:
        raise SystemExit("openssl not found. Install it: sudo apt install openssl")
    except subprocess.CalledProcessError as e:
        raise SystemExit("openssl failed: " + e.stderr.decode())
    finally:
        os.umask(old_umask)

    # Old pairings were bound to the old identity and can't work with the new one
    if os.path.exists(DB_PATH):
        os.remove(DB_PATH)
        print("Removed old paired.json: every device must pair again.")

def cli():
    ap = argparse.ArgumentParser(description="ClipSync server")
    ap.add_argument("--pair", action="store_true", help=f"allow pairing for {PAIRING_WINDOW}s")
    ap.add_argument("--list", action="store_true", help="list paired devices and exit")
    ap.add_argument("--revoke", metavar="ID", help="remove a device (ID or unique prefix) and exit")
    args = ap.parse_args()

    if args.list:
        for did, e in load_db().items():
            print(f"{did}  {e['name']}  paired {e['paired_at']}  last seen {e['last_seen']}")
        return
    if args.revoke:
        db = load_db()
        hits = [d for d in db if d.startswith(args.revoke)]
        if len(hits) != 1:
            print("no unique match")
            return
        del db[hits[0]]
        save_db(db)
        print("revoked", hits[0])
        return
    ensure_identity()
    try:
        asyncio.run(main(args.pair))
    except KeyboardInterrupt:
        pass


async def set_laptop_clipboard(text):
    """Put text on the laptop clipboard. Returns None on success, or an error message."""
    if os.environ.get("WAYLAND_DISPLAY") and shutil.which("wl-copy"):
        cmd = ["wl-copy"]
    elif shutil.which("xclip"):
        cmd = ["xclip", "-selection", "clipboard"]
    else:
        return "no clipboard tool found (sudo apt install wl-clipboard)"

    # These tools keep running in the background to serve the clipboard, so their
    # output must not be piped back to us, otherwise we would wait forever.
    proc = await asyncio.create_subprocess_exec(
        *cmd,
        stdin=asyncio.subprocess.PIPE,
        stdout=asyncio.subprocess.DEVNULL,
        stderr=asyncio.subprocess.DEVNULL)
    proc.stdin.write(text.encode("utf-8"))
    await proc.stdin.drain()
    proc.stdin.close()
    try:
        code = await asyncio.wait_for(proc.wait(), 5)
    except asyncio.TimeoutError:
        proc.kill()
        return "clipboard tool timed out"
    return None if code == 0 else f"clipboard tool failed (exit code {code})"

if __name__ == "__main__":
    cli()


