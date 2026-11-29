package tw.captions.transcribe

import tw.captions.pc.audio.AudioSource
import tw.captions.pc.audio.Resampler
import tw.captions.pc.audio.SAMPLE_RATE
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem

/**
 * Any video or audio file as 16 kHz mono floats. ffmpeg decodes everything it knows (mp4, mkv, webm,
 * mov, mp3, m4a, …); without ffmpeg only WAV files work (Java Sound plus the desktop app's resampler).
 */
object AudioInput {
    fun hasFfmpeg(): Boolean = runCatching {
        val p = ProcessBuilder("ffmpeg", "-version").redirectErrorStream(true).start()
        p.inputStream.readAllBytes()
        p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0
    }.getOrDefault(false)

    /** Length in seconds (ffprobe, or the WAV header), or null when unknown. */
    fun durationSec(file: File): Double? = runCatching {
        val p = ProcessBuilder("ffprobe", "-v", "error", "-show_entries", "format=duration", "-of", "default=nw=1:nk=1", file.path)
            .redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        p.waitFor(30, TimeUnit.SECONDS)
        out.lines().firstNotNullOfOrNull { it.trim().toDoubleOrNull() }
    }.getOrNull() ?: runCatching {
        AudioSystem.getAudioInputStream(file).use { it.frameLength.toDouble() / it.format.frameRate }
    }.getOrNull()

    fun open(file: File): AudioSource {
        require(file.isFile) { "找不到檔案：$file" }
        if (hasFfmpeg()) return FfmpegSource(file)
        if (file.extension.lowercase() == "wav") return WavSource(file)
        throw IllegalStateException("需要 ffmpeg 才能讀 .${file.extension} 檔（Linux：apt-get install ffmpeg；Mac：brew install ffmpeg；Windows：winget install ffmpeg）")
    }
}

/** Little-endian 32-bit float PCM from a stream, [AudioSource] style: fills the buffer, -1 at the end. */
internal fun readFloats(input: InputStream, buffer: FloatArray, bytes: ByteArray): Int {
    val want = buffer.size * 4
    var got = 0
    while (got < want) {
        val n = input.read(bytes, got, want - got)
        if (n < 0) break
        got += n
    }
    val samples = got / 4
    if (samples == 0) return -1
    for (i in 0 until samples) {
        val o = i * 4
        val bits = (bytes[o].toInt() and 0xff) or ((bytes[o + 1].toInt() and 0xff) shl 8) or
            ((bytes[o + 2].toInt() and 0xff) shl 16) or (bytes[o + 3].toInt() shl 24)
        buffer[i] = java.lang.Float.intBitsToFloat(bits)
    }
    return samples
}

private class FfmpegSource(file: File) : AudioSource {
    private val process = ProcessBuilder(
        "ffmpeg", "-nostdin", "-v", "error", "-i", file.path,
        "-vn", "-sn", "-dn", "-ac", "1", "-ar", SAMPLE_RATE.toString(), "-f", "f32le", "-",
    ).redirectError(ProcessBuilder.Redirect.PIPE).start()
    private val input = BufferedInputStream(process.inputStream, 1 shl 16)
    private val errors = StringBuffer()
    private val errorReader = Thread {
        process.errorStream.bufferedReader().forEachLine { if (errors.length < 4000) errors.append(it).append('\n') }
    }.apply { isDaemon = true; start() }
    private var bytes = ByteArray(0)

    override fun read(buffer: FloatArray): Int {
        if (bytes.size != buffer.size * 4) bytes = ByteArray(buffer.size * 4)
        val n = readFloats(input, buffer, bytes)
        if (n < 0) {
            process.waitFor(30, TimeUnit.SECONDS)
            errorReader.join(2000)
            val code = runCatching { process.exitValue() }.getOrDefault(-1)
            if (code != 0) throw IllegalStateException("ffmpeg 無法讀取這個檔案（代碼 $code）：${errors.toString().trim().take(500)}")
        }
        return n
    }

    override fun close() {
        runCatching { input.close() }
        process.destroy()
    }
}

/** WAV without ffmpeg: any PCM rate and channel count, resampled to 16 kHz mono. */
private class WavSource(file: File) : AudioSource {
    private val stream = AudioSystem.getAudioInputStream(file).let { raw ->
        val f = raw.format
        val pcm = AudioFormat(AudioFormat.Encoding.PCM_SIGNED, f.sampleRate, 16, f.channels, f.channels * 2, f.sampleRate, false)
        if (f.encoding == AudioFormat.Encoding.PCM_SIGNED && f.sampleSizeInBits == 16 && !f.isBigEndian) raw else AudioSystem.getAudioInputStream(pcm, raw)
    }
    private val channels = stream.format.channels
    private val resampler = Resampler(stream.format.sampleRate.toInt(), channels)
    private var pending = FloatArray(0)
    private var ended = false

    override fun read(buffer: FloatArray): Int {
        while (pending.size < buffer.size && !ended) {
            val bytes = ByteArray(8192 * channels)
            val n = stream.read(bytes)
            if (n <= 0) {
                ended = true
                break
            }
            val frames = n / (2 * channels)
            val interleaved = FloatArray(frames * channels) { i ->
                ((bytes[2 * i].toInt() and 0xff) or (bytes[2 * i + 1].toInt() shl 8)).toShort() / 32768f
            }
            pending += resampler.process(interleaved, frames)
        }
        if (pending.isEmpty()) return -1
        val n = minOf(buffer.size, pending.size)
        System.arraycopy(pending, 0, buffer, 0, n)
        pending = pending.copyOfRange(n, pending.size)
        return n
    }

    override fun close() = stream.close()
}
