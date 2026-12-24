import asyncio, hashlib, json, mimetypes, os, secrets, ssl, struct, sys, uuid

HOST, PORT = "127.0.0.1", 7777   # same laptop; use the LAN IP from another machine
STATE = "client_state.json"
CHUNK_SIZE = 65536


async def read_msg(r):
    (n,) = struct.unpack(">I", await r.readexactly(4))
    return json.loads(await r.readexactly(n))


async def send(w, obj):
    body = json.dumps(obj).encode()
    w.write(struct.pack(">I", len(body)) + body)
    await w.drain()


async def connect(pinned=None):
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE   # we do our own pinning below
    r, w = await asyncio.open_connection(HOST, PORT, ssl=ctx)
    der = w.get_extra_info("ssl_object").getpeercert(binary_form=True)
    fp = hashlib.sha256(der).hexdigest().upper()
    if pinned and fp != pinned:
        w.close()
        sys.exit(f"SERVER IDENTITY CHANGED!\n expected {pinned}\n got      {fp}")
    return r, w, fp


async def pair():
    r, w, fp = await connect()
    device_id, nonce_p = str(uuid.uuid4()), secrets.token_hex(16)
    await send(w, {"type": "pair_request", "device_id": device_id, "name": "test-client",
                   "commit": hashlib.sha256(nonce_p.encode()).hexdigest()})
    ch = await read_msg(r)
    if ch.get("type") != "pair_challenge":
        return print("server said:", ch)
    await send(w, {"type": "pair_reveal", "nonce": nonce_p})
    digest = hashlib.sha256(f"{fp}|{nonce_p}|{ch['nonce']}|{device_id}".encode()).digest()
    code = f"{int.from_bytes(digest[:4], 'big') % 1_000_000:06d}"
    print(f"Code: {code[:3]} {code[3:]}   <- must match the server terminal")
    ans = input("Does this match the laptop? [y/N] ")
    await send(w, {"type": "pair_confirm", "match": ans.strip().lower() == "y"})
    resp = await read_msg(r)
    if resp.get("type") == "pair_ok":
        json.dump({"device_id": device_id, "secret": resp["secret"], "fp": fp}, open(STATE, "w"))
        print("paired!")
    else:
        print("server said:", resp)
    w.close()


async def session(msg_type, text=None):
    st = json.load(open(STATE))
    r, w, _ = await connect(pinned=st["fp"])   # fingerprint saved at pairing, no typing
    await send(w, {"type": "auth", "device_id": st["device_id"], "secret": st["secret"]})
    resp = await read_msg(r)
    print(resp)
    if resp.get("type") != "auth_ok":
        w.close()
        return
    if msg_type == "clipboard":
        await send(w, {"type": "clipboard", "id": secrets.token_hex(8), "text": text})
    else:
        await send(w, {"type": msg_type, "version": 1, "name": "test-client"})
    print(await read_msg(r))
    if msg_type == "forget":
        os.remove(STATE)
    w.close()


async def send_file(path):
    if not os.path.isfile(path):
        sys.exit(f"file not found: {path}")
    size = os.path.getsize(path)
    name = os.path.basename(path)
    mime = mimetypes.guess_type(path)[0] or "application/octet-stream"
    transfer_id = secrets.token_hex(8)

    st = json.load(open(STATE))
    r, w, _ = await connect(pinned=st["fp"])
    try:
        # role="transfer" keeps any live clipboard session for this device_id open.
        await send(w, {
            "type": "auth",
            "role": "transfer",
            "device_id": st["device_id"],
            "secret": st["secret"],
        })
        resp = await read_msg(r)
        if resp.get("type") != "auth_ok":
            sys.exit(f"auth failed: {resp}")

        await send(w, {
            "type": "file_offer",
            "id": transfer_id,
            "name": name,
            "size": size,
            "mime": mime,
        })
        decision = await read_msg(r)
        if decision.get("type") != "file_accept":
            sys.exit(f"server rejected file: {decision}")

        hasher = hashlib.sha256()
        sent = 0
        with open(path, "rb") as f:
            while True:
                chunk = f.read(CHUNK_SIZE)
                if not chunk:
                    break
                w.write(chunk)
                await w.drain()
                hasher.update(chunk)
                sent += len(chunk)
                if size > 0:
                    print(f"\rSending {name}: {sent}/{size} bytes ({sent * 100 // size}%)", end="", flush=True)
        print()

        await send(w, {
            "type": "file_done",
            "id": transfer_id,
            "sha256": hasher.hexdigest(),
        })
        print(await read_msg(r))
    finally:
        w.close()


