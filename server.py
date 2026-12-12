import asyncio, json, struct
import ssl, hashlib

def cert_fingerprint(path):
    der = ssl.PEM_cert_to_DER_cert(open(path).read())
    digest = hashlib.sha256(der).hexdigest().upper()
    return ":".join(digest[i:i+2] for i in range(0, len(digest), 2))

MAX_MSG = 1_000_000

async def read_msg(reader):
    (length,) = struct.unpack(">I", await reader.readexactly(4))
    if length > MAX_MSG:
        raise ValueError(f"message too large ({length})")
    body = await reader.readexactly(length)
    return json.loads(body.decode("utf-8"))

def write_msg(writer, obj):
    body = json.dumps(obj).encode("utf-8")
    writer.write(struct.pack(">I", len(body)) + body)

async def handle(reader, writer):
    addr = writer.get_extra_info("peername")
    print(f"connection from {addr}")
    try:
        while True:
            msg = await read_msg(reader)
            print("received:", msg)
            if msg.get("type") == "hello":
                write_msg(writer, {"type": "hello_ack", "version": 1, "name": "linux-laptop"})
            else:
                write_msg(writer, {"type": "error", "reason": "unknown type"})
            await writer.drain()
    except asyncio.IncompleteReadError:
        pass  # client closed the connection
    except (ValueError, json.JSONDecodeError) as e:
        print("bad message:", e)
    finally:
        writer.close()
        print(f"{addr} disconnected")

async def main():
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain("cert.pem", "key.pem")

    server = await asyncio.start_server(handle, "0.0.0.0", 7777, ssl=ctx)
    print("listening (TLS) on 0.0.0.0:7777")
    print("fingerprint:", cert_fingerprint("cert.pem"))
    async with server:
        await server.serve_forever()

asyncio.run(main())