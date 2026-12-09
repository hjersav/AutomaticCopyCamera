#!/bin/sh
set -eu

source_dir=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
export ACC_SOURCE_DIR="$source_dir"
python3 - "$@" <<'PY'
import argparse
import ipaddress
import os
import shlex
import shutil
import subprocess
from pathlib import Path

parser = argparse.ArgumentParser(prog="install.sh", description="Install the per-user Plasma companion.")
parser.add_argument("--allow-from", type=ipaddress.IPv4Address, metavar="PHONE_IP",
                    help="use sudo to allow TCP 48842 through UFW from this IPv4 address")
args = parser.parse_args()
if args.allow_from is not None and (args.allow_from.is_unspecified
                                    or args.allow_from.is_loopback
                                    or args.allow_from.is_multicast):
    parser.error("--allow-from must be the phone's IPv4 address")

home = Path.home()
source = Path(os.environ["ACC_SOURCE_DIR"])
data = Path(os.environ.get("XDG_DATA_HOME") or home / ".local/share")
install = data / "automatic-copy-camera"
bin_dir = home / ".local/bin"
desktop_dir = data / "applications"
launcher = bin_dir / "automatic-copy-camera"
uninstaller = bin_dir / "automatic-copy-camera-uninstall"

uv = shutil.which("uv")
if not uv:
    raise SystemExit("Install uv from https://docs.astral.sh/uv/getting-started/installation/ and rerun the installer.")

install.mkdir(parents=True, exist_ok=True)
python = install / "venv/bin/python"
if not python.is_file():
    subprocess.run([uv, "venv", "--python", ">=3.11", "--no-python-downloads",
                    str(install / "venv")], check=True)
subprocess.run([uv, "pip", "install", "--python", str(python),
                "-r", str(source / "requirements.txt")], check=True)
shutil.copytree(source / "acc", install / "acc", dirs_exist_ok=True,
                ignore=shutil.ignore_patterns("__pycache__"))
shutil.copy2(source / "uninstall.sh", install / "uninstall.sh")
bin_dir.mkdir(parents=True, exist_ok=True)
launcher.write_text("#!/bin/sh\n"
                    f"cd {shlex.quote(str(install))} || exit 1\n"
                    f"exec {shlex.quote(str(python))} -m acc {shlex.quote(str(launcher))}\n")
launcher.chmod(0o755)
uninstaller.write_text("#!/bin/sh\n"
                       f"export XDG_DATA_HOME={shlex.quote(str(data))}\n"
                       f"exec /bin/sh {shlex.quote(str(install / 'uninstall.sh'))} \"$@\"\n")
uninstaller.chmod(0o755)
desktop_dir.mkdir(parents=True, exist_ok=True)
path = str(launcher)
for char in ('\\', '"', '`', '$'):
    path = path.replace(char, '\\' + char)
path = path.replace('\\', '\\\\').replace('%', '%%')
(desktop_dir / "automatic-copy-camera.desktop").write_text(
    '[Desktop Entry]\nType=Application\nName=Automatic Copy Camera\n'
    f'Exec="{path}"\nIcon=camera-photo\nTerminal=false\nCategories=Utility;\n'
)
print(f"Installed {launcher}. Open Automatic Copy Camera from the application menu.")
print(f"Uninstaller: {uninstaller}")
if not shutil.which("tor"):
    print("For internet pairing, install your distribution's tor package and open Pair over Tor.")

ufw = shutil.which("ufw")
if not ufw and Path("/usr/sbin/ufw").is_file():
    ufw = "/usr/sbin/ufw"
if args.allow_from is not None:
    if not ufw:
        raise SystemExit("Companion installed. UFW was not found, so no firewall rule was added.")
    rule = ["allow", "in", "proto", "tcp", "from", str(args.allow_from),
            "to", "any", "port", "48842"]
    try:
        subprocess.run(["sudo", "--", ufw, *rule], check=True)
    except (OSError, subprocess.CalledProcessError):
        raise SystemExit("Companion installed. The requested UFW rule could not be added.") from None
elif ufw:
    print("If UFW blocks pairing, rerun with --allow-from PHONE_IP to allow just that phone.")
PY
