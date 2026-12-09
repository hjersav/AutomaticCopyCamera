import asyncio
import hmac
import json
import logging
import re
import uuid
from collections import deque
from urllib.parse import urlsplit

import aiohttp
from aiohttp import web

from .receiver import MAX_JPEG, compact64

SIGNAL_LIMIT = 64 * 1024
CHUNK_LIMIT = 16 * 1024
LABEL = "acc-photo-v1"
KEY = re.compile(r"[A-Za-z0-9_-]{32,128}")


def remote_config(data):
    urls = [data.get(name, "") for name in ("signal", "stun", "turn")]
    signal, stun, turn = urls
    if not all(isinstance(value, str) and len(value) <= 256 for value in urls):
        raise ValueError("Invalid remote server URLs")
    parsed = urlsplit(signal)
    if (parsed.scheme != "https" or not parsed.hostname or parsed.username
            or parsed.password or parsed.query or parsed.fragment):
        raise ValueError("The signaling server must use an HTTPS URL")
    if stun and not re.fullmatch(r"stun:[a-zA-Z0-9.:-]+", stun):
        raise ValueError("Use a stun: hostname and port")
    if turn and not re.fullmatch(r"turns?:[a-zA-Z0-9.:-]+\?transport=tcp", turn):
        raise ValueError("Use a turn: or turns: URL with ?transport=tcp")
    key, user, password = [data.get(name, "") for name in ("key", "user", "password")]
    if not all(isinstance(value, str) and len(value) <= 128 for value in (key, user, password)):
        raise ValueError("Invalid remote credentials")
    if not KEY.fullmatch(key) or (turn and (not user or not password)):
        raise ValueError("Remote signaling and TURN need credentials")
    invite_key = data.get("invite_key", "")
    if not isinstance(invite_key, str) or (invite_key and (
        not KEY.fullmatch(invite_key) or hmac.compare_digest(invite_key, key)
    )):
        raise ValueError("Use a separate secret for internet invites")
    return dict(signal=signal.rstrip("/"), key=key, stun=stun, turn=turn,
                user=user, password=password, invite_key=invite_key)


def phone_config(config):
    return {field: config[field] for field in ("signal", "key", "stun", "turn", "user", "password")}


def mailbox(key):
    return hmac.digest(key, b"ACC remote mailbox v1", "sha256").hex()


def signature(key, kind, receiver_id, nonce, body):
    message = "\n".join(("ACC remote v1", kind, receiver_id, nonce, body)).encode("utf-8")
    return compact64(hmac.digest(key, message, "sha256"))


