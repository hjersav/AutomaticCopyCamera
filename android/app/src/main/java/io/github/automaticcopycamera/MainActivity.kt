package io.github.automaticcopycamera

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.TorchState
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    private val ink = Color.rgb(16, 23, 19)
    private val panel = Color.rgb(31, 43, 35)
    private val white = Color.rgb(238, 245, 239)
    private val muted = Color.rgb(172, 191, 177)
    private val green = Color.rgb(185, 245, 161)

    private lateinit var store: PeerStore
    private lateinit var client: ReceiverClient
    private lateinit var tor: TorConnection
    private lateinit var remoteTransfer: RemoteTransfer
    private lateinit var root: LinearLayout
    private lateinit var cameraPanel: FrameLayout
    private lateinit var controlsPanel: ScrollView
    private lateinit var preview: PreviewView
    private lateinit var focus: View
    private lateinit var status: TextView
    private lateinit var galleryWarning: TextView
    private lateinit var flash: TextView
    private lateinit var torch: TextView
    private lateinit var flip: TextView
    private lateinit var shutter: FrameLayout
    private lateinit var localScanner: TextView
    private lateinit var torScanner: TextView
    private lateinit var manualPairing: TextView
    private lateinit var internetPairingButton: TextView
    private val internetPairing = InternetPairing()
    private var queuedInvite: String? = null
    private var openCameraAfterInvite = false
    private lateinit var retry: TextView
    private lateinit var discard: TextView
    private lateinit var bluetooth: TextView
    private lateinit var enableCamera: TextView
    private lateinit var orientation: OrientationEventListener
    private lateinit var cache: File

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var capture: ImageCapture? = null
    private var lens = CameraSelector.DEFAULT_BACK_CAMERA
    private var hasBothCameras = false
    private var rotation = Surface.ROTATION_0
    private var rearTorch = false
    private var flashMode = ImageCapture.FLASH_MODE_OFF

    private var peer: Peer? = null
    private var pendingCode: ReceiverCode? = null
    private var pendingToken: String? = null
    private var failed: Shot? = null
    private var nextBluetooth = false
    private var bluetoothOffered = false
    private var working = false
    private var permissionContinuation: Continuation<Boolean>? = null
    private var focusSequence = 0

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        val continuation = permissionContinuation
        permissionContinuation = null
        continuation?.resume(it)
    }
    private val scan = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (camera == null) runCatching { bindCamera(keepControls = true) }
        if (result.resultCode == RESULT_OK) {
            result.data?.getStringExtra(PairScannerActivity.EXTRA_CODE)?.let(::handleCode)
        }
    }

    private fun handleCode(text: String) {
        if (PairTarget.isInvite(text)) {
            pairInternet { PairTarget.invite(text) }
            return
        }
        runAction("Checking QR…") {
            if (text.startsWith("ACCR1:")) {
                val current = peer ?: throw ReceiverError("Pair this PC locally before setting up remote delivery.")
                val config = try {
                    RemoteConfig.fromQr(text, current)
                } catch (_: Exception) {
                    throw ReceiverError("This remote setup QR could not be verified for your paired PC.")
                }
                keepPeer(current.copy(remote = config))
                setStatus("Remote delivery enabled")
                return@runAction
            }
            val code = try {
                ReceiverCode.parse(text)
            } catch (_: Exception) {
                throw ReceiverError("Scan a QR from the Automatic Copy Camera tray.")
            }
            if (code.pairing) {
                if (peer != null) throw ReceiverError("Forget the current PC before pairing a new one.")
                preparePairing(code)
                if (code.onion != null || code.endpoint.addresses.isNotEmpty()) connect(bluetooth = false)
                else setStatus("Pair with Bluetooth to continue")
            } else {
                val current = peer ?: throw ReceiverError("Scan a pairing QR first.")
                if (code.id != current.id) throw ReceiverError("This QR is for a different PC.")
                if (code.onion != null) {
                    setStatus("Connecting through Tor…")
                    val updated = try {
                        withContext(Dispatchers.IO) { client.setupTor(current, code) }
                    } catch (_: RouteUnavailable) {
                        throw ReceiverError("Could not reach the PC through Tor. Try the setup QR again.")
                    }
                    keepPeer(updated)
                    setStatus("Tor delivery enabled")
                    return@runAction
                }
                if (!localPermission()) throw ReceiverError("Allow local-network access to reconnect.")
                val updated = withContext(Dispatchers.IO) { client.reconnect(current, code) }
                keepPeer(updated)
                setStatus("Reconnected to PC")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = PeerStore(this)
        tor = TorConnection(applicationContext)
        client = ReceiverClient(applicationContext, tor)
        remoteTransfer = RemoteTransfer(applicationContext)
        peer = store.load()
        if (peer?.onion != null) tor.start()
        cache = File(cacheDir, "shots").apply {
            mkdirs()
            listFiles()?.forEach { it.delete() }
        }
        buildScreen()
        orientation = object : OrientationEventListener(this) {
            override fun onOrientationChanged(angle: Int) {
                rotation = when (angle) {
                    ORIENTATION_UNKNOWN -> return
                    in 45..134 -> Surface.ROTATION_270
                    in 135..224 -> Surface.ROTATION_180
                    in 225..314 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                capture?.targetRotation = rotation
            }
        }
        setStatus(if (peer == null) "Pair with your PC" else "Ready to capture")
        queuedInvite = inviteLink(intent)
        openCameraAfterInvite = queuedInvite != null
        if (openCameraAfterInvite) consumeInvite() else openCamera()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        queuedInvite = inviteLink(intent)
        consumeInvite()
    }

    private fun inviteLink(intent: Intent): String? = intent.data
        ?.takeIf { it.scheme == "acc" && it.host == "pair" }
        ?.getQueryParameter("url")

    private fun consumeInvite() {
        if (working) return
        val link = queuedInvite ?: return
        queuedInvite = null
        pairInternet { PairTarget.invite(link) }
    }

    override fun onStart() {
        super.onStart()
        orientation.enable()
    }

    override fun onResume() {
        super.onResume()
        if (camera == null && !working &&
            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            openCamera()
        }
    }

    override fun onStop() {
        orientation.disable()
        super.onStop()
    }

    override fun onDestroy() {
        tor.close()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        arrange(newConfig.orientation)
    }

    private fun arrange(orientation: Int) {
        val landscape = orientation == Configuration.ORIENTATION_LANDSCAPE
        root.orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        cameraPanel.layoutParams = if (landscape) {
            LinearLayout.LayoutParams(0, -1, 1f).apply { marginEnd = dp(12) }
        } else LinearLayout.LayoutParams(-1, 0, 1f)
        controlsPanel.layoutParams = if (landscape) LinearLayout.LayoutParams(dp(330), -1)
        else LinearLayout.LayoutParams(-1, -2)
    }

    private fun openCamera() {
        runAction(null) {
            if (!allow(Manifest.permission.CAMERA)) {
                setStatus("Allow camera access to take photos")
                return@runAction
            }
            val future = ProcessCameraProvider.getInstance(this)
            val provider = suspendCancellableCoroutine { continuation ->
                future.addListener({
                    try {
                        if (continuation.isActive) continuation.resume(future.get())
                    } catch (error: Exception) {
                        if (continuation.isActive) continuation.resumeWith(Result.failure(error))
                    }
                }, mainExecutor)
            }
            val back = provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)
            val front = provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)
            if (!back && !front) throw ReceiverError("No usable camera was found.")
            hasBothCameras = back && front
            if (!back) lens = CameraSelector.DEFAULT_FRONT_CAMERA
            cameraProvider = provider
            bindCamera()
        }
    }

    private fun bindCamera(keepControls: Boolean = false) {
        val provider = cameraProvider ?: return
        val selectedFlash = if (keepControls) flashMode else ImageCapture.FLASH_MODE_OFF
        val restoreTorch = keepControls && rearTorch
        unbindCamera()
        val cameraPreview = Preview.Builder().build().also {
            it.setSurfaceProvider(preview.surfaceProvider)
        }
        val imageCapture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setTargetRotation(rotation)
            .setFlashMode(selectedFlash)
            .build()
        camera = provider.bindToLifecycle(this, lens, cameraPreview, imageCapture)
        capture = imageCapture
        rearTorch = false
        flashMode = selectedFlash
        camera?.cameraInfo?.torchState?.observe(this) {
            rearTorch = it == TorchState.ON
            render()
        }
        if (restoreTorch) camera?.cameraControl?.enableTorch(true)
        render()
    }

    private suspend fun takePhoto(imageCapture: ImageCapture, file: File) {
        suspendCancellableCoroutine { continuation ->
            val options = ImageCapture.OutputFileOptions.Builder(file).build()
            imageCapture.takePicture(options, mainExecutor, object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                    if (continuation.isActive) continuation.resume(Unit) else file.delete()
                }
                override fun onError(error: ImageCaptureException) {
                    if (continuation.isActive) continuation.resumeWith(Result.failure(error))
                }
            })
        }
    }

    private fun shoot() {
        val imageCapture = capture ?: return
        if (peer == null) return
        runAction("Capturing…") {
            clearFailed()
            galleryWarning.text = ""
            val useBluetooth = nextBluetooth
            nextBluetooth = false
            val id = UUID.randomUUID()
            val original = File(cache, "$id.original.jpg")
            val output = File(cache, "$id.sending.jpg")
            val save = store.saveToGallery
            try {
                takePhoto(imageCapture, original)
                coroutineScope {
                    val gallery = if (save) launch {
                        val saved = withContext(Dispatchers.IO) {
                            runCatching { saveOriginal(contentResolver, original, id) }
                        }
                        if (saved.isFailure) {
                            galleryWarning.text = "Could not save this shot to the gallery"
                            render()
                        }
                    } else null
                    try {
                        val shot = withContext(Dispatchers.IO) { prepareShot(original, output, id) }
                        failed = shot
                        send(shot, useBluetooth)
                    } finally {
                        gallery?.join()
                    }
                }
            } finally {
                original.delete()
            }
        }
    }

    private suspend fun send(shot: Shot, useBluetooth: Boolean) {
        val current = peer ?: throw ReceiverError("Pair with your PC first.")
        bluetoothOffered = false
        val (updated, duplicate) = try {
            if (useBluetooth) {
                ensureBluetooth(current.bluetooth)
                setStatus("Sending via Bluetooth…")
                withContext(Dispatchers.IO) { client.send(current, shot, bluetooth = true) }
            } else {
                try {
                    if (current.onion != null && current.endpoint.addresses.isEmpty()) throw RouteUnavailable()
                    if (!localPermission()) {
                        if (current.remote == null && current.onion == null) {
                            throw ReceiverError("Allow local-network access or use Bluetooth.")
                        }
                        throw RouteUnavailable()
                    }
                    setStatus("Sending…")
                    withContext(Dispatchers.IO) { client.send(current, shot, bluetooth = false) }
                } catch (error: RouteUnavailable) {
                    if (error.mayHaveDelivered) throw error
                    if (current.onion != null) {
                        setStatus("Sending through Tor…")
                        withContext(Dispatchers.IO) { client.send(current, shot, bluetooth = false, viaTor = true) }
                    } else if (current.remote != null) {
                        setStatus("Sending remotely…")
                        current to withContext(Dispatchers.IO) { remoteTransfer.send(current, shot) }
                    } else throw error
                }
            }
        } catch (error: RouteUnavailable) {
            bluetoothOffered = current.bluetooth != null
            throw ReceiverError(if (useBluetooth) "Bluetooth delivery could not be confirmed. Retry this shot."
            else if (current.onion != null) "PC delivery could not be confirmed. Check Tor on the PC and retry."
            else "PC delivery could not be confirmed. Retry or scan a Reconnect QR.")
        } catch (error: ReceiverError) {
            bluetoothOffered = current.bluetooth != null
            throw error
        }
        clearFailed()
        setStatus(if (duplicate) "Already delivered" else "Copied to PC")
        keepPeer(updated)
    }

    private fun preparePairing(code: ReceiverCode) {
        pendingCode = code
        pendingToken = ReceiverClient.newToken()
        bluetoothOffered = code.onion == null && code.bluetooth != null
    }

    private fun enterPairCode() {
        val address = EditText(this).apply {
            hint = "PC address"
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        val code = EditText(this).apply {
            hint = "Pair code"
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        val fields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(address)
            addView(code)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Enter pair code")
            .setMessage("Use the PC address and code from Pair phone on the Plasma tray.")
            .setView(fields)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Pair", null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val ip = address.text.toString()
            val entered = code.text.toString()
            if (ip.isBlank()) {
                address.error = "Enter the PC address"
                return@setOnClickListener
            }
            if (!Regex("[0-9]{6}").matches(entered.trim())) {
                code.error = "Enter all six digits"
                return@setOnClickListener
            }
            dialog.dismiss()
            runAction("Checking pair code…") {
                if (!localPermission()) throw ReceiverError("Allow local-network access to use a pair code.")
                val verified = withContext(Dispatchers.IO) {
                    try {
                        client.manualCode(ip, entered)
                    } catch (_: IllegalArgumentException) {
                        throw ReceiverError("Check the PC address and pair code.")
                    }
                }
                if (confirmFingerprint(verified.verificationFingerprint())) {
                    preparePairing(verified)
                    connect(bluetooth = false)
                } else {
                    setStatus("Pairing canceled")
                }
            }
        }
    }

    private fun showInternetPairing() {
        val invite = EditText(this).apply {
            hint = "Tor invite or invite link"
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        val fields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(invite)
        }
        val dialog = AlertDialog.Builder(this).setTitle("Pair over internet")
            .setMessage("Paste the invite copied from the PC.")
            .setView(fields).setNegativeButton("Cancel", null).setPositiveButton("Continue", null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val value = invite.text.toString().trim()
            if (!ReceiverCode.isTorInvite(value) && !PairTarget.isInvite(value)) {
                invite.error = "Paste a Tor invite or the full invite link."
                return@setOnClickListener
            }
            dialog.dismiss()
            handleCode(value)
        }
    }

    private fun pairInternet(target: () -> PairTarget) {
        runAction("Connecting to the pairing server…") {
            if (peer != null) throw ReceiverError("Forget the current PC before pairing a new one.")
            val pending = try {
                withContext(Dispatchers.IO) { internetPairing.begin(target()) }
            } catch (_: IllegalArgumentException) {
                throw ReceiverError("The internet pairing invite is invalid.")
            }
            var paired = false
            try {
                setStatus("Verify the laptop")
                if (!confirmFingerprint(pending.verification,
                        "Compare this phrase with the one on the PC, then approve on both devices.")) {
                    setStatus("Pairing canceled")
                    return@runAction
                }
                setStatus("Waiting for the PC to approve…")
                val approved = withContext(Dispatchers.IO) { pending.approve() }
                keepPeer(approved)
                paired = true
                setStatus("Paired · remote delivery enabled")
            } finally {
                if (!paired) withContext(Dispatchers.IO) { pending.cancel() }
            }
        }
    }

    private suspend fun confirmFingerprint(
        value: String, prompt: String = "Check that this is exactly the same as Verify on phone in the PC dialog."
    ): Boolean =
        suspendCancellableCoroutine { continuation ->
            val dialog = AlertDialog.Builder(this)
                .setTitle("Verify your PC")
                .setMessage("$prompt\n\n$value")
                .setNegativeButton("Cancel") { _, _ -> continuation.resume(false) }
                .setPositiveButton("Matches") { _, _ -> continuation.resume(true) }
                .setOnCancelListener { continuation.resume(false) }
                .show()
            continuation.invokeOnCancellation { mainExecutor.execute { dialog.dismiss() } }
        }

    private suspend fun connect(bluetooth: Boolean) {
        val code = pendingCode ?: return
        val token = pendingToken ?: return
        bluetoothOffered = code.onion == null && code.bluetooth != null
        if (bluetooth) ensureBluetooth(code.bluetooth)
        else if (code.onion == null && !localPermission()) {
            throw ReceiverError("Allow local-network access or pair with Bluetooth.")
        }
        setStatus(when {
            bluetooth -> "Pairing via Bluetooth…"
            code.onion != null -> "Pairing through Tor…"
            else -> "Pairing with PC…"
        })
        val result = try {
            withContext(Dispatchers.IO) { client.pair(code, bluetooth, token) }
        } catch (_: RouteUnavailable) {
            throw ReceiverError(if (code.onion != null) "Could not reach this PC through Tor. Retry pairing."
            else "Could not reach this PC. Retry pairing or try Bluetooth.")
        }
        keepPeer(result)
        pendingCode = null
        pendingToken = null
        bluetoothOffered = false
        setStatus(if (code.onion != null) "Paired · Tor delivery enabled" else "Paired · ready to capture")
    }

    private suspend fun keepPeer(updated: Peer) {
        if (peer == updated) return
        withContext(Dispatchers.IO) { store.save(updated) }
        peer = updated
    }

    private fun clearFailed() {
        failed?.jpeg?.delete()
        failed = null
        bluetoothOffered = false
    }

    private fun unbindCamera() {
        camera?.cameraInfo?.torchState?.removeObservers(this)
        cameraProvider?.unbindAll()
        camera = null
        capture = null
    }

    private fun launchScanner(purpose: PairScan) {
        runAction(null) {
            if (!allow(Manifest.permission.CAMERA)) throw ReceiverError("Allow camera access to scan a QR.")
            unbindCamera()
            scan.launch(Intent(this, PairScannerActivity::class.java)
                .putExtra(PairScannerActivity.EXTRA_PURPOSE, purpose.name))
        }
    }

    private suspend fun bluetoothPermission() {
        if (Build.VERSION.SDK_INT >= 31 && !allow(Manifest.permission.BLUETOOTH_CONNECT)) {
            throw ReceiverError("Allow nearby-device access to use Bluetooth.")
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun ensureBluetooth(address: String?) {
        if (address == null) throw ReceiverError("Choose your PC in Settings → Test Bluetooth.")
        bluetoothPermission()
        val device = BluetoothRelay.device(this, address)
        if (device == null || device.bondState != BluetoothDevice.BOND_BONDED) {
            AlertDialog.Builder(this).setTitle("Connect in Bluetooth settings")
                .setMessage("Enable Bluetooth on both devices. Pair the phone and laptop in their system settings, then return and retry.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Open settings") { _, _ ->
                    startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                }.show()
            throw ReceiverError("Bluetooth setup is needed")
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun selectBluetoothPc() {
        val current = peer ?: return
        bluetoothPermission()
        val devices = BluetoothRelay.bonded(this)
        if (devices.isEmpty()) {
            throw ReceiverError("Turn on Bluetooth on both devices and pair them in system settings.")
        }
        val labels = devices.map { it.name ?: it.address }.toTypedArray()
        val selected = suspendCancellableCoroutine<BluetoothDevice?> { continuation ->
            val dialog = AlertDialog.Builder(this)
                .setTitle("Choose the bonded PC")
                .setItems(labels) { _, which -> continuation.resume(devices[which]) }
                .setNegativeButton("Cancel") { _, _ -> continuation.resume(null) }
                .setOnCancelListener { continuation.resume(null) }
                .show()
            continuation.invokeOnCancellation { mainExecutor.execute { dialog.dismiss() } }
        } ?: return
        setStatus("Testing Bluetooth…")
        val updated = try {
            withContext(Dispatchers.IO) { client.checkBluetooth(current, selected.address) }
        } catch (_: RouteUnavailable) {
            throw ReceiverError("Bluetooth connected, but the companion did not answer securely.")
        }
        keepPeer(updated)
        setStatus("Bluetooth connection verified")
    }

    private suspend fun localPermission() = Build.VERSION.SDK_INT < 37 ||
        allow(Manifest.permission.ACCESS_LOCAL_NETWORK)

    private suspend fun allow(name: String): Boolean {
        if (checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED) return true
        return suspendCancellableCoroutine { continuation ->
            permissionContinuation = continuation
            permission.launch(name)
        }
    }

    private fun runAction(message: String?, action: suspend () -> Unit) {
        if (working) return
        working = true
        if (message != null) setStatus(message) else render()
        lifecycleScope.launch {
            try {
                action()
            } catch (error: CancellationException) {
                throw error
            } catch (error: ReceiverError) {
                setStatus(error.message ?: "Operation failed")
            } catch (error: ImageCaptureException) {
                setStatus("Could not take the photo. Try again.")
            } catch (_: Exception) {
                setStatus(if (failed == null) "Could not finish. Try again."
                else "Delivery could not be confirmed. Retry this shot.")
            } finally {
                working = false
                render()
                consumeInvite()
                if (openCameraAfterInvite && !working) {
                    openCameraAfterInvite = false
                    openCamera()
                }
            }
        }
    }

    private fun setStatus(message: String) {
        status.text = message
        render()
    }

    private fun render() {
        val ready = camera != null
        val hasFlash = camera?.cameraInfo?.hasFlashUnit() == true
        shutter.isEnabled = ready && peer != null && !working
        shutter.alpha = if (shutter.isEnabled) 1f else 0.42f
        flip.visibility = visible(hasBothCameras)
        flip.isEnabled = ready && !working
        flash.visibility = visible(hasFlash)
        flash.isEnabled = !rearTorch && !working
        flash.text = when (flashMode) {
            ImageCapture.FLASH_MODE_ON -> "Flash on"
            ImageCapture.FLASH_MODE_AUTO -> "Flash auto"
            else -> "Flash off"
        }
        torch.visibility = visible(hasFlash)
        torch.isEnabled = !working
        torch.text = if (rearTorch) "Torch on" else "Torch off"
        localScanner.visibility = visible(peer == null)
        localScanner.isEnabled = !working
        torScanner.visibility = visible(peer == null)
        torScanner.isEnabled = !working
        manualPairing.visibility = visible(peer == null)
        manualPairing.isEnabled = !working
        internetPairingButton.visibility = visible(peer == null)
        internetPairingButton.isEnabled = !working
        retry.visibility = visible(failed != null || pendingCode?.let {
            it.onion != null || it.endpoint.addresses.isNotEmpty()
        } == true)
        retry.isEnabled = !working
        retry.text = if (failed != null) "Retry" else "Retry pairing"
        discard.visibility = visible(failed != null)
        discard.isEnabled = !working
        bluetooth.visibility = visible(bluetoothOffered && (failed != null || pendingCode != null))
        bluetooth.isEnabled = !working
        bluetooth.text = if (failed != null) "Use Bluetooth to send this shot" else "Pair with Bluetooth"
        enableCamera.visibility = visible(!ready && !working)
        galleryWarning.visibility = visible(galleryWarning.text.isNotEmpty())
    }

    private fun visible(value: Boolean) = if (value) View.VISIBLE else View.GONE
    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    private fun text(label: String, size: Float, color: Int, bold: Boolean = false) =
        TextView(this).apply {
            this.text = label
            textSize = size
            setTextColor(color)
            if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }

    private fun shape(color: Int, radius: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        stroke?.let { setStroke(dp(1), it) }
    }

    private fun button(label: String, primary: Boolean = false, action: () -> Unit) =
        text(label, 14f, if (primary) ink else white, true).apply {
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = shape(if (primary) green else panel, 12)
            isFocusable = true
            setOnClickListener { action() }
        }

    private fun row(vararg items: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        items.forEachIndexed { index, item ->
            addView(item, LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (index > 0) marginStart = dp(8)
            })
        }
    }

    private fun buildScreen() {
        root = LinearLayout(this).apply {
            setBackgroundColor(ink)
            setOnApplyWindowInsetsListener { view, insets ->
                @Suppress("DEPRECATION")
                view.setPadding(insets.systemWindowInsetLeft + dp(12),
                    insets.systemWindowInsetTop + dp(10), insets.systemWindowInsetRight + dp(12),
                    insets.systemWindowInsetBottom + dp(8))
                insets
            }
        }
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        window.isStatusBarContrastEnforced = false
        window.isNavigationBarContrastEnforced = false

        cameraPanel = FrameLayout(this).apply {
            background = shape(Color.rgb(11, 17, 13), 22)
            clipToOutline = true
        }
        preview = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
            contentDescription = "Camera preview. Tap to focus or pinch to zoom."
        }
        cameraPanel.addView(preview, FrameLayout.LayoutParams(-1, -1))
        focus = View(this).apply { background = shape(Color.TRANSPARENT, 12, green); visibility = View.GONE }
        cameraPanel.addView(focus, FrameLayout.LayoutParams(dp(62), dp(62), Gravity.TOP or Gravity.START))
        val heading = text("Automatic Copy Camera", 16f, white, true).apply {
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = shape(0xCC101713.toInt(), 12)
        }
        cameraPanel.addView(heading, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
            setMargins(dp(12), dp(12), dp(12), 0)
        })
        val settings = button("Settings") { }
        settings.setOnClickListener { settings(it) }
        cameraPanel.addView(settings, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
            setMargins(dp(12), dp(12), dp(12), dp(12))
        })
        wireGestures()
        root.addView(cameraPanel)

        val stack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        controlsPanel = ScrollView(this).apply { addView(stack); isFillViewport = true }
        fun add(item: View, width: Int = -1, top: Int = 6) =
            stack.addView(item, LinearLayout.LayoutParams(width, -2).apply { topMargin = dp(top) })

        status = text("", 19f, green, true).apply { gravity = Gravity.CENTER; minHeight = dp(30) }
        galleryWarning = text("", 13f, muted).apply { gravity = Gravity.CENTER }
        add(status, top = 0)
        add(galleryWarning)
        enableCamera = button("Enable camera") {
            if (cameraProvider == null && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
                && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            } else openCamera()
        }
        localScanner = button("Scan local QR", true) { launchScanner(PairScan.LOCAL) }
        torScanner = button("Scan Tor QR", true) { launchScanner(PairScan.TOR) }
        add(enableCamera)
        add(localScanner)
        add(torScanner)
        manualPairing = button("Enter pair code") { enterPairCode() }
        add(manualPairing)
        internetPairingButton = button("Pair over internet") { showInternetPairing() }
        add(internetPairingButton)
        flash = button("Flash off") {
            flashMode = when (flashMode) {
                ImageCapture.FLASH_MODE_OFF -> ImageCapture.FLASH_MODE_AUTO
                ImageCapture.FLASH_MODE_AUTO -> ImageCapture.FLASH_MODE_ON
                else -> ImageCapture.FLASH_MODE_OFF
            }
            capture?.flashMode = flashMode
            render()
        }
        torch = button("Torch off") {
            camera?.cameraControl?.enableTorch(!rearTorch)
        }
        flip = button("Flip camera") {
            runAction(null) {
                lens = if (lens == CameraSelector.DEFAULT_BACK_CAMERA) CameraSelector.DEFAULT_FRONT_CAMERA
                else CameraSelector.DEFAULT_BACK_CAMERA
                bindCamera()
            }
        }
        add(row(flip, flash, torch))
        shutter = FrameLayout(this).apply {
            contentDescription = "Take photo"
            isFocusable = true
            background = shape(panel, 42, green)
            val center = View(this@MainActivity).apply { background = shape(green, 32) }
            addView(center, FrameLayout.LayoutParams(dp(54), dp(54), Gravity.CENTER))
            setOnClickListener { shoot() }
        }
        stack.addView(shutter, LinearLayout.LayoutParams(dp(72), dp(72)).apply { topMargin = dp(10) })
        retry = button("Retry") {
            runAction(null) { failed?.let { send(it, false) } ?: connect(false) }
        }
        discard = button("Discard shot") {
            clearFailed()
            setStatus("Ready to capture")
        }
        add(row(retry, discard))
        bluetooth = button("Use Bluetooth to send this shot") {
            runAction(null) { failed?.let { send(it, true) } ?: connect(true) }
        }
        add(bluetooth)
        root.addView(controlsPanel)
        arrange(resources.configuration.orientation)
        setContentView(root)
        root.requestApplyInsets()
    }

    private fun settings(anchor: View) {
        if (working) return
        val menu = PopupMenu(this, anchor)
        menu.menu.add("Save shots to gallery").apply {
            isCheckable = true
            isChecked = store.saveToGallery
            setOnMenuItemClickListener {
                store.saveToGallery = !store.saveToGallery
                isChecked = store.saveToGallery
                true
            }
        }
        if (peer != null) {
            menu.menu.add("Scan Reconnect QR").setOnMenuItemClickListener { launchScanner(PairScan.RECONNECT); true }
            menu.menu.add("Scan Tor setup QR").setOnMenuItemClickListener { launchScanner(PairScan.TOR_SETUP); true }
            if (peer?.onion != null) {
                menu.menu.add("Disable Tor delivery").setOnMenuItemClickListener {
                    runAction(null) {
                        peer?.let { keepPeer(it.copy(onion = null)) }
                        tor.close()
                        setStatus("Tor delivery disabled")
                    }
                    true
                }
            }
            menu.menu.add("Scan remote setup QR").setOnMenuItemClickListener { launchScanner(PairScan.REMOTE_SETUP); true }
            if (peer?.remote != null) {
                menu.menu.add("Disable remote delivery").setOnMenuItemClickListener {
                    runAction(null) {
                        peer?.let { keepPeer(it.copy(remote = null)) }
                        setStatus("Remote delivery disabled")
                    }
                    true
                }
            }
            menu.menu.add(if (nextBluetooth) "Use Wi-Fi for next shot" else "Bluetooth for next shot")
                .setOnMenuItemClickListener {
                    runAction(null) {
                        if (!nextBluetooth) ensureBluetooth(peer?.bluetooth)
                        nextBluetooth = !nextBluetooth
                        setStatus(if (nextBluetooth) "Next shot uses Bluetooth" else "Ready to capture")
                    }
                    true
                }
            menu.menu.add("Test Bluetooth").setOnMenuItemClickListener {
                runAction(null) { selectBluetoothPc() }
                true
            }
            menu.menu.add("Forget PC").setOnMenuItemClickListener {
                AlertDialog.Builder(this).setTitle("Forget this PC?")
                    .setMessage("To revoke access on the PC, also choose Forget phone in its tray menu.")
                    .setNegativeButton("Cancel", null).setPositiveButton("Forget") { _, _ ->
                        runAction(null) {
                            withContext(Dispatchers.IO) { store.forget() }
                            peer = null
                            tor.close()
                            nextBluetooth = false
                            clearFailed()
                            setStatus("Pair with your PC")
                        }
                    }.show()
                true
            }
        }
        menu.show()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun wireGestures() {
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val current = camera ?: return false
                val zoom = current.cameraInfo.zoomState.value ?: return false
                current.cameraControl.setZoomRatio(
                    (zoom.zoomRatio * detector.scaleFactor).coerceIn(zoom.minZoomRatio, zoom.maxZoomRatio)
                )
                return true
            }
        })
        val taps = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(event: MotionEvent) = true
            override fun onSingleTapUp(event: MotionEvent): Boolean {
                val current = camera ?: return false
                val point = preview.meteringPointFactory.createPoint(event.x, event.y)
                val action = FocusMeteringAction.Builder(point)
                    .setAutoCancelDuration(3, TimeUnit.SECONDS).build()
                if (!current.cameraInfo.isFocusMeteringSupported(action)) return false
                current.cameraControl.startFocusAndMetering(action)
                val marker = ++focusSequence
                focus.x = event.x - dp(31)
                focus.y = event.y - dp(31)
                focus.visibility = View.VISIBLE
                focus.postDelayed({ if (marker == focusSequence) focus.visibility = View.GONE }, 850)
                preview.performClick()
                return true
            }
        })
        var multiTouch = false
        preview.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) multiTouch = false
            if (event.pointerCount > 1) multiTouch = true
            scale.onTouchEvent(event)
            if (!multiTouch) taps.onTouchEvent(event)
            true
        }
    }
}
