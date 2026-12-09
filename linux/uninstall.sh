#!/bin/sh
set -eu

python3 - "$@" <<'PY'
import argparse
import os
import shutil
from pathlib import Path

parser = argparse.ArgumentParser(description="Uninstall the per-user Plasma companion.")
parser.add_argument("--purge", action="store_true", help="also remove pairing and receiver identity")
args = parser.parse_args()

home = Path.home()
data = Path(os.environ.get("XDG_DATA_HOME") or home / ".local/share")
config = Path(os.environ.get("XDG_CONFIG_HOME") or home / ".config")
bin_dir = home / ".local/bin"
name = "automatic-copy-camera"


def remove_directory(path):
    if path.is_symlink():
        path.unlink()
    elif path.exists():
        shutil.rmtree(path)


(config / "autostart" / f"{name}.desktop").unlink(missing_ok=True)
(data / "applications" / f"{name}.desktop").unlink(missing_ok=True)
(bin_dir / name).unlink(missing_ok=True)
(bin_dir / f"{name}-uninstall").unlink(missing_ok=True)
remove_directory(data / name)
if args.purge:
    remove_directory(config / name)
    print("Automatic Copy Camera and its pairing data were removed.")
else:
    print(f"Automatic Copy Camera was removed. Pairing data is kept in {config / name}.")
PY
