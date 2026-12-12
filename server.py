import asyncio, struct

async def handle(reader, writer):
    addr = writer.get_extra_info("peername")
    print(f"connection from {addr}")
    try:
        while True:
            # 4-byte big-endian length prefix, then the message body
            (length,) = struct.unpack(">I", await reader.readexactly(4))
            if length > 1_000_000:
                print("message too large, dropping connection")
                break
            body = await reader.readexactly(length)
            print("received:", body.decode("utf-8", errors="replace"))
    except asyncio.IncompleteReadError:
        pass  # client disconnected
    finally:
        writer.close()
        print(f"{addr} disconnected")

async def main():
    server = await asyncio.start_server(handle, "0.0.0.0", 7777)
    print("listening on 0.0.0.0:7777")
    async with server:
        await server.serve_forever()

asyncio.run(main())