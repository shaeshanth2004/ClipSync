import argparse, asyncio, hashlib, hmac, json, mimetypes, os, secrets, shutil, signal, socket, ssl, struct, subprocess, time
from datetime import datetime, timezone

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
# Keep mutable keys and paired-device state outside the extension install folder
# so extension updates never wipe pairings or trigger "identity changed".
DATA_DIR = os.path.join(
    os.environ.get("XDG_DATA_HOME") or os.path.join(os.path.expanduser("~"), ".local", "share"),
    "clipsync",
)
CERT = os.path.join(DATA_DIR, "cert.pem")
KEY = os.path.join(DATA_DIR, "key.pem")
DB_PATH = os.path.join(DATA_DIR, "paired.json")

RUNTIME_DIR = os.environ.get("XDG_RUNTIME_DIR") or f"/tmp/clipsync-{os.getuid()}"
SOCK_PATH = os.path.join(RUNTIME_DIR, "clipsync.sock")
DOWNLOADS_DIR = os.path.join(os.path.expanduser("~"), "Downloads", "ClipSync")

MAX_CLIPBOARD_CHARS = 200_000
MAX_FILE_BYTES = 2 * 1024 * 1024 * 1024  # 2 GiB max per file transfer
FILE_CHUNK_SIZE = 65536                  # 64 KiB streaming chunk size
FILE_READ_TIMEOUT = 60                   # seconds a transfer may stall before aborting
OFFER_TTL = 300                          # seconds an outbound file offer stays pullable
PHONE_CONFIRM_TIMEOUT = 90   # seconds the phone user has to answer
MAX_MSG = 1_000_000
PORT = 7777
SERVICE_TYPE = "_clipsync._tcp"
SERVER_NAME = socket.gethostname()
FIRST_MSG_TIMEOUT = 10       # seconds a new connection has to send its first message
PAIRING_WINDOW = 120         # seconds pairing stays open after --pair
SESSION_IDLE_TIMEOUT = 45    # seconds a session may stay idle before the server closes it

pairing_open_until = 0.0
pair_lock = None             # created in main() (needs the running event loop)
file_save_lock = None        # created in main() (serializes collision-safe final renames)
offers_lock = None           # created in main() (protects pending_offers)
pending_offers = {}          # transfer_id -> {path, name, size, mime, expires_at, allowed}
SERVER_FP = ""               # 64 uppercase hex chars, set in main()
last_from_phone_hash = None  # echo suppression for automatic laptop watchers

# Persistent sessions: one per authenticated device_id.
sessions = {}                # device_id -> Session
sessions_lock = None         # created in main() (needs the running event loop)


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

def ensure_data_dir():
    os.makedirs(DATA_DIR, mode=0o700, exist_ok=True)
    os.chmod(DATA_DIR, 0o700)

def save_db(db):
    ensure_data_dir()
    tmp = DB_PATH + ".tmp"
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f:
        json.dump(db, f, indent=2)
    os.replace(tmp, DB_PATH)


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


# ---------- persistent sessions ----------
class Session:
    """One authenticated TLS connection. Writes are serialized with lock."""
    def __init__(self, device_id, writer):
        self.device_id = device_id
        self.writer = writer
        self.lock = asyncio.Lock()
        self.closed = False

    async def send(self, obj):
        if self.closed:
            return False
        async with self.lock:
            if self.closed:
                return False
            try:
                write_msg(self.writer, obj)
                await self.writer.drain()
                return True
            except (ConnectionError, ssl.SSLError, OSError):
                self.closed = True
                return False

    def close(self):
        self.closed = True
        self.writer.close()


async def register_session(device_id, session):
    async with sessions_lock:
        old = sessions.get(device_id)
        if old is not None:
            old.close()
        sessions[device_id] = session
        print(f"session registered for {device_id[:8]}")

async def remove_session(device_id, session):
    # Only remove if this handler still owns the entry (prevents a closing old
    # session from wiping out a newer reconnect).
    async with sessions_lock:
        if sessions.get(device_id) is session:
            del sessions[device_id]
            print(f"session removed for {device_id[:8]}")

