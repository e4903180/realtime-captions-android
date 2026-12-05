package tw.captions.app.history

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import tw.captions.core.Latency
import tw.captions.core.LatencyRecorder
import tw.captions.core.LatencySample
import tw.captions.core.LatencySession
import tw.captions.core.TranscriptEvent
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 延遲紀錄 (ADR-046): one CSV file per listening session in the app's private files folder
 * (filesDir/latency). Only timings, lengths and the network type: no caption text, no audio.
 * Never uploaded; the user shares a file themselves. Writing never stops captions: errors are logged.
 */
class LatencyStore(private val context: Context) {
    private val dir = File(context.filesDir, "latency").apply { mkdirs() }
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    private var recorder: LatencyRecorder? = null
    private var writer: BufferedWriter? = null
    private var file: File? = null
    private var lastFlushMs = 0L
    private var written = 0
    private var network = "other"
    private var networkCheckedMs = 0L

    /** Starts a new session file. Called on the main thread like [record] and [end]. */
    fun begin(info: Map<String, String>) {
        end()
        val now = System.currentTimeMillis()
        val r = LatencyRecorder(now, info + ("network_at_start" to currentNetwork(force = true)))
        val f = File(dir, "$now.csv")
        writer = runCatching { f.bufferedWriter().also { it.write(r.header) } }.onFailure { Log.w(TAG, "latency log not started", it) }.getOrNull()
        recorder = r
        file = f
        written = 0
        prune()
    }

    /** Logs a caption update; returns its sample (null when it has no timing) for the live numbers (ADR-049). */
    fun record(event: TranscriptEvent): LatencySample? {
        val r = recorder ?: return null
        if (event !is TranscriptEvent.Partial && event !is TranscriptEvent.Final) return null
        val sample = r.record(event, System.currentTimeMillis(), currentNetwork(force = false)) ?: return null
        val w = writer ?: return sample
        runCatching {
            w.write(Latency.csvLine(sample))
            w.write("\n")
            written++
            // A finished line, or every few seconds: little is lost if the app is killed.
            val now = SystemClock.elapsedRealtime()
            if (sample.final || now - lastFlushMs > FLUSH_MS) {
                w.flush()
                lastFlushMs = now
            }
            if ((file?.length() ?: 0L) > MAX_FILE_BYTES) {
                Log.w(TAG, "latency log full for this session")
                end()
            }
        }.onFailure {
            Log.w(TAG, "latency log write failed", it)
            end()
        }
        return sample
    }

    /** Captions cleared: the next text starts a new line. */
    fun newLine() {
        recorder?.startNewLine()
    }

    fun end() {
        runCatching { writer?.close() }
        writer = null
        recorder = null
        // A session without any caption tells nothing.
        if (written == 0) file?.delete()
        file = null
    }

    /** Saved sessions, newest first (the one being written is included). */
    fun loadAll(): List<Pair<File, LatencySession>> {
        runCatching { writer?.flush() }
        return (dir.listFiles { f -> f.extension == "csv" } ?: emptyArray())
            .sortedByDescending { it.nameWithoutExtension.toLongOrNull() ?: 0L }
            .mapNotNull { f -> runCatching { f to Latency.parse(f.readText()) }.getOrNull() }
    }

    /** All sessions in one file to send to the developer: the files one after another. */
    fun exportAll(): File {
        runCatching { writer?.flush() }
        val shareDir = File(context.cacheDir, "share").apply { mkdirs() }
        shareDir.listFiles()?.forEach { it.delete() }
        val out = File(shareDir, "延遲紀錄_${stamp(System.currentTimeMillis())}.csv")
        out.bufferedWriter().use { w ->
            (dir.listFiles { f -> f.extension == "csv" } ?: emptyArray()).sortedBy { it.name }.forEach { f ->
                w.write(f.readText())
                w.write("\n")
            }
        }
        return out
    }

    fun deleteAll() {
        val current = file
        dir.listFiles { f -> f.extension == "csv" && f != current }?.forEach { it.delete() }
    }

    /** Keeps the newest [MAX_SESSIONS] sessions. */
    private fun prune() {
        (dir.listFiles { f -> f.extension == "csv" } ?: return)
            .sortedByDescending { it.nameWithoutExtension.toLongOrNull() ?: 0L }
            .drop(MAX_SESSIONS)
            .forEach { it.delete() }
    }

    /** wifi / cellular / ethernet / none / other; looked up at most every 2 s. */
    private fun currentNetwork(force: Boolean): String {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - networkCheckedMs < NETWORK_CHECK_MS) return network
        networkCheckedMs = now
        network = runCatching {
            val caps = connectivity?.getNetworkCapabilities(connectivity.activeNetwork)
            when {
                caps == null -> "none"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                else -> "other"
            }
        }.getOrDefault("other")
        return network
    }

    companion object {
        private const val TAG = "CaptionsLatency"
        private const val FLUSH_MS = 5_000L
        private const val NETWORK_CHECK_MS = 2_000L
        private const val MAX_SESSIONS = 50
        /** Many hours of captions; a session longer than that stops logging instead of filling the phone. */
        private const val MAX_FILE_BYTES = 20L * 1024 * 1024

        fun stamp(ms: Long): String = SimpleDateFormat("yyyy-MM-dd_HHmm", Locale.US).format(Date(ms))

        fun title(s: LatencySession): String =
            SimpleDateFormat("M月d日 EEE HH:mm", Locale.TAIWAN).format(Date(s.startedAtMs))

        fun clock(ms: Long): String = SimpleDateFormat("HH:mm:ss", Locale.TAIWAN).format(Date(ms))

        fun dayClock(ms: Long): String = SimpleDateFormat("M/d HH:mm:ss", Locale.TAIWAN).format(Date(ms))
    }
}
