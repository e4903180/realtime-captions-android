package tw.captions.core

import kotlin.math.ceil
import kotlin.math.roundToLong

/*
 * 延遲紀錄 (ADR-046): how far behind the speech each caption update was, kept on the phone so a
 * slow moment in real use can be explained afterwards (microphone, phone, network or the service).
 * Only records and summarises: nothing here changes which engine runs. No caption text is kept.
 */

/**
 * Where one caption update stood, as the engine saw it. Seconds count audio from the start of
 * listening (16 kHz samples / 16 000), not the wall clock.
 */
data class CaptionTiming(
    /** Audio the engine had been given so far: sent to the cloud, or fed to the on-phone model. */
    val sentSec: Double,
    /** End of the audio this text covers, when the engine says (Azure does); null otherwise. */
    val resultEndSec: Double? = null,
    /** Audio the microphone had captured that was still waiting to be sent or decoded. */
    val backlogSec: Double = 0.0,
) {
    /** Time from the audio being sent until its text came back (network and service, or the model). */
    val engineLagSec: Double? get() = resultEndSec?.let { (sentSec - it).coerceAtLeast(0.0) }

    /** How far behind the speech this caption was: waiting on the phone plus waiting on the engine. */
    val lagSec: Double get() = backlogSec.coerceAtLeast(0.0) + (engineLagSec ?: 0.0)
}

/** One caption update in a latency log. */
data class LatencySample(
    /** Wall clock when the caption arrived, milliseconds since 1970 (UTC). */
    val atMs: Long,
    /** Seconds since listening started. */
    val elapsedSec: Double,
    /** True for a finished line, false for text still in progress. */
    val final: Boolean,
    /** The first text of a new line: the delay people notice as "slow to show up". */
    val first: Boolean,
    val sentSec: Double,
    val resultEndSec: Double?,
    val backlogSec: Double,
    val lagSec: Double,
    /** Length of the text (the text itself is not kept). */
    val chars: Int,
    /** wifi, cellular, ethernet, none or other. */
    val network: String,
)

/** Summary of one listening session (or several), as shown on the phone and in the report. */
data class LatencySummary(
    val updates: Int,
    val lines: Int,
    /** Median and 90th percentile delay of the first text of each line, seconds. */
    val firstMedianSec: Double?,
    val firstP90Sec: Double?,
    /** Median delay over every update, seconds. */
    val medianSec: Double?,
    val maxSec: Double?,
    /** Wall clock of [maxSec]. */
    val maxAtMs: Long?,
    /** Updates at or above [SLOW_SEC]. */
    val slowUpdates: Int,
    /** Separate stretches where captions were [SLOW_SEC] or more behind. */
    val slowStretches: Int,
    /** Largest part of the worst delay that was waiting on the phone (microphone / processing). */
    val maxBacklogSec: Double?,
) {
    companion object {
        /** A delay people clearly notice. */
        const val SLOW_SEC = 3.0
    }
}

/** One saved listening session: what it ran on, and its samples. */
data class LatencySession(
    /** Key/value lines at the top of the file: engine, device, app, network at start, settings. */
    val info: Map<String, String>,
    val samples: List<LatencySample>,
) {
    val engine: String get() = info["engine"] ?: ""
    val startedAtMs: Long get() = info["started_ms"]?.toLongOrNull() ?: samples.firstOrNull()?.atMs ?: 0L
    val durationSec: Double get() = samples.lastOrNull()?.elapsedSec ?: 0.0
    fun summary(): LatencySummary = Latency.summarize(samples)
}

/**
 * Records caption timings for one listening session and writes them as CSV lines (the platform
 * appends them to a file). The file format is read back by [Latency.parse] and by
 * tools/latency_report.py.
 */
class LatencyRecorder(
    private val startedAtMs: Long,
    info: Map<String, String>,
) {
    private var lineOpen = false

    /** The top of the file: "# key=value" lines, then the column names. */
    val header: String = buildString {
        append("# ").append(Latency.MAGIC).append('\n')
        (mapOf("started_ms" to startedAtMs.toString()) + info).forEach { (k, v) ->
            append("# ").append(k.clean()).append('=').append(v.clean()).append('\n')
        }
        append(Latency.COLUMNS).append('\n')
    }

    /** The sample for a caption update, or null for other events or engines that give no timing. */
    fun record(event: TranscriptEvent, nowMs: Long, network: String): LatencySample? {
        val (final, text, timing) = when (event) {
            is TranscriptEvent.Partial -> Triple(false, event.text, event.timing)
            is TranscriptEvent.Final -> Triple(true, event.text, event.timing)
            else -> return null
        }
        if (text.isBlank()) return null
        val first = !lineOpen
        lineOpen = !final
        if (timing == null) return null
        return LatencySample(
            atMs = nowMs,
            elapsedSec = (nowMs - startedAtMs) / 1000.0,
            final = final,
            first = first,
            sentSec = timing.sentSec,
            resultEndSec = timing.resultEndSec,
            backlogSec = timing.backlogSec,
            lagSec = timing.lagSec,
            chars = text.length,
            network = network,
        )
    }

    /** Captions were cleared or listening restarted: the next text starts a new line. */
    fun startNewLine() {
        lineOpen = false
    }

    private fun String.clean() = replace('\n', ' ').replace('\r', ' ')
}

