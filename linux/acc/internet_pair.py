import asyncio
import base64
import hashlib
import hmac
import json
import secrets

import aiohttp
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from .receiver import PORT, compact64, private_write
from .remote import phone_config


def encode(data):
    return compact64(json.dumps(data, separators=(",", ":")).encode())


def decode(data):
    return base64.urlsafe_b64decode(data + "=" * (-len(data) % 4))


def digest(text):
    return compact64(hashlib.sha256(text.encode()).digest())


def new_hello(identity=None):
    key = ec.generate_private_key(ec.SECP256R1())
    public = key.public_key().public_bytes(
        serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo
    )
    payload = {"key": compact64(public), "salt": secrets.token_urlsafe(16)}
    if identity:
        payload.update(id=identity.id, pin=compact64(identity.pin))
    hello = encode(payload)
    return key, hello, digest(hello)


def pair_material(private, peer_hello, desktop_commit, phone_commit):
    data = json.loads(decode(peer_hello))
    public = serialization.load_der_public_key(decode(data["key"]))
    if not isinstance(public, ec.EllipticCurvePublicKey) or not isinstance(public.curve, ec.SECP256R1):
        raise ValueError("Invalid pairing key")
    context = hashlib.sha256(f"ACC internet pair v1\n{desktop_commit}\n{phone_commit}".encode()).digest()
    extracted = hmac.digest(context, private.exchange(ec.ECDH(), public), "sha256")
    return context, extracted


def derive(master, label):
    return hmac.digest(master, label.encode() + b"\x01", "sha256")


def verification(master):
    value = derive(master, "verify").hex()[:10].upper()
    return f"{value[:5]} {value[5:]}"


class InternetPair:
    def __init__(self, receiver, config, addresses, bluetooth):
        self.receiver = receiver
        self.config = config
        self.addresses = [str(addr) for addr in addresses[:3]]
        self.bluetooth = bluetooth
        self.invite = None
        self.link = None
        self.code = None
        self.check = None
        self.error = None
        self.done = False
        self.approve = asyncio.Event()

    async def run(self):
        identity = self.receiver.identity
        private, hello, commitment = new_hello(identity)
        origin = self.config["signal"]
        headers = {"Authorization": f"Bearer {self.config['invite_key']}"}
        timeout = aiohttp.ClientTimeout(total=8)
        async with aiohttp.ClientSession(headers=headers, timeout=timeout) as session:
            endpoint = None
            token_hash = None
            delivered = False
            try:
                if identity.paired:
                    raise ValueError("Forget the current phone before pairing another one.")
                async with asyncio.timeout(295):
                    async with session.post(f"{origin}/v1/invites", json={"commit": commitment},
                                            allow_redirects=False) as response:
                        response.raise_for_status()
                        registered = await response.json()
                    self.invite = registered["invite"]
                    self.code = registered["code"]
                    self.link = f"{origin}/join#acc1.{self.invite}.{commitment}"
                    endpoint = f"{origin}/v1/invites/{self.invite}/desktop"

                    async def wait_field(field):
                        while not identity.paired:
                            async with session.get(endpoint, allow_redirects=False) as response:
                                response.raise_for_status()
                                data = await response.json()
                            if data.get("phone_canceled"):
                                raise ValueError("The phone canceled pairing.")
                            if field in data:
                                return data[field]
                            await asyncio.sleep(0.65)
                        raise ValueError("The PC is already paired.")

                    async def send(payload):
                        async with session.post(endpoint, json=payload, allow_redirects=False) as response:
                            response.raise_for_status()

                    phone_commit = await wait_field("phone_commit")
                    await send({"hello": hello})
                    phone_hello = await wait_field("phone_hello")
                    if not hmac.compare_digest(phone_commit, digest(phone_hello)):
                        raise ValueError("The phone’s verification data did not match.")
                    context, shared = pair_material(private, phone_hello, commitment, phone_commit)
                    self.check = verification(shared)
                    confirmation = await wait_field("phone_confirm")
                    await self.approve.wait()
                    if not hmac.compare_digest(confirmation, compact64(derive(shared, "phone approved"))):
                        raise ValueError("The phone did not confirm pairing.")
                    async with self.receiver.writes:
                        if identity.paired:
                            raise ValueError("The PC is already paired.")
                        token = secrets.token_urlsafe(32)
                        token_hash = hashlib.sha256(token.encode()).digest()
                        payload = json.dumps(dict(
                            id=identity.id, pin=compact64(identity.pin), token=token,
                            lan=self.addresses, port=PORT, bluetooth=self.bluetooth, remote=phone_config(self.config),
                        ), separators=(",", ":")).encode()
                        nonce = secrets.token_bytes(12)
                        grant = compact64(nonce + AESGCM(derive(shared, "grant")).encrypt(nonce, payload, context))
                        private_write(identity.credential, token_hash)
                        self.receiver.secret = self.receiver.manual = ""
                    # Retries reuse the grant if an acknowledgement was lost.
                    for attempt in range(3):
                        try:
                            await send({"grant": grant})
                            delivered = True
                            break
                        except (aiohttp.ClientConnectionError, TimeoutError):
                            if attempt == 2:
                                raise
                    self.done = True
            except TimeoutError:
                self.error = "The internet pairing invite expired or the server timed out."
            except (aiohttp.ClientError, OSError, ValueError, TypeError, KeyError) as error:
                self.error = str(error) if isinstance(error, ValueError) else "Could not complete internet pairing."
            finally:
                if not delivered:
                    if token_hash is not None:
                        async with self.receiver.writes:
                            if (identity.credential.is_file()
                                    and identity.credential.read_bytes() == token_hash):
                                identity.credential.unlink()
                    if endpoint:
                        try:
                            await session.delete(endpoint, allow_redirects=False)
                        except (aiohttp.ClientError, OSError, TimeoutError):
                            pass
