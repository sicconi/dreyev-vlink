package com.dreyev.vlink.diag

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.FileProvider
import com.dreyev.vlink.VLinkApp
import com.dreyev.vlink.obd.Elm327
import com.dreyev.vlink.obd.ObdTransport
import com.dreyev.vlink.obd.Prober
import com.dreyev.vlink.obd.SimulatedElm327
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.io.PrintWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A byte that changed while watching, with the action that was tagged at the time. */
data class ByteChange(
    val timeMs: Long, val target: String, val index: Int, val from: Int, val to: Int, val marker: String,
) {
    /** Torque-style letter for the byte (A = first byte after the 62xxxx prefix). */
    val letter: String get() = if (index < 26) ('A' + index).toString() else "" + ('A' + index / 26 - 1) + ('A' + index % 26)
}

data class FinderState(
    val running: Boolean = false,
    val step: String = "",
    val progress: Float = 0f,
    val profileRows: List<Prober.ProbeRow> = emptyList(),
    val found: List<Prober.ProbeRow> = emptyList(),
    val changes: List<ByteChange> = emptyList(),
    val watchCount: Int = 0,
    val file: File? = null,
    /** Where the log was copied for the user, e.g. "Downloads/dreyev-vlink/vlink-watch-….csv". */
    val savedPath: String? = null,
    val error: String? = null,
)

/**
 * Runs the [Prober] on the real adapter: pauses the dashboard's link, opens its own
 * connection, logs every request/reply to a CSV, then hands the adapter back.
 */
class SignalFinder(private val app: VLinkApp) {
    private val _state = MutableStateFlow(FinderState())
    val state: StateFlow<FinderState> = _state

    /** What the driver is doing right now; stamped on every watch row. */
    val marker = MutableStateFlow("baseline (nothing pressed)")

    private var job: Job? = null
    private var out: PrintWriter? = null

    enum class Mode { CHECK_PROFILE, SCAN, WATCH, BELT_HUNT }

