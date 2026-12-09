package io.github.automaticcopycamera

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.io.IOException
import java.net.Proxy
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val PHOTO_CHANNEL = "acc-photo-v1"
private const val LIMIT = 64 * 1024
private const val CHUNK = 16 * 1024
private const val MAX_BUFFERED = 512 * 1024L

data class RemoteConfig(
    val signal: String, val key: String, val stun: String, val turn: String,
    val user: String, val password: String
) {
    fun json() = JSONObject().put("signal", signal).put("key", key).put("stun", stun)
        .put("turn", turn).put("user", user).put("password", password)

    companion object {
        fun parse(data: JSONObject): RemoteConfig {
            val signal = data.getString("signal").trimEnd('/')
            val url = signal.toHttpUrl()
            require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() &&
                url.query == null && url.fragment == null && signal.length <= 256)
            val key = data.getString("key")
            require(Regex("[A-Za-z0-9_-]{32,128}").matches(key))
            val stun = data.optString("stun")
            val turn = data.optString("turn")
            val user = data.optString("user")
            val password = data.optString("password")
            require(stun.isEmpty() || Regex("stun:[a-zA-Z0-9.:-]+").matches(stun))
            require(turn.isEmpty() || (Regex("turns?:[a-zA-Z0-9.:-]+\\?transport=tcp").matches(turn)
                && user.isNotEmpty() && password.isNotEmpty()))
            require(listOf(stun, turn).all { it.length <= 256 } &&
                listOf(user, password).all { it.length <= 128 })
            return RemoteConfig(signal, key, stun, turn, user, password)
        }

        fun fromQr(text: String, peer: Peer): RemoteConfig {
            require(text.length <= 4096)
            val parts = text.split(':')
            require(parts.size == 4 && parts[0] == "ACCR1" && parts[1] == peer.id)
            val expected = sign(sharedKey(peer), "setup", peer.id, "", parts[2])
            require(equal(parts[3], expected))
            val payload = Base64.decode(parts[2], Base64.URL_SAFE or Base64.NO_WRAP)
            return parse(JSONObject(payload.toString(Charsets.UTF_8)))
        }
    }
}

private fun sharedKey(peer: Peer) = MessageDigest.getInstance("SHA-256").digest(peer.token.toByteArray())

private fun hmac(key: ByteArray, message: String): ByteArray = Mac.getInstance("HmacSHA256").run {
    init(SecretKeySpec(key, "HmacSHA256"))
    doFinal(message.toByteArray(Charsets.UTF_8))
}

private fun sign(key: ByteArray, kind: String, id: String, nonce: String, body: String): String =
    Base64.encodeToString(
        hmac(key, listOf("ACC remote v1", kind, id, nonce, body).joinToString("\n")),
        Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
    )

private fun equal(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

private object WebRtc {
    private var factory: PeerConnectionFactory? = null

    @Synchronized
    fun factory(context: Context): PeerConnectionFactory {
        return factory ?: run {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                    .createInitializationOptions()
            )
            PeerConnectionFactory.builder().createPeerConnectionFactory().also { factory = it }
        }
    }
}

private class SignalListener : WebSocketListener() {
    val opened = CompletableDeferred<Unit>()
    val messages = Channel<String>(4)

    override fun onOpen(webSocket: WebSocket, response: Response) {
        opened.complete(Unit)
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        if (text.length > LIMIT || messages.trySend(text).isFailure) {
            webSocket.cancel()
            messages.close(IOException("Invalid signaling response"))
        }
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        response?.close()
        opened.completeExceptionally(IOException("Could not reach the remote signaling server", t))
        messages.close(IOException("Remote signaling connection ended", t))
    }

    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
        opened.completeExceptionally(IOException("Remote signaling connection ended"))
        messages.close(IOException("Remote signaling connection ended"))
    }
}

private class RtcObserver : PeerConnection.Observer {
    val gathering = MutableStateFlow(PeerConnection.IceGatheringState.NEW)
    val connected = CompletableDeferred<Unit>()

    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
        gathering.value = state
    }

    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
        if (state == PeerConnection.IceConnectionState.CONNECTED ||
            state == PeerConnection.IceConnectionState.COMPLETED) connected.complete(Unit)
        if (state == PeerConnection.IceConnectionState.FAILED ||
            state == PeerConnection.IceConnectionState.CLOSED) {
            connected.completeExceptionally(IOException("A remote path could not be established"))
        }
    }

    override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
    override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
    override fun onIceCandidate(candidate: IceCandidate) = Unit
    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
    override fun onAddStream(stream: MediaStream) = Unit
    override fun onRemoveStream(stream: MediaStream) = Unit
    override fun onDataChannel(channel: DataChannel) = Unit
    override fun onRenegotiationNeeded() = Unit
}

private suspend fun createOffer(peer: PeerConnection): SessionDescription =
    suspendCancellableCoroutine { continuation ->
        peer.createOffer(object : SdpObserver {
            override fun onCreateSuccess(result: SessionDescription) { continuation.resume(result) }
            override fun onCreateFailure(error: String) {
                continuation.resumeWithException(IOException("Could not create a remote offer"))
            }
            override fun onSetSuccess() = Unit
            override fun onSetFailure(error: String) = Unit
        }, MediaConstraints())
    }

private suspend fun setDescription(peer: PeerConnection, description: SessionDescription, local: Boolean) =
    suspendCancellableCoroutine { continuation ->
        val observer = object : SdpObserver {
            override fun onCreateSuccess(result: SessionDescription) = Unit
            override fun onCreateFailure(error: String) = Unit
            override fun onSetSuccess() { continuation.resume(Unit) }
            override fun onSetFailure(error: String) {
                continuation.resumeWithException(IOException("Could not negotiate a remote connection"))
            }
        }
        if (local) peer.setLocalDescription(observer, description)
        else peer.setRemoteDescription(observer, description)
    }

