package tw.captions.pc.engine

import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import tw.captions.core.PipelineConfig
import tw.captions.core.RecognitionConfig
import tw.captions.core.SpeakerClusterer
import tw.captions.core.SpeakerEmbedder
import tw.captions.core.SpeechEngine
import tw.captions.core.StreamingAsr
import tw.captions.core.StreamingPipeline
import tw.captions.core.TranscriptEvent
import tw.captions.core.VoiceActivityDetector
import tw.captions.pc.audio.AudioSource
import tw.captions.pc.audio.SAMPLE_RATE
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * The phone app's offline engine on the computer: X-ASR 160 ms streaming zipformer (zh + en),
 * Silero VAD and CAM++ speaker labels through the shared [StreamingPipeline], with the Android app's
 * settings (lines end after 0.6 s of silence, 20 ms chunks, 4 threads).
 */
class OfflineEngine(
    private val models: ModelStore,
    private val openInput: () -> AudioSource,
    private val speakersOn: () -> Boolean = { true },
    /** Live speaker groups; shared with the caption session so letters survive stop/start. */
    private val clusterer: SpeakerClusterer = SpeakerClusterer(0.5f),
) : SpeechEngine {
    override val id = ID
    override val displayName = "離線（電腦上辨識）"
    override val requiresNetwork = false

    companion object {
        const val ID = "sherpa-onnx"
        val PACKS = listOf(ModelStore.XASR_160, ModelStore.SHARED)
    }

    override fun transcribe(config: RecognitionConfig): Flow<TranscriptEvent> = flow {
        if (!models.isInstalled(PACKS)) {
            emit(TranscriptEvent.Error("離線模型還沒下載完成", recoverable = false))
            return@flow
        }
        val asr = Asr(models, "asr", config.hotwords)
        val vad = SileroVad(models)
        val embedder = if (speakersOn()) Embedder(models) else null
        val input = try {
            openInput()
        } catch (e: Exception) {
            asr.close(); vad.close(); embedder?.close()
            emit(TranscriptEvent.Error(e.message ?: "無法開啟聲音來源", recoverable = false))
            return@flow
        }
        try {
            val pipeline = StreamingPipeline(asr, vad, embedder, clusterer, PipelineConfig(vadEndpointSilenceSec = 0.6f))
            val chunk = FloatArray(SAMPLE_RATE / 50)
            while (currentCoroutineContext().isActive) {
                val n = input.read(chunk)
                if (n < 0) break
                if (n == 0) continue
                pipeline.feed(if (n == chunk.size) chunk else chunk.copyOf(n)).forEach { emit(it) }
            }
            pipeline.flush().forEach { emit(it) }
        } finally {
            input.close()
            asr.close()
            vad.close()
            embedder?.close()
        }
    }.flowOn(Dispatchers.Default)

    /** Also used by the file transcriber (transcribe/), which drives [StreamingPipeline] itself to know audio times. */
    class Asr(models: ModelStore, prefix: String, hotwords: List<String>, numThreads: Int = 4) : StreamingAsr, AutoCloseable {
        private val boost = Hotwords.prepare(models, prefix, hotwords)
        private val recognizer: OnlineRecognizer
        private val stream: com.k2fsa.sherpa.onnx.OnlineStream

        init {
            fun path(name: String) = models.file("$prefix-$name").path
            val config = OnlineRecognizerConfig.builder()
                .setFeatureConfig(FeatureConfig.builder().setSampleRate(SAMPLE_RATE).setFeatureDim(80).build())
                .setOnlineModelConfig(
                    OnlineModelConfig.builder()
                        .setTransducer(
                            OnlineTransducerModelConfig.builder()
                                .setEncoder(path("encoder.onnx"))
                                .setDecoder(path("decoder.onnx"))
                                .setJoiner(path("joiner.onnx"))
                                .build(),
                        )
                        .setTokens(path("tokens.txt"))
                        .setNumThreads(numThreads)
                        .setDebug(false)
                        .apply { if (boost != null) setModelingUnit("bpe").setBpeVocab(boost.vocab.path) }
                        .build(),
                )
                .setEnableEndpoint(true)
                .setEndpointConfig(
                    EndpointConfig.builder()
                        .setRule1(EndpointRule.builder().setMustContainNonSilence(false).setMinTrailingSilence(2.4f).setMinUtteranceLength(0f).build())
                        .setRule2(EndpointRule.builder().setMustContainNonSilence(true).setMinTrailingSilence(0.8f).setMinUtteranceLength(0f).build())
                        .setRule3(EndpointRule.builder().setMustContainNonSilence(false).setMinTrailingSilence(0f).setMinUtteranceLength(20f).build())
                        .build(),
                )
                .setDecodingMethod(if (boost != null) "modified_beam_search" else "greedy_search")
                .setMaxActivePaths(4)
                .apply { if (boost != null) setHotwordsFile(boost.file.path).setHotwordsScore(Hotwords.SCORE) }
                .build()
            recognizer = OnlineRecognizer(config)
            stream = recognizer.createStream()
        }

        override fun accept(samples: FloatArray) {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            while (recognizer.isReady(stream)) recognizer.decode(stream)
        }

        override fun text(): String = recognizer.getResult(stream).text
        override fun isEndpoint(): Boolean = recognizer.isEndpoint(stream)
        override fun reset() = recognizer.reset(stream)

        override fun close() {
            stream.release()
            recognizer.release()
        }
    }

    /** Frame-level Silero speech probability; the pipeline does its own smoothing. */
    class SileroVad(models: ModelStore, private val threshold: Float = 0.65f) : VoiceActivityDetector, AutoCloseable {
        private val vad = Vad(
            VadModelConfig.builder()
                .setSileroVadModelConfig(
                    SileroVadModelConfig.builder()
                        .setModel(models.file("silero_vad.onnx").path)
                        .setThreshold(threshold)
                        .setMinSilenceDuration(0.25f)
                        .setMinSpeechDuration(0.25f)
                        .setWindowSize(512)
                        .setMaxSpeechDuration(20f)
                        .build(),
                )
                .setSampleRate(SAMPLE_RATE)
                .setNumThreads(1)
                .setDebug(false)
                .build(),
        )
        private var pending = FloatArray(0)
        private var speech = false

        override fun accept(samples: FloatArray) {
            pending += samples
            var off = 0
            var voiced = false
            while (pending.size - off >= 512) {
                if (vad.compute(pending.copyOfRange(off, off + 512)) >= threshold) voiced = true
                off += 512
            }
            if (off > 0) speech = voiced
            pending = pending.copyOfRange(off, pending.size)
        }

        override fun isSpeech() = speech
        override fun reset() {
            vad.reset()
            pending = FloatArray(0)
            speech = false
        }

        override fun close() = vad.release()
    }

    class Embedder(models: ModelStore) : SpeakerEmbedder, AutoCloseable {
        private val extractor = SpeakerEmbeddingExtractor(
            SpeakerEmbeddingExtractorConfig.builder().setModel(models.file("speaker.onnx").path).setNumThreads(1).setDebug(false).build(),
        )

        override fun embed(samples: FloatArray): FloatArray {
            val s = extractor.createStream()
            try {
                s.acceptWaveform(samples, SAMPLE_RATE)
                s.inputFinished()
                return extractor.compute(s)
            } finally {
                s.release()
            }
        }

        override fun close() = extractor.release()
    }
}

/** Sound level 0..1 for the meter: -60 dB is empty, -10 dB is full. */
fun levelOf(sumSquares: Double, n: Int): Float {
    val db = 20 * log10(sqrt(sumSquares / n.coerceAtLeast(1)) + 1e-9)
    return ((db + 60) / 50).toFloat().coerceIn(0f, 1f)
}
