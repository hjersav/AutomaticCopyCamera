import asyncio
import hashlib
import json
import secrets
import tempfile
import unittest
from pathlib import Path
from urllib.parse import urlsplit

import aiohttp
from aiohttp import web
from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from acc.internet_pair import InternetPair, decode, derive, digest, new_hello, pair_material, verification
from acc.receiver import Identity, Receiver, compact64
from remote.signaling import create_app


class InternetPairTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.identity = Identity(Path(temp.name))
        self.receiver = Receiver(self.identity, None)
        self.key = secrets.token_urlsafe(32)
        self.invite_key = secrets.token_urlsafe(32)
        runner = web.AppRunner(create_app(self.key, self.invite_key))
        await runner.setup()
        self.addAsyncCleanup(runner.cleanup)
        site = web.TCPSite(runner, "127.0.0.1", 0)
        await site.start()
        self.origin = f"http://127.0.0.1:{runner.addresses[0][1]}"
        self.config = dict(signal=self.origin, key=self.key, stun="", turn="", user="", password="", invite_key=self.invite_key)
        self.session = aiohttp.ClientSession()
        self.addAsyncCleanup(self.session.close)

    async def await_value(self, getter):
        async with asyncio.timeout(5):
            while not (result := getter()):
                await asyncio.sleep(0.025)
        return result

    async def pair(self, use_link):
        desktop = InternetPair(self.receiver, self.config, ["192.168.0.192"], None)
        task = asyncio.create_task(desktop.run())
        try:
            await self.await_value(lambda: desktop.link)
            _, invite, anchor = urlsplit(desktop.link).fragment.split(".")
            if use_link:
                async with self.session.get(f"{self.origin}/join") as landing:
                    self.assertIn("Open in Automatic Copy Camera", await landing.text())
                    self.assertNotIn(invite, await landing.text())
            private, hello, phone_commit = new_hello()
            claim = secrets.token_urlsafe(32)
            target = invite if use_link else desktop.code
            async with self.session.post(f"{self.origin}/v1/invites/join", json={
                "locate": target, "claim": claim, "commit": phone_commit,
            }) as response:
                self.assertEqual(response.status, 200)
                joined = await response.json()
            if use_link:
                self.assertEqual(joined["commit"], anchor)
            self.assertEqual(joined["invite"], invite)
            phone_url = f"{self.origin}/v1/invites/{invite}/phone"
            headers = {"Authorization": f"Bearer {claim}"}

            async def phone_field(field):
                async with asyncio.timeout(5):
                    while True:
                        async with self.session.get(phone_url, headers=headers) as response:
                            self.assertEqual(response.status, 200)
                            data = await response.json()
                        if field in data:
                            return data[field]
                        await asyncio.sleep(0.05)

            desktop_hello = await phone_field("desktop_hello")
            self.assertEqual(joined["commit"], digest(desktop_hello))
            async with self.session.post(phone_url, headers=headers, json={"hello": hello}) as response:
                self.assertEqual(response.status, 204)
            context, master = pair_material(private, desktop_hello, joined["commit"], phone_commit)
            self.assertEqual(await self.await_value(lambda: desktop.check), verification(master))
            desktop.approve.set()
            await asyncio.sleep(0.1)
            self.assertFalse(self.identity.paired, "desktop approval alone created a credential")
            async with self.session.post(phone_url, headers=headers, json={
                "confirm": compact64(derive(master, "phone approved")),
            }) as response:
                self.assertEqual(response.status, 204)
            blob = decode(await phone_field("grant"))
            with self.assertRaises(InvalidTag):
                AESGCM(secrets.token_bytes(32)).decrypt(blob[:12], blob[12:], context)
            peer = json.loads(AESGCM(derive(master, "grant")).decrypt(blob[:12], blob[12:], context))
            self.assertEqual(peer["id"], self.identity.id)
            self.assertEqual(peer["pin"], compact64(self.identity.pin))
            self.assertNotIn("invite_key", peer["remote"])
            self.assertEqual(peer["remote"]["key"], self.key)
            self.assertTrue(self.identity.accepts(peer["token"]))
            self.assertEqual(hashlib.sha256(peer["token"].encode()).digest(),
                             self.identity.credential.read_bytes())
            await task
            self.assertTrue(desktop.done)
            async with self.session.post(f"{self.origin}/v1/invites/join", json={
                "locate": desktop.code, "claim": claim, "commit": phone_commit,
            }) as response:
                self.assertEqual(response.status, 404)
        finally:
            task.cancel()
            await asyncio.gather(task, return_exceptions=True)

    async def test_link_can_pair_across_the_signaling_service(self):
        await self.pair(True)

    async def test_numeric_pairing_grant_is_end_to_end_encrypted(self):
        await self.pair(False)

    async def test_signaling_key_cannot_create_invites(self):
        async with self.session.post(f"{self.origin}/v1/invites",
                                     headers={"Authorization": f"Bearer {self.key}"},
                                     json={"commit": secrets.token_urlsafe(32)}) as response:
            self.assertEqual(response.status, 401)

    async def test_cancel_revokes_code(self):
        desktop = InternetPair(self.receiver, self.config, [], None)
        task = asyncio.create_task(desktop.run())
        await self.await_value(lambda: desktop.link)
        task.cancel()
        await asyncio.gather(task, return_exceptions=True)
        async with self.session.post(f"{self.origin}/v1/invites/join", json={
            "locate": desktop.code, "claim": secrets.token_urlsafe(32), "commit": secrets.token_urlsafe(32),
        }) as response:
            self.assertEqual(response.status, 404)
        self.assertFalse(self.identity.paired)