class RemoteTransfer(private val context: Context) {
    private val http = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false)
        .followSslRedirects(false).pingInterval(15, TimeUnit.SECONDS).build()

    suspend fun send(peer: Peer, shot: Shot): Boolean {
        val config = peer.remote ?: throw ReceiverError("Remote delivery is not configured")
        try {
            return withTimeout(100_000) { transfer(peer, shot, config) }
        } catch (_: TimeoutCancellationException) {
            throw ReceiverError("Remote delivery timed out. Retry the same shot.")
        } catch (_: IOException) {
            throw ReceiverError("Could not confirm remote delivery. Check that the PC is open and online, then retry.")
        }
    }

    private suspend fun transfer(destination: Peer, shot: Shot, config: RemoteConfig): Boolean {
        val key = sharedKey(destination)
        val mailbox = hmac(key, "ACC remote mailbox v1").joinToString("") { "%02x".format(it.toInt() and 255) }
        val nonce = UUID.randomUUID().toString()
        val listener = SignalListener()
        val request = Request.Builder().url("${config.signal}/v1/signal/$mailbox/phone")
            .header("Authorization", "Bearer ${config.key}").build()
        val websocket = http.newWebSocket(request, listener)
        var connection: PeerConnection? = null
        var dataChannel: DataChannel? = null
        try {
            withTimeout(10_000) { listener.opened.await() }
            val iceServers = buildList {
                if (config.stun.isNotEmpty()) add(PeerConnection.IceServer.builder(config.stun).createIceServer())
                if (config.turn.isNotEmpty()) add(PeerConnection.IceServer.builder(config.turn)
                    .setUsername(config.user).setPassword(config.password).createIceServer())
            }
            val observer = RtcObserver()
            val rtc = PeerConnection.RTCConfiguration(iceServers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            }
            val pc = WebRtc.factory(context).createPeerConnection(rtc, observer)
                ?: throw IOException("Could not create a remote connection")
            connection = pc
            val channel = pc.createDataChannel(PHOTO_CHANNEL, DataChannel.Init())
                ?: throw IOException("Could not create the photo channel")
            dataChannel = channel
            val opened = CompletableDeferred<Unit>()
            val reply = CompletableDeferred<JSONObject>()
            channel.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(previousAmount: Long) = Unit
                override fun onStateChange() {
                    when (channel.state()) {
                        DataChannel.State.OPEN -> opened.complete(Unit)
                        DataChannel.State.CLOSED -> reply.completeExceptionally(IOException("Remote photo channel closed"))
                        else -> Unit
                    }
                }
                override fun onMessage(buffer: DataChannel.Buffer) {
                    if (buffer.binary || buffer.data.remaining() > 512) return
                    val bytes = ByteArray(buffer.data.remaining())
                    buffer.data.get(bytes)
                    try {
                        reply.complete(JSONObject(bytes.toString(Charsets.UTF_8)))
                    } catch (error: Exception) {
                        reply.completeExceptionally(IOException("Invalid acknowledgment", error))
                    }
                }
            })
            val offer = createOffer(pc)
            setDescription(pc, offer, local = true)
            withTimeout(22_000) { observer.gathering.first { it == PeerConnection.IceGatheringState.COMPLETE } }
            val sdp = pc.localDescription.description
            val envelope = JSONObject().put("kind", "offer").put("sdp", sdp).put("nonce", nonce)
                .put("mac", sign(key, "offer", destination.id, nonce, sdp)).toString()
            if (envelope.length > LIMIT || !websocket.send(envelope)) throw IOException("Could not send remote offer")
            val answer = JSONObject(withTimeout(30_000) { listener.messages.receive() })
            if (answer.optString("error") == "peer_offline") {
                throw ReceiverError("The PC is offline for remote delivery. Leave the companion open and online.")
            }
            val body = answer.optString("sdp")
            if (answer.optString("kind") != "answer" || answer.optString("nonce") != nonce ||
                !equal(answer.optString("mac"), sign(key, "answer", destination.id, nonce, body))) {
                throw ReceiverError("Remote connection could not verify the paired PC.")
            }
            setDescription(pc, SessionDescription(SessionDescription.Type.ANSWER, body), local = false)
            withTimeout(23_000) {
                observer.connected.await()
                opened.await()
            }
            val header = JSONObject().put("id", shot.id.toString()).put("size", shot.jpeg.length())
            if (!channel.send(DataChannel.Buffer(ByteBuffer.wrap(header.toString().toByteArray()), false))) {
                throw IOException("Could not open remote shot")
            }
            shot.jpeg.inputStream().use { file ->
                val bytes = ByteArray(CHUNK)
                while (true) {
                    while (channel.bufferedAmount() > MAX_BUFFERED) {
                        if (channel.state() != DataChannel.State.OPEN) throw IOException("Remote channel closed")
                        delay(10)
                    }
                    val count = file.read(bytes)
                    if (count < 0) break
                    if (!channel.send(DataChannel.Buffer(ByteBuffer.wrap(bytes.copyOf(count)), true))) {
                        throw IOException("Could not send photo chunk")
                    }
                }
            }
            val result = withTimeout(32_000) { reply.await() }
            return when (result.optString("result")) {
                "copied" -> false
                "duplicate" -> true
                else -> throw ReceiverError(when (result.optInt("error")) {
                    401 -> "The PC revoked this pairing."
                    422 -> "The PC could not read the photo."
                    503 -> "The PC could not confirm the photo on its clipboard."
                    else -> "The PC could not confirm remote delivery."
                })
            }
        } finally {
            dataChannel?.unregisterObserver()
            dataChannel?.close()
            dataChannel?.dispose()
            connection?.dispose()
            websocket.close(1000, null)
        }
    }
}
