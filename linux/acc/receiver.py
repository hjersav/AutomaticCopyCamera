import asyncio
import base64
import hashlib
import hmac
import io
import ipaddress
import json
import os
import re
import secrets
import socket
import ssl
import tempfile
import time
import uuid
from datetime import datetime, timedelta, timezone

import psutil
from aiohttp import web
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID
from PIL import Image, ImageOps

from .tor import ONION

PORT = 48842
SERVICE = "_acc-camera._tcp.local."
PROFILE = "cb549066-fd11-493c-958a-e005f5f962b7"
MAX_JPEG = 10 * 1024 * 1024
TOKEN = re.compile(r"[A-Za-z0-9_-]{43}")
QR_SECRET = re.compile(r"[A-Za-z0-9_-]{22}")
MANUAL_CODE = re.compile(r"[0-9]{6}")
MANUAL_ATTEMPTS = 5
QR_ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ $%*+-./:"


def compact64(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def tor_qr(invite):
    # Base45 lets the QR encode the whole invite in alphanumeric mode.
    encoded = invite.removeprefix("ACC3:")
    payload = base64.urlsafe_b64decode(encoded + "=" * (-len(encoded) % 4))
    result = ["ACC4:"]
    for offset in range(0, len(payload), 2):
        block = payload[offset:offset + 2]
        value = int.from_bytes(block, "big")
        for _ in range(len(block) + 1):
            value, digit = divmod(value, 45)
            result.append(QR_ALPHABET[digit])
    return "".join(result)


def lan_interfaces():
    interfaces = []
    statuses = psutil.net_if_stats()
    for name, addresses in psutil.net_if_addrs().items():
        status = statuses.get(name)
        if not status or not status.isup:
            continue
        for address in addresses:
            if address.family != socket.AF_INET or not address.netmask:
                continue
            ip = ipaddress.IPv4Address(address.address)
            if not ip.is_loopback and not ip.is_unspecified:
                interfaces.append((ip, ipaddress.IPv4Network(
                    (address.address, address.netmask), strict=False
                )))
    return interfaces


def private_write(path, data):
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as file:
        temporary = file.name
        try:
            file.write(data)
            file.flush()
            os.fsync(file.fileno())
            os.replace(temporary, path)
        finally:
            if os.path.exists(temporary):
                os.unlink(temporary)


class Identity:
    def __init__(self, directory):
        directory.mkdir(mode=0o700, parents=True, exist_ok=True)
        self.credential = directory / "phone.sha256"
        self.id_path = directory / "receiver-id"
        if not self.id_path.exists():
            private_write(self.id_path, uuid.uuid4().hex.encode())
        self.id = self.id_path.read_text()
        self.host = f"acc-{self.id}.local"
        self.key_path = directory / "key.pem"
        self.cert_path = directory / "cert.pem"
        if not self.key_path.exists() or not self.cert_path.exists():
            key = ec.generate_private_key(ec.SECP256R1())
            name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, self.host)])
            now = datetime.now(timezone.utc)
            cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
                    .public_key(key.public_key()).serial_number(x509.random_serial_number())
                    .not_valid_before(now - timedelta(days=1))
                    .not_valid_after(now + timedelta(days=3650))
                    .add_extension(x509.SubjectAlternativeName([x509.DNSName(self.host)]),
                                   critical=False)
                    .sign(key, hashes.SHA256()))
            private_write(self.key_path, key.private_bytes(
                serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                serialization.NoEncryption()
            ))
            private_write(self.cert_path, cert.public_bytes(serialization.Encoding.PEM))
        cert = x509.load_pem_x509_certificate(self.cert_path.read_bytes())
        self.pin = cert.fingerprint(hashes.SHA256())

    def tls(self):
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.minimum_version = ssl.TLSVersion.TLSv1_2
        context.load_cert_chain(self.cert_path, self.key_path)
        return context

    @property
    def paired(self):
        return self.credential.exists()

    def accepts(self, token):
        return bool(token and TOKEN.fullmatch(token) and self.paired and
                    hmac.compare_digest(self.credential.read_bytes(),
                                        hashlib.sha256(token.encode()).digest()))


def image_png(jpeg):
    with Image.open(io.BytesIO(jpeg), formats=["JPEG"]) as image:
        if not 0 < min(image.size) <= max(image.size) <= 2560:
            raise ValueError("Invalid image dimensions")
        upright = ImageOps.exif_transpose(image).convert("RGB")
        output = io.BytesIO()
        # Copy only pixel data so input metadata is never embedded in the clipboard.
        upright.info.clear()
        upright.save(output, format="PNG", compress_level=1)
        return output.getvalue()


