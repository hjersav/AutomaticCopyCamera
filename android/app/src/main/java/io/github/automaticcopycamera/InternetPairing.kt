package io.github.automaticcopycamera

import android.util.Base64
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.Proxy
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private val loc = Regex("[A-Za-z0-9_-]{24}")
private val hash = Regex("[A-Za-z0-9_-]{43}")
private val json = "application/json".toMediaType()

data class PairTarget(val server: String, val locate: String, val commit: String) {
    companion object {
        private fun server(value: String): String {
            require(value.length <= 256)
            val url = value.trim().toHttpUrl()
            require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() &&
                url.query == null && url.fragment == null)
            return url.toString().trimEnd('/')
        }

        fun isInvite(url: String): Boolean = url.contains("/join#acc1.")

        fun invite(value: String): PairTarget {
            val chunks = value.trim().split("/join#acc1.")
            require(chunks.size == 2)
            val pair = chunks[1].split(".")
            require(pair.size == 2 && loc.matches(pair[0]) && hash.matches(pair[1]))
            return PairTarget(server(chunks[0]), pair[0], pair[1])
        }
    }
}

private fun pack(bytes: ByteArray) = Base64.encodeToString(
    bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
)
private fun unpack(value: String) = Base64.decode(value, Base64.URL_SAFE or Base64.NO_WRAP)
private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
private fun same(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
private fun mac(key: ByteArray, data: ByteArray) = Mac.getInstance("HmacSHA256").run {
    init(SecretKeySpec(key, "HmacSHA256"))
    doFinal(data)
}
private fun derive(master: ByteArray, label: String) = mac(master, label.toByteArray() + byteArrayOf(1))
private fun random(size: Int) = ByteArray(size).also { SecureRandom().nextBytes(it) }

class InternetPairing {
    private val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false)
        .followSslRedirects(false).callTimeout(8, TimeUnit.SECONDS).build()

    suspend fun begin(target: PairTarget): Pending {
        val keys = KeyPairGenerator.getInstance("EC").run {
            initialize(ECGenParameterSpec("secp256r1"))
            generateKeyPair()
        }
        val hello = pack(JSONObject().put("key", pack(keys.public.encoded))
            .put("salt", pack(random(16))).toString().toByteArray())
        val phoneCommit = pack(digest(hello.toByteArray()))
        val claim = pack(random(32))
        val joined = request("${target.server}/v1/invites/join", null, JSONObject()
            .put("locate", target.locate).put("claim", claim).put("commit", phoneCommit))
        val invite = joined.getString("invite")
        val desktopCommit = joined.getString("commit")
        require(loc.matches(invite) && hash.matches(desktopCommit))
        if (target.locate != invite || !same(target.commit, desktopCommit)) {
            throw ReceiverError("The laptop identity did not match your invite.")
        }
        val url = "${target.server}/v1/invites/$invite/phone"
        try {
            val desktopHello = waitFor(url, claim, "desktop_hello", 45_000)
            if (!same(desktopCommit, pack(digest(desktopHello.toByteArray())))) {
                throw ReceiverError("The laptop's verification data did not match.")
            }
            val desktop = JSONObject(unpack(desktopHello).toString(Charsets.UTF_8))
            val id = desktop.getString("id")
            val pin = desktop.getString("pin")
            require(Regex("[a-f0-9]{32}").matches(id) && hash.matches(pin))
            val public = KeyFactory.getInstance("EC").generatePublic(
                X509EncodedKeySpec(unpack(desktop.getString("key")))
            ) as ECPublicKey
            require(public.params.curve.field.fieldSize == 256)
            val shared = KeyAgreement.getInstance("ECDH").run {
                init(keys.private)
                doPhase(public, true)
                generateSecret()
            }
            val context = digest("ACC internet pair v1\n$desktopCommit\n$phoneCommit".toByteArray())
            val master = mac(context, shared)
            request(url, claim, JSONObject().put("hello", hello))
            return Pending(url, claim, context, master, id, pin)
        } catch (error: Exception) {
            runCatching { request(url, claim, JSONObject().put("cancel", true)) }
            throw error
        }
    }

    inner class Pending(
        private val url: String, private val claim: String, private val context: ByteArray,
        private val master: ByteArray, private val id: String, private val pin: String
    ) {
        val verification: String = derive(master, "verify").copyOf(5).joinToString("") {
            "%02x".format(it.toInt() and 255)
        }.uppercase(Locale.ROOT).chunked(5).joinToString(" ")

        suspend fun approve(): Peer {
            request(url, claim, JSONObject().put("confirm", pack(derive(master, "phone approved"))))
            val encrypted = unpack(waitFor(url, claim, "grant", 230_000))
            require(encrypted.size in 28..4096)
            val decrypted = Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(derive(master, "grant"), "AES"),
                    GCMParameterSpec(128, encrypted.copyOf(12)))
                updateAAD(context)
                doFinal(encrypted, 12, encrypted.size - 12)
            }
            val peer = PeerStore.decode(JSONObject(decrypted.toString(Charsets.UTF_8)))
            require(peer.id == id && same(peer.pin, pin) && peer.remote != null)
            return peer
        }

        fun cancel() {
            runCatching { request(url, claim, JSONObject().put("cancel", true)) }
        }
    }

    private suspend fun waitFor(url: String, claim: String, field: String, millis: Long): String {
        try {
            return withTimeout(millis) {
                while (true) {
                    val result = request(url, claim)
                    if (result.has(field)) return@withTimeout result.getString(field)
                    delay(750)
                }
                @Suppress("UNREACHABLE_CODE")
                error("Pairing poll stopped")
            }
        } catch (_: TimeoutCancellationException) {
            throw ReceiverError("The pairing invite timed out. Open a new invite on the PC.")
        }
    }

    private fun request(url: String, claim: String?, payload: JSONObject? = null): JSONObject {
        val builder = Request.Builder().url(url)
        if (claim != null) builder.header("Authorization", "Bearer $claim")
        if (payload != null) builder.post(payload.toString().toRequestBody(json))
        try {
            client.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) throw ReceiverError(when (response.code) {
                    404, 410 -> "The pairing invite expired or was canceled."
                    409 -> "This invite is already being used. Open a new one on the PC."
                    429 -> "Too many code attempts. Wait a minute before retrying."
                    else -> "The pairing server rejected the request (${response.code})."
                })
                if (response.code == 204) return JSONObject()
                val text = response.peekBody(8193).string()
                require(text.length <= 8192)
                return JSONObject(text)
            }
        } catch (_: IOException) {
            throw ReceiverError("Could not reach the internet pairing server.")
        }
    }
}
