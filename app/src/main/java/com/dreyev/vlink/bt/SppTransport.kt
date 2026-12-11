package com.dreyev.vlink.bt

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import com.dreyev.vlink.obd.ObdTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

/**
 * Bluetooth Classic (SPP / RFCOMM) link. This is how most VLink / vLinker adapters
 * talk to Android. Pair the adapter in Android Bluetooth settings first (PIN 1234 or 0000).
 */
@SuppressLint("MissingPermission")
class SppTransport(private val device: BluetoothDevice) : ObdTransport() {
    override val name: String = device.name ?: device.address
    override val kind = "Bluetooth Classic"

    private var socket: BluetoothSocket? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var reader: Job? = null

    /** The socket being connected, so [abort] can cut a slow attempt short. */
    @Volatile private var connecting: BluetoothSocket? = null

    /**
     * Connect with a time limit: Android's connect() to an adapter that is still asleep can block
     * 10-20 s, and while it blocks a freshly powered adapter waits. Closing the socket ends it.
     */
    private fun connectWithin(s: BluetoothSocket, ms: Long): BluetoothSocket {
        connecting = s
        val timer = java.util.Timer(true).apply { schedule(object : java.util.TimerTask() { override fun run() { try { s.close() } catch (_: Exception) {} } }, ms) }
        try { s.connect(); return s } finally { timer.cancel(); connecting = null }
    }

    /** Stop a connection attempt in progress (it fails at once and the next one can start). */
    override fun abort() { try { connecting?.close() } catch (_: Exception) {} }

    override suspend fun open() = withContext(Dispatchers.IO) {
        // Discovery (a scan) slows every connection down a lot.
        @Suppress("DEPRECATION") try { android.bluetooth.BluetoothAdapter.getDefaultAdapter()?.cancelDiscovery() } catch (_: Exception) {}
        val s = try {
            connectWithin(device.createRfcommSocketToServiceRecord(SPP_UUID), CONNECT_MS)
        } catch (e: IOException) {
            // Some clones only answer on channel 1 without an SDP record.
            try {
                @Suppress("DiscouragedPrivateApi")
                val m = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                connectWithin(m.invoke(device, 1) as BluetoothSocket, CONNECT_MS)
            } catch (e2: Exception) {
                throw IOException("Could not connect to $name: ${e.message}", e)
            }
        }
        socket = s
        val input = s.inputStream
        reader = scope.launch {
            val buf = ByteArray(1024)
            try {
                while (isActive) {
                    val n = input.read(buf)
                    if (n < 0) break
                    deliver(buf.copyOf(n))
                }
            } catch (_: IOException) {
            } finally {
                markClosed()
            }
        }
    }

    override suspend fun write(bytes: ByteArray) = withContext(Dispatchers.IO) {
        val out = socket?.outputStream ?: throw IOException("Not connected")
        out.write(bytes)
        out.flush()
    }

    override suspend fun close() {
        withContext(Dispatchers.IO) { try { socket?.close() } catch (_: IOException) {} }
        reader?.cancel()
        scope.cancel()
        markClosed()
    }

    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        /** Per connect() try; an awake adapter answers in 1-3 s. */
        const val CONNECT_MS = 7_000L
    }
}
