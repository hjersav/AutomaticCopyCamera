package io.github.automaticcopycamera

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Base64
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

private const val PORT = 48842
private const val SERVICE = "_acc-camera._tcp."
private val idPattern = Regex("[a-f0-9]{32}")
private val tokenPattern = Regex("[A-Za-z0-9_-]{43}")
private val macPattern = Regex("([A-F0-9]{2}:){5}[A-F0-9]{2}")
private val onionPattern = Regex("[a-z2-7]{56}\\.onion")
private val jsonType = "application/json".toMediaType()
private val jpegType = "image/jpeg".toMediaType()

data class Shot(val id: UUID, val jpeg: File)
data class Endpoint(val addresses: List<String>, val port: Int)

data class Peer(
    val id: String,
    val pin: String,
    val token: String,
    val endpoint: Endpoint,
    val bluetooth: String?,
    val remote: RemoteConfig? = null,
    val onion: String? = null
) {
    val host: String get() = "acc-$id.local"

    fun json() = JSONObject()
        .put("id", id).put("pin", pin).put("token", token)
        .put("lan", JSONArray(endpoint.addresses)).put("port", endpoint.port)
        .put("bluetooth", bluetooth).put("remote", remote?.json()).put("onion", onion)
}

data class ReceiverCode(
    val id: String,
    val endpoint: Endpoint,
    val pin: String?,
    val secret: String?,
    val bluetooth: String?,
    val onion: String? = null
) {
    val pairing get() = pin != null

    fun verificationFingerprint(): String = hex(
        Base64.decode(requireNotNull(pin), Base64.URL_SAFE or Base64.NO_WRAP).copyOf(10)
    ).uppercase(java.util.Locale.ROOT).chunked(4).joinToString(" ")

    companion object {
        fun isTorInvite(text: String) = text.startsWith("ACC3:") || text.startsWith("ACC4:")

        fun parse(text: String): ReceiverCode {
            require(text.length <= 4096)
            if (text.startsWith("ACC2:")) return parseCompact(decode64(text.substring(5)))
            if (text.startsWith("ACC3:")) return parseCompact(decode64(text.substring(5)), tor = true)
            if (text.startsWith("ACC4:")) return parseCompact(decode45(text.substring(5)), tor = true)
            val data = JSONObject(text)
            require(data.getInt("v") == 1)
            val id = data.getString("id")
            require(idPattern.matches(id))
            val endpoint = readEndpoint(data)
            return when (data.getString("kind")) {
                "pair" -> {
                    val cert = data.getString("cert")
                    val secret = data.getString("secret")
                    val bluetooth = readMac(data)
                    require(tokenPattern.matches(secret))
                    require(endpoint.addresses.isNotEmpty() || bluetooth != null)
                    ReceiverCode(id, endpoint, fingerprint(checkCertificate(cert)), secret, bluetooth)
                }
                "reconnect" -> {
                    require(endpoint.addresses.isNotEmpty())
                    ReceiverCode(id, endpoint, null, null, readMac(data))
                }
                else -> error("Unknown QR type")
            }
        }

        private fun decode64(encoded: String): ByteArray =
            Base64.decode(encoded, Base64.URL_SAFE or Base64.NO_WRAP)

        private fun decode45(encoded: String): ByteArray {
            val alphabet = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ \$%*+-./:"
            val remainder = encoded.length % 3
            require(remainder != 1)
            val output = ByteArray(encoded.length / 3 * 2 + if (remainder == 2) 1 else 0)
            var offset = 0
            var index = 0
            while (index < encoded.length) {
                fun digit() = alphabet.indexOf(encoded[index++]).also { require(it >= 0) }
                var value = digit() + 45 * digit()
                if (index < encoded.length) {
                    value += 2025 * digit()
                    require(value <= 65535)
                    output[offset++] = (value shr 8).toByte()
                } else require(value <= 255)
                output[offset++] = value.toByte()
            }
            return output
        }

        private fun parseCompact(bytes: ByteArray, tor: Boolean = false): ReceiverCode {
            require(bytes.isNotEmpty())
            val flags = bytes[0].toInt()
            require(flags in 0..15)
            val count = flags and 3
            val hasBluetooth = flags and 4 != 0
            val reconnect = flags and 8 != 0
            require(bytes.size == 17 + (if (reconnect) 0 else 48) + 4 * count +
                (if (hasBluetooth) 6 else 0) + (if (tor) 35 else 0))
            val id = hex(bytes.copyOfRange(1, 17))
            var offset = if (reconnect) 17 else 65
            val addresses = List(count) {
                val value = InetAddress.getByAddress(bytes.copyOfRange(offset, offset + 4))
                offset += 4
                parseIp(value.hostAddress!!).hostAddress!!
            }
            val bluetooth = if (hasBluetooth) hex(bytes.copyOfRange(offset, offset + 6))
                .chunked(2).joinToString(":").uppercase(java.util.Locale.ROOT) else null
            val onion = if (tor) base32(bytes.takeLast(35)) + ".onion" else null
            require(tor || addresses.isNotEmpty() || (!reconnect && bluetooth != null))
            return ReceiverCode(
                id, Endpoint(addresses, PORT),
                if (reconnect) null else encode64(bytes.copyOfRange(17, 49)),
                if (reconnect) null else encode64(bytes.copyOfRange(49, 65)), bluetooth, onion
            )
        }

        private fun base32(bytes: List<Byte>): String = buildString {
            val alphabet = "abcdefghijklmnopqrstuvwxyz234567"
            var bits = 0
            var value = 0
            for (byte in bytes) {
                value = (value shl 8) or (byte.toInt() and 255)
                bits += 8
                while (bits >= 5) {
                    bits -= 5
                    append(alphabet[(value ushr bits) and 31])
                }
            }
        }
    }
}