async def broadcast(obj):
    """Send [obj] to all authenticated devices with an open session."""
    async with sessions_lock:
        targets = list(sessions.values())
    sent = 0
    for session in targets:
        if await session.send(obj):
            sent += 1
    return sent


# ---------- local control socket (for --send, --send-file, and GNOME extension) ----------
def _prune_expired_offers():
    now_t = time.time()
    expired = [tid for tid, o in pending_offers.items() if o["expires_at"] <= now_t]
    for tid in expired:
        del pending_offers[tid]


async def offer_local_file(path):
    """Register a local file for connected devices to pull, and notify them over their session."""
    if not isinstance(path, str) or not path:
        return {"ok": False, "reason": "missing file path"}
    abs_path = os.path.abspath(os.path.expanduser(path))
    if not os.path.isfile(abs_path):
        return {"ok": False, "reason": f"file not found: {abs_path}"}
    try:
        size = os.path.getsize(abs_path)
        with open(abs_path, "rb"):
            pass
    except OSError as e:
        return {"ok": False, "reason": f"cannot read file: {e}"}
    if size < 0 or size > MAX_FILE_BYTES:
        return {"ok": False, "reason": f"file too large (max {MAX_FILE_BYTES} bytes)"}

    async with sessions_lock:
        targets = [(did, sess) for did, sess in sessions.items() if not sess.closed]
    if not targets:
        return {"ok": True, "sent": 0, "reason": "no phone is connected"}

    name = sanitize_filename(os.path.basename(abs_path))
    mime = mimetypes.guess_type(abs_path)[0] or "application/octet-stream"
    transfer_id = secrets.token_hex(8)
    allowed = {did for did, _ in targets}

    async with offers_lock:
        _prune_expired_offers()
        pending_offers[transfer_id] = {
            "path": abs_path,
            "name": name,
            "size": size,
            "mime": mime,
            "expires_at": time.time() + OFFER_TTL,
            "allowed": allowed,
        }

    offer_msg = {
        "type": "file_offer",
        "id": transfer_id,
        "name": name,
        "size": size,
        "mime": mime,
    }
    sent = 0
    for did, sess in targets:
        if await sess.send(offer_msg):
            sent += 1
        else:
            async with offers_lock:
                o = pending_offers.get(transfer_id)
                if o is not None:
                    o["allowed"].discard(did)

    if sent == 0:
        async with offers_lock:
            pending_offers.pop(transfer_id, None)
        return {"ok": True, "sent": 0, "reason": "no phone is connected"}

    print(f"offered file {name} ({size} bytes) to {sent} device(s)")
    return {"ok": True, "sent": sent, "id": transfer_id, "name": name, "size": size}


async def handle_local(reader, writer):
    try:
        raw = await asyncio.wait_for(reader.readline(), 5)
        if not raw:
            return
        msg = json.loads(raw.decode("utf-8"))
        if not isinstance(msg, dict):
            resp = {"ok": False, "reason": "unknown command"}
        elif msg.get("type") == "changed":
            text = msg.get("text")
            if not isinstance(text, str) or len(text) > MAX_CLIPBOARD_CHARS:
                resp = {"ok": False, "reason": "bad clipboard text"}
            elif not msg.get("force") and sha256_hex(text) == last_from_phone_hash:
                resp = {"ok": True, "sent": 0, "skipped": True}
            else:
                clip_id = secrets.token_hex(8)
                sent = await broadcast({"type": "clipboard", "id": clip_id, "text": text})
                # Log size only, never the content
                print(f"pushed clipboard ({len(text)} chars) to {sent} device(s)")
                resp = {"ok": True, "sent": sent}
        elif msg.get("type") == "send_file":
            resp = await offer_local_file(msg.get("path"))
        else:
            resp = {"ok": False, "reason": "unknown command"}
        writer.write((json.dumps(resp) + "\n").encode("utf-8"))
        await writer.drain()
    except (asyncio.TimeoutError, asyncio.LimitOverrunError, ValueError, OSError) as e:
        try:
            writer.write((json.dumps({"ok": False, "reason": str(e)}) + "\n").encode("utf-8"))
            await writer.drain()
        except OSError:
            pass
    finally:
        writer.close()
        try:
            await writer.wait_closed()
        except OSError:
            pass


