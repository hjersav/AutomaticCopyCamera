import asyncio

from aiohttp import web
from zeroconf import IPVersion, ServiceInfo
from zeroconf.asyncio import AsyncZeroconf

from .bluetooth import Bluetooth
from .receiver import PORT, SERVICE, lan_interfaces
from .remote import Remote
from .tor import OnionService


class Service:
    def __init__(self, receiver):
        self.receiver = receiver
        self.bluetooth = Bluetooth()
        self.remote = Remote(receiver, receiver.identity.credential.with_name("remote.json"))
        self.tor = OnionService(receiver.identity.credential.with_name("tor"))
        self.receiver.bluetooth_address = lambda: self.bluetooth.address
        self.addresses = []
        self.available = False
        self.discovery_failed = False
        self.stop = asyncio.Event()

    async def discovery(self):
        previous = None
        zeroconf = None
        info = None
        try:
            while True:
                addresses = sorted({ip for ip, _ in lan_interfaces()})
                self.addresses = addresses
                if addresses != previous:
                    if zeroconf:
                        if info:
                            await zeroconf.async_unregister_service(info)
                        await zeroconf.async_close()
                    zeroconf, info = None, None
                    try:
                        if addresses:
                            identity = self.receiver.identity
                            zeroconf = AsyncZeroconf(
                                interfaces=[str(ip) for ip in addresses], ip_version=IPVersion.V4
                            )
                            record = ServiceInfo(
                                SERVICE, f"acc-{identity.id}.{SERVICE}",
                                addresses=[ip.packed for ip in addresses], port=PORT,
                                properties={"id": identity.id}, server=identity.host + "."
                            )
                            await zeroconf.async_register_service(record)
                            info = record
                        self.discovery_failed = False
                        previous = addresses
                    except (OSError, RuntimeError):
                        self.discovery_failed = True
                await asyncio.sleep(4)
        finally:
            if zeroconf:
                await zeroconf.async_close()

    def qr(self, reconnect):
        if not self.available:
            raise ValueError("The receiver is unavailable. Check the tray status.")
        if not self.addresses and (reconnect or not self.bluetooth.available):
            raise ValueError("No available address. Connect to Wi-Fi or enable Bluetooth.")
        qr = self.receiver.code(reconnect, self.addresses, self.bluetooth.address)
        return (qr, self.addresses.copy(), None if reconnect else self.receiver.manual,
                self.receiver.identity.pin.hex()[:20].upper())

    async def run(self):
        if self.stop.is_set():
            return
        runner = web.AppRunner(self.receiver.app(), access_log=None, auto_decompress=False,
                               keepalive_timeout=8, shutdown_timeout=5)
        onion_runner = None
        await runner.setup()
        tasks = []
        try:
            tls = self.receiver.identity.tls()
            await web.TCPSite(runner, "0.0.0.0", PORT, ssl_context=tls).start()
            if self.tor.executable:
                onion_app = web.AppRunner(self.receiver.app(tor=True), access_log=None,
                                          auto_decompress=False, keepalive_timeout=8, shutdown_timeout=5)
                await onion_app.setup()
                onion_runner = onion_app
                await web.TCPSite(onion_runner, "127.0.0.1", 0, ssl_context=tls).start()
                self.tor.target_port = onion_runner.addresses[0][1]
            self.available = True
            tasks = [
                asyncio.create_task(self.discovery()),
                asyncio.create_task(self.bluetooth.run()),
                asyncio.create_task(self.remote.run()),
                asyncio.create_task(self.tor.run()),
            ]
            await self.stop.wait()
        finally:
            self.available = False
            for task in tasks:
                task.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
            await runner.cleanup()
            if onion_runner is not None:
                await onion_runner.cleanup()
            await self.receiver.clipboard.close()
