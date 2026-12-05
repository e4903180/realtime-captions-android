@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package tw.captions.core

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.get
import kotlinx.cinterop.usePinned
import platform.posix.memcpy

/*
 * Small helpers for the Swift side of the iPhone app. Swift sees Kotlin default arguments only as
 * required arguments, and a Kotlin FloatArray only as an object with get/set, so these keep the
 * Swift code short and avoid copying audio one sample at a time.
 */

/** Copies [count] samples from a Swift buffer into a new Kotlin FloatArray. */
fun floatArrayFromPointer(src: CPointer<FloatVar>, count: Int): FloatArray {
    val out = FloatArray(count)
    if (count == 0) return out
    out.usePinned { memcpy(it.addressOf(0), src, (count * Float.SIZE_BYTES).toULong()) }
    return out
}

/** Copies all of [array] into a Swift buffer (not named copy…: Objective-C reserves that prefix) that has room for at least [array].size samples. */
fun writeFloatArrayToPointer(array: FloatArray, dst: CPointer<FloatVar>) {
    if (array.isEmpty()) return
    array.usePinned { memcpy(dst, it.addressOf(0), (array.size * Float.SIZE_BYTES).toULong()) }
}

/** Reads one sample; used by tests on the Swift side. */
fun floatAt(src: CPointer<FloatVar>, index: Int): Float = src[index]

/**
 * The offline pipeline. Differences from the Android defaults, from iPhone testing (ADR-024):
 * a line ends after 0.6 s of silence instead of 0.4 s, and the volume-based background filter is
 * off (the iPhone has no switch for it, and it left quieter speakers without a speaker label).
 * With [keepAudio], each line's audio is kept for the second pass (ADR-025).
 */
fun createOfflinePipeline(
    asr: StreamingAsr,
    vad: VoiceActivityDetector?,
    embedder: SpeakerEmbedder?,
    clusterer: SpeakerClusterer,
    keepAudio: Boolean,
    registry: VoiceRegistry?,
    backgroundFilter: Boolean,
): StreamingPipeline = StreamingPipeline(
    asr, vad, embedder, clusterer,
    PipelineConfig(
        vadEndpointSilenceSec = 0.6f,
        // 背景過濾 (ADR-035): off by default, as quiet partners were hidden as often as a TV.
        focusMarginDb = if (backgroundFilter) 8f else null,
        keepUtteranceAudioSec = if (keepAudio) 20f else 0f,
        unknownIsBackground = backgroundFilter,
    ),
    registry = registry,
)

/**
 * Caption assembler with the default clean-up steps and the given Chinese converter. One person's
 * utterances less than 1.5 s apart are joined into one line (ADR-024).
 */
fun createCaptionAssembler(converter: ChineseScriptConverter): CaptionAssembler =
    CaptionAssembler(TextProcessor.default(converter = converter), mergeGapSec = 1.5)

/** Speaker letter of a caption line ("A", "B", ...), or null. Value classes reach Swift boxed, so read it here. */
fun speakerLabelOf(line: CaptionLine): String? = line.speakerName ?: line.speaker?.label

/** Live speaker grouping for [createOfflinePipeline]; the app keeps it to sync after regrouping. */
fun createSpeakerClusterer(threshold: Float): SpeakerClusterer = SpeakerClusterer(threshold)

/** Captions cleared: the live grouping starts again from A. */
fun resetSpeakers(clusterer: SpeakerClusterer) = clusterer.replaceProfiles(emptyMap())

/** Swift sees Kotlin enums as classes; these pick the mode by name. */
fun backgroundModeOf(name: String): BackgroundMode = BackgroundMode.entries.firstOrNull { it.name == name } ?: BackgroundMode.OFF

/** Speaker letter of the line in progress, or null. */
fun currentSpeakerLabelOf(state: CaptionState): String? = state.currentSpeakerName ?: state.currentSpeaker?.label

/*
 * Event constructors for engines written in Swift (e.g. Azure). Swift has no Kotlin default
 * arguments and sees SpeakerId (a value class) only boxed, so speakers are passed as an index:
 * -1 means unknown.
 */
private fun speakerOf(index: Int): SpeakerId? = if (index >= 0) SpeakerId(index) else null

fun partialEvent(text: String, speakerIndex: Int): TranscriptEvent = TranscriptEvent.Partial(text, speakerOf(speakerIndex))
fun finalEvent(text: String, speakerIndex: Int): TranscriptEvent = TranscriptEvent.Final(text, speakerOf(speakerIndex))
fun errorEvent(message: String, recoverable: Boolean): TranscriptEvent = TranscriptEvent.Error(message, recoverable)

/**
 * The same caption with its timing for the latency log (ADR-046). [resultEndSec] below 0 means the
 * engine does not say where its text ends (the offline engine). Other events come back unchanged.
 */
fun withTiming(event: TranscriptEvent, sentSec: Double, resultEndSec: Double, backlogSec: Double): TranscriptEvent {
    val timing = CaptionTiming(sentSec, resultEndSec.takeIf { it >= 0 }, backlogSec)
    return when (event) {
        is TranscriptEvent.Partial -> event.copy(timing = timing)
        is TranscriptEvent.Final -> event.copy(timing = timing)
        else -> event
    }
}

/** Latency log of one session; Swift appends [LatencyRecorder.header] and then [latencyLine] for each caption. */
/** The same finished line with where it was said in the audio (seconds), for 雙軌 (ADR-048). */
fun withSpan(event: TranscriptEvent, startSec: Double, endSec: Double): TranscriptEvent =
    if (event is TranscriptEvent.Final) event.copy(span = AudioSpan(startSec, maxOf(startSec, endSec))) else event

/** 雙軌 (ADR-048) on the iPhone's caption assembler. */
fun createDualTrack(assembler: CaptionAssembler): DualTrack = DualTrack(assembler)

fun createLatencyRecorder(startedAtMs: Long, info: Map<String, String>): LatencyRecorder = LatencyRecorder(startedAtMs, info)

/** The CSV line for [event], or null when it is not a caption with timing. */
fun latencyLine(recorder: LatencyRecorder, event: TranscriptEvent, nowMs: Long, network: String): String? =
    recorder.record(event, nowMs, network)?.let { Latency.csvLine(it) }

/** One saved file read back, with its summary numbers (seconds; -1 when there is nothing to say). */
class LatencyOverview(val session: LatencySession) {
    private val s = session.summary()
    val engine: String get() = session.engine
    val startedAtMs: Long get() = session.startedAtMs
    val durationSec: Double get() = session.durationSec
    val lines: Int get() = s.lines
    val firstMedianSec: Double get() = s.firstMedianSec ?: -1.0
    val firstP90Sec: Double get() = s.firstP90Sec ?: -1.0
    val maxSec: Double get() = s.maxSec ?: -1.0
    val maxAtMs: Long get() = s.maxAtMs ?: -1L
    val slowStretches: Int get() = s.slowStretches
    val cause: String? get() = Latency.cause(session)
    val networks: List<String> get() = session.samples.map { it.network }.distinct()
    /** Offline engines only show the phone's own waiting, not how slow the model is. */
    val phoneOnly: Boolean get() = session.samples.all { it.resultEndSec == null }
}

fun latencyOverview(text: String): LatencyOverview = LatencyOverview(Latency.parse(text))

/** The sample for [event] (null when it is not a caption with timing), for the file and the live numbers (ADR-049). */
fun latencySample(recorder: LatencyRecorder, event: TranscriptEvent, nowMs: Long, network: String): LatencySample? =
    recorder.record(event, nowMs, network)

fun latencyCsvLine(sample: LatencySample): String = Latency.csvLine(sample)

/** The in-app analysis of saved sessions started at or after [sinceMs] (0: all) (ADR-049). */
fun latencyAnalyze(overviews: List<LatencyOverview>, sinceMs: Long): LatencyReport =
    LatencyAnalysis.analyze(overviews.map { it.session }, sinceMs)

fun latencyTimeline(overview: LatencyOverview): List<LatencyPoint> = LatencyAnalysis.timeline(overview.session)
fun latencySlowMoments(overview: LatencyOverview): List<SlowMoment> = LatencyAnalysis.slowMoments(overview.session)
fun latencyEngineName(id: String): String = LatencyAnalysis.engineName(id)
fun latencyNetworkName(name: String): String = LatencyAnalysis.networkName(name)
fun latencyLabel(sec: Double): String = LiveLatency.label(sec)
/** Seconds, or -1 when unknown: Swift reads plain numbers more easily than KotlinDouble. */
fun secOrNone(x: Double?): Double = x ?: -1.0
fun liveLineSec(live: LiveLatency, lineId: Long): Double = live.lineSec(lineId) ?: -1.0
fun levelEvent(level: Float): TranscriptEvent = TranscriptEvent.AudioLevel(level)
fun listeningEvent(): TranscriptEvent = TranscriptEvent.Listening

/** Same 0..1 level scale as the offline pipeline (-60 dBFS → 0, -10 dBFS → 1). */
fun levelOfSamples(src: CPointer<FloatVar>, count: Int): Float {
    if (count <= 0) return 0f
    var s = 0.0
    for (i in 0 until count) { val x = src[i]; s += x * x }
    val db = 20 * kotlin.math.log10(kotlin.math.sqrt(s / count) + 1e-9)
    return ((db + 60) / 50).toFloat().coerceIn(0f, 1f)
}
