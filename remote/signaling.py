"""Forward short-lived WebRTC signaling messages between two connected peers."""
import hmac
import json
import os
import re

from aiohttp import WSMsgType, web

if __package__:
    from .invites import install_routes
else:
    from invites import install_routes

KEY = re.compile(r"[A-Za-z0-9_-]{32,128}")
MAILBOX = re.compile(r"[a-f0-9]{64}")
MAX_SIGNAL = 64 * 1024


def create_app(key, invite_key=None):
    if not KEY.fullmatch(key or ""):
        raise ValueError("Set ACC_SIGNAL_KEY to a randomly generated URL-safe key of at least 32 characters")
    rooms = {}

    async def signal(request):
        expected = f"Bearer {key}".encode()
        if not hmac.compare_digest(request.headers.get("Authorization", "").encode(), expected):
            raise web.HTTPUnauthorized()
        mailbox, role = request.match_info["mailbox"], request.match_info["role"]
        if not MAILBOX.fullmatch(mailbox) or role not in ("pc", "phone"):
            raise web.HTTPNotFound()
        own = (mailbox, role)
        other = (mailbox, "phone" if role == "pc" else "pc")
        if own in rooms:
            raise web.HTTPConflict()
        if len(rooms) >= 256:
            raise web.HTTPServiceUnavailable()
        socket = web.WebSocketResponse(heartbeat=20, max_msg_size=MAX_SIGNAL, compress=False)
        rooms[own] = socket
        try:
            await socket.prepare(request)
            async for msg in socket:
                if msg.type != WSMsgType.TEXT:
                    await socket.close(code=1003)
                    break
                try:
                    envelope = json.loads(msg.data)
                    expected_kind = "answer" if role == "pc" else "offer"
                    if (set(envelope) != {"kind", "nonce", "sdp", "mac"}
                            or envelope["kind"] != expected_kind
                            or not all(isinstance(value, str) for value in envelope.values())):
                        raise ValueError
                except (ValueError, TypeError, AttributeError):
                    await socket.close(code=1008)
                    break
                peer = rooms.get(other)
                if peer is None or peer.closed or not peer.prepared:
                    await socket.send_json({"error": "peer_offline"})
                    continue
                try:
                    await peer.send_str(msg.data)
                except ConnectionError:
                    await socket.send_json({"error": "peer_offline"})
        finally:
            rooms.pop(own, None)
        return socket

    app = web.Application(client_max_size=MAX_SIGNAL)
    app.router.add_get("/v1/signal/{mailbox}/{role}", signal, allow_head=False)
    if invite_key is not None:
        if not KEY.fullmatch(invite_key) or hmac.compare_digest(invite_key, key):
            raise ValueError("Set ACC_INVITE_KEY to a separate randomly generated URL-safe key")
        install_routes(app, invite_key)
    return app


if __name__ == "__main__":
    web.run_app(create_app(os.getenv("ACC_SIGNAL_KEY"), os.getenv("ACC_INVITE_KEY")), host="0.0.0.0", port=8788, access_log=None)
