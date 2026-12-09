import asyncio
import logging
import socket

from dbus_next import BusType, Variant
from dbus_next.aio import MessageBus
from dbus_next.service import ServiceInterface, method
from dbus_next.errors import DBusError

from .receiver import PORT, PROFILE

PATH = "/io/github/automaticcopycamera/Profile"
BLUEZ = "org.bluez"


async def copy_stream(reader, writer):
    while data := await reader.read(65536):
        writer.write(data)
        await writer.drain()


class Bluetooth(ServiceInterface):
    def __init__(self, port=PORT):
        super().__init__("org.bluez.Profile1")
        self.port = port
        self.address = None
        self.available = False
        self.connections = {}

    @method(name="Release")
    def release(self):
        self.available = False
        self.cancel_connections()

    @method(name="NewConnection")
    def new_connection(self, device: "o", fd: "h", properties: "a{sv}"):
        connection = socket.socket(fileno=fd)
        if self.connections:
            connection.close()
            raise DBusError("org.bluez.Error.Rejected", "Receiver is busy")
        connection.setblocking(False)
        task = asyncio.create_task(self.relay(connection))
        self.connections[device] = task
        task.add_done_callback(lambda _: (connection.close(), self.connections.pop(device, None)))

    @method(name="RequestDisconnection")
    def disconnect(self, device: "o"):
        if task := self.connections.get(device):
            task.cancel()

    def cancel_connections(self):
        for task in self.connections.values():
            task.cancel()

    async def relay(self, connection):
        writers = []
        tasks = []
        try:
            radio_read, radio_write = await asyncio.open_connection(sock=connection)
            writers.append(radio_write)
            local_read, local_write = await asyncio.open_connection("127.0.0.1", self.port)
            writers.append(local_write)
            async with asyncio.timeout(120):
                tasks = [
                    asyncio.create_task(copy_stream(radio_read, local_write)),
                    asyncio.create_task(copy_stream(local_read, radio_write)),
                ]
                await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
        except (OSError, TimeoutError):
            pass
        finally:
            for task in tasks:
                task.cancel()
            for writer in writers:
                writer.close()
            await asyncio.gather(*tasks, return_exceptions=True)

    async def run(self):
        while True:
            bus = None
            try:
                bus = await MessageBus(bus_type=BusType.SYSTEM, negotiate_unix_fd=True).connect()
                root = bus.get_proxy_object(BLUEZ, "/", await bus.introspect(BLUEZ, "/"))
                manager = root.get_interface("org.freedesktop.DBus.ObjectManager")
                if not await self.find_adapter(manager):
                    await asyncio.sleep(4)
                    continue
                bluez = bus.get_proxy_object(
                    BLUEZ, "/org/bluez", await bus.introspect(BLUEZ, "/org/bluez")
                )
                profiles = bluez.get_interface("org.bluez.ProfileManager1")
                bus.export(PATH, self)
                await profiles.call_register_profile(PATH, PROFILE, {
                    "Name": Variant("s", "Automatic Copy Camera"),
                    "Role": Variant("s", "server"),
                    "RequireAuthentication": Variant("b", True),
                })
                while adapter := await self.find_adapter(manager):
                    self.address, self.available = adapter
                    await asyncio.sleep(3)
                await profiles.call_unregister_profile(PATH)
            except (OSError, DBusError, EOFError, RuntimeError) as error:
                logging.debug("Bluetooth unavailable: %s", error)
                await asyncio.sleep(4)
            finally:
                self.available = False
                self.cancel_connections()
                if bus:
                    bus.disconnect()

    @staticmethod
    async def find_adapter(manager):
        adapters = [
            (adapter["Address"].value, adapter["Powered"].value)
            for interfaces in (await manager.call_get_managed_objects()).values()
            if (adapter := interfaces.get("org.bluez.Adapter1"))
        ]
        return max(adapters, key=lambda adapter: adapter[1], default=None)