private fun readMac(data: JSONObject): String? =
    data.optString("bluetooth").takeIf { macPattern.matches(it) }

private fun parseIp(text: String): InetAddress {
    val parts = text.split(".")
    require(parts.size == 4)
    val ip = InetAddress.getByAddress(parts.map {
        require(it.length in 1..3 && it.all { char -> char in '0'..'9' })
        it.toInt().also { octet -> require(octet in 0..255) }.toByte()
    }.toByteArray())
    require(!ip.isLoopbackAddress && !ip.isAnyLocalAddress && !ip.isMulticastAddress)
    return ip
}

private fun readEndpoint(data: JSONObject): Endpoint {
    val port = data.getInt("port")
    require(port in 1024..65535)
    val array = data.getJSONArray("lan")
    require(array.length() <= 32)
    val addresses = (0 until array.length()).map { parseIp(array.getString(it)).hostAddress!! }
    return Endpoint(addresses.distinct(), port)
}

private fun checkCertificate(encoded: String): X509Certificate {
    val raw = Base64.decode(encoded, Base64.DEFAULT)
    require(raw.size in 100..2048)
    return CertificateFactory.getInstance("X.509")
        .generateCertificate(raw.inputStream()) as X509Certificate
}

private fun encode64(data: ByteArray): String = Base64.encodeToString(
    data, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
)

private fun hex(data: ByteArray): String = data.joinToString("") { "%02x".format(it.toInt() and 255) }

private fun fingerprint(cert: X509Certificate): String =
    encode64(MessageDigest.getInstance("SHA-256").digest(cert.encoded))

class PeerStore(context: Context) {
    private val preferences = context.getSharedPreferences("automatic-copy-camera", Context.MODE_PRIVATE)

    var saveToGallery: Boolean
        get() = preferences.getBoolean("gallery", false)
        set(value) { preferences.edit().putBoolean("gallery", value).apply() }

    fun load(): Peer? = runCatching {
        val data = JSONObject(preferences.getString("peer", null) ?: return null)
        decode(data)
    }.getOrNull()

    companion object {
        fun decode(data: JSONObject): Peer {
            val id = data.getString("id")
            val token = data.getString("token")
            require(idPattern.matches(id) && tokenPattern.matches(token))
            val pin = data.optString("pin").ifEmpty { fingerprint(checkCertificate(data.getString("cert"))) }
            require(tokenPattern.matches(pin))
            val remote = data.optJSONObject("remote")?.let { runCatching { RemoteConfig.parse(it) }.getOrNull() }
            val onion = data.optString("onion").takeIf { onionPattern.matches(it) }
            return Peer(id, pin, token, readEndpoint(data), readMac(data), remote, onion)
        }
    }

    fun save(peer: Peer) {
        check(preferences.edit().putString("peer", peer.json().toString()).commit()) {
            "Could not save pairing on this phone"
        }
    }

    fun forget() {
        check(preferences.edit().remove("peer").commit()) { "Could not remove pairing" }
    }
}

