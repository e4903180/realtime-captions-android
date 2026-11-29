package tw.captions.pc

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import tw.captions.core.CaptionAssembler
import tw.captions.core.RecognitionConfig
import tw.captions.core.TextProcessor
import tw.captions.core.TranscriptEvent
import tw.captions.pc.audio.AudioSource
import tw.captions.pc.audio.Resampler
import tw.captions.pc.audio.SAMPLE_RATE
import tw.captions.pc.audio.SoundSource
import tw.captions.pc.audio.openSource
import tw.captions.pc.engine.AzureSpeechEngine
import tw.captions.pc.engine.ModelStore
import tw.captions.pc.engine.OfflineEngine
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import kotlin.math.sqrt

/**
 * Command-line checks without the windows, for testing on the Windows PC and the Mac:
 *
 *   --test --download                          download the offline models
 *   --test --source system --seconds 20 --dump out.wav   record what the computer plays (16 kHz) and print levels
 *   --test --source system --seconds 60        print captions of what the computer plays
 *   --test --wav file.wav [--engine azure]     captions of a wav file, played in real time
 *
 * Captions print as "[12.3s] A：text" with the delay from the end of the sentence's audio.
 */
object SelfTest {
    suspend fun run(args: List<String>) {
        // UTF-8 output whatever the console code page is (Windows Traditional Chinese uses Big5).
        System.setOut(java.io.PrintStream(java.io.FileOutputStream(java.io.FileDescriptor.out), true, "UTF-8"))
        fun opt(name: String) = args.indexOf(name).takeIf { it >= 0 && it + 1 < args.size }?.let { args[it + 1] }
        val models = ModelStore(opt("--models")?.let(::File) ?: AppDirs.models)
        if ("--download" in args) {
            var last = -1
            models.ensure(OfflineEngine.PACKS) { p -> val pct = (p * 100).toInt(); if (pct / 10 != last / 10) { last = pct; println("download $pct%") } }
            println("models ready in ${models.dir}")
            return
        }
        val seconds = opt("--seconds")?.toDouble() ?: 60.0
        val wav = opt("--wav")?.let(::File)
        val source = when (opt("--source")) { "mic" -> SoundSource.MIC; else -> SoundSource.SYSTEM }
        val open: () -> AudioSource = { if (wav != null) WavSource(wav) else openSource(source) }

        opt("--dump")?.let { out ->
            val input = open()
            val all = ArrayList<FloatArray>()
            val chunk = FloatArray(SAMPLE_RATE / 10)
            var t = 0.0
            var chunks = 0
            var sum = 0.0
            var peak = 0f
            while (t < seconds) {
                val n = input.read(chunk)
                if (n < 0) break
                if (n == 0) { println("（沒有收到聲音）"); continue }
                all += chunk.copyOf(n)
                for (i in 0 until n) { sum += chunk[i] * chunk[i]; peak = maxOf(peak, kotlin.math.abs(chunk[i])) }
                t += n.toDouble() / SAMPLE_RATE
                if (++chunks % 10 == 0) {
                    println("%5.1fs rms %.4f peak %.3f".format(t, sqrt(sum / SAMPLE_RATE), peak))
                    sum = 0.0; peak = 0f
                }
            }
            input.close()
            writeWav(File(out), all)
            println("wrote $out (${"%.1f".format(t)} s)")
            return
        }

        val engine = if (opt("--engine") == "azure") {
            val key = System.getenv("AZURE_SPEECH_KEY") ?: SecretStore.get("azureKey")
            val region = System.getenv("AZURE_SPEECH_REGION") ?: Settings.load().azureRegion
            AzureSpeechEngine(credentials = { key?.let { it to region } }, openInput = open)
        } else {
            OfflineEngine(models, open)
        }
        val assembler = CaptionAssembler(TextProcessor.default(converter = OpenCcTaiwan))
        val started = System.nanoTime()
        fun now() = (System.nanoTime() - started) / 1e9
        var lastSpeech = 0.0
        var level = 0f
        withTimeoutOrNull((seconds * 1000).toLong()) {
            engine.transcribe(RecognitionConfig(languageTag = "zh-TW")).collect { e ->
                when (e) {
                    is TranscriptEvent.Final -> {
                        val state = assembler.onEvent(e)
                        val line = state.lines.lastOrNull()
                        println("[%6.1fs] %s%s".format(now(), e.speaker?.let { "${it.label}：" } ?: "", OpenCcTaiwan.toTraditional(e.text).ifBlank { line?.text ?: "" }))
                    }
                    is TranscriptEvent.Error -> println("ERROR ${e.message}")
                    is TranscriptEvent.AudioLevel -> level = maxOf(level, e.level)
                    is TranscriptEvent.Listening -> println("[%6.1fs] listening".format(now()))
                    is TranscriptEvent.Partial -> { if (e.text.isNotBlank()) lastSpeech = now(); assembler.onEvent(e) }
                    else -> assembler.onEvent(e)
                }
            }
        }
        println("done after %.1f s, loudest level %.2f".format(now(), level))
        delay(100)
    }

    private fun writeWav(file: File, chunks: List<FloatArray>) {
        val n = chunks.sumOf { it.size }
        RandomAccessFile(file, "rw").use { f ->
            f.setLength(0)
            val b = ByteBuffer.allocate(44 + n * 2).order(ByteOrder.LITTLE_ENDIAN)
            b.put("RIFF".toByteArray()).putInt(36 + n * 2).put("WAVE".toByteArray())
            b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * 2).putShort(2).putShort(16)
            b.put("data".toByteArray()).putInt(n * 2)
            for (c in chunks) for (v in c) b.putShort((v.coerceIn(-1f, 1f) * 32767).toInt().toShort())
            f.write(b.array())
        }
    }
}

/** A wav file played in real time, as if it were live sound. */
class WavSource(file: File, private val realTime: Boolean = true) : AudioSource {
    private val samples: FloatArray
    private var pos = 0
    private val startNs = System.nanoTime()

    init {
        val ais = try {
            AudioSystem.getAudioInputStream(file)
        } catch (e: javax.sound.sampled.UnsupportedAudioFileException) {
            throw IllegalArgumentException("只支援 WAV 檔（PCM）：$file", e)
        }
        val target = AudioFormat(AudioFormat.Encoding.PCM_SIGNED, ais.format.sampleRate, 16, ais.format.channels, ais.format.channels * 2, ais.format.sampleRate, false)
        val pcm = AudioSystem.getAudioInputStream(target, ais).readAllBytes()
        val bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        val raw = FloatArray(pcm.size / 2) { bb.short / 32768f }
        samples = Resampler(target.sampleRate.toInt(), target.channels).process(raw) + FloatArray(SAMPLE_RATE) // 1 s of silence to end the last line
    }

    override fun read(buffer: FloatArray): Int {
        if (pos >= samples.size) return -1
        val n = minOf(buffer.size, samples.size - pos)
        System.arraycopy(samples, pos, buffer, 0, n)
        pos += n
        if (realTime) {
            val due = startNs + pos * 1_000_000_000L / SAMPLE_RATE
            val wait = due - System.nanoTime()
            if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
        }
        return n
    }

    override fun close() {}
}