async def start_local_server():
    os.makedirs(RUNTIME_DIR, mode=0o700, exist_ok=True)
    try:
        os.unlink(SOCK_PATH)
    except FileNotFoundError:
        pass
    # Create the socket owner-only right away so no other local user can connect.
    old_umask = os.umask(0o077)
    try:
        srv = await asyncio.start_unix_server(
            handle_local, path=SOCK_PATH, limit=MAX_MSG + 1024
        )
    finally:
        os.umask(old_umask)
    os.chmod(SOCK_PATH, 0o600)
    print(f"local control socket: {SOCK_PATH}")
    return srv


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

    async with pair_lock:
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

        try:
            confirm = await asyncio.wait_for(read_msg(reader), PHONE_CONFIRM_TIMEOUT)
        except asyncio.TimeoutError:
            print("pairing timed out: the phone never confirmed")
            return None
        if confirm.get("type") != "pair_confirm" or confirm.get("match") is not True:
            await reply(writer, {"type": "pair_denied"})
            print("pairing denied: the phone user said the code does not match")
            return None

        loop = asyncio.get_running_loop()
        answer = await loop.run_in_executor(
            None, input, "Phone confirmed. Does the code match what the phone shows? [y/N] ")
        if answer.strip().lower() != "y":
            await reply(writer, {"type": "pair_denied"})
            print("pairing denied")
            return None

        secret = secrets.token_hex(32)
        db = load_db()
        db[device_id] = {
            "name": name,
            "secret_hash": sha256_hex(secret),
            "paired_at": now(),
            "last_seen": now(),
        }
        save_db(db)
        pairing_open_until = 0.0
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
    ok = hmac.compare_digest(given, expected) and entry is not None
    if ok:
        entry["last_seen"] = now()
        save_db(db)
        await reply(writer, {"type": "auth_ok", "name": SERVER_NAME})
        return device_id
    await asyncio.sleep(1)
    await reply(writer, {"type": "auth_failed"})
    return None


# ---------- file transfer helpers ----------
def sanitize_filename(name):
    """Strip paths, control chars, and leading dots so remote names stay inside DOWNLOADS_DIR."""
    base = os.path.basename(str(name).replace("\\", "/"))
    cleaned = "".join(ch for ch in base if 32 <= ord(ch) != 127 and ch not in "/\\")
    cleaned = cleaned.strip().lstrip(".")
    if len(cleaned) > 180:
        stem, ext = os.path.splitext(cleaned)
        ext = ext[:20]
        cleaned = stem[:180 - len(ext)] + ext
    if not cleaned or cleaned in (".", ".."):
        return "file"
    return cleaned


def unique_dest_path(directory, filename):
    """Return a non-existing path in [directory], appending ' (1)', ' (2)', ... on collision."""
    candidate = os.path.join(directory, filename)
    if not os.path.exists(candidate):
        return filename, candidate
    stem, ext = os.path.splitext(filename)
    n = 1
    while True:
        alt_name = f"{stem} ({n}){ext}"
        alt_path = os.path.join(directory, alt_name)
        if not os.path.exists(alt_path):
            return alt_name, alt_path
        n += 1