class RouteUnavailable(
    cause: IOException? = null, val mayHaveDelivered: Boolean = false
) : IOException(
    "Could not confirm delivery to the PC", cause
)
class ReceiverError(message: String) : Exception(message)
private class TransferUnconfirmed(cause: IOException) : Exception(cause)

class ReceiverClient(private val context: Context, private val tor: TorConnection) {
    suspend fun pair(code: ReceiverCode, bluetooth: Boolean, token: String): Peer {
        val peer = Peer(code.id, requireNotNull(code.pin), token, code.endpoint, code.bluetooth, onion = code.onion)
        val body = JSONObject().put("secret", code.secret).put("token", peer.token)
        val operation: (OkHttpClient, String) -> Unit = { client, base ->
            // If pairing succeeded but its reply was lost, the same token can verify it.
            if (!isPaired(client, base, peer)) {
                val request = Request.Builder().url("$base/v1/pair")
                    .post(body.toString().toRequestBody(jsonType)).build()
                requireIdentity(peer, request(client, request))
            }
        }
        return if (peer.onion != null) {
            overTor(peer, operation)
            peer
        } else if (bluetooth) {
            overBluetooth(peer, operation)
            peer
        } else {
            overLan(peer, discover = false, operation).first
        }
    }

    fun manualCode(address: String, code: String): ReceiverCode {
        val ip = parseIp(address.trim())
        val secret = code.trim()
        require(Regex("[0-9]{6}").matches(secret)) { "Enter the six digits shown on the PC." }
        // Discover the candidate certificate without disclosing the code. The caller
        // must compare its fingerprint before sending credentials on a pinned connection.
        val host = "acc-pair.local"
        val presented = AtomicReference<X509Certificate>()
        val client = client(host, null, ip, false) { presented.set(it) }
        try {
            val request = Request.Builder().url("https://$host:$PORT/v1/pair-info").build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw ReceiverError("Open Pair phone on the PC for a fresh code.")
                }
                val cert = presented.get()
                    ?: throw ReceiverError("Could not verify the PC.")
                val pin = fingerprint(cert)
                val info = response.peekBody(4097).string()
                require(info.length <= 4096)
                val data = JSONObject(info)
                val id = data.getString("id")
                require(idPattern.matches(id))
                return ReceiverCode(id, Endpoint(listOf(ip.hostAddress!!), PORT), pin, secret, readMac(data))
            }
        } catch (_: IOException) {
            throw ReceiverError("Could not reach that PC. Check the address and Wi-Fi connection.")
        } finally {
            client.connectionPool.evictAll()
        }
    }

    fun reconnect(peer: Peer, code: ReceiverCode): Peer {
        require(!code.pairing && code.id == peer.id)
        val updated = peer.copy(endpoint = code.endpoint, bluetooth = code.bluetooth ?: peer.bluetooth)
        return throughAddresses(updated, listOf(code.endpoint)) { client, base ->
            requireIdentity(peer, request(client, authorized(peer, "$base/v1/status").build()))
        }?.first ?: throw RouteUnavailable()
    }

    suspend fun setupTor(peer: Peer, code: ReceiverCode): Peer {
        require(!code.pairing && code.id == peer.id)
        val updated = peer.copy(onion = requireNotNull(code.onion))
        overTor(updated) { client, base ->
            requireIdentity(peer, request(client, authorized(peer, "$base/v1/status").build()))
        }
        return updated
    }

    suspend fun send(peer: Peer, shot: Shot, bluetooth: Boolean, viaTor: Boolean = false): Pair<Peer, Boolean> {
        val operation: (OkHttpClient, String) -> Boolean = { client, base ->
            if (!bluetooth) requireIdentity(peer, request(client, authorized(peer, "$base/v1/status").build()))
            val request = authorized(peer, "$base/v1/shots/${shot.id}")
                .put(shot.jpeg.asRequestBody(jpegType)).build()
            try {
                when (request(client, request).getString("result")) {
                    "copied" -> false
                    "duplicate" -> true
                    else -> throw RouteUnavailable()
                }
            } catch (error: IOException) {
                // Once an upload may have reached the PC, leave retry to the user.
                throw TransferUnconfirmed(error)
            }
        }
        try {
            return when {
                bluetooth -> peer to overBluetooth(peer, operation)
                viaTor -> peer to overTor(peer, operation)
                else -> overLan(peer, discover = true, operation)
            }
        } catch (error: TransferUnconfirmed) {
            throw RouteUnavailable(error.cause as? IOException, mayHaveDelivered = true)
        }
    }

    fun checkBluetooth(peer: Peer, address: String): Peer {
        val updated = peer.copy(bluetooth = address)
        overBluetooth(updated) { client, base ->
            requireIdentity(peer, request(client, authorized(peer, "$base/v1/status").build()))
        }
        return updated
    }

    private fun isPaired(client: OkHttpClient, base: String, peer: Peer): Boolean {
        client.newCall(authorized(peer, "$base/v1/status").build()).execute().use { response ->
            if (response.code == 401) {
                response.body?.string()
                return false
            }
            if (!response.isSuccessful) throw ReceiverError("Receiver rejected the pairing check")
            requireIdentity(peer, JSONObject(response.body?.string().orEmpty()))
            return true
        }
    }

    private fun requireIdentity(peer: Peer, response: JSONObject) {
        if (response.optString("id") != peer.id) throw ReceiverError("PC identity did not match")
    }

    private fun request(client: OkHttpClient, request: Request): JSONObject {
        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val error = when (response.code) {
                    401 -> "Pairing is no longer valid. Pair this phone again."
                    403 -> "Pair code is incorrect or expired. Open Pair phone again."
                    429 -> "Too many attempts. Open Pair phone again for a new code."
                    408 -> "The PC timed out. Retry the same shot."
                    413, 415, 422 -> "The PC could not read this photo."
                    503 -> "The PC could not confirm the photo on its clipboard."
                    else -> "PC returned an error (${response.code})."
                }
                throw ReceiverError(error)
            }
            return JSONObject(text)
        }
    }

    private fun authorized(peer: Peer, url: String) =
        Request.Builder().url(url).header("Authorization", "Bearer ${peer.token}")

    private suspend fun <T> overLan(
        peer: Peer, discover: Boolean, operation: (OkHttpClient, String) -> T
    ): Pair<Peer, T> {
        throughAddresses(peer, listOf(peer.endpoint), operation)?.let { return it }
        if (discover) {
            val found = try {
                discover(peer.id)
            } catch (_: SecurityException) {
                null
            } catch (_: IllegalStateException) {
                null
            }
            if (found != null && found != peer.endpoint) {
                throughAddresses(peer, listOf(found), operation)?.let { return it }
            }
        }
        throw RouteUnavailable()
    }

    private fun <T> throughAddresses(
        peer: Peer, endpoints: List<Endpoint>, operation: (OkHttpClient, String) -> T
    ): Pair<Peer, T>? {
        for (endpoint in endpoints) {
            for (address in endpoint.addresses) {
                val client = client(peer.host, peer.pin, parseIp(address), false)
                try {
                    val result = operation(client, "https://${peer.host}:${endpoint.port}")
                    // Cache only an address that completed pinned HTTPS.
                    return peer.copy(endpoint = Endpoint(listOf(address), endpoint.port)) to result
                } catch (_: IOException) {
                    // An old address can belong to another device after a network change.
                } finally {
                    client.connectionPool.evictAll()
                }
            }
        }
        return null
    }

    private fun <T> overBluetooth(peer: Peer, operation: (OkHttpClient, String) -> T): T {
        try {
            BluetoothRelay.connect(context, requireNotNull(peer.bluetooth)).use { relay ->
                val client = client(peer.host, peer.pin, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), true)
                try {
                    return operation(client, "https://${peer.host}:${relay.port}")
                } finally {
                    client.connectionPool.evictAll()
                }
            }
        } catch (error: IOException) {
            throw RouteUnavailable(error)
        }
    }

    private suspend fun <T> overTor(peer: Peer, operation: (OkHttpClient, String) -> T): T {
        val onion = requireNotNull(peer.onion)
        val client = client(peer.host, peer.pin, null, false, torProxy = tor.proxy())
        try {
            return operation(client, "https://$onion")
        } catch (error: IOException) {
            throw RouteUnavailable(error)
        } finally {
            client.connectionPool.evictAll()
        }
    }

    // The only unpinned request discovers the certificate for visual verification.
    // Regular requests verify the fingerprint and let OkHttp check the hostname.
    @SuppressLint("CustomX509TrustManager")
    private fun client(
        host: String, pin: String?, address: InetAddress?, bluetooth: Boolean, torProxy: Proxy? = null,
        observeCertificate: ((X509Certificate) -> Unit)? = null
    ): OkHttpClient {
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                throw CertificateException("Client certificate authentication is unavailable")
            }
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                val presented = chain.firstOrNull() ?: throw CertificateException("Missing certificate")
                if (pin != null && !MessageDigest.isEqual(pin.toByteArray(), fingerprint(presented).toByteArray())) {
                    throw CertificateException("PC certificate did not match its saved fingerprint")
                }
                presented.checkValidity()
                observeCertificate?.invoke(presented)
            }
        }
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        val builder = OkHttpClient.Builder()
        if (pin == null) builder.hostnameVerifier { _, _ -> true }
        // Tor connects to the onion address; the pinned certificate names the receiver ID.
        if (torProxy != null) builder.hostnameVerifier { hostname, session ->
            onionPattern.matches(hostname) && runCatching {
                (session.peerCertificates.firstOrNull() as? X509Certificate)
                    ?.subjectAlternativeNames?.any { it.firstOrNull() == 2 && it.getOrNull(1) == host } == true
            }.getOrDefault(false)
        }
        if (!bluetooth && address != null) {
            // Android can prefer cellular when the shared Wi-Fi has no internet.
            // The phone's tethering interface may not be exposed as a Network.
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            @Suppress("DEPRECATION")
            val wifi = connectivity?.allNetworks?.firstOrNull { network ->
                connectivity.getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                    connectivity.getLinkProperties(network)?.routes?.any { route ->
                        val subnet = route.destination
                        subnet.prefixLength > 0 && subnet.address is Inet4Address && subnet.contains(address)
                    } == true
            }
            wifi?.let { builder.socketFactory(it.socketFactory) }
        }
        return builder
            .sslSocketFactory(tls.socketFactory, trust)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    if (hostname != host || address == null) throw UnknownHostException(hostname)
                    return listOf(address)
                }
            })
            .proxy(torProxy ?: Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(if (torProxy == null) 2 else 60, TimeUnit.SECONDS)
            .readTimeout(if (torProxy == null) 10 else 30, TimeUnit.SECONDS)
            .writeTimeout(if (torProxy == null) 10 else 60, TimeUnit.SECONDS)
            .callTimeout(if (torProxy != null) 90 else if (bluetooth) 85 else 12, TimeUnit.SECONDS)
            .build()
    }

    @Suppress("DEPRECATION")
    private suspend fun discover(id: String): Endpoint? = withTimeoutOrNull(4000) {
        callbackFlow {
            val nsd = context.getSystemService(NsdManager::class.java)
            val lock = context.getSystemService(WifiManager::class.java)
                ?.createMulticastLock("acc-discovery")
            val resolving = AtomicBoolean()
            val expected = "acc-$id"
            val discovery = object : NsdManager.DiscoveryListener {
                override fun onStartDiscoveryFailed(type: String, code: Int) { close() }
                override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
                override fun onDiscoveryStarted(type: String) = Unit
                override fun onDiscoveryStopped(type: String) = Unit
                override fun onServiceLost(service: NsdServiceInfo) = Unit
                override fun onServiceFound(service: NsdServiceInfo) {
                    if (service.serviceName != expected || !resolving.compareAndSet(false, true)) return
                    try {
                        nsd.resolveService(service, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(service: NsdServiceInfo, code: Int) {
                                resolving.set(false)
                            }
                            override fun onServiceResolved(service: NsdServiceInfo) {
                                val addresses = if (Build.VERSION.SDK_INT >= 34) service.hostAddresses
                                else listOfNotNull(service.host)
                                val ipv4 = addresses.filterIsInstance<Inet4Address>()
                                    .filterNot { it.isLoopbackAddress || it.isAnyLocalAddress || it.isMulticastAddress }
                                    .mapNotNull { it.hostAddress }
                                if (ipv4.isNotEmpty()) trySend(Endpoint(ipv4, service.port))
                            }
                        })
                    } catch (_: IllegalArgumentException) {
                        resolving.set(false)
                    }
                }
            }
            try {
                lock?.acquire()
                nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, discovery)
                awaitClose { runCatching { nsd.stopServiceDiscovery(discovery) } }
            } finally {
                if (lock?.isHeld == true) lock.release()
            }
        }.firstOrNull()
    }

    companion object {
        fun newToken(): String = Base64.encodeToString(
            ByteArray(32).also { SecureRandom().nextBytes(it) },
            Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
        )
    }
}
