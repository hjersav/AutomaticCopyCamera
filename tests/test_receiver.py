import asyncio
import base64
import io
import os
from pathlib import Path
import json
import secrets
import socket
import ssl
import tempfile
import unittest
import uuid

from aiohttp import ClientConnectorCertificateError, ClientSession, TCPConnector, web
from aiohttp.abc import AbstractResolver
from PIL import Image

from acc.bluetooth import Bluetooth
from acc.clipboard import Clipboard, output
from acc.receiver import Identity, MAX_JPEG, Receiver, compact64, tor_qr


def jpeg(color, size=(4, 3), orientation=None):
    file = io.BytesIO()
    exif = Image.Exif()
    if orientation:
        exif[274] = orientation
    Image.new("RGB", size, color).save(file, "JPEG", exif=exif)
    return file.getvalue()


class TorQrTests(unittest.TestCase):
    def test_compact_tor_qr_preserves_the_payload_and_reduces_modules(self):
        import qrcode

        self.assertEqual(tor_qr("ACC3:" + compact64(b"AB")), "ACC4:BB8")
        self.assertEqual(tor_qr("ACC3:" + compact64(b"\xff")), "ACC4:U5")
        invite = "ACC3:" + compact64(bytes(range(118)))
        sizes = []
        for text in (invite, tor_qr(invite)):
            qr = qrcode.QRCode(error_correction=qrcode.constants.ERROR_CORRECT_M)
            qr.add_data(text)
            qr.make()
            sizes.append(qr.modules_count)
        self.assertLess(sizes[1], sizes[0])


class ClipboardStub:
    def __init__(self):
        self.writes = []
        self.fail = False

    async def publish(self, png):
        if self.fail:
            raise RuntimeError("Could not confirm the clipboard")
        self.writes.append(png)


class LoopbackResolver(AbstractResolver):
    async def resolve(self, host, port=0, family=0):
        return [dict(hostname=host, host="127.0.0.1", port=port, family=socket.AF_INET,
                     proto=socket.IPPROTO_TCP, flags=0)]

    async def close(self):
        pass


class ReceiverTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.identity = Identity(Path(self.directory.name))
        self.clipboard = ClipboardStub()
        self.receiver = Receiver(self.identity, self.clipboard)
        app = web.AppRunner(self.receiver.app(), auto_decompress=False)
        await app.setup()
        self.addAsyncCleanup(app.cleanup)
        site = web.TCPSite(app, "127.0.0.1", 0, ssl_context=self.identity.tls())
        await site.start()
        self.port = app.addresses[0][1]
        self.base = f"https://{self.identity.host}:{self.port}"
        self.session = self.connect(self.identity)
        self.addAsyncCleanup(self.session.close)
        self.token = secrets.token_urlsafe(32)
        self.headers = {"Authorization": f"Bearer {self.token}"}

    @staticmethod
    def connect(identity):
        context = ssl.create_default_context(cafile=identity.cert_path)
        return ClientSession(connector=TCPConnector(ssl=context, resolver=LoopbackResolver()))

    async def pair(self):
        self.receiver.code(False, [], "AA:BB:CC:DD:EE:FF")
        payload = {"secret": self.receiver.secret, "token": self.token}
        async with self.session.post(self.base + "/v1/pair", json=payload) as response:
            self.assertEqual(response.status, 200)
            self.assertEqual((await response.json())["id"], self.identity.id)
        return payload

    async def upload(self, shot, body, status=200, result=None):
        async with self.session.put(self.base + f"/v1/shots/{shot}", data=body,
                                    headers={**self.headers, "Content-Type": "image/jpeg"}) as response:
            self.assertEqual(response.status, status)
            if result:
                self.assertEqual((await response.json())["result"], result)

    async def test_pair_status_duplicate_revocation_and_identity_persistence(self):
        body = await self.pair()
        async with self.session.post(self.base + "/v1/pair", json=body) as response:
            self.assertEqual(response.status, 403)
        persisted = Identity(Path(self.directory.name))
        self.assertEqual(persisted.pin, self.identity.pin)
        self.assertTrue(persisted.accepts(self.token))

        shot = uuid.uuid4()
        first = jpeg("red", orientation=6)
        await self.upload(shot, first, result="copied")
        with Image.open(io.BytesIO(self.clipboard.writes[0])) as png:
            self.assertEqual(png.size, (3, 4))
        await self.upload(uuid.uuid4(), jpeg("blue"), result="copied")
        await self.session.close()

        # A different connection models Bluetooth after the first acknowledgment was lost.
        self.session = self.connect(self.identity)
        self.addAsyncCleanup(self.session.close)
        await self.upload(shot, first, result="duplicate")
        self.assertEqual(len(self.clipboard.writes), 2)
        await self.receiver.forget()
        await self.upload(shot, first, status=401)

    async def test_compact_qr_and_manual_pairing(self):
        qr = self.receiver.code(False, ["192.168.43.2"], "AA:BB:CC:DD:EE:FF")
        self.assertLess(len(qr), 110)
        payload = base64.urlsafe_b64decode(qr.removeprefix("ACC2:") + "===")
        self.assertEqual(payload[0], 5)
        self.assertEqual(payload[1:17].hex(), self.identity.id)
        self.assertEqual(payload[17:49], self.identity.pin)
        self.assertEqual(compact64(payload[49:65]), self.receiver.secret)
        self.assertEqual(payload[65:69], socket.inet_aton("192.168.43.2"))
        self.assertEqual(payload[69:], bytes.fromhex("AABBCCDDEEFF"))

        self.assertRegex(self.receiver.manual, r"^[0-9]{6}$")
        async with self.session.get(self.base + "/v1/pair-info") as response:
            self.assertEqual(response.status, 200)
            self.assertEqual(set(await response.json()), {"id", "bluetooth"})
        async with self.session.post(self.base + "/v1/pair", json={
            "secret": self.receiver.manual, "token": self.token
        }) as response:
            self.assertEqual(response.status, 200)
        async with self.session.get(self.base + "/v1/pair-info") as response:
            self.assertEqual(response.status, 403)
        reconnect = self.receiver.code(True, ["192.168.43.2"], None)
        self.assertLess(len(reconnect), 35)

    async def test_tor_pairing_and_delivery_share_the_existing_credential_and_clipboard(self):
        onion_app = web.AppRunner(self.receiver.app(tor=True))
        await onion_app.setup()
        self.addAsyncCleanup(onion_app.cleanup)
        await web.TCPSite(onion_app, "127.0.0.1", 0, ssl_context=self.identity.tls()).start()
        onion_base = f"https://{self.identity.host}:{onion_app.addresses[0][1]}"
        onion = base64.b32encode(bytes(range(35))).decode().lower() + ".onion"
        self.receiver.code(False, ["192.168.43.2"], None)
        invite = self.receiver.code(False, [], None, onion)
        raw = base64.urlsafe_b64decode(invite.removeprefix("ACC3:") + "===")
        self.assertEqual(raw[1:17].hex(), self.identity.id)
        self.assertEqual(raw[17:49], self.identity.pin)
        self.assertEqual(raw[65:], bytes(range(35)))
        secret = compact64(raw[49:65])

        async with self.session.get(onion_base + "/v1/pair-info") as response:
            self.assertEqual(response.status, 404)
        for base, credential, status in [
            (onion_base, self.receiver.manual, 400),
            (onion_base, self.receiver.secret, 403),
            (self.base, secret, 403),
            (onion_base, secret, 200),
            (onion_base, secret, 403),
        ]:
            async with self.session.post(base + "/v1/pair", json={
                "secret": credential, "token": self.token,
            }) as response:
                self.assertEqual(response.status, status)
        async with self.session.get(onion_base + "/v1/status", headers=self.headers) as response:
            self.assertEqual((await response.json())["id"], self.identity.id)
        setup = self.receiver.code(True, [], None, onion)
        self.assertEqual(base64.urlsafe_b64decode(setup[5:] + "===")[17:], bytes(range(35)))

        shot = uuid.uuid4()
        await self.upload(shot, jpeg("red"), result="copied")
        await self.upload(uuid.uuid4(), jpeg("blue"), result="copied")
        async with self.session.put(onion_base + f"/v1/shots/{shot}", data=jpeg("red"),
                                    headers={**self.headers, "Content-Type": "image/jpeg"}) as response:
            self.assertEqual((await response.json())["result"], "duplicate")
        self.assertEqual(len(self.clipboard.writes), 2)
        await self.receiver.forget()
        async with self.session.get(onion_base + "/v1/status", headers=self.headers) as response:
            self.assertEqual(response.status, 401)

    async def test_numeric_code_attempt_limit_preserves_qr(self):
        self.receiver.code(False, ["192.168.43.2"], None)
        bad = "111111" if self.receiver.manual != "111111" else "111112"
        for _ in range(5):
            async with self.session.post(self.base + "/v1/pair", json={
                "secret": bad, "token": self.token
            }) as response:
                self.assertEqual(response.status, 403)
        async with self.session.post(self.base + "/v1/pair", json={
            "secret": self.receiver.manual, "token": self.token
        }) as response:
            self.assertEqual(response.status, 429)
        async with self.session.post(self.base + "/v1/pair", json={
            "secret": self.receiver.secret, "token": self.token
        }) as response:
            self.assertEqual(response.status, 200)

    async def test_validation_and_explicit_retry(self):
        await self.pair()
        shot = uuid.uuid4()
        await self.upload(shot, b"no photo", status=422)
        await self.upload(shot, jpeg("red", (2561, 1)), status=422)
        await self.upload(shot, io.BytesIO(b"0" * (MAX_JPEG + 1)), status=413)
        self.clipboard.fail = True
        await self.upload(shot, jpeg("red"), status=503)
        self.assertFalse(self.clipboard.writes)
        self.clipboard.fail = False
        await self.upload(shot, jpeg("red"), result="copied")

    async def test_expired_code_and_wrong_certificate(self):
        self.receiver.code(False, [], None)
        self.receiver.deadline = 0
        async with self.session.post(self.base + "/v1/pair", json={
            "secret": self.receiver.secret, "token": self.token
        }) as response:
            self.assertEqual(response.status, 403)

        with tempfile.TemporaryDirectory() as other:
            async with self.connect(Identity(Path(other))) as wrong:
                with self.assertRaises(ClientConnectorCertificateError):
                    await wrong.get(self.base + "/v1/status", headers=self.headers)


    async def test_tls_pairing_and_transfer_through_stream_relay(self):
        connection, phone = socket.socketpair()
        connection.setblocking(False)
        phone.setblocking(False)
        relay = asyncio.create_task(Bluetooth(self.port).relay(connection))
        self.addAsyncCleanup(asyncio.wait_for, relay, 3)
        trust = ssl.create_default_context(cafile=self.identity.cert_path)
        read, write = await asyncio.open_connection(sock=phone, ssl=trust,
                                                     server_hostname=self.identity.host)
        self.addCleanup(write.close)

        async def request(method, path, body, headers):
            fields = {"Host": self.identity.host, "Content-Length": str(len(body)), **headers}
            head = f"{method} {path} HTTP/1.1\r\n"
            head += "".join(f"{key}: {value}\r\n" for key, value in fields.items()) + "\r\n"
            write.write(head.encode() + body)
            await write.drain()
            header = (await read.readuntil(b"\r\n\r\n")).decode()
            self.assertTrue(header.startswith("HTTP/1.1 200 OK"), header)
            size = next(int(line.split(":")[1]) for line in header.splitlines()
                        if line.lower().startswith("content-length:"))
            return json.loads(await read.readexactly(size))

        try:
            self.receiver.code(False, [], "AA:BB:CC:DD:EE:FF")
            body = json.dumps({"secret": self.receiver.secret, "token": self.token}).encode()
            self.assertEqual(await request("POST", "/v1/pair", body, {
                "Content-Type": "application/json"
            }), {"id": self.identity.id})
            self.assertEqual(await request("PUT", f"/v1/shots/{uuid.uuid4()}", jpeg("red"), {
                **self.headers, "Content-Type": "image/jpeg"
            }), {"result": "copied"})
        finally:
            write.close()
            try:
                await asyncio.wait_for(write.wait_closed(), 1)
            except (TimeoutError, ConnectionError):
                pass

    async def test_concurrent_retries_commit_once(self):
        await self.pair()
        shot = uuid.uuid4()
        await asyncio.gather(*(self.upload(shot, jpeg("red")) for _ in range(4)))
        self.assertEqual(len(self.clipboard.writes), 1)


@unittest.skipUnless(os.getenv("ACC_TEST_CLIPBOARD") == "1", "requires a graphical test session")
class NativeClipboardTests(unittest.IsolatedAsyncioTestCase):
    async def test_repeated_paste_and_replacement(self):
        clipboard = Clipboard()
        self.addAsyncCleanup(clipboard.close)
        self.assertIsNone(await clipboard.check())
        read = ("wl-paste", "--no-newline", "--type", "image/png") if clipboard.mode == "wayland" else (
            "xclip", "-out", "-selection", "clipboard", "-t", "image/png"
        )
        for color in ("red", "green"):
            file = io.BytesIO()
            Image.new("RGB", (6, 6), color).save(file, "PNG")
            png = file.getvalue()
            await clipboard.publish(png)
            self.assertEqual(await output(*read), png)
            self.assertEqual(await output(*read), png)