async def pull_file(st, offer):
    transfer_id = offer.get("id", "")
    r, w, _ = await connect(pinned=st["fp"])
    try:
        await send(w, {
            "type": "auth",
            "role": "transfer",
            "device_id": st["device_id"],
            "secret": st["secret"],
        })
        resp = await read_msg(r)
        if resp.get("type") != "auth_ok":
            print("[file] auth failed:", resp)
            return

        await send(w, {"type": "file_pull", "id": transfer_id})
        meta = await read_msg(r)
        if meta.get("type") != "file_data":
            print("[file] pull refused:", meta)
            return

        name = os.path.basename(str(meta.get("name", "file"))) or "file"
        size = int(meta["size"])
        out_dir = os.path.abspath("received")
        os.makedirs(out_dir, exist_ok=True)
        part_path = os.path.join(out_dir, f".{transfer_id}.part")
        dest_path = os.path.join(out_dir, name)
        hasher = hashlib.sha256()
        remaining = size
        try:
            with open(part_path, "wb") as f:
                while remaining > 0:
                    chunk = await r.read(min(CHUNK_SIZE, remaining))
                    if not chunk:
                        raise IOError("connection closed early")
                    f.write(chunk)
                    hasher.update(chunk)
                    remaining -= len(chunk)

            done = await read_msg(r)
            if done.get("type") != "file_done" or done.get("sha256", "").lower() != hasher.hexdigest():
                print(f"[file] checksum mismatch for {name}")
                return
            os.replace(part_path, dest_path)
            part_path = None
            await send(w, {"type": "file_ok", "id": transfer_id})
            print(f"[file] saved {dest_path} ({size} bytes)")
        finally:
            if part_path and os.path.exists(part_path):
                os.unlink(part_path)
    finally:
        w.close()


async def listen():
    st = json.load(open(STATE))
    r, w, _ = await connect(pinned=st["fp"])
    await send(w, {"type": "auth", "device_id": st["device_id"], "secret": st["secret"]})
    resp = await read_msg(r)
    print(resp)
    if resp.get("type") != "auth_ok":
        w.close()
        return

    async def pinger():
        while True:
            await asyncio.sleep(15)
            await send(w, {"type": "ping"})

    ping_task = asyncio.create_task(pinger())
    print("listening for clipboard pushes and file offers (Ctrl+C to stop)...")
    try:
        while True:
            msg = await read_msg(r)
            kind = msg.get("type")
            if kind == "pong":
                continue
            elif kind == "clipboard":
                txt = msg.get("text", "")
                print(f"[clipboard] ({len(txt)} chars): {txt[:80]!r}")
            elif kind == "file_offer":
                print(f"[file_offer] {msg.get('name')} ({msg.get('size')} bytes)")
                asyncio.create_task(pull_file(st, msg))
            else:
                print("[msg]", msg)
    finally:
        ping_task.cancel()
        w.close()


cmd = sys.argv[1] if len(sys.argv) > 1 else ""
if cmd == "pair":
    asyncio.run(pair())
elif cmd in ("hello", "forget"):
    asyncio.run(session(cmd))
elif cmd == "clipboard" and len(sys.argv) >= 3:
    asyncio.run(session("clipboard", " ".join(sys.argv[2:])))
elif cmd == "send-file" and len(sys.argv) == 3:
    asyncio.run(send_file(sys.argv[2]))
elif cmd == "listen":
    try:
        asyncio.run(listen())
    except KeyboardInterrupt:
        pass
else:
    print("usage: python3 test_client.py pair|hello|forget|clipboard <text>|send-file <path>|listen")