async def receive_file(reader, writer, device_id, offer):
    """Receive one file on a dedicated transfer connection and save it into DOWNLOADS_DIR."""
    transfer_id = str(offer.get("id") or secrets.token_hex(8))
    if device_id not in load_db():
        await reply(writer, {"type": "auth_failed"})
        print(f"rejected file transfer from revoked device {device_id[:8]}")
        return

    size = offer.get("size")
    if isinstance(size, bool) or not isinstance(size, int) or size < 0 or size > MAX_FILE_BYTES:
        await reply(writer, {
            "type": "file_reject",
            "id": transfer_id,
            "reason": f"invalid file size (max {MAX_FILE_BYTES} bytes)",
        })
        return

    safe_name = sanitize_filename(offer.get("name", ""))
    os.makedirs(DOWNLOADS_DIR, exist_ok=True)
    free_bytes = shutil.disk_usage(DOWNLOADS_DIR).free
    if free_bytes < size + 10 * 1024 * 1024:
        await reply(writer, {
            "type": "file_reject",
            "id": transfer_id,
            "reason": "not enough free disk space on laptop",
        })
        return

    part_path = os.path.join(DOWNLOADS_DIR, f".clipsync-{secrets.token_hex(8)}.part")
    try:
        fd = os.open(part_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o644)
    except OSError as e:
        await reply(writer, {"type": "file_reject", "id": transfer_id, "reason": str(e)})
        return

    try:
        await reply(writer, {"type": "file_accept", "id": transfer_id})

        hasher = hashlib.sha256()
        remaining = size
        with os.fdopen(fd, "wb") as f:
            while remaining > 0:
                chunk = await asyncio.wait_for(
                    reader.read(min(FILE_CHUNK_SIZE, remaining)),
                    FILE_READ_TIMEOUT,
                )
                if not chunk:
                    raise asyncio.IncompleteReadError(b"", remaining)
                f.write(chunk)
                hasher.update(chunk)
                remaining -= len(chunk)

        done = await asyncio.wait_for(read_msg(reader), FILE_READ_TIMEOUT)
        if done.get("type") != "file_done" or str(done.get("id", "")) != transfer_id:
            await reply(writer, {"type": "error", "id": transfer_id, "reason": "expected file_done"})
            return

        expected_sha = str(done.get("sha256", "")).lower()
        actual_sha = hasher.hexdigest()
        if len(expected_sha) != 64 or not hmac.compare_digest(actual_sha, expected_sha):
            await reply(writer, {"type": "error", "id": transfer_id, "reason": "checksum mismatch"})
            print(f"file checksum mismatch from {device_id[:8]} ({safe_name})")
            return

        async with file_save_lock:
            saved_name, dest_path = unique_dest_path(DOWNLOADS_DIR, safe_name)
            os.replace(part_path, dest_path)
            part_path = None

        print(f"file received from {device_id[:8]}: {saved_name} ({size} bytes)")
        await reply(writer, {
            "type": "file_ok",
            "id": transfer_id,
            "saved_as": saved_name,
            "size": size,
        })
    finally:
        if part_path is not None:
            try:
                os.unlink(part_path)
            except FileNotFoundError:
                pass


async def send_file_to_device(reader, writer, device_id, req):
    """Stream an offered local file to an authenticated device that requested file_pull."""
    transfer_id = str(req.get("id", ""))
    if device_id not in load_db():
        await reply(writer, {"type": "auth_failed"})
        print(f"rejected file pull from revoked device {device_id[:8]}")
        return

    async with offers_lock:
        _prune_expired_offers()
        offer = pending_offers.get(transfer_id)
        if offer is None or device_id not in offer["allowed"]:
            offer = None
        else:
            offer["allowed"].discard(device_id)
            if not offer["allowed"]:
                del pending_offers[transfer_id]

    if offer is None:
        await reply(writer, {"type": "error", "id": transfer_id, "reason": "offer expired or unknown"})
        return

    path = offer["path"]
    try:
        size = os.path.getsize(path)
        f = open(path, "rb")
    except OSError as e:
        await reply(writer, {"type": "error", "id": transfer_id, "reason": f"cannot read file: {e}"})
        return

    try:
        if size > MAX_FILE_BYTES:
            await reply(writer, {"type": "error", "id": transfer_id, "reason": "file exceeds size limit"})
            return

        await reply(writer, {
            "type": "file_data",
            "id": transfer_id,
            "name": offer["name"],
            "size": size,
            "mime": offer["mime"],
        })

        hasher = hashlib.sha256()
        remaining = size
        while remaining > 0:
            chunk = f.read(min(FILE_CHUNK_SIZE, remaining))
            if not chunk:
                raise IOError("file changed size while reading")
            writer.write(chunk)
            await writer.drain()
            hasher.update(chunk)
            remaining -= len(chunk)

        await reply(writer, {
            "type": "file_done",
            "id": transfer_id,
            "sha256": hasher.hexdigest(),
        })

        ack = await asyncio.wait_for(read_msg(reader), FILE_READ_TIMEOUT)
        if ack.get("type") == "file_ok":
            print(f"file sent to {device_id[:8]}: {offer['name']} ({size} bytes)")
        else:
            print(f"file send to {device_id[:8]} not confirmed: {ack.get('reason', 'unknown')}")
    finally:
        f.close()


async def handle_transfer(reader, writer, device_id):
    """Handle one file transfer (upload or download) on a non-session connection."""
    msg = await asyncio.wait_for(read_msg(reader), FIRST_MSG_TIMEOUT)
    kind = msg.get("type")
    if kind == "file_offer":
        await receive_file(reader, writer, device_id, msg)
    elif kind == "file_pull":
        await send_file_to_device(reader, writer, device_id, msg)
    else:
        await reply(writer, {"type": "error", "reason": "expected file_offer or file_pull"})


# ---------- connection handler ----------
async def handle(reader, writer):
    global last_from_phone_hash
    peer = writer.get_extra_info("peername")
    print(f"connection from {peer}")
    device_id = None
    session = None
    try:
        first = await asyncio.wait_for(read_msg(reader), FIRST_MSG_TIMEOUT)
        kind = first.get("type")
        if kind == "pair_request":
            device_id = await do_pairing(reader, writer, first)
        elif kind == "auth":
            device_id = await do_auth(writer, first)
        else:
            await reply(writer, {"type": "error", "reason": "authenticate first"})
        if device_id is None:
            return

        # Dedicated file-transfer connections do NOT replace the persistent clipboard session.
        if kind == "auth" and first.get("role") == "transfer":
            await handle_transfer(reader, writer, device_id)
            return

        session = Session(device_id, writer)
        await register_session(device_id, session)

        while True:
            try:
                msg = await asyncio.wait_for(read_msg(reader), SESSION_IDLE_TIMEOUT)
            except asyncio.TimeoutError:
                print(f"session idle timeout for {device_id[:8]}")
                break

            kind = msg.get("type")
            msg_id = msg.get("id")
            if kind == "ping":
                if device_id not in load_db():
                    await session.send({"type": "auth_failed"})
                    print(f"closing revoked session for {device_id[:8]}")
                    break
                await session.send({"type": "pong"})
            elif kind == "hello":
                if device_id not in load_db():
                    await session.send({"type": "auth_failed"})
                    print(f"closing revoked session for {device_id[:8]}")
                    break
                await session.send({"type": "hello_ack", "version": 1, "name": SERVER_NAME})
            elif kind == "clipboard":
                if device_id not in load_db():
                    await session.send({"type": "auth_failed"})
                    print(f"closing revoked session for {device_id[:8]}")
                    break
                text = msg.get("text")
                if not isinstance(text, str) or len(text) > MAX_CLIPBOARD_CHARS:
                    err_resp = {"type": "error", "reason": "bad clipboard text"}
                    if msg_id is not None:
                        err_resp["id"] = msg_id
                    await session.send(err_resp)
                else:
                    err = await set_laptop_clipboard(text)
                    if err:
                        err_resp = {"type": "error", "reason": err}
                        if msg_id is not None:
                            err_resp["id"] = msg_id
                        await session.send(err_resp)
                    else:
                        last_from_phone_hash = sha256_hex(text)
                        print(f"clipboard set by {device_id[:8]} ({len(text)} chars)")
                        ok_resp = {"type": "clipboard_ok"}
                        if msg_id is not None:
                            ok_resp["id"] = msg_id
                        await session.send(ok_resp)
            elif kind == "forget":
                db = load_db()
                db.pop(device_id, None)
                save_db(db)
                await session.send({"type": "forget_ok"})
                print(f"device {device_id[:8]} forgot itself")
                return
            else:
                await session.send({"type": "error", "reason": "unknown type"})

    except (asyncio.IncompleteReadError, ConnectionError, asyncio.TimeoutError, ssl.SSLError):
        pass
    except ValueError as e:
        print("bad message:", e)
    finally:
        if session is not None:
            await remove_session(device_id, session)
            session.close()
        else:
            writer.close()
        print(f"{peer} disconnected")


