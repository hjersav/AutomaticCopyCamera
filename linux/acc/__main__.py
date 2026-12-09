import asyncio
import io
import os
import sys
import threading
from pathlib import Path

import qrcode
from PySide6.QtCore import QLockFile, Qt, QTimer
from PySide6.QtGui import QIcon, QImage, QPainter, QPixmap
from PySide6.QtWidgets import (
    QApplication, QCheckBox, QDialog, QLabel, QMainWindow, QMenu, QMessageBox, QPushButton,
    QSystemTrayIcon, QToolButton, QVBoxLayout, QWidget,
)

from .clipboard import Clipboard
from .internet_pair import InternetPair
from .receiver import Identity, Receiver, tor_qr
from .service import Service


def config_home():
    return Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config")


def icon():
    themed = QIcon.fromTheme("camera-photo")
    if not themed.isNull():
        return themed
    pixmap = QPixmap(64, 64)
    pixmap.fill(Qt.GlobalColor.transparent)
    painter = QPainter(pixmap)
    painter.setRenderHint(QPainter.RenderHint.Antialiasing)
    painter.setBrush(Qt.GlobalColor.darkCyan)
    painter.drawRoundedRect(3, 14, 58, 41, 7, 7)
    painter.setBrush(Qt.GlobalColor.white)
    painter.drawEllipse(21, 20, 29, 29)
    painter.end()
    return QIcon(pixmap)


