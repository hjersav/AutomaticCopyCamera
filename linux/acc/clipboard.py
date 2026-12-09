import asyncio
import io
import os
import re
import shutil

from PIL import Image


async def stop(process):
    if process and process.returncode is None:
        try:
            process.kill()
        except ProcessLookupError:
            pass
        await process.wait()


async def output(*command, limit=28 * 1024 * 1024):
    process = await asyncio.create_subprocess_exec(
        *command, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL
    )
    try:
        async with asyncio.timeout(2):
            chunks = bytearray()
            while chunk := await process.stdout.read(65536):
                chunks.extend(chunk)
                if len(chunks) > limit:
                    raise RuntimeError("Clipboard readback exceeds the supported size")
            if await process.wait():
                return None
            return chunks
    finally:
        await stop(process)


def same_image(expected, actual):
    if expected == actual:
        return True
    if not actual:
        return False
    try:
        # Clipboard managers may re-encode PNG while preserving the pixels.
        with Image.open(io.BytesIO(expected)) as left, Image.open(io.BytesIO(actual)) as right:
            return left.size == right.size and left.tobytes() == right.convert("RGB").tobytes()
    except (OSError, ValueError, Image.DecompressionBombError):
        return False


class Clipboard:
    def __init__(self):
        self.owner = None
        self.mode = os.getenv("XDG_SESSION_TYPE") or (
            "wayland" if os.getenv("WAYLAND_DISPLAY") else "x11"
        )

    async def check(self):
        if self.mode == "wayland":
            if not all(shutil.which(name) for name in ("wl-copy", "wl-paste", "wayland-info")):
                return "Install wl-clipboard 2.3+ and wayland-utils."
            version = await output("wl-copy", "--version")
            match = re.search(rb"(\d+)\.(\d+)", version or b"")
            if not match or tuple(map(int, match.groups())) < (2, 3):
                return "Install wl-clipboard 2.3 or newer."
            protocols = await output("wayland-info")
            if not any(protocol in (protocols or b"") for protocol in (
                b"ext_data_control_manager_v1", b"zwlr_data_control_manager_v1"
            )):
                return "This Wayland session lacks a background clipboard protocol."
        elif self.mode != "x11" or not os.getenv("DISPLAY") or not shutil.which("xclip"):
            return "Start the companion in an X11 desktop session with xclip installed."
        return None

    async def publish(self, png):
        if error := await self.check():
            raise RuntimeError(error)
        if self.mode == "wayland":
            write = ("wl-copy", "--foreground", "--type", "image/png")
            read = ("wl-paste", "--no-newline", "--type", "image/png")
        else:
            write = ("xclip", "-quiet", "-selection", "clipboard", "-t", "image/png")
            read = ("xclip", "-out", "-selection", "clipboard", "-t", "image/png")

        candidate = await asyncio.create_subprocess_exec(
            *write, stdin=asyncio.subprocess.PIPE,
            stdout=asyncio.subprocess.DEVNULL, stderr=asyncio.subprocess.DEVNULL
        )
        try:
            async with asyncio.timeout(4):
                candidate.stdin.write(png)
                await candidate.stdin.drain()
                candidate.stdin.close()
                for _ in range(5):
                    if candidate.returncode is not None:
                        break
                    await asyncio.sleep(0.06)
                    if await asyncio.to_thread(same_image, png, await output(*read)):
                        previous, self.owner = self.owner, candidate
                        await stop(previous)
                        return
        finally:
            if self.owner is not candidate:
                await stop(candidate)
        raise RuntimeError("Could not confirm the photo on the system clipboard")

    async def close(self):
        await stop(self.owner)
