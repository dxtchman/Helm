#!/usr/bin/env python3
"""The way to a phone that's away: PC -> agent -> (VPS) -> phone app -> adbd. Real agent code, pretend phone."""
import asyncio
import hashlib
import hmac
import json
import os
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "pc"))
import helm_agent as ha  # noqa: E402
import aiohttp  # noqa: E402
from aiohttp import web  # noqa: E402

ha.load_config = lambda: {"devices": [{"id": "1", "name": "Test phone", "token": "secret"}]}


async def main():
    agent = ha.Agent.__new__(ha.Agent)
    agent.aloop = asyncio.get_running_loop()
    agent.fail, agent.links, agent.relays, agent.clients = {}, [], {}, set()
    app = web.Application()
    app.router.add_get("/ws", agent.ws_handler)
    runner = web.AppRunner(app)
    await runner.setup()
    site = web.TCPSite(runner, "127.0.0.1", 0)
    await site.start()
    url = f"http://127.0.0.1:{site._server.sockets[0].getsockname()[1]}/ws?raw=1"
    local = await asyncio.start_server(agent.phone_conn, "127.0.0.1", 0)
    port = local.sockets[0].getsockname()[1]

    r, w = await asyncio.open_connection("127.0.0.1", port)
    assert await asyncio.wait_for(r.read(1), 2) == b""
    print("ok   no phone: closes right away")

    async with aiohttp.ClientSession() as http:
        async def join(role, rid="", token="secret"):
            ws = await http.ws_connect(url, max_msg_size=0)
            nonce = (await ws.receive_json())["nonce"]
            mac = hmac.new(token.encode(), nonce.encode(), hashlib.sha256).hexdigest()
            await ws.send_json({"t": "auth", "role": role, "id": rid, "mac": mac})
            return ws

        bad = await join("link", token="wrong")
        assert (await bad.receive_json())["t"] == "denied" and not agent.links
        print("ok   an unpaired phone is refused")
        link = await join("link")
        assert (await link.receive_json())["t"] == "ok"

        async def phone():
            async for m in link:
                rid = json.loads(m.data)["id"]
                ws = await join("relay", rid)
                assert (await ws.receive_json())["t"] == "ok"
                async for b in ws:  # an adbd that echoes
                    await ws.send_bytes(b.data)

        task = asyncio.create_task(phone())
        r, w = await asyncio.open_connection("127.0.0.1", port)
        t = time.time()
        w.write(b"CNXN")
        assert await asyncio.wait_for(r.readexactly(4), 5) == b"CNXN"
        blob = os.urandom(20_000_000)
        w.write(blob)
        assert await asyncio.wait_for(r.readexactly(len(blob)), 20) == blob
        print(f"ok   20 MB there and back unchanged in {time.time() - t:.1f} s")
        w.close()
        await asyncio.sleep(.3)
        assert not agent.relays
        stray = await join("relay", "guess")
        assert (await stray.receive()).type.name in ("CLOSE", "CLOSED", "CLOSING")
        print("ok   a relay nobody asked for is refused")
        await link.close()
        await asyncio.sleep(.2)
        assert not agent.links
        task.cancel()
    print("ALL PASSED")
    await runner.cleanup()


asyncio.run(main())
