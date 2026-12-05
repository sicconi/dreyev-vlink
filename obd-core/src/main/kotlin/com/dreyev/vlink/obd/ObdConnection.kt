package com.dreyev.vlink.obd

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Owns one adapter connection: opens the transport, runs the poller, and reconnects
 * with back-off if the link drops (e.g. ignition off, phone out of range).
 */
class ObdConnection(
    private val scope: CoroutineScope,
    private val store: VehicleStore,
    private val profileFor: (CarIdentity) -> ManufacturerProfile,
    private val log: (String) -> Unit = {},
    /** Every adapter command and reply (very chatty: keep it out of files). */
    private val trace: (String) -> Unit = {},
    /** Use the speed-ups the adapter passes a check for (see [Elm327.tuneUp]). */
    private val fastMode: () -> Boolean = { true },
) {
    private var job: Job? = null
    @Volatile private var current: ObdTransport? = null

    val isRunning get() = job?.isActive == true

    fun start(transportFactory: () -> ObdTransport, simulated: Boolean = false) {
        stop()
        job = scope.launch {
            var attempt = 0
            while (isActive) {
                val transport = transportFactory()
                current = transport
                try {
                    store.clearCarData(
                        LinkInfo(LinkState.CONNECTING, transport.name, transport.kind, simulated = simulated, message = "Connecting…")
                    )
                    transport.open()
                    attempt = 0
                    val elm = Elm327(transport, trace)
                    ObdPoller(elm, store, transport.name, transport.kind, simulated, profileFor, log = log, fastMode = fastMode).run()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("link error: ${e.message}")
                    store.updateLink { it.copy(state = LinkState.ERROR, message = e.message ?: e.javaClass.simpleName) }
                } finally {
                    try { transport.close() } catch (_: Exception) {}
                    current = null
                }
                attempt++
                delay(minOf(30_000L, 2_000L * attempt))
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        store.clearCarData(LinkInfo(LinkState.DISCONNECTED))
    }

    /**
     * Stop and wait until the adapter is really released. A Bluetooth socket blocked in a read
     * ignores cancellation, so it is closed here directly; otherwise the next connection (the
     * signal finder) finds the adapter still busy.
     */
    suspend fun stopAndRelease() {
        val j = job
        job = null
        j?.cancel()
        try { current?.close() } catch (_: Exception) {}
        j?.join()
        store.clearCarData(LinkInfo(LinkState.DISCONNECTED))
    }
}