class Remote:
    def __init__(self, receiver, config_path):
        self.receiver = receiver
        self.config_path = config_path
        self.config = None
        self.status = None
        self.seen = deque(maxlen=128)

    def setup_code(self):
        identity = self.receiver.identity
        if not self.config or not identity.paired:
            raise ValueError("Configure remote.json and pair the phone locally first.")
        payload = compact64(json.dumps(phone_config(self.config), separators=(",", ":")).encode("utf-8"))
        mac = signature(identity.credential.read_bytes(), "setup", identity.id, "", payload)
        return f"ACCR1:{identity.id}:{payload}:{mac}"

    async def run(self):
        if not self.config_path.exists():
            return
        try:
            self.config = remote_config(json.loads(self.config_path.read_text()))
            import aiortc
        except (ImportError, OSError, ValueError, TypeError, AttributeError) as error:
            self.status = f"Remote unavailable: {error}"
            return
        timeout = aiohttp.ClientTimeout(total=12)
        async with aiohttp.ClientSession(timeout=timeout, trust_env=False) as session:
            while True:
                if not self.receiver.identity.paired:
                    self.status = "Remote waits for a paired phone"
                    await asyncio.sleep(1)
                    continue
                key = self.receiver.identity.credential.read_bytes()
                self.status = "Connecting to remote signaling…"
                await self.listen(session, key, aiortc)
                await asyncio.sleep(2)

    async def listen(self, session, key, rtc):
        transport = None
        try:
            address = f"{self.config['signal']}/v1/signal/{mailbox(key)}/pc"
            headers = {"Authorization": f"Bearer {self.config['key']}"}
            async with session.ws_connect(address, headers=headers, heartbeat=15,
                                          max_msg_size=SIGNAL_LIMIT) as websocket:
                self.status = "Remote ready"
                while self.receiver.identity.paired and self.current(key):
                    try:
                        message = await websocket.receive(timeout=2)
                    except TimeoutError:
                        continue
                    if message.type != aiohttp.WSMsgType.TEXT:
                        break
                    offer = self.offer(message.data, key)
                    if offer is None:
                        continue
                    if transport:
                        await transport.close()
                    transport = await self.answer(websocket, rtc, offer, key)
        except (aiohttp.ClientError, OSError, TimeoutError, ValueError) as error:
            self.status = "Remote signaling unavailable"
            logging.debug("Remote connection: %s", type(error).__name__)
        finally:
            if transport:
                await transport.close()

    def current(self, key):
        try:
            return hmac.compare_digest(self.receiver.identity.credential.read_bytes(), key)
        except FileNotFoundError:
            return False

    def offer(self, text, key):
        try:
            data = json.loads(text)
            nonce, sdp, mac = (data[name] for name in ("nonce", "sdp", "mac"))
            if (data["kind"] != "offer" or not isinstance(sdp, str)
                    or str(uuid.UUID(nonce)) != nonce or nonce in self.seen):
                return None
            expected = signature(key, "offer", self.receiver.identity.id, nonce, sdp)
            if isinstance(mac, str) and hmac.compare_digest(mac, expected):
                self.seen.append(nonce)
                return nonce, sdp
        except (TypeError, ValueError, KeyError, AttributeError):
            pass
        return None

    async def answer(self, websocket, rtc, offer, key):
        config = self.config
        servers = [rtc.RTCIceServer(config["stun"])] if config["stun"] else []
        if config["turn"]:
            servers.append(rtc.RTCIceServer(config["turn"], config["user"], config["password"]))
        connection = rtc.RTCPeerConnection(rtc.RTCConfiguration(iceServers=servers))
        active_channel = None

        @connection.on("datachannel")
        def channel_opened(channel):
            nonlocal active_channel
            if channel.label != LABEL or active_channel is not None or not self.current(key):
                channel.close()
                return
            active_channel = channel
            IncomingShot(channel, self.receiver, lambda: self.current(key))

        try:
            nonce, sdp = offer
            async with asyncio.timeout(25):
                await connection.setRemoteDescription(rtc.RTCSessionDescription(sdp=sdp, type="offer"))
                await connection.setLocalDescription(await connection.createAnswer())
                answer = connection.localDescription.sdp
                await websocket.send_json({
                    "kind": "answer", "sdp": answer, "nonce": nonce,
                    "mac": signature(key, "answer", self.receiver.identity.id, nonce, answer),
                })
            return connection
        except Exception as error:
            logging.debug("Remote negotiation failed: %s", type(error).__name__)
            await connection.close()
            return None
        except asyncio.CancelledError:
            await connection.close()
            raise


class IncomingShot:
    def __init__(self, channel, receiver, valid):
        self.channel = channel
        self.receiver = receiver
        self.valid = valid
        self.shot = None
        self.size = 0
        self.data = bytearray()
        self.finished = False
        channel.on("message", self.message)

    def message(self, data):
        if self.finished:
            return
        try:
            if self.shot is None:
                if not isinstance(data, str) or len(data) > 256:
                    raise ValueError
                header = json.loads(data)
                self.shot = uuid.UUID(header["id"])
                self.size = header["size"]
                if type(self.size) is not int or not 0 < self.size <= MAX_JPEG:
                    raise ValueError
            elif (isinstance(data, bytes) and 0 < len(data) <= CHUNK_LIMIT
                  and len(self.data) + len(data) <= self.size):
                self.data.extend(data)
                if len(self.data) == self.size:
                    self.finished = True
                    asyncio.ensure_future(self.commit())
            else:
                raise ValueError
        except (ValueError, KeyError, TypeError, AttributeError):
            self.finished = True
            self.send({"error": 422})

    async def commit(self):
        def authorize():
            if not self.valid():
                raise web.HTTPUnauthorized()
        try:
            result = await self.receiver.commit(self.shot, self.data, authorize)
            self.send({"result": result})
        except web.HTTPException as error:
            self.send({"error": error.status})
        finally:
            self.data.clear()

    def send(self, reply):
        if self.channel.readyState == "open":
            self.channel.send(json.dumps(reply, separators=(",", ":")))
