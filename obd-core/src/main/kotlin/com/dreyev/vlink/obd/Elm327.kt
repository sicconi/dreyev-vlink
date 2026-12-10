package com.dreyev.vlink.obd

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

/** Result of one OBD request. */
sealed interface ObdResult {
    /** Data bytes after the response prefix (e.g. for 010D → the single speed byte). */
    data class Data(val bytes: IntArray) : ObdResult
    data class NoData(val reason: String) : ObdResult
    data class Failure(val reason: String) : ObdResult
}

/** Raw adapter text for one request plus the parsed result. */
data class RawReply(val raw: String, val result: ObdResult)

data class ElmInfo(val version: String, val protocol: String, val voltage: Double?)

/**
 * Talks to an ELM327-compatible chip (VLink uses one). Handles initialization,
 * the '>' prompt, headers, multi-line CAN replies and error strings.
 */
class Elm327(
    private val transport: ObdTransport,
    private val log: (String) -> Unit = {},
) {
    private val mutex = Mutex()
    private var header: String? = null
    /** Request header currently set on the adapter (null = functional 7DF). */
    val currentHeader: String? get() = header
    private var isCan = true
    var protocol: String = "?"
        private set

    // ---- speed-ups, switched on only after [tuneUp] checks them on this adapter and car ----
    /** Skip ATCRA on header changes: the adapter's automatic receive filter already matches. */
    private var skipCra = false
    private var craMisses = 0
    /**
     * Reply-count shortcut, learned per request: after a few normal replies, try appending the
     * expected count ("…1", or the number of CAN frames) so the adapter answers as soon as the
     * reply is complete instead of waiting out its timeout. Kept only if the reply is identical
     * and at least 15% faster; dropped for good the first time it misses.
     */
    private var countSuffix = false
    private class Learn {
        var plainMs = 0.0; var plainN = 0; var len = -1; var frames = 1
        var candidates: ArrayDeque<Int>? = null
        var trialMs = 0.0; var trialN = 0
        var chosen: Int? = null; var done = false
    }
    private val learn = HashMap<String, Learn>()
    /** Learned shortcuts, for the log: request → suffix. */
    fun shortcuts(): Map<String, Int> = learn.filterValues { it.chosen != null }.mapValues { it.value.chosen!! }

    /** Send a raw command and return the text before the '>' prompt. */
    suspend fun command(cmd: String, timeoutMs: Long = 2_000): String = mutex.withLock {
        rawCommand(cmd, timeoutMs)
    }

    private suspend fun rawCommand(cmd: String, timeoutMs: Long): String {
        transport.drain()
        transport.write((cmd + "\r").toByteArray(Charsets.US_ASCII))
        val sb = StringBuilder()
        try {
            withTimeout(timeoutMs) {
                while (true) {
                    val chunk = transport.read()
                    sb.append(String(chunk, Charsets.ISO_8859_1))
                    if (sb.indexOf(">") >= 0) break
                }
            }
        } catch (e: TimeoutCancellationException) {
            log("timeout on $cmd: '${sb.toString().trim()}'")
            if (sb.isEmpty()) throw ElmTimeoutException(cmd)
        }
        val text = sb.toString().substringBefore('>').replace("\u0000", "")
        log("$cmd → ${text.trim().replace('\r', '|')}")
        return text
    }

    /** Standard ELM327 setup. Works with VLink, vLinker and most clones. */
    suspend fun initialize(): ElmInfo = mutex.withLock {
        // ATZ resets the chip; some clones take ~1 s and print the banner twice.
        val banner = try { rawCommand("ATZ", 4_000) } catch (_: ElmTimeoutException) { "" }
        delay(300)
        for (c in listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATCAF1", "ATAT1", "ATST96", "ATSP0")) {
            rawCommand(c, 2_000)
        }
        val version = rawCommand("ATI", 2_000).lines().map { it.trim() }
            .lastOrNull { it.startsWith("ELM", true) || it.contains("v", true) }
            ?: banner.lines().map { it.trim() }.lastOrNull { it.startsWith("ELM", true) } ?: "ELM327"
        // First PID request triggers the automatic protocol search (can take several seconds).
        rawCommand("0100", 12_000)
        val dpn = rawCommand("ATDPN", 2_000).trim().removePrefix("A")
        protocol = protocolName(dpn)
        isCan = dpn.firstOrNull()?.let { it in '6'..'9' || it in 'A'..'C' } ?: true
        val volts = parseVoltage(rawCommand("ATRV", 2_000))
        header = null
        ElmInfo(version, protocol, volts)
    }

    suspend fun voltage(): Double? = parseVoltage(command("ATRV"))

    /** Ask which protocol the adapter settled on (after the car woke up and the search succeeded). */
    suspend fun refreshProtocol(): String = mutex.withLock {
        val dpn = rawCommand("ATDPN", 2_000).trim().removePrefix("A")
        protocol = protocolName(dpn)
        isCan = dpn.firstOrNull()?.let { it in '6'..'9' || it in 'A'..'C' } ?: true
        header = null
        protocol
    }

    /**
     * Find out which speed-ups this adapter (and car) handle, and switch on only those:
     *  1. aggressive adaptive timing (ATAT2);
     *  2. the reply-count shortcut ("01001");
     *  3. header changes without ATCRA (CAN only; checked against [probeHeader]/[probeRequest]).
     * Each is verified by comparing replies with the plain way. Returns a one-line summary
     * with the measured time per request before and after.
     */
    suspend fun tuneUp(probeHeader: String?, probeRequest: String?): String {
        val base = timePerRequest("0100", null)
        val baseProbe = probeHeader?.let { h -> probeRequest?.let { query(it, h, timeoutMs = 2_000) } }
        val probeMs = if (baseProbe is ObdResult.Data) timePerRequest(probeRequest!!, probeHeader) else null
        val on = mutableListOf<String>()
        val version = try { command("ATI").trim().lines().lastOrNull()?.trim() } catch (_: Exception) { null }

        // 1. Quick timing: keep only if every reply still arrives and the probe gets faster.
        if (mutex.withLock { rawCommand("ATAT2", 1_000) }.contains("OK", true)) {
            val okStd = (1..3).all { query("0100") is ObdResult.Data }
            val fastProbe = if (probeMs != null) timePerRequest(probeRequest!!, probeHeader) else null
            val keep = okStd && (probeMs == null || (fastProbe != null && fastProbe < probeMs * 0.95))
            if (keep) on += "quick timing" else mutex.withLock { rawCommand("ATAT1", 1_000) }
        }

        // 2. Reply-count shortcut: allowed if the adapter understands it at all; each request
        //    then learns on its own whether it helps (see [Learn]).
        val plain = query("0100")
        if (plain is ObdResult.Data) {
            val short = mutex.withLock {
                if (header != null) { rawCommand("ATSH" + if (isCan) "7DF" else "686AF1", 1_000); if (isCan && !skipCra) rawCommand("ATCRA", 1_000); header = null }
                parse(rawCommand("01001", 1_500), "4100")
            }
            if (short is ObdResult.Data && short.bytes.contentEquals(plain.bytes)) { countSuffix = true; on += "reply-count shortcut (learned per request)" }
        }

        // 3. Header changes without ATCRA (CAN only).
        if (isCan && probeHeader != null && probeRequest != null && baseProbe is ObdResult.Data) {
            val noFilter = mutex.withLock {
                rawCommand("ATCRA", 1_000)
                rawCommand("ATSH$probeHeader", 1_000)
                header = probeHeader
                parse(rawCommand(probeRequest, 2_000), defaultPrefix(probeRequest))
            }
            if (noFilter is ObdResult.Data && noFilter.bytes.size == baseProbe.bytes.size) { skipCra = true; on += "fewer header commands" }
            else mutex.withLock { header = "?" } // force a full header + filter set next time
        }
        val after = timePerRequest("0100", null)
        val ms = { v: Double? -> v?.let { "${it.toInt()} ms" } ?: "?" }
        val summary = (if (on.isEmpty()) "Standard mode (no speed-ups passed the check)" else "Fast mode: " + on.joinToString(", ")) +
            " · ${ms(base)} → ${ms(after)} per request" + (probeMs?.let { " · module reply ${it.toInt()} ms" } ?: "") +
            (version?.let { " · $it" } ?: "")
        log(summary)
        return summary
    }

    private fun learnFrom(l: Learn, suffix: Int?, result: ObdResult, raw: String, took: Double) {
        val len = (result as? ObdResult.Data)?.bytes?.size
        if (l.done) {
            if (suffix != null && len != l.len) { l.chosen = null; log("shortcut dropped after a miss") }
            return
        }
        if (suffix == null) {
            if (len == null) return
            if (l.len < 0) l.len = len
            l.plainMs += took; l.plainN++
            l.frames = maxOf(1, frameCount(raw))
            if (l.plainN == 3) l.candidates = ArrayDeque(listOf(1, l.frames).distinct().filter { it in 1..15 })
            return
        }
        val cands = l.candidates ?: return
        val plainAvg = l.plainMs / l.plainN
        if (len != l.len || took > plainAvg * 2) {
            cands.removeFirst(); l.trialMs = 0.0; l.trialN = 0
        } else {
            l.trialMs += took; l.trialN++
            if (l.trialN == 3) {
                if (l.trialMs / 3 < plainAvg * 0.85) { l.chosen = suffix; l.done = true; return }
                cands.removeFirst(); l.trialMs = 0.0; l.trialN = 0
            }
        }
        if (cands.isEmpty()) l.done = true
    }

    /** Average round trip of [request] over a few tries, or null if it doesn't answer. */
    private suspend fun timePerRequest(request: String, hdr: String?): Double? {
        query(request, hdr) // header change / warm-up
        val t0 = System.nanoTime()
        var ok = 0
        repeat(5) { if (query(request, hdr) is ObdResult.Data) ok++ }
        return if (ok == 0) null else (System.nanoTime() - t0) / 1e6 / 5
    }

    /**
     * Send an OBD request such as "010D" or "221234".
     * [header] selects the target ECU for manufacturer PIDs (e.g. "7B0"); null = broadcast.
     * [prefix] overrides the expected response prefix (default: mode+0x40 followed by the PID bytes).
     */
    suspend fun query(
        request: String,
        header: String? = null,
        prefix: String? = null,
        timeoutMs: Long = 1_500,
    ): ObdResult = queryRaw(request, header, prefix, timeoutMs).result

    /** Like [query], but also returns the adapter's raw text (for the signal finder log). */
    suspend fun queryRaw(
        request: String,
        header: String? = null,
        prefix: String? = null,
        timeoutMs: Long = 1_500,
    ): RawReply = mutex.withLock {
        try {
            if (header != this.header) {
                val target = header ?: if (isCan) "7DF" else "686AF1"
                rawCommand("ATSH$target", 1_000)
                if (isCan && !skipCra) rawCommand(if (header == null) "ATCRA" else "ATCRA${responseHeaderFor(header)}", 1_000)
                this.header = header
            }
            val req = request.replace(" ", "")
            val l = if (countSuffix) learn.getOrPut("$header|$req") { Learn() } else null
            val suffix: Int? = when {
                l == null -> null
                l.done -> l.chosen
                l.plainN < 3 -> null
                else -> l.candidates?.firstOrNull()
            }
            val t0 = System.nanoTime()
            val raw = rawCommand(if (suffix != null) req + suffix.toString(16).uppercase() else req, timeoutMs)
            val took = (System.nanoTime() - t0) / 1e6
            val result = parse(raw, prefix ?: defaultPrefix(request))
            if (l != null) learnFrom(l, suffix, result, raw, took)
            if (skipCra && header != null) {
                if (result is ObdResult.NoData && result.reason.startsWith("unexpected")) {
                    // Someone else's frames got through without the filter: go back to ATCRA.
                    if (++craMisses >= 3) { skipCra = false; this.header = "?"; log("speed-up off: receive filter needed") }
                } else if (result is ObdResult.Data) craMisses = 0
            }
            RawReply(raw.trim().replace("\r", "|").replace("\n", "|"), result)
        } catch (e: ElmTimeoutException) {
            RawReply("", ObdResult.Failure("timeout"))
        }
    }

    companion object {
        private val ERRORS = listOf(
            "NO DATA", "UNABLE TO CONNECT", "CAN ERROR", "BUS ERROR", "BUS BUSY",
            "DATA ERROR", "STOPPED", "ERROR", "?", "FB ERROR", "BUFFER FULL", "LV RESET",
        )

        /** 11-bit CAN: ECU at 7E0 answers on 7E8, 7B0 → 7B8, etc. 29-bit left unfiltered. */
        fun responseHeaderFor(h: String): String =
            if (h.length == 3) (h.toInt(16) + 8).toString(16).uppercase() else ""

        fun defaultPrefix(request: String): String {
            val r = request.replace(" ", "").uppercase()
            val mode = r.substring(0, 2).toInt(16) + 0x40
            return String.format("%02X", mode) + r.substring(2)
        }

        fun parseVoltage(text: String): Double? =
            Regex("""(\d+(\.\d+)?)\s*V""", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)?.toDoubleOrNull()

        fun protocolName(dpn: String): String = when (dpn.trim().uppercase()) {
            "1" -> "SAE J1850 PWM"
            "2" -> "SAE J1850 VPW"
            "3" -> "ISO 9141-2"
            "4" -> "ISO 14230-4 KWP (5 baud)"
            "5" -> "ISO 14230-4 KWP (fast)"
            "6" -> "ISO 15765-4 CAN 11/500"
            "7" -> "ISO 15765-4 CAN 29/500"
            "8" -> "ISO 15765-4 CAN 11/250"
            "9" -> "ISO 15765-4 CAN 29/250"
            "A" -> "SAE J1939 CAN"
            else -> "Auto ($dpn)"
        }

        /**
         * Parse an ELM reply with headers off. Handles:
         *  - single frames:          "410D3C"
         *  - several ECUs answering: "410D3C\r410D3D" (first match wins)
         *  - ISO-TP multi-frame:     "014\r0:490201314847\r1:434D3832363333\r2:..."
         *  - legacy multi-line:      "490201000000 31\r49020231484743..." (mode 09 on K-line)
         */
        fun parse(raw: String, prefix: String): ObdResult {
            val lines = raw.split('\r', '\n').map { it.trim().replace(" ", "") }
                .filter { it.isNotEmpty() && !it.startsWith("SEARCHING", true) && !it.startsWith("BUSINIT", true) }
            if (lines.isEmpty()) return ObdResult.NoData("empty")
            lines.firstOrNull { l -> ERRORS.any { l.equals(it.replace(" ", ""), true) } }?.let {
                return if (it.equals("NODATA", true)) ObdResult.NoData("NO DATA") else ObdResult.Failure(it)
            }
            val pfx = prefix.uppercase()
            val isMulti = lines.any { Regex("^[0-9A-F]:").containsMatchIn(it) }
            val frames: List<String> = if (isMulti) {
                listOf(lines.filter { Regex("^[0-9A-F]:").containsMatchIn(it) }.joinToString("") { it.substring(2) })
            } else lines
            val hexOnly = frames.filter { it.matches(Regex("^[0-9A-Fa-f]+$")) && it.length % 2 == 0 }
            // Legacy multi-line mode 09: every line repeats the prefix plus a sequence byte.
            if (!isMulti && pfx.startsWith("49") && hexOnly.count { it.uppercase().startsWith(pfx) } > 1) {
                val data = hexOnly.filter { it.uppercase().startsWith(pfx) }
                    .flatMap { hexToInts(it.substring(pfx.length + 2)) }
                return ObdResult.Data(data.toIntArray())
            }
            for (f in hexOnly) {
                val idx = f.uppercase().indexOf(pfx)
                if (idx >= 0 && idx % 2 == 0) {
                    return ObdResult.Data(hexToInts(f.substring(idx + pfx.length)).toIntArray())
                }
            }
            return ObdResult.NoData("unexpected reply: ${lines.joinToString("|")}")
        }

        /**
         * Every ECU's single-frame answer to [prefix] (e.g. all "4100…" lines when several ECUs
         * reply to a broadcast). Multi-frame replies fall back to [parse].
         */
        fun parseEach(raw: String, prefix: String): List<IntArray> {
            val pfx = prefix.uppercase()
            val lines = raw.split('\r', '\n', '|').map { it.trim().replace(" ", "").uppercase() }
            if (lines.any { Regex("^[0-9A-F]:").containsMatchIn(it) }) return listOfNotNull((parse(raw.replace('|', '\r'), prefix) as? ObdResult.Data)?.bytes)
            return lines.filter { it.matches(Regex("^[0-9A-F]+$")) && it.length % 2 == 0 && it.startsWith(pfx) }
                .map { hexToInts(it.substring(pfx.length)).toIntArray() }
        }

        /** CAN frames in a reply: 1 for a single frame, else the number of "n:" segments. */
        fun frameCount(raw: String): Int {
            val lines = raw.split('\r', '\n').map { it.trim().replace(" ", "") }.filter { it.isNotEmpty() && !it.startsWith("SEARCHING", true) }
            val segs = lines.count { Regex("^[0-9A-F]:").containsMatchIn(it) }
            return if (segs > 0) segs else lines.size
        }

        fun hexToInts(s: String): List<Int> = s.chunked(2).filter { it.length == 2 }.mapNotNull { it.toIntOrNull(16) }
    }
}

class ElmTimeoutException(cmd: String) : Exception("No reply from adapter to $cmd")
