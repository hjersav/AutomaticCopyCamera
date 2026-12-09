import asyncio
import hashlib
import io
import json
import os
import secrets
import tempfile
import unittest
import uuid
from pathlib import Path

import aiohttp
import aiortc
from aiohttp import web
from PIL import Image

from acc.receiver import Identity, Receiver, private_write
from acc.remote import CHUNK_LIMIT, LABEL, Remote, mailbox, remote_config, signature
from remote.signaling import create_app


class Clipboard:
    def __init__(self):
        self.images = []

    async def publish(self, png):
        self.images.append(png)


class RemoteTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.identity = Identity(Path(directory.name))
        self.key = hashlib.sha256(secrets.token_urlsafe(32).encode()).digest()
        private_write(self.identity.credential, self.key)
        self.clipboard = Clipboard()
        self.receiver = Receiver(self.identity, self.clipboard)
        self.remote = Remote(self.receiver, Path(directory.name) / "remote.json")
        self.signal_key = secrets.token_urlsafe(32)
        runner = web.AppRunner(create_app(self.signal_key))
        await runner.setup()
        self.addAsyncCleanup(runner.cleanup)
        site = web.TCPSite(runner, "127.0.0.1", 0)
        await site.start()
        self.server = f"http://127.0.0.1:{runner.addresses[0][1]}"
        self.remote.config = dict(signal=self.server, key=self.signal_key, stun="", turn="",
                                  user="", password="")
        self.session = aiohttp.ClientSession()
        self.addAsyncCleanup(self.session.close)

    async def test_signaling_authentication_and_offline_reply(self):
        url = f"{self.server}/v1/signal/{mailbox(self.key)}/phone"
        with self.assertRaises(aiohttp.WSServerHandshakeError) as error:
            await self.session.ws_connect(url)
        self.assertEqual(error.exception.status, 401)
        async with self.session.ws_connect(url, headers={
            "Authorization": f"Bearer {self.signal_key}",
        }) as phone:
            await phone.send_json({"kind": "offer", "sdp": "sdp", "nonce": "unused", "mac": "mac"})
            self.assertEqual(await phone.receive_json(timeout=2), {"error": "peer_offline"})

    async def test_signed_remote_photo_and_cross_route_duplicate(self):
        image = io.BytesIO()
        Image.effect_noise((800, 900), 60).save(image, "JPEG")
        jpeg = image.getvalue()
        shot = uuid.uuid4()
        self.assertEqual(await self.receiver.commit(shot, jpeg, lambda: None), "copied")
        async with asyncio.TaskGroup() as group:
            listener = group.create_task(self.remote.listen(self.session, self.key, aiortc))
            try:
                async with asyncio.timeout(4):
                    while self.remote.status != "Remote ready":
                        await asyncio.sleep(0.025)
                self.assertEqual(await self.send(shot, jpeg), {"result": "duplicate"})
                self.assertEqual(await self.send(uuid.uuid4(), jpeg), {"result": "copied"})
            finally:
                listener.cancel()
        self.assertEqual(len(self.clipboard.images), 2)

    @unittest.skipUnless(os.getenv("ACC_TEST_TURN"), "requires a temporary TURN server")
    async def test_photo_with_only_turn_candidates(self):
        self.remote.config.update(turn=os.environ["ACC_TEST_TURN"], user="acc-test",
                                  password="test-coturn-password")
        image = io.BytesIO()
        Image.new("RGB", (240, 300), "blue").save(image, "JPEG")
        async with asyncio.TaskGroup() as group:
            listener = group.create_task(self.remote.listen(self.session, self.key, aiortc))
            try:
                async with asyncio.timeout(4):
                    while self.remote.status != "Remote ready":
                        await asyncio.sleep(0.025)
                self.assertEqual(await self.send(uuid.uuid4(), image.getvalue(), relay_only=True),
                                 {"result": "copied"})
            finally:
                listener.cancel()
        self.assertEqual(len(self.clipboard.images), 1)

    async def send(self, shot, jpeg, relay_only=False):
        nonce = str(uuid.uuid4())
        config = self.remote.config
        servers = [aiortc.RTCIceServer(config["turn"], config["user"], config["password"])] if config["turn"] else []
        peer = aiortc.RTCPeerConnection(aiortc.RTCConfiguration(iceServers=servers))
        channel = peer.createDataChannel(LABEL)
        opened = asyncio.Event()
        reply = asyncio.get_running_loop().create_future()

        @channel.on("open")
        def on_open():
            opened.set()

        @channel.on("message")
        def on_message(message):
            if not reply.done():
                reply.set_result(json.loads(message))

        try:
            async with asyncio.timeout(28), self.session.ws_connect(
                f"{self.server}/v1/signal/{mailbox(self.key)}/phone",
                headers={"Authorization": f"Bearer {self.signal_key}"},
            ) as phone:
                await peer.setLocalDescription(await peer.createOffer())
                sdp = peer.localDescription.sdp
                if relay_only:
                    sdp = self.relay_candidates(sdp)
                envelope = {
                    "kind": "offer", "nonce": nonce, "sdp": sdp,
                    "mac": signature(self.key, "offer", self.identity.id, nonce, sdp),
                }
                if not relay_only:
                    await phone.send_json({**envelope, "mac": "invalid"})
                    too_soon = asyncio.create_task(phone.receive())
                    await asyncio.sleep(0.1)
                    self.assertFalse(too_soon.done(), "desktop replied to a tampered offer")
                    too_soon.cancel()
                    await asyncio.gather(too_soon, return_exceptions=True)
                await phone.send_json(envelope)
                answer = await phone.receive_json()
                self.assertEqual(answer["nonce"], nonce)
                self.assertEqual(answer["mac"], signature(
                    self.key, "answer", self.identity.id, nonce, answer["sdp"]
                ))
                sdp = self.relay_candidates(answer["sdp"]) if relay_only else answer["sdp"]
                await peer.setRemoteDescription(aiortc.RTCSessionDescription(sdp, "answer"))
                await opened.wait()
                channel.send(json.dumps({"id": str(shot), "size": len(jpeg)}))
                for start in range(0, len(jpeg), CHUNK_LIMIT):
                    channel.send(jpeg[start:start + CHUNK_LIMIT])
                return await reply
        finally:
            await peer.close()

    def test_remote_setup_is_bound_to_pairing(self):
        with self.assertRaises(ValueError):
            remote_config({"signal": "http://example.org", "key": self.signal_key})
        self.remote.config = remote_config({"signal": "https://example.org", "key": self.signal_key})
        prefix, receiver, payload, mac = self.remote.setup_code().split(":")
        self.assertEqual((prefix, receiver), ("ACCR1", self.identity.id))
        self.assertEqual(mac, signature(self.key, "setup", self.identity.id, "", payload))
        self.assertNotEqual(mac, signature(b"x" * 32, "setup", self.identity.id, "", payload))

    @staticmethod
    def relay_candidates(sdp):
        candidates = [line for line in sdp.splitlines()
                      if not line.startswith("a=candidate:") or " typ relay " in f"{line} "]
        if not any(" typ relay " in f"{line} " for line in candidates):
            raise AssertionError("TURN did not produce a relay candidate")
        return "\r\n".join(candidates) + "\r\n"