class Companion:
    def __init__(self, app, directory):
        self.app = app
        self.receiver = Receiver(Identity(directory), Clipboard())
        self.service = Service(self.receiver)
        self.loop = asyncio.new_event_loop()
        self.failure = None
        self.clipboard_warning = None
        self.thread = threading.Thread(target=self.run_receiver, daemon=True)

        self.window = QMainWindow()
        self.window.setWindowTitle("Automatic Copy Camera")
        self.window.setWindowIcon(icon())
        self.window.setMinimumWidth(360)
        content = QWidget(self.window)
        self.window.setCentralWidget(content)
        layout = QVBoxLayout(content)
        layout.setContentsMargins(20, 20, 20, 20)
        layout.setSpacing(12)
        self.window_status = QLabel()
        self.window_status.setWordWrap(True)
        layout.addWidget(self.window_status)
        self.window_warning = QLabel()
        self.window_warning.setWordWrap(True)
        layout.addWidget(self.window_warning)

        self.menu = QMenu()
        self.menu.addAction("Show window", self.show_window)
        self.status = self.menu.addAction("Starting receiver…")
        self.status.setEnabled(False)
        self.clipboard_status = self.menu.addAction("")
        self.clipboard_status.setEnabled(False)
        self.clipboard_status.setVisible(False)
        self.pair = self.menu.addAction("Pair phone", lambda: self.show_qr(False))
        self.tor_pair = self.menu.addAction("Pair over Tor", self.show_tor_pair)
        self.internet_pair = self.menu.addAction("Pair via configured server", self.show_internet_pair)
        self.remote_setup = self.menu.addAction("Remote setup QR", self.show_remote_setup)
        self.reconnect = self.menu.addAction("Reconnect QR", lambda: self.show_qr(True))
        self.forget = self.menu.addAction("Forget phone", self.forget_phone)
        for action in (self.pair, self.tor_pair, self.internet_pair, self.reconnect,
                       self.remote_setup, self.forget):
            button = QToolButton(content)
            button.setDefaultAction(action)
            action.changed.connect(lambda item=action, control=button: control.setVisible(item.isVisible()))
            layout.addWidget(button, alignment=Qt.AlignmentFlag.AlignLeft)
        layout.addStretch()
        self.menu.addSeparator()
        self.tor_enabled = self.menu.addAction("Enable Tor")
        self.tor_enabled.setCheckable(True)
        self.tor_enabled.setChecked(self.service.tor.enabled)
        self.tor_enabled.toggled.connect(self.toggle_tor)
        self.window_tor = QCheckBox("Enable Tor")
        self.window_tor.setChecked(self.tor_enabled.isChecked())
        self.window_tor.toggled.connect(self.tor_enabled.setChecked)
        self.tor_enabled.toggled.connect(self.window_tor.setChecked)
        layout.addWidget(self.window_tor)
        self.launcher = Path(sys.argv[1]).absolute() if len(sys.argv) > 1 else None
        self.autostart_path = config_home() / "autostart" / "automatic-copy-camera.desktop"
        self.autostart = self.menu.addAction("Launch at login")
        self.autostart.setCheckable(True)
        self.autostart.setEnabled(self.launcher is not None)
        self.autostart.setChecked(self.autostart_path.exists())
        self.window_autostart = QCheckBox("Launch at login")
        self.window_autostart.setEnabled(self.autostart.isEnabled())
        self.window_autostart.setChecked(self.autostart.isChecked())
        self.window_autostart.toggled.connect(self.autostart.setChecked)
        self.autostart.toggled.connect(self.window_autostart.setChecked)
        self.autostart.toggled.connect(self.toggle_autostart)
        layout.addWidget(self.window_autostart)
        layout.addWidget(QLabel("Minimize this window to keep receiving photos. Close it to quit.", wordWrap=True))
        self.menu.addAction("Quit", app.quit)
        self.tray = QSystemTrayIcon(icon())
        self.tray.setContextMenu(self.menu)
        self.tray.activated.connect(self.click)
        if QSystemTrayIcon.isSystemTrayAvailable():
            self.tray.show()
        self.timer = QTimer(self.menu)
        self.timer.timeout.connect(self.update_status)
        self.thread.start()
        self.timer.start(500)
        self.update_status()

    def run_receiver(self):
        async def run():
            async def check():
                try:
                    self.clipboard_warning = await self.receiver.clipboard.check()
                except (TimeoutError, OSError, RuntimeError):
                    self.clipboard_warning = "Could not verify clipboard support."
            task = asyncio.create_task(check())
            try:
                await self.service.run()
            finally:
                task.cancel()
                await asyncio.gather(task, return_exceptions=True)
        try:
            self.loop.run_until_complete(run())
        except (OSError, RuntimeError) as error:
            self.failure = f"Receiver unavailable: {error}"
        finally:
            self.loop.run_until_complete(self.loop.shutdown_default_executor())
            self.loop.close()

    def update_status(self):
        paired = self.receiver.identity.paired
        available = self.service.available
        lan = bool(self.service.addresses)
        bluetooth = self.service.bluetooth.available
        routes = []
        if lan:
            routes.append("LAN (QR only)" if self.service.discovery_failed else "LAN")
        if bluetooth:
            routes.append("Bluetooth ready")
        elif self.service.bluetooth.address:
            routes.append("Bluetooth off or blocked")
        tor_ready = self.service.tor.address is not None
        if tor_ready:
            routes.append("Tor ready")
        available_routes = " · ".join(routes) or "No connection available"
        state = "Phone paired" if paired else "Ready to pair"
        message = self.failure or (
            f"{state} · {available_routes}" if available else "Starting receiver…"
        )
        self.status.setText(message)
        self.window_status.setText("\n".join(filter(None, (
            message, "" if tor_ready else self.service.tor.status, self.service.remote.status,
        ))))
        self.tor_pair.setText("Tor setup QR" if paired else "Pair over Tor")
        self.tor_pair.setEnabled(available)
        self.tor_enabled.setEnabled(available)
        self.window_tor.setEnabled(available)
        has_invites = bool(self.service.remote.config and self.service.remote.config["invite_key"])
        self.internet_pair.setVisible(has_invites and not paired)
        self.internet_pair.setEnabled(has_invites and not paired)
        self.remote_setup.setVisible(self.service.remote.config is not None and paired)
        self.remote_setup.setEnabled(paired and self.service.remote.config is not None)
        self.clipboard_status.setText(self.clipboard_warning or "")
        self.clipboard_status.setVisible(bool(self.clipboard_warning))
        self.window_warning.setText(self.clipboard_warning or "")
        self.window_warning.setVisible(bool(self.clipboard_warning))
        self.tray.setToolTip(f"Automatic Copy Camera\n{message}")
        self.pair.setEnabled(available and (lan or bluetooth) and not paired)
        self.reconnect.setEnabled(available and lan and paired)
        self.forget.setEnabled(available and paired)

    def click(self, reason):
        if reason == QSystemTrayIcon.ActivationReason.Trigger:
            self.show_window()

    def show_window(self):
        if self.window.isMinimized():
            self.window.showNormal()
        else:
            self.window.show()
        self.window.raise_()
        self.window.activateWindow()

    def show_qr(self, reconnect):
        self.show_window()

        async def generate():
            return self.service.qr(reconnect)
        try:
            payload, addresses, manual, fingerprint = asyncio.run_coroutine_threadsafe(generate(), self.loop).result(timeout=2)
        except (ValueError, TimeoutError, RuntimeError) as error:
            QMessageBox.warning(self.window, "Automatic Copy Camera", str(error))
            return
        pixmap = self.qr_pixmap(payload)

        dialog = QDialog(self.window)
        dialog.setWindowTitle("Reconnect phone" if reconnect else "Pair phone")
        layout = QVBoxLayout(dialog)
        guide = QLabel("Scan this code in Automatic Copy Camera on your phone."
                       if reconnect else
                       "Scan this code in Automatic Copy Camera. The code expires in five minutes.")
        guide.setWordWrap(True)
        layout.addWidget(guide)
        image_label = QLabel(alignment=Qt.AlignmentFlag.AlignCenter)
        image_label.setPixmap(pixmap)
        layout.addWidget(image_label)
        if manual and addresses:
            fingerprint_groups = " ".join(fingerprint[i:i + 4] for i in range(0, len(fingerprint), 4))
            address_list = ", ".join(map(str, addresses[:3]))
            manual_label = QLabel(
                f"Or choose Enter pair code on your phone.\nPC address: {address_list}\n"
                f"Pair code: {manual}\nVerify on phone: {fingerprint_groups}"
            )
            manual_label.setTextInteractionFlags(Qt.TextInteractionFlag.TextSelectableByMouse)
            layout.addWidget(manual_label)
        if not reconnect:
            bluetooth_guide = QLabel(
                "For Bluetooth, first pair the phone and laptop in your system Bluetooth settings."
            )
            bluetooth_guide.setWordWrap(True)
            layout.addWidget(bluetooth_guide)
            expiry = QTimer(dialog)
            expiry.setSingleShot(True)
            expiry.timeout.connect(dialog.reject)
            expiry.start(300_000)
            timer = QTimer(dialog)
            timer.timeout.connect(lambda: dialog.accept() if self.receiver.identity.paired else None)
            timer.start(500)
        dialog.exec()

    def show_internet_pair(self):
        self.show_window()
        flow = InternetPair(self.receiver, self.service.remote.config,
                            self.service.addresses, self.service.bluetooth.address)
        future = asyncio.run_coroutine_threadsafe(flow.run(), self.loop)
        dialog = QDialog(self.window)
        dialog.setWindowTitle("Pair over internet")
        layout = QVBoxLayout(dialog)
        status = QLabel("Creating a one-time invite…", wordWrap=True)
        image = QLabel(alignment=Qt.AlignmentFlag.AlignCenter)
        description = QLabel(wordWrap=True, textInteractionFlags=Qt.TextInteractionFlag.TextSelectableByMouse)
        copy = QPushButton("Copy invite link")
        approve = QPushButton("Matches · approve phone")
        cancel = QPushButton("Cancel")
        for widget in (status, image, description, copy, approve, cancel):
            layout.addWidget(widget)
        copy.setEnabled(False)
        approve.setVisible(False)
        cancel.clicked.connect(dialog.reject)
        copy.clicked.connect(lambda: self.app.clipboard().setText(flow.link or ""))
        approved = False

        def confirm():
            nonlocal approved
            approved = True
            approve.setEnabled(False)
            self.loop.call_soon_threadsafe(flow.approve.set)

        approve.clicked.connect(confirm)

        def refresh():
            if flow.done:
                dialog.accept()
                return
            if flow.error:
                status.setText(flow.error)
                image.hide()
                description.clear()
                copy.hide()
                approve.hide()
                cancel.setText("Close")
                return
            if flow.check is not None:
                status.setText("Compare this verification phrase with the one in the phone app.")
                description.setText(flow.check if not approved else
                                    f"{flow.check}\nWaiting for the phone to confirm…")
                image.hide()
                copy.hide()
                approve.setVisible(True)
                return
            if flow.link and not copy.isEnabled():
                image.setPixmap(self.qr_pixmap(flow.link))
                status.setText("Open the invite link on Android, scan it with your phone’s camera, "
                               "or paste it under Pair over internet.")
                copy.setEnabled(True)

        timer = QTimer(dialog)
        timer.timeout.connect(refresh)
        timer.start(150)
        try:
            dialog.exec()
        finally:
            if not flow.done:
                future.cancel()

    def toggle_tor(self, enabled):
        async def change():
            self.service.tor.enable(enabled)
        try:
            asyncio.run_coroutine_threadsafe(change(), self.loop).result(timeout=2)
        except (OSError, ValueError, TimeoutError, RuntimeError) as error:
            self.tor_enabled.blockSignals(True)
            self.tor_enabled.setChecked(self.service.tor.enabled)
            self.tor_enabled.blockSignals(False)
            self.window_tor.setChecked(self.service.tor.enabled)
            QMessageBox.warning(self.window, "Tor", str(error))

    def show_tor_pair(self):
        self.show_window()
        if not self.tor_enabled.isChecked():
            self.tor_enabled.setChecked(True)
        if not self.service.tor.enabled:
            return
        paired = self.receiver.identity.paired
        dialog = QDialog(self.window)
        dialog.setWindowTitle("Tor setup" if paired else "Pair over Tor")
        layout = QVBoxLayout(dialog)
        status = QLabel(wordWrap=True)
        image = QLabel(alignment=Qt.AlignmentFlag.AlignCenter)
        copy = QPushButton("Copy Tor invite")
        copy.setVisible(False)
        for widget in (status, image, copy):
            layout.addWidget(widget)
        payload = None
        invite_secret = None
        expiry = QTimer(dialog)
        expiry.setSingleShot(True)
        expiry.timeout.connect(dialog.reject)

        def refresh():
            nonlocal payload, invite_secret
            if self.receiver.identity.paired != paired:
                dialog.accept()
                return
            onion = self.service.tor.address
            if not onion:
                status.setText(self.service.tor.status or "Tor is disabled.")
                return
            if payload:
                return

            async def generate():
                receiver = self.receiver
                code = receiver.code(
                    paired, [] if paired else self.service.addresses,
                    None if paired else self.service.bluetooth.address, onion,
                )
                return code, receiver.tor_secret

            try:
                payload, invite_secret = asyncio.run_coroutine_threadsafe(
                    generate(), self.loop
                ).result(timeout=2)
            except (ValueError, TimeoutError) as error:
                status.setText(str(error))
                return
            status.setText(
                "On the paired phone, open Settings → Scan Tor setup QR."
                if paired else
                "Tap Scan Tor QR in Automatic Copy Camera, or paste the invite on Android. "
                "The invite expires in five minutes. Share it privately."
            )
            image.setPixmap(self.qr_pixmap(tor_qr(payload)))
            copy.setVisible(True)
            if not paired:
                expiry.start(300_000)

        copy.clicked.connect(lambda: self.app.clipboard().setText(payload or ""))
        timer = QTimer(dialog)
        timer.timeout.connect(refresh)
        timer.start(250)
        refresh()
        try:
            dialog.exec()
        finally:
            if not paired and invite_secret:
                async def revoke():
                    if self.receiver.tor_secret == invite_secret:
                        self.receiver.tor_secret = ""
                asyncio.run_coroutine_threadsafe(revoke(), self.loop)

    def show_remote_setup(self):
        self.show_window()
        try:
            payload = self.service.remote.setup_code()
        except (ValueError, OSError) as error:
            QMessageBox.warning(self.window, "Remote setup", str(error))
            return
        dialog = QDialog(self.window)
        dialog.setWindowTitle("Remote setup")
        layout = QVBoxLayout(dialog)
        layout.addWidget(QLabel(
            "On your paired phone, open Settings → Scan remote setup QR.",
            wordWrap=True,
        ))
        code = QLabel(alignment=Qt.AlignmentFlag.AlignCenter)
        code.setPixmap(self.qr_pixmap(payload, box_size=5))
        layout.addWidget(code)
        dialog.exec()

    @staticmethod
    def qr_pixmap(payload, box_size=5):
        qr = qrcode.QRCode(box_size=box_size, error_correction=qrcode.constants.ERROR_CORRECT_M)
        qr.add_data(payload)
        qr.make(fit=True)
        image = io.BytesIO()
        qr.make_image().save(image, format="PNG")
        return QPixmap.fromImage(QImage.fromData(image.getvalue()))

    def forget_phone(self):
        answer = QMessageBox.question(self.window, "Forget phone?",
                                      "The phone will need to pair again.")
        if answer == QMessageBox.StandardButton.Yes:
            asyncio.run_coroutine_threadsafe(self.receiver.forget(), self.loop)

    def toggle_autostart(self, enabled):
        try:
            if enabled:
                self.autostart_path.parent.mkdir(parents=True, exist_ok=True)
                path = str(self.launcher)
                for character in ('\\', '"', '`', '$'):
                    path = path.replace(character, '\\' + character)
                path = path.replace('\\', '\\\\').replace('%', '%%')
                self.autostart_path.write_text(
                    '[Desktop Entry]\nType=Application\nName=Automatic Copy Camera\n'
                    f'Exec="{path}"\nIcon=camera-photo\nTerminal=false\n'
                )
            else:
                self.autostart_path.unlink(missing_ok=True)
        except OSError as error:
            self.autostart.blockSignals(True)
            self.autostart.setChecked(self.autostart_path.exists())
            self.autostart.blockSignals(False)
            self.window_autostart.setChecked(self.autostart.isChecked())
            QMessageBox.warning(self.window, "Launch at login", str(error))

    def close(self):
        try:
            self.loop.call_soon_threadsafe(self.service.stop.set)
        except RuntimeError:
            if not self.loop.is_closed():
                raise
        self.thread.join(timeout=8)


def main():
    app = QApplication([sys.argv[0]])
    app.setApplicationName("Automatic Copy Camera")
    app.setQuitOnLastWindowClosed(True)
    directory = config_home() / "automatic-copy-camera"
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    lock = QLockFile(str(directory / "receiver.lock"))
    if not lock.tryLock(0):
        print("Automatic Copy Camera is already running.", file=sys.stderr)
        return 1
    try:
        companion = Companion(app, directory)
        try:
            companion.window.show()
            return app.exec()
        finally:
            companion.close()
    finally:
        lock.unlock()


if __name__ == "__main__":
    sys.exit(main())
