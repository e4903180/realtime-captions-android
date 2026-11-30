package tw.captions.pc.audio

import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.TargetDataLine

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
