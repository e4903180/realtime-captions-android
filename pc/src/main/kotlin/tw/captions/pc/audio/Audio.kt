package tw.captions.pc.audio

import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.TargetDataLine
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

const val SAMPLE_RATE = 16_000

/** 16 kHz mono audio for the recognizer. */
interface AudioSource : AutoCloseable {
    /**
     * Blocks until [buffer] is filled, the source ends, or about 0.3 s passes without sound arriving.
     * Returns the number of samples (0 when nothing arrived, so callers can check for stop), or -1 at the end.
     */
    fun read(buffer: FloatArray): Int
}

/** Where captions get their sound from. */
enum class SoundSource(val label: String, val detail: String) {
    SYSTEM("電腦播放的聲音", "影片、直播、會議軟體正在播的聲音，不收旁邊的雜音"),
    MIC("麥克風", "現場說話，或電腦喇叭以外的聲音"),
}

/** Opens [source] on this computer. Throws with a message for the user when it cannot. */
fun openSource(source: SoundSource): AudioSource = when (source) {
    SoundSource.MIC -> MicSource()
    SoundSource.SYSTEM -> when {
        Platform.isWindows -> WindowsLoopback()
        Platform.isMac -> MacSystemAudio()
        else -> throw UnsupportedOperationException("這個系統還不支援擷取播放的聲音，請改用麥克風")
    }
}

object Platform {
    private val os = System.getProperty("os.name").lowercase()
    val isWindows = os.startsWith("windows")
    val isMac = os.startsWith("mac")
}

/**
 * Turns interleaved audio at any rate and channel count into 16 kHz mono: channels are averaged,
 * then a windowed-sinc low-pass resampler (cut-off just under 8 kHz) avoids the aliasing a plain
 * linear resampler adds. Streaming: keeps a little history between calls.
 */
class Resampler(private val inRate: Int, private val channels: Int, private val outRate: Int = SAMPLE_RATE) {
    private val step = inRate.toDouble() / outRate
    /** Cut-off as a fraction of the input rate (0.45 of the output's Nyquist band edge). */
    private val cutoff = minOf(1.0, outRate.toDouble() / inRate) * 0.9 * 0.5
    private val halfTaps = if (inRate == outRate) 0 else 16 * maxOf(1, (inRate / outRate))
    private var history = FloatArray(0)
    /** Position of the next output sample, in input samples relative to the start of [history]. */
    private var pos = 0.0

    fun process(interleaved: FloatArray, frames: Int = interleaved.size / channels): FloatArray {
        val mono = FloatArray(frames)
        for (f in 0 until frames) {
            var s = 0f
            for (c in 0 until channels) s += interleaved[f * channels + c]
            mono[f] = s / channels
        }
        if (inRate == outRate) return mono
        val x = history + mono
        val out = ArrayList<Float>((frames / step).toInt() + 2)
        // The first output needs halfTaps samples of history before it, the last halfTaps after it.
        if (pos < halfTaps) pos = halfTaps.toDouble()
        while (pos + halfTaps < x.size) {
            val center = floor(pos).toInt()
            val frac = pos - center
            var acc = 0.0
            var norm = 0.0
            for (k in -halfTaps + 1..halfTaps) {
                val t = k - frac
                val w = kernel(t)
                acc += x[center + k] * w
                norm += w
            }
            out += (acc / norm).toFloat()
            pos += step
        }
        // Keep what the next call still needs.
        val keepFrom = maxOf(0, floor(pos).toInt() - halfTaps)
        history = x.copyOfRange(keepFrom, x.size)
        pos -= keepFrom
        return out.toFloatArray()
    }

    private fun kernel(t: Double): Double {
        val sinc = if (abs(t) < 1e-9) 2 * cutoff else sin(2 * PI * cutoff * t) / (PI * t)
        val window = 0.5 + 0.5 * cos(PI * t / halfTaps) // Hann
        return sinc * window
    }
}

/**
 * Hands audio from a capture thread to the recognizer. The capture side never blocks (a slow
 * moment in recognition must not lose sound); after [maxBufferedSec] the oldest audio is dropped.
 */
class AudioQueue(maxBufferedSec: Int = 30) {
    private val queue = LinkedBlockingDeque<FloatArray>()
    private val maxSamples = maxBufferedSec * SAMPLE_RATE
    @Volatile private var queued = 0
    @Volatile var ended = false
        private set
    @Volatile var failure: Throwable? = null
        private set
    private var current: FloatArray? = null
    private var offset = 0

    fun push(samples: FloatArray) {
        if (samples.isEmpty()) return
        queue.offerLast(samples)
        queued += samples.size
        while (queued > maxSamples) queue.pollFirst()?.let { queued -= it.size } ?: break
    }

    fun end(error: Throwable? = null) {
        failure = error
        ended = true
    }

    fun read(buffer: FloatArray): Int {
        var filled = 0
        var waitedMs = 0
        while (filled < buffer.size) {
            val cur = current ?: run {
                val next = queue.pollFirst(50, TimeUnit.MILLISECONDS)
                if (next == null) {
                    if (ended) return if (filled > 0) filled else { failure?.let { throw it }; -1 }
                    // Never hang: the caller gets control back to notice a stop.
                    waitedMs += 50
                    if (waitedMs >= 300) return filled
                    null
                } else {
                    queued -= next.size
                    offset = 0
                    next
                }
            } ?: continue
            current = cur
            val n = minOf(buffer.size - filled, cur.size - offset)
            System.arraycopy(cur, offset, buffer, filled, n)
            filled += n
            offset += n
            if (offset >= cur.size) current = null
        }
        return filled
    }
}

/** The default microphone through Java Sound. */
class MicSource : AudioSource {
    private val format = AudioFormat(SAMPLE_RATE.toFloat(), 16, 1, true, false)
    private val line: TargetDataLine = try {
        AudioSystem.getTargetDataLine(format).apply { open(format, SAMPLE_RATE / 5 * 2); start() }
    } catch (e: Exception) {
        throw IllegalStateException("無法開啟麥克風（請確認系統設定允許使用麥克風）", e)
    }
    private var bytes = ByteArray(0)

    override fun read(buffer: FloatArray): Int {
        if (bytes.size != buffer.size * 2) bytes = ByteArray(buffer.size * 2)
        var got = 0
        while (got < bytes.size) {
            val n = line.read(bytes, got, bytes.size - got)
            if (n <= 0) return if (got > 0) got / 2 else -1
            got += n
        }
        for (i in buffer.indices) {
            val v = (bytes[2 * i].toInt() and 0xff) or (bytes[2 * i + 1].toInt() shl 8)
            buffer[i] = v.toShort() / 32768f
        }
        return buffer.size
    }

    override fun close() {
        runCatching { line.stop() }
        runCatching { line.close() }
    }
}
