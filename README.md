# Automatic Copy Camera

Take a photo on Android and paste it straight into an app on your KDE Plasma desktop. The Linux companion copies the photo as an image to the system clipboard. The app you paste into must support clipboard images.

## 1. Install the Linux companion

You need a KDE Plasma desktop session, Python 3.11 or newer, and [uv](https://docs.astral.sh/uv/getting-started/installation/). Install the clipboard tools for your session:

| Desktop session | Clipboard tools |
| --- | --- |
| Wayland | `wayland-utils` and `wl-clipboard` 2.3 or newer. The compositor must advertise `ext_data_control_manager_v1` or `zwlr_data_control_manager_v1`. |
| X11 | `xclip` |

Download and extract the source for this repository or the Plasma companion bundle. Open a terminal in the extracted folder containing `linux/` and run:

```sh
sh linux/install.sh
```

Open **Automatic Copy Camera** from the Plasma application menu. Keep the window open or minimized to receive photos. Closing it quits the companion. Turn on **Launch at login** if you want it to start with Plasma.

## 2. Install the Android app

Use a phone running Android 10 or newer. If you have a copy of `AutomaticCopyCamera.apk`, open it on the phone to install it. You can also enable USB debugging, connect the phone to your computer, and install it with Android SDK Platform Tools:

```sh
adb install -r /path/to/AutomaticCopyCamera.apk
```

If you only have the source, [build the Android app](#build-the-android-app) first. Use an APK signed with the same key when updating an installed copy.

## 3. Pair, capture, and paste

1. Connect your phone and computer to the same Wi-Fi network. You can also turn on the Android hotspot and connect the computer to it. Hotspot transfers use the local network and work with mobile data off.
2. In the Plasma companion, select **Pair phone**. Open Automatic Copy Camera on Android, tap **Scan local QR**, and scan the QR on the computer. Allow camera access and local-network access if Android asks. The pairing QR expires after five minutes.
3. Take a photo on Android. When the phone shows **Copied to PC**, press **Ctrl+V** in the desktop app where you want the photo. You can paste it again until you copy something else.

Tap the camera preview to focus or pinch to zoom. The camera controls switch cameras and control flash or torch. To keep the full-resolution photo on the phone, enable **Save shots to gallery** in Android Settings. Gallery saving is off by default. The companion keeps no photo archive. Plasma clipboard history follows your desktop settings.

## Troubleshooting

- **Can't scan the pairing QR?** Tap **Enter pair code** on Android and enter the PC address and six-digit code from **Pair phone**. Compare the fingerprint on Android with **Verify on phone** on the PC before tapping **Matches**.
- **The phone can't reach the PC?** Check that both devices are on the same local IPv4 network. If UFW blocks the connection, run `sh linux/install.sh --allow-from PHONE_IP` with the phone's Wi-Fi IPv4 address. This allows TCP port 48842 from that address. Local discovery uses UDP port 5353.
- **The PC address changed?** Open **Reconnect QR** on the PC. On Android, go to Settings and choose **Scan Reconnect QR**.
- **A send failed?** Retry or discard the photo from the phone. The app keeps the latest failed shot temporarily. **Already delivered** means the companion had already received that shot and kept the current clipboard contents.

## Other ways to connect

### Bluetooth

1. Turn on Bluetooth and pair the devices in Android and Plasma **system Bluetooth settings**. The Linux computer needs BlueZ. Make the PC discoverable if it doesn't appear on the phone.
2. For a new app pairing with Wi-Fi off, open **Pair phone** on the PC, tap **Scan local QR** on Android, and choose **Pair with Bluetooth**. Grant Nearby devices access when prompted.
3. If the app is already paired, run **Test Bluetooth** from Android Settings and select the PC. Then use **Bluetooth for next shot** or choose **Use Bluetooth to send this shot** after a failed send. New shots default back to the network route.

Use **Forget phone** on the PC to revoke the app pairing across all connection methods.

### Tor

Use Tor to pair or send from a different network. Install the `tor` package on Linux. The Android app includes its own Tor client.

1. For a new pairing, choose **Pair over Tor** on the PC, then **Scan Tor QR** on Android. You can also choose **Copy Tor invite** on the PC and paste it under **Pair over internet** on Android. Keep the PC pairing dialog open until pairing finishes. The invite expires after five minutes.
2. For an existing pairing, choose **Tor setup QR** on the PC and **Scan Tor setup QR** in Android Settings.
3. Keep the companion running. It remembers the **Enable Tor** setting across launches. Take a photo as usual. The phone tries the local route first and uses Tor when it can't reach the PC locally. The first Tor transfer can take longer while it connects.

Both devices need internet access to Tor. The Android Tor client supports ARM, ARM64, and x86-64. The other routes also work on 32-bit x86.

For a self-hosted WebRTC alternative, see the [remote deployment and pairing guide](remote/README.md).

## Update or uninstall

Rerun `sh linux/install.sh` from the updated source or bundle to update the companion and keep your pairing.

To uninstall, close the companion and run `~/.local/bin/automatic-copy-camera-uninstall`. Add `--purge` to remove the receiver identity and pairing. You can also run `sh linux/uninstall.sh` from the source folder with the same options. If you previously added a UFW rule, remove it with `sudo ufw delete allow in proto tcp from PHONE_IP to any port 48842`, using the address you originally allowed.

## Build the Android app

Install JDK 17 or newer, Android SDK Platform 37.2, and Android SDK Build Tools 36.0.0. Set `ANDROID_HOME` to the SDK directory or set `sdk.dir` in `android/local.properties`.

From the repository root on Linux or macOS, run:

```sh
cd android
sh ./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

On Windows, run `gradlew.bat :app:assembleDebug` from the `android` directory. The debug APK uses the Android SDK debug signing key. To build a signed release, set `ACC_SIGNING_FILE` to the keystore path, `ACC_SIGNING_ALIAS` to its alias, and `ACC_SIGNING_PASSWORD` to its password, then run the wrapper with `:app:assembleRelease`.

## Run the Linux tests

From the repository root:

```sh
uv venv --python '>=3.11'
uv pip install --python .venv/bin/python -r linux/requirements.txt
PYTHONPATH=linux .venv/bin/python -m unittest discover -s tests -v
```

Set `ACC_TEST_CLIPBOARD=1` to include native clipboard checks in a dedicated graphical test session. Prior testing in an isolated KWin X11 session verified that Writer, Firefox, and Obsidian could each paste an image twice and still copy ordinary text afterward.

Physical camera controls, transfers between real devices over Wi-Fi, hotspot, Bluetooth, and Tor, and the full Plasma Wayland flow still need an acceptance run. Check first-time pairing, interrupted sends and retries, reconnection after an address change, and clipboard behavior in the target desktop app.