class Receiver:
    def __init__(self, identity, clipboard):
        self.identity = identity
        self.clipboard = clipboard
        self.secret = ""
        self.manual = ""
        self.manual_attempts = 0
        self.deadline = 0
        self.tor_secret = ""
        self.tor_deadline = 0
        self.writes = asyncio.Lock()
        self.committed = set()
        self.bluetooth_address = lambda: None

    def code(self, reconnect, addresses, bluetooth, onion=None):
        if reconnect != self.identity.paired:
            raise ValueError("Choose Reconnect QR for a paired phone")
        if onion is not None and not ONION.fullmatch(onion):
            raise ValueError("Invalid onion address")
        addresses = addresses[:3]
        flags = len(addresses) | (4 if bluetooth else 0) | (8 if reconnect else 0)
        payload = bytes([flags]) + bytes.fromhex(self.identity.id)
        if not reconnect:
            secret = secrets.token_bytes(16)
            if onion:
                self.tor_secret = compact64(secret)
                self.tor_deadline = time.monotonic() + 300
            else:
                self.secret = compact64(secret)
                self.manual = f"{secrets.randbelow(1_000_000):06d}"
                self.manual_attempts = MANUAL_ATTEMPTS
                self.deadline = time.monotonic() + 300
            payload += self.identity.pin + secret
        payload += b"".join(ipaddress.IPv4Address(ip).packed for ip in addresses)
        if bluetooth:
            payload += bytes.fromhex(bluetooth.replace(":", ""))
        if onion:
            payload += base64.b32decode(onion.removesuffix(".onion"), casefold=True)
            return "ACC3:" + compact64(payload)
        return "ACC2:" + compact64(payload)

    def pairing_open(self):
        return bool(self.secret and not self.identity.paired and time.monotonic() < self.deadline)

    async def forget(self):
        async with self.writes:
            self.identity.credential.unlink(missing_ok=True)
            self.secret = self.manual = ""
            self.tor_secret = ""

    @web.middleware
    async def local_only(self, request, handler):
        transport = request.transport
        if transport is None:
            raise web.HTTPForbidden()
        incoming = ipaddress.IPv4Address(transport.get_extra_info("peername")[0])
        local = ipaddress.IPv4Address(transport.get_extra_info("sockname")[0])
        if not (incoming.is_loopback and local.is_loopback) and not any(
            local == ip and incoming in subnet for ip, subnet in lan_interfaces()
        ):
            raise web.HTTPForbidden()
        return await handler(request)

    def app(self, tor=False):
        app = web.Application(client_max_size=MAX_JPEG, middlewares=[self.local_only])
        async def pair(request):
            return await self.pair(request, tor=tor)

        app.add_routes([
            web.post("/v1/pair", pair),
            web.get("/v1/status", self.status, allow_head=False),
            web.put("/v1/shots/{shot_id}", self.upload),
        ])
        if not tor:
            app.add_routes([web.get("/v1/pair-info", self.pair_info, allow_head=False)])
        return app

    async def pair_info(self, request):
        if not self.pairing_open():
            raise web.HTTPForbidden()
        return web.json_response({
            "id": self.identity.id,
            "bluetooth": self.bluetooth_address(),
        })

    async def pair(self, request, tor=False):
        try:
            length = request.content_length
            if not length or length > 2048 or request.content_type != 'application/json':
                raise ValueError
            async with asyncio.timeout(5):
                body = json.loads(await request.content.readexactly(length))
            secret, token = body["secret"], body["token"]
            if not (isinstance(token, str) and TOKEN.fullmatch(token)
                    and isinstance(secret, str)
                    and (QR_SECRET.fullmatch(secret) or (not tor and MANUAL_CODE.fullmatch(secret)))):
                raise ValueError
        except (ValueError, KeyError, TypeError, TimeoutError, asyncio.IncompleteReadError):
            return web.json_response({"error": "Invalid pairing request"}, status=400)
        pairing_open = (self.tor_secret and not self.identity.paired
                        and time.monotonic() < self.tor_deadline) if tor else self.pairing_open()
        if not pairing_open:
            return web.json_response({"error": "Pairing code unavailable or expired"}, status=403)
        if MANUAL_CODE.fullmatch(secret):
            if self.manual_attempts <= 0:
                return web.json_response({"error": "Open a new pairing window"}, status=429)
            self.manual_attempts -= 1
            expected = self.manual
        else:
            expected = self.tor_secret if tor else self.secret
        if not hmac.compare_digest(secret, expected):
            return web.json_response({"error": "Pairing code did not match"}, status=403)
        private_write(self.identity.credential, hashlib.sha256(token.encode()).digest())
        self.secret = self.manual = ""
        self.tor_secret = ""
        return web.json_response({"id": self.identity.id})

    def authorize(self, request):
        prefix, _, token = request.headers.get("Authorization", "").partition(" ")
        if prefix != "Bearer" or not self.identity.accepts(token):
            raise web.HTTPUnauthorized()

    async def status(self, request):
        self.authorize(request)
        return web.json_response({"id": self.identity.id})

    async def upload(self, request):
        self.authorize(request)
        try:
            shot = uuid.UUID(request.match_info["shot_id"])
        except ValueError:
            raise web.HTTPBadRequest(text="Invalid shot ID") from None
        if request.content_type != "image/jpeg" or request.headers.get("Content-Encoding"):
            raise web.HTTPUnsupportedMediaType()
        if request.content_length is not None and request.content_length > MAX_JPEG:
            raise web.HTTPRequestEntityTooLarge(
                max_size=MAX_JPEG, actual_size=request.content_length
            )
        try:
            async with asyncio.timeout(75):
                data = bytearray()
                async for chunk in request.content.iter_chunked(64 * 1024):
                    data.extend(chunk)
                    if len(data) > MAX_JPEG:
                        raise web.HTTPRequestEntityTooLarge(max_size=MAX_JPEG, actual_size=len(data))
        except TimeoutError:
            raise web.HTTPRequestTimeout() from None

        try:
            result = await self.commit(shot, data, lambda: self.authorize(request))
        except web.HTTPServiceUnavailable as error:
            return web.json_response({"error": error.text}, status=503)
        return web.json_response({"result": result})

    async def commit(self, shot, data, authorize):
        async with self.writes:
            authorize()
            if shot in self.committed:
                return "duplicate"
            try:
                png = await asyncio.to_thread(image_png, data)
            except (ValueError, OSError, Image.DecompressionBombError):
                raise web.HTTPUnprocessableEntity(text="Invalid JPEG") from None
            authorize()
            try:
                await self.clipboard.publish(png)
            except (OSError, RuntimeError, TimeoutError) as error:
                raise web.HTTPServiceUnavailable(text=str(error)) from None
            self.committed.add(shot)
        return "copied"