# ---------- laptop clipboard helpers ----------
async def set_laptop_clipboard(text):
    """Put text on the laptop clipboard. Returns None on success, or an error message."""
    if os.environ.get("WAYLAND_DISPLAY") and shutil.which("wl-copy"):
        cmd = ["wl-copy"]
    elif shutil.which("xclip"):
        cmd = ["xclip", "-selection", "clipboard"]
    else:
        return "no clipboard tool found (sudo apt install wl-clipboard)"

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


def send_local_clipboard():
    """Read the laptop clipboard and ask the running server to push it to connected phones."""
    if os.environ.get("WAYLAND_DISPLAY") and shutil.which("wl-paste"):
        cmd = ["wl-paste", "--no-newline"]
    elif shutil.which("xclip"):
        cmd = ["xclip", "-selection", "clipboard", "-o"]
    else:
        raise SystemExit("no clipboard read tool found (sudo apt install wl-clipboard)")

    proc = subprocess.run(cmd, capture_output=True)
    if proc.returncode != 0:
        raise SystemExit("nothing text-based on the clipboard (or clipboard is empty)")
    text = proc.stdout.decode("utf-8", errors="replace")
    if not text:
        raise SystemExit("clipboard is empty")
    if len(text) > MAX_CLIPBOARD_CHARS:
        raise SystemExit(f"clipboard text too long ({len(text)} chars, max {MAX_CLIPBOARD_CHARS})")

    resp = _local_request({"type": "changed", "text": text, "force": True})
    if resp.get("ok"):
        print(f"Sent clipboard ({len(text)} chars) to {resp.get('sent', 0)} device(s).")
    else:
        raise SystemExit(f"Failed: {resp.get('reason', 'unknown error')}")


def _local_request(obj):
    payload = (json.dumps(obj) + "\n").encode("utf-8")
    sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    sock.settimeout(5)
    try:
        sock.connect(SOCK_PATH)
        sock.sendall(payload)
        buf = b""
        while b"\n" not in buf:
            chunk = sock.recv(4096)
            if not chunk:
                break
            buf += chunk
    except (FileNotFoundError, ConnectionRefusedError):
        raise SystemExit(f"server is not running (socket not found: {SOCK_PATH})")
    finally:
        sock.close()
    return json.loads(buf.decode("utf-8"))


def send_local_file(path):
    """Ask the running server to offer [path] to connected phones."""
    abs_path = os.path.abspath(os.path.expanduser(path))
    if not os.path.isfile(abs_path):
        raise SystemExit(f"file not found: {abs_path}")
    size = os.path.getsize(abs_path)
    if size > MAX_FILE_BYTES:
        raise SystemExit(f"file too large ({size} bytes, max {MAX_FILE_BYTES})")

    resp = _local_request({"type": "send_file", "path": abs_path})
    if not resp.get("ok"):
        raise SystemExit(f"Failed: {resp.get('reason', 'unknown error')}")
    sent = resp.get("sent", 0)
    if sent == 0:
        print("No phone is connected right now.")
    else:
        print(f"Offered {resp.get('name', os.path.basename(abs_path))} ({size} bytes) to {sent} device(s).")


