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
    private val kick = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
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
                    val t0 = System.currentTimeMillis()
                    opening = true
                    try { transport.open() } catch (e: CancellationException) { throw e } catch (e: Exception) {
                        throw Exception("${e.message} (after %.1f s, attempt ${attempt + 1})".format((System.currentTimeMillis() - t0) / 1000.0), e)
                    } finally { opening = false }
                    log("adapter link open after %.1f s (attempt ${attempt + 1})".format((System.currentTimeMillis() - t0) / 1000.0))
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
                // Retry quickly: at the start of a trip the adapter powers up with the car, and a
                // long back-off left the app "disconnected" for a minute after it was ready.
                // Bluetooth coming on or the adapter connecting cuts the wait short ([retryNow]).
                // After ~25 min of failures the car is surely parked: try once a minute so the phone isn't kept
                // busy all night (Dec 2026 log: 1,245 tries overnight, then Android ended the app).
                val wait = when { attempt <= FAST_TRIES -> RETRY_MS; attempt <= IDLE_AFTER_TRIES -> SLOW_RETRY_MS; else -> IDLE_RETRY_MS }
                kotlinx.coroutines.withTimeoutOrNull(wait) { kick.receive() }
            }
        }
    }

    @Volatile private var opening = false

    /**
     * Try again now (app opened, Bluetooth on, the user asked): skip the wait before the next
     * attempt, and cut short an attempt that is still waiting on an adapter that was asleep when
     * it began (Dec 2026: half the trips the link waited minutes until a manual connect).
     */
    fun retryNow() {
        kick.trySend(Unit)
        if (opening) { log("retry now: restarting the connection attempt"); current?.abort() }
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

    companion object {
        var RETRY_MS = 3_000L
        var SLOW_RETRY_MS = 10_000L
        /** About 3 minutes of quick retries (each try also waits for Bluetooth to give up). */
        var FAST_TRIES = 20
        /** Then 10 s waits up to this many tries (~25 min in all), then [IDLE_RETRY_MS]. */
        var IDLE_AFTER_TRIES = 80
        var IDLE_RETRY_MS = 60_000L
    }
}