    fun start(mode: Mode) {
        if (job?.isActive == true) return
        val factory = transportFactory() ?: run {
            _state.update { it.copy(error = "Pick your VLink adapter in Settings first.") }
            return
        }
        _state.update { it.copy(running = true, error = null, step = "Connecting to the adapter…", progress = 0f, changes = if (mode == Mode.WATCH || mode == Mode.BELT_HUNT) emptyList() else it.changes) }
        // Resolve the profile while the dashboard still knows the car (VIN, EV): pausing clears it.
        val profile = app.currentProfile()
        job = app.scope.launch {
            app.pauseLink()
            var transport = factory()
            try {
                openLog(mode)
                log("# opening ${transport.name}")
                // The dashboard just let go of the adapter; give Bluetooth a few tries.
                var opened = false
                for (attempt in 1..3) {
                    try { transport.open(); opened = true; break } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        log("# open attempt $attempt failed: ${e.message}")
                        try { transport.close() } catch (_: Exception) {}
                        kotlinx.coroutines.delay(1_500)
                        transport = factory()
                    }
                }
                if (!opened) throw IllegalStateException("Couldn't open the adapter. Turn the car on (READY) and try again.")
                val elm = Elm327(transport) { Log.d("VLinkFinder", it) }
                val info = elm.initialize()
                log("# adapter ${info.version}, ${info.protocol}, ${info.voltage ?: "?"} V, mode $mode")
                val prober = Prober(elm, { row -> out?.println(row.csv()) })
                when (mode) {
                    Mode.CHECK_PROFILE -> checkProfile(prober, profile)
                    Mode.SCAN -> scan(prober)
                    Mode.WATCH -> watch(prober)
                    Mode.BELT_HUNT -> beltHunt(prober)
                }
                _state.update { it.copy(step = "Done", progress = 1f) }
            } catch (e: CancellationException) {
                _state.update { it.copy(step = "Stopped") }
            } catch (e: Exception) {
                Log.w("VLinkFinder", "finder failed", e)
                log("# error: ${e.javaClass.simpleName}: ${e.message}")
                _state.update { it.copy(error = e.message ?: e.javaClass.simpleName) }
            } finally {
                out?.flush(); out?.close(); out = null
                val saved = _state.value.file?.let { com.dreyev.vlink.data.Downloads.save(app, it) }
                _state.update { it.copy(savedPath = saved) }
                try { transport.close() } catch (_: Exception) {}
                _state.update { it.copy(running = false) }
                app.resumeLink()
            }
        }
    }

    fun stop() { job?.cancel() }

    private fun transportFactory(): (() -> ObdTransport)? =
        if (app.isSimulated) ({ SimulatedElm327() })
        else app.settings.value.device?.let { app.transportFor(it) }

    private suspend fun checkProfile(p: Prober, profile: com.dreyev.vlink.obd.ManufacturerProfile) {
        log("# profile ${profile.id}")
        val rows = p.checkProfile(profile) { i, n ->
            _state.update { it.copy(step = "Checking ${profile.name}: request ${minOf(i + 1, n)} of $n", progress = if (n == 0) 1f else i.toFloat() / n) }
        }
        _state.update { it.copy(profileRows = rows) }
    }

    private suspend fun scan(p: Prober) {
        val found = p.scan(Prober.EGMP_ECUS, Prober::defaultDids) { step, i, n ->
            _state.update { it.copy(step = step, progress = i.toFloat() / n) }
        }
        _state.update { it.copy(found = found) }
    }

    private suspend fun watch(p: Prober) {
        // A short list keeps each DID read every few seconds, so short actions aren't missed.
        val targets = KNOWN_BODY_TARGETS
        log("# watching ${targets.size} DIDs")
        val last = HashMap<String, IntArray>()
        var n = 0
        p.watch(targets, { marker.value }) { row ->
            n++
            if (row.ok) {
                val now = row.bytes
                val prev = last.put(row.request.let { "${row.header} $it" }, now)
                if (prev != null) {
                    val diffs = (0 until minOf(prev.size, now.size)).filter { prev[it] != now[it] }
                        .map { ByteChange(row.timeMs, "${row.header} ${row.request}", it, prev[it], now[it], row.marker) }
                    if (diffs.isNotEmpty()) _state.update { s -> s.copy(changes = (diffs + s.changes).take(200)) }
                }
            }
            _state.update { it.copy(step = "Watching ${targets.size} DIDs · ${n} reads", watchCount = n) }
        }
    }

    /**
     * Seat belt hunt: the readable default-session DIDs don't carry the belts, so open the
     * extended diagnostic session on the cluster, body, BCM and airbag modules, find every DID
     * that answers there, then watch those (still in session) while the user toggles the belts.
     */
    private suspend fun beltHunt(p: Prober) {
        // The 1 Dec run already searched the extended session (102 IDs answered). Nothing in the 40
        // it watched followed the belts, so this round watches only what is left, in session, so each
        // ID is read every few seconds.
        val targets = BELT_CANDIDATES
        _state.update { it.copy(step = "Opening diagnostic session…", progress = 0f) }
        log("# belt hunt round 2: watching ${targets.size}: " + targets.joinToString(" ") { it.key })
        val last = HashMap<String, IntArray>()
        var n = 0
        p.watchInSession(targets, targets.map { it.header }.distinct(), { marker.value }) { row ->
            if (row.phase != "watch") return@watchInSession
            n++
            if (row.ok) {
                val now = row.bytes
                val prev = last.put("${row.header} ${row.request}", now)
                if (prev != null) {
                    val diffs = (0 until minOf(prev.size, now.size)).filter { prev[it] != now[it] }
                        .map { ByteChange(row.timeMs, "${row.header} ${row.request}", it, prev[it], now[it], row.marker) }
                    if (diffs.isNotEmpty()) _state.update { s -> s.copy(changes = (diffs + s.changes).take(200)) }
                }
            }
            _state.update { it.copy(step = "Step 2 of 2 · watching ${targets.size} IDs · $n reads. Toggle the belts now.", watchCount = n, progress = 1f) }
        }
    }

    private fun openLog(mode: Mode) {
        val dir = File(app.getExternalFilesDir(null) ?: app.filesDir, "signal-finder").apply { mkdirs() }
        val kind = when (mode) { Mode.CHECK_PROFILE -> "check"; Mode.SCAN -> "scan"; Mode.WATCH -> "watch"; Mode.BELT_HUNT -> "belts" }
        val f = File(dir, "vlink-$kind-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".csv")
        out = PrintWriter(f.bufferedWriter()).also { it.println(Prober.ProbeRow.CSV_HEADER) }
        _state.update { it.copy(file = f, savedPath = null) }
    }

    /** All finder logs from this app, newest first (so several runs can be sent together). */
    fun allLogs(): List<File> =
        File(app.getExternalFilesDir(null) ?: app.filesDir, "signal-finder").listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()

    private fun log(line: String) { out?.println(line) }

    /** Share the latest finder CSV (and optionally the latest trip CSV) with any app. */
    fun share(context: Context, files: List<File>) {
        val uris = files.filter { it.exists() }.map { FileProvider.getUriForFile(context, context.packageName + ".files", it) }
        if (uris.isEmpty()) return
        val send = Intent(if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
            type = "text/*"
            if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris[0]) else putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            putExtra(Intent.EXTRA_SUBJECT, "dreyev VLink log")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, "Share log").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun latestTrip(): File? =
        File(app.getExternalFilesDir(null) ?: app.filesDir, "trips").listFiles()?.maxByOrNull { it.lastModified() }

    companion object {
        /**
         * Body and chassis DIDs that answer on Roberto's 2022 Ioniq 5 (scan of 2026-11-28): the
         * body control module (770), the brake module (7D1) and 7C4. Turn signals (770 BC07) and
         * brake pressure (7D1 0104) were found this way; seat belts are still being looked for.
         */
        // 2026-11-30 belt watch on the Ioniq 5: nothing in 770, 7D1 or 7C4 followed the belts, so this
        // round covers the modules not watched yet: 7A0 (integrated body unit, already the source of
        // brake pedal and TPMS) and 7C6 (instrument cluster, which shows the belt warning), plus 770.
        val KNOWN_BODY_TARGETS = (
            ((0x01..0x10).map { "B0%02X".format(it) } + (0x01..0x0F).filter { it != 0x0A }.map { "C0%02X".format(it) }).map { "7A0" to "22$it" } +
                listOf("B001", "B002", "B003").map { "7C6" to "22$it" } +
                listOf("010B", "010C", "010D", "010E", "010F", "BC01", "BC03", "BC04", "BC05", "BC06", "BC07", "BC08", "BC09", "BC10").map { "770" to "22$it" }
            ).map { (h, r) -> Prober.Target(h, r) }

        /** Actions offered as markers on the watch screen. */
        /** Belt candidates left after the 1 Dec extended-session search (body 770, BCM 7A0, cluster 7C6). */
        val BELT_CANDIDATES: List<Prober.Target> =
            (listOf("010B", "010C", "010D", "010E", "010F", "0111", "0112", "0113", "0114", "0115", "0201", "BC01", "BC03", "BC04", "BC05", "BC06", "BC08", "BC09", "BC10")
                .map { Prober.Target("770", "22$it") } +
                listOf("C015", "C016", "C017", "C018", "B001", "B003", "B00C", "B00D", "B00E", "B00F", "B010").map { Prober.Target("7A0", "22$it") } +
                listOf("B001", "B002", "B003").map { Prober.Target("7C6", "22$it") })

        val MARKERS = listOf(
            "baseline (nothing pressed)",
            "left signal on", "right signal on", "hazards on",
            "driver belt buckled", "driver belt unbuckled",
            "passenger belt buckled", "passenger belt unbuckled",
            "brake light press", "brake firm press", "brake released",
            "steering full left", "steering full right",
        )
    }
}