# ---------- startup ----------
async def main(open_pairing):
    global pair_lock, file_save_lock, offers_lock, pairing_open_until, SERVER_FP, sessions_lock
    pair_lock = asyncio.Lock()
    file_save_lock = asyncio.Lock()
    offers_lock = asyncio.Lock()
    sessions_lock = asyncio.Lock()
    SERVER_FP = cert_fp_hex(CERT)
    if open_pairing:
        pairing_open_until = time.time() + PAIRING_WINDOW
        print(f"pairing is OPEN for {PAIRING_WINDOW} seconds")

    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(CERT, KEY)

    server = await asyncio.start_server(handle, "0.0.0.0", PORT, ssl=ctx)
    local_server = await start_local_server()
    print(f"listening (TLS) on 0.0.0.0:{PORT}")
    print(f"server name: {SERVER_NAME}")
    print("fingerprint:", pretty(SERVER_FP))

    loop = asyncio.get_running_loop()
    stop_event = asyncio.Event()
    # Python does not turn SIGTERM into KeyboardInterrupt/CancelledError, so without
    # a handler the finally block below would be skipped and avahi-publish-service leaked.
    for sig in (signal.SIGTERM, signal.SIGINT):
        try:
            loop.add_signal_handler(sig, stop_event.set)
        except NotImplementedError:
            pass

    advertiser = start_advertising()
    try:
        async with server:
            await stop_event.wait()
    finally:
        for sig in (signal.SIGTERM, signal.SIGINT):
            try:
                loop.remove_signal_handler(sig)
            except NotImplementedError:
                pass
        if advertiser:
            advertiser.terminate()
            try:
                advertiser.wait(timeout=2)
            except subprocess.TimeoutExpired:
                advertiser.kill()
                advertiser.wait(timeout=2)
        local_server.close()
        await local_server.wait_closed()
        try:
            os.unlink(SOCK_PATH)
        except FileNotFoundError:
            pass
        async with sessions_lock:
            for session in list(sessions.values()):
                session.close()
            sessions.clear()


def _copy_private(src, dst):
    with open(src, "rb") as f_in:
        data = f_in.read()
    fd = os.open(dst, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "wb") as f_out:
        f_out.write(data)


def _migrate_legacy_data():
    """Copy existing cert/key/paired.json from BASE_DIR into DATA_DIR once."""
    if os.path.abspath(BASE_DIR) == os.path.abspath(DATA_DIR):
        return
    if os.path.exists(CERT) or os.path.exists(KEY):
        return
    old_cert = os.path.join(BASE_DIR, "cert.pem")
    old_key = os.path.join(BASE_DIR, "key.pem")
    if not (os.path.exists(old_cert) and os.path.exists(old_key)):
        return
    ensure_data_dir()
    _copy_private(old_cert, CERT)
    _copy_private(old_key, KEY)
    old_db = os.path.join(BASE_DIR, "paired.json")
    if os.path.exists(old_db) and not os.path.exists(DB_PATH):
        _copy_private(old_db, DB_PATH)
    print(f"migrated existing identity and pairings to {DATA_DIR}")


def ensure_identity():
    """Create cert.pem / key.pem on first run inside DATA_DIR."""
    ensure_data_dir()
    _migrate_legacy_data()
    have_cert, have_key = os.path.exists(CERT), os.path.exists(KEY)
    if have_cert and have_key:
        return
    if have_cert != have_key:
        raise SystemExit(f"Only one of {CERT} / {KEY} exists. Delete both to regenerate.")

    print("No server identity found, generating a new one...")
    old_umask = os.umask(0o077)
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

    if os.path.exists(DB_PATH):
        os.remove(DB_PATH)
        print("Removed old paired.json: every device must pair again.")


def cli():
    ap = argparse.ArgumentParser(description="ClipSync server")
    ap.add_argument("--pair", action="store_true", help=f"allow pairing for {PAIRING_WINDOW}s")
    ap.add_argument("--send", action="store_true", help="push current laptop clipboard to connected phones")
    ap.add_argument("--send-file", metavar="PATH", help="send a file to connected phones")
    ap.add_argument("--list", action="store_true", help="list paired devices and exit")
    ap.add_argument("--revoke", metavar="ID", help="remove a device (ID or unique prefix) and exit")
    args = ap.parse_args()

    if args.send:
        send_local_clipboard()
        return
    if args.send_file:
        send_local_file(args.send_file)
        return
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


if __name__ == "__main__":
    cli()