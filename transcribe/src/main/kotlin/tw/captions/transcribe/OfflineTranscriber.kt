package tw.captions.transcribe

import tw.captions.core.PipelineConfig
import tw.captions.core.SpeakerClusterer
import tw.captions.core.SpeakerId
import tw.captions.core.SpeakerPolicy
import tw.captions.core.SpeakerRecluster
import tw.captions.core.StreamingPipeline
import tw.captions.core.TextProcessor
import tw.captions.core.TranscriptEvent
import tw.captions.core.VoiceActivityDetector
import tw.captions.pc.OpenCcTaiwan
import tw.captions.pc.audio.AudioSource
import tw.captions.pc.audio.SAMPLE_RATE
import tw.captions.pc.engine.ModelStore
import tw.captions.pc.engine.OfflineEngine
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

/** How speaker letters are given. */
sealed interface SpeakerMode {
    /** No letters (faster: the speaker model does not run). */
    data object Off : SpeakerMode

    /** Same as the apps' 「自動」: live grouping, a letter never changes (ADR-039). */
    data object Auto : SpeakerMode

    /** The number of people is known: all lines are grouped again at the end, at most [count] people. */
    data class Count(val count: Int) : SpeakerMode
}

/**
 * The apps' offline engine on a whole file: X-ASR streaming zipformer, Silero VAD and CAM++ speaker
 * groups through the shared [StreamingPipeline] with the phone's settings (lines end after 0.6 s of
 * silence), then the shared text clean-up with Taiwan phrasing. Times come from the audio position.
 *
 * Differences from live captions, because nobody waits for the first word here (ADR-047):
 * - the 480 ms-chunk model: same accuracy, about half the compute of the 160 ms one;
 * - long files are cut at quiet moments into [jobs] parts recognised at the same time, one CPU
 *   core each; each part's speaker groups are then joined across parts.
 */
class OfflineTranscriber(
    private val models: ModelStore,
    private val speakers: SpeakerMode = SpeakerMode.Auto,
    private val vocabulary: List<String> = emptyList(),
    private val jobs: Int = defaultJobs(),
    private val chunkSamples: Int = SAMPLE_RATE / 10,
) {
    companion object {
        const val PREFIX = "asr480"
        val PACKS = listOf(ModelStore.XASR_480, ModelStore.SHARED)

        /** Parts shorter than this are not worth a recognizer of their own. */
        const val MIN_PART_SEC = 120.0

        /** Silence fed after a line ends so the model writes out its last words (480 ms chunks hold more back: 0.4 s, the apps' value, cut off the final 了 of many lines). */
        const val TAIL_PAD_SEC = 1.0f

        fun defaultJobs(): Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
    }

    fun run(input: AudioSource, durationSec: Double?, progress: (Double) -> Unit = {}): List<Segment> {
        val audio = readAll(input)
        val parts = splitPoints(audio, jobs)
        val done = AtomicLong(0)
        val total = audio.size.toDouble() / SAMPLE_RATE
        val reporter = Thread {
            try {
                while (true) {
                    Thread.sleep(maxOf(5_000L, (total / 20 / 4 * 1000).toLong()).coerceAtMost(30_000L))
                    progress(done.get().toDouble() / SAMPLE_RATE)
                }
            } catch (_: InterruptedException) {
            }
        }.apply { isDaemon = true; start() }
        val pool = Executors.newFixedThreadPool(parts.size)
        val results = try {
            parts.map { (from, to) -> pool.submit(Callable { runPart(audio, from, to, done) }) }.map { it.get() }
        } finally {
            pool.shutdownNow()
            reporter.interrupt()
        }
        progress(total)

        // Speaker groups of different parts are separate: join them like live grouping joins lines.
        val joined = SpeakerClusterer(0.5f)
        val raw = results.flatMap { part ->
            val map = part.groupBy { it.speaker }.filterKeys { it != null }.mapValues { (_, lines) ->
                centroid(lines.mapNotNull { it.voice })?.let { joined.assign(it) }
            }
            if (results.size == 1) part else part.map { it.copy(speaker = it.speaker?.let { s -> map[s] }) }
        }

        val ids: List<SpeakerId?> = when (speakers) {
            SpeakerMode.Off -> raw.map { null }
            SpeakerMode.Auto -> raw.map { it.speaker }
            is SpeakerMode.Count -> SpeakerRecluster.relabel(
                voices = raw.map { it.voice },
                current = raw.map { it.speaker },
                threshold = SpeakerPolicy.REGROUP_THRESHOLD,
                speakers = speakers.count,
            )
        }
        val letters = lettersInOrder(ids)
        return raw.mapIndexed { i, r -> Segment(r.start, r.end, ids[i]?.let { letters[it] }, r.text) }
    }

    private data class Raw(val start: Double, val end: Double, val speaker: SpeakerId?, val voice: FloatArray?, val text: String)

    private fun runPart(audio: ShortArray, from: Int, to: Int, done: AtomicLong): List<Raw> {
        val offset = from.toDouble() / SAMPLE_RATE
        val asr = OfflineEngine.Asr(models, PREFIX, vocabulary, numThreads = 1)
        val vad = TimedVad(OfflineEngine.SileroVad(models))
        val embedder = if (speakers == SpeakerMode.Off) null else OfflineEngine.Embedder(models)
        val pipeline = StreamingPipeline(asr, vad, embedder, SpeakerClusterer(0.5f), PipelineConfig(vadEndpointSilenceSec = 0.6f, tailPaddingSec = TAIL_PAD_SEC))
        val text = TextProcessor.default(converter = OpenCcTaiwan)

        val raw = mutableListOf<Raw>()
        var lineStart: Double? = null
        fun handle(events: List<TranscriptEvent>) {
            val now = pipeline.audioTimeSec
            for (e in events) when (e) {
                is TranscriptEvent.Partial -> if (lineStart == null) lineStart = vad.onset ?: (now - 0.5)
                is TranscriptEvent.Final -> {
                    val start = (lineStart ?: vad.onset ?: (now - 1.0)).coerceAtLeast(raw.lastOrNull()?.end?.minus(offset) ?: 0.0).coerceAtLeast(0.0)
                    val end = (vad.lastSpeech ?: now).coerceIn(start + 0.3, maxOf(start + 0.3, now))
                    val t = text.process(e.text).trim()
                    if (t.isNotEmpty()) raw += Raw(offset + start, offset + end, e.speaker, e.voice, t)
                    lineStart = null
                    vad.onset = null
                }
                else -> Unit
            }
            // A noise that never became words must not stretch the next line back to it.
            if (lineStart == null && vad.silentSec > 1.0) vad.onset = null
        }

        try {
            val chunk = FloatArray(chunkSamples)
            var pos = from
            while (pos < to) {
                val n = minOf(chunk.size, to - pos)
                for (i in 0 until n) chunk[i] = audio[pos + i] / 32768f
                handle(pipeline.feed(if (n == chunk.size) chunk else chunk.copyOf(n)))
                pos += n
                done.addAndGet(n.toLong())
            }
            handle(pipeline.flush())
        } finally {
            asr.close()
            vad.inner.close()
            embedder?.close()
        }
        return raw
    }

    /** Silero VAD that also remembers, in audio seconds, where speech started and was last heard. */
    private class TimedVad(val inner: OfflineEngine.SileroVad) : VoiceActivityDetector {
        private var clock = 0.0
        var onset: Double? = null
        var lastSpeech: Double? = null
        var silentSec = 0.0
            private set

        override fun accept(samples: FloatArray) {
            val before = clock
            clock += samples.size.toDouble() / SAMPLE_RATE
            inner.accept(samples)
            if (inner.isSpeech()) {
                // Step back a little so the first syllable is inside the line.
                if (onset == null) onset = (before - 0.1).coerceAtLeast(0.0)
                lastSpeech = clock
                silentSec = 0.0
            } else {
                silentSec += clock - before
            }
        }

        override fun isSpeech() = inner.isSpeech()
        override fun reset() = inner.reset()
    }
}

/** The whole file as 16-bit samples (half the memory of floats: an hour is about 115 MB). */
fun readAll(input: AudioSource): ShortArray {
    var out = ShortArray(SAMPLE_RATE * 60)
    var size = 0
    val buf = FloatArray(SAMPLE_RATE)
    while (true) {
        val n = input.read(buf)
        if (n < 0) break
        if (size + n > out.size) out = out.copyOf(maxOf(out.size * 2, size + n))
        for (i in 0 until n) out[size + i] = (buf[i].coerceIn(-1f, 1f) * 32767).toInt().toShort()
        size += n
    }
    return out.copyOf(size)
}

/**
 * Cuts [audio] into at most [jobs] parts of at least [OfflineTranscriber.MIN_PART_SEC], each cut at
 * the quietest 0.5 s within 15 s of the even split, so no line is cut in the middle of a word.
 */
fun splitPoints(audio: ShortArray, jobs: Int): List<Pair<Int, Int>> {
    val parts = minOf(jobs, (audio.size / (OfflineTranscriber.MIN_PART_SEC * SAMPLE_RATE)).toInt()).coerceAtLeast(1)
    if (parts == 1) return listOf(0 to audio.size)
    val frame = SAMPLE_RATE / 10
    fun energy(f: Int): Double {
        var s = 0.0
        val a = f * frame
        for (i in a until minOf(a + frame, audio.size)) s += audio[i].toDouble() * audio[i]
        return s
    }
    val cuts = (1 until parts).map { k ->
        val target = (audio.size.toLong() * k / parts).toInt() / frame
        val window = 150 // ±15 s
        var best = target
        var bestScore = Double.MAX_VALUE
        for (f in (target - window).coerceAtLeast(5)..(target + window).coerceAtMost(audio.size / frame - 6)) {
            val score = (f - 2..f + 2).sumOf { energy(it) } // 0.5 s around the cut
            if (score < bestScore) {
                bestScore = score
                best = f
            }
        }
        best * frame + frame / 2
    }
    val bounds = listOf(0) + cuts + audio.size
    return bounds.zipWithNext()
}

/** Mean of normalised voice profiles, or null when there are none. */
internal fun centroid(voices: List<FloatArray>): FloatArray? {
    if (voices.isEmpty()) return null
    val out = FloatArray(voices[0].size)
    for (v in voices) {
        val norm = sqrt(v.fold(0.0) { a, x -> a + x * x }).toFloat().coerceAtLeast(1e-9f)
        for (i in out.indices) out[i] += v[i] / norm
    }
    return out
}

/** Letters by first appearance in the file: A for whoever speaks first, then B, … */
fun lettersInOrder(ids: List<SpeakerId?>): Map<SpeakerId, String> {
    val out = LinkedHashMap<SpeakerId, String>()
    for (id in ids) if (id != null && id !in out) out[id] = SpeakerId(out.size).label
    return out
}
