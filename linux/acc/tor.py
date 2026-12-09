import asyncio
import os
import re
import shutil


ONION = re.compile(r"[a-z2-7]{56}\.onion")
BOOTSTRAP = re.compile(rb"Bootstrapped (\d+)%")


class OnionService:
    def __init__(self, directory):
        self.directory = directory
        self.preference = directory / "tor-enabled"
        self.executable = shutil.which("tor")
        self.enabled = self.preference.exists()
        self.address = None
        self.status = ""
        self.changed = asyncio.Event()
        self.target_port = None

    def enable(self, enabled):
        if enabled:
            if not self.executable:
                raise ValueError("Install the tor package and reopen Automatic Copy Camera.")
            self.directory.mkdir(mode=0o700, exist_ok=True)
            self.preference.touch(mode=0o600)
            self.status = "Connecting to Tor…"
        else:
            self.preference.unlink(missing_ok=True)
            self.status = ""
        self.address = None
        self.enabled = enabled
        self.changed.set()

    async def run(self):
        while True:
            self.changed.clear()
            if not self.enabled:
                await self.changed.wait()
                continue
            if not self.executable:
                self.status = "Install the tor package and reopen Automatic Copy Camera."
                await self.changed.wait()
                continue
            child = asyncio.create_task(self.serve())
            update = asyncio.create_task(self.changed.wait())
            try:
                await asyncio.wait((child, update), return_when=asyncio.FIRST_COMPLETED)
                if child.done() and not update.done():
                    await update
            finally:
                child.cancel()
                update.cancel()
                await asyncio.gather(child, update, return_exceptions=True)

    async def serve(self):
        process = None
        try:
            directory = self.directory
            directory.mkdir(mode=0o700, exist_ok=True)
            keys = directory / "onion"
            keys.mkdir(mode=0o700, exist_ok=True)
            config = directory / "torrc"
            config.touch(mode=0o600)
            self.status = "Connecting to Tor…"
            process = await asyncio.create_subprocess_exec(
                self.executable, "-f", str(config), "--DataDirectory", str(directory),
                "--HiddenServiceDir", str(keys),
                "--HiddenServicePort", f"443 127.0.0.1:{self.target_port}",
                "--SocksPort", "0", "--Log", "notice stdout",
                "--__OwningControllerProcess", str(os.getpid()),
                stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.STDOUT,
            )
            async for line in process.stdout:
                progress = BOOTSTRAP.search(line)
                if not progress:
                    continue
                percent = int(progress[1])
                if percent == 100:
                    address = (keys / "hostname").read_text().strip()
                    if not ONION.fullmatch(address):
                        raise ValueError("Invalid onion address")
                    self.address = address
                    self.status = "Tor ready"
                else:
                    self.status = f"Connecting to Tor… {percent}%"
            self.status = "Tor stopped. Turn Tor off and on to retry."
        except (OSError, ValueError):
            self.status = "Could not start Tor. Turn Tor off and on to retry."
        finally:
            self.address = None
            if process and process.returncode is None:
                try:
                    process.terminate()
                    await asyncio.wait_for(process.communicate(), timeout=3)
                except ProcessLookupError:
                    pass
                except TimeoutError:
                    process.kill()
                    await process.communicate()