object Latency {
    const val MAGIC = "captions-latency v1"
    const val COLUMNS = "at_ms,elapsed_s,kind,first,sent_s,result_end_s,backlog_s,lag_s,chars,network"

    fun csvLine(s: LatencySample): String = listOf(
        s.atMs.toString(),
        fmt(s.elapsedSec),
        if (s.final) "F" else "P",
        if (s.first) "1" else "0",
        fmt(s.sentSec),
        s.resultEndSec?.let { fmt(it) } ?: "",
        fmt(s.backlogSec),
        fmt(s.lagSec),
        s.chars.toString(),
        s.network,
    ).joinToString(",")

    /** Milliseconds are enough, and keep files small. */
    private fun fmt(x: Double): String {
        val ms = (x * 1000).roundToLong()
        val sign = if (ms < 0) "-" else ""
        val a = kotlin.math.abs(ms)
        return "$sign${a / 1000}.${(a % 1000).toString().padStart(3, '0')}"
    }

    /** Reads one file's text (one session) back; lines it does not understand are skipped. */
    fun parse(text: String): LatencySession {
        val info = LinkedHashMap<String, String>()
        val samples = ArrayList<LatencySample>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line == COLUMNS) continue
            if (line.startsWith("#")) {
                val kv = line.removePrefix("#").trim()
                val eq = kv.indexOf('=')
                if (eq > 0) info[kv.substring(0, eq)] = kv.substring(eq + 1)
                continue
            }
            val f = line.split(',')
            if (f.size < 10) continue
            samples += LatencySample(
                atMs = f[0].toLongOrNull() ?: continue,
                elapsedSec = f[1].toDoubleOrNull() ?: continue,
                final = f[2] == "F",
                first = f[3] == "1",
                sentSec = f[4].toDoubleOrNull() ?: 0.0,
                resultEndSec = f[5].toDoubleOrNull(),
                backlogSec = f[6].toDoubleOrNull() ?: 0.0,
                lagSec = f[7].toDoubleOrNull() ?: continue,
                chars = f[8].toIntOrNull() ?: 0,
                network = f[9],
            )
        }
        return LatencySession(info, samples)
    }

    /**
     * Whether a sample counts as "how late the text showed up". A finished line that followed text
     * in progress does not: its delay is mostly the engine waiting for the speaker to stop (Azure
     * also joins phrases into one line), not the network or the phone. Its row is still in the file.
     */
    fun counts(s: LatencySample): Boolean = !s.final || s.first

    fun summarize(samples: List<LatencySample>): LatencySummary {
        val live = samples.filter(::counts)
        val firsts = live.filter { it.first }.map { it.lagSec }.sorted()
        val all = live.map { it.lagSec }.sorted()
        val worst = live.maxByOrNull { it.lagSec }
        var stretches = 0
        var inSlow = false
        for (s in live) {
            val slow = s.lagSec >= LatencySummary.SLOW_SEC
            if (slow && !inSlow) stretches++
            inSlow = slow
        }
        return LatencySummary(
            updates = samples.size,
            lines = samples.count { it.final },
            firstMedianSec = percentile(firsts, 0.5),
            firstP90Sec = percentile(firsts, 0.9),
            medianSec = percentile(all, 0.5),
            maxSec = worst?.lagSec,
            maxAtMs = worst?.atMs,
            slowUpdates = live.count { it.lagSec >= LatencySummary.SLOW_SEC },
            slowStretches = stretches,
            maxBacklogSec = worst?.backlogSec,
        )
    }

    /** Nearest-rank percentile of sorted values. */
    fun percentile(sorted: List<Double>, p: Double): Double? {
        if (sorted.isEmpty()) return null
        val rank = ceil(p * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }

    /**
     * One line saying where the delay came from, for the phone's summary: "等網路／雲端" when the
     * worst delay was mostly after the audio left the phone, "手機來不及處理" when the audio was
     * still waiting on the phone, or null when nothing was slow.
     */
    fun cause(session: LatencySession): String? {
        val slow = session.samples.filter { counts(it) && it.lagSec >= LatencySummary.SLOW_SEC }
        if (slow.isEmpty()) return null
        val backlog = slow.sumOf { it.backlogSec }
        val total = slow.sumOf { it.lagSec }
        return if (backlog >= total / 2) "主要卡在手機（聲音還沒送出或還沒處理完）" else "主要卡在聲音送出手機之後（網路或雲端服務）"
    }
}
