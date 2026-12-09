package io.github.automaticcopycamera

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class BluetoothRelay private constructor(
    private val radio: BluetoothSocket,
    private val listener: ServerSocket
) : Closeable {
    val port: Int get() = listener.localPort
    @Volatile private var local: Socket? = null
    @Volatile private var closed = false

    private fun start() {
        thread(name = "acc-rfcomm-relay", isDaemon = true) {
            try {
                while (!closed) {
                    val socket = listener.accept().also { local = it }
                    if (closed) {
                        socket.close()
                        break
                    }
                    // The HTTPS client reuses this connection for pairing status and pair.
                    thread(name = "acc-rfcomm-upstream", isDaemon = true) {
                        try {
                            socket.getInputStream().copyTo(radio.outputStream)
                        } catch (_: IOException) {
                        } finally {
                            close()
                        }
                    }
                    radio.inputStream.copyTo(socket.getOutputStream())
                    break
                }
            } catch (_: IOException) {
            } finally {
                close()
            }
        }
    }

    override fun close() {
        closed = true
        runCatching { listener.close() }
        runCatching { local?.close() }
        runCatching { radio.close() }
    }

    companion object {
        private val profile = UUID.fromString("cb549066-fd11-493c-958a-e005f5f962b7")

        @SuppressLint("MissingPermission")
        fun bonded(context: Context): List<BluetoothDevice> {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            return adapter?.takeIf { it.isEnabled }?.bondedDevices.orEmpty()
                .sortedBy { it.name ?: it.address }
        }

        @SuppressLint("MissingPermission")
        fun device(context: Context, address: String): BluetoothDevice? {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            return adapter?.takeIf { it.isEnabled }?.getRemoteDevice(address)
        }

        @SuppressLint("MissingPermission")
        fun connect(context: Context, address: String): BluetoothRelay {
            val device = device(context, address) ?: throw IOException("Bluetooth is unavailable")
            if (device.bondState != BluetoothDevice.BOND_BONDED) {
                throw IOException("Bluetooth devices must be paired in system settings")
            }
            val radio = device.createRfcommSocketToServiceRecord(profile)
            val scheduler = Executors.newSingleThreadScheduledExecutor()
            val deadline = scheduler.schedule({ runCatching { radio.close() } }, 20, TimeUnit.SECONDS)
            try {
                try {
                    radio.connect()
                } catch (_: IOException) {
                    throw ReceiverError("Bluetooth could not connect. Turn it on on the PC and keep the companion open.")
                }
                deadline.cancel(false)
                val localhost = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
                return BluetoothRelay(radio, ServerSocket(0, 1, localhost)).also { it.start() }
            } catch (error: Exception) {
                runCatching { radio.close() }
                throw error
            } finally {
                scheduler.shutdownNow()
            }
        }
    }
}
