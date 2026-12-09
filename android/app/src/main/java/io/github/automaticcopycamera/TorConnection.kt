package io.github.automaticcopycamera

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.torproject.jni.TorService
import java.net.InetSocketAddress
import java.net.Proxy

class TorConnection(private val context: Context) : ServiceConnection {
    @Volatile private var service: TorService? = null
    private var bound = false
    private val supported by lazy {
        try {
            System.loadLibrary("tor")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    fun start(): Boolean {
        if (!supported) return false
        if (!bound) {
            bound = context.bindService(Intent(context, TorService::class.java), this, Context.BIND_AUTO_CREATE)
        }
        return bound
    }

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        service = (binder as TorService.LocalBinder).service
    }

    override fun onServiceDisconnected(name: ComponentName) {
        service = null
    }

    fun close() {
        if (bound) context.unbindService(this)
        bound = false
        service = null
    }

    suspend fun proxy(): Proxy {
        if (!withContext(Dispatchers.Main.immediate) { start() }) {
            throw ReceiverError("The embedded Tor client is unavailable on this device.")
        }
        return withTimeoutOrNull(75_000) {
            while (true) {
                val tor = service
                val port = tor?.socksPort ?: -1
                if (tor != null && port in 1..65535 &&
                    tor.getInfo("status/bootstrap-phase")?.contains("PROGRESS=100 ") == true) {
                    return@withTimeoutOrNull Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))
                }
                delay(500)
            }
            @Suppress("UNREACHABLE_CODE")
            null
        } ?: throw RouteUnavailable()
    }
}
