package tw.captions.transcribe

import com.microsoft.cognitiveservices.speech.CancellationReason
import com.microsoft.cognitiveservices.speech.ProfanityOption
import com.microsoft.cognitiveservices.speech.SpeechConfig
import com.microsoft.cognitiveservices.speech.audio.AudioConfig
import com.microsoft.cognitiveservices.speech.audio.AudioStreamFormat
import com.microsoft.cognitiveservices.speech.audio.PushAudioInputStream
import com.microsoft.cognitiveservices.speech.transcription.ConversationTranscriber
import tw.captions.core.SpeakerId
import tw.captions.core.TextProcessor
import tw.captions.pc.OpenCcTaiwan
import tw.captions.pc.audio.AudioSource
import tw.captions.pc.audio.SAMPLE_RATE
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Azure AI Speech conversation transcription on a whole file (text + speaker labels), with the
 * user's own key, the same service and settings as the apps' Azure engine (zh-TW, profanity masking
 * off, phrase list from the vocabulary). Audio is pushed as fast as Azure takes it; times come from
 * Azure's own offsets. Billed per audio hour by Azure.
 */
class AzureTranscriber(
    private val key: String,
    private val region: String,
    private val language: String = "zh-TW",
    private val speakersOn: Boolean = true,
    private val vocabulary: List<String> = emptyList(),
) {
    fun run(input: AudioSource, progress: (Double) -> Unit = {}): List<Segment> {
        val config = SpeechConfig.fromSubscription(key, region).apply {
            speechRecognitionLanguage = language
            setProfanity(ProfanityOption.Raw)
        }
        val stream = PushAudioInputStream.create(AudioStreamFormat.getWaveFormatPCM(SAMPLE_RATE.toLong(), 16.toShort(), 1.toShort()))
        val transcriber = ConversationTranscriber(config, AudioConfig.fromStreamInput(stream))
        if (vocabulary.isNotEmpty()) {
            runCatching {
                val phrases = com.microsoft.cognitiveservices.speech.PhraseListGrammar.fromRecognizer(transcriber)
                vocabulary.forEach { phrases.addPhrase(it) }
            }.onFailure { System.err.println("[azure] 自訂詞彙沒有套用：${it.message}") }
        }
        val text = TextProcessor.default(converter = OpenCcTaiwan)
        data class Raw(val start: Double, val end: Double, val guest: Int?, val text: String)
        val raw = Collections.synchronizedList(mutableListOf<Raw>())
        val done = CountDownLatch(1)
        val failure = java.util.concurrent.atomic.AtomicReference<String?>(null)

        transcriber.transcribed.addEventListener { _, e ->
            val r = e.result
            val t = r.text?.let { text.process(it).trim() }.orEmpty()
            if (t.isNotEmpty()) {
                val start = r.offset.toDouble() / 1e7
                val guest = if (speakersOn) r.speakerId?.substringAfter("Guest-", "")?.toIntOrNull() else null
                raw += Raw(start, start + r.duration.toDouble() / 1e7, guest, t)
            }
        }
        transcriber.canceled.addEventListener { _, e ->
            if (e.reason == CancellationReason.Error) {
                failure.set(when (e.errorCode?.name) {
                    "AuthenticationFailure" -> "Azure 金鑰無效或區域不對（AZURE_SPEECH_KEY／AZURE_SPEECH_REGION）"
                    "ConnectionFailure", "ServiceTimeout" -> "連不上 Azure，請確認網路"
                    "TooManyRequests", "Forbidden" -> "Azure 拒絕了請求（用量或額度已滿）"
                    else -> "Azure 中斷：${e.errorCode?.name} ${e.errorDetails.orEmpty()}"
                })
            }
            done.countDown()
        }
        transcriber.sessionStopped.addEventListener { _, _ -> done.countDown() }

        try {
            transcriber.startTranscribingAsync().get()
            val chunk = FloatArray(SAMPLE_RATE / 10)
            val bytes = ByteArray(chunk.size * 2)
            var sent = 0.0
            var nextReport = 0.0
            while (failure.get() == null) {
                val n = input.read(chunk)
                if (n < 0) break
                for (i in 0 until n) {
                    val v = (chunk[i].coerceIn(-1f, 1f) * 32767).toInt()
                    bytes[2 * i] = v.toByte()
                    bytes[2 * i + 1] = (v shr 8).toByte()
                }
                stream.write(if (n == chunk.size) bytes else bytes.copyOf(n * 2))
                sent += n.toDouble() / SAMPLE_RATE
                if (sent >= nextReport) {
                    progress(sent)
                    nextReport = sent + 60
                }
            }
            stream.close()
            // Azure ends the session once it has worked through everything that was sent.
            if (!done.await(maxOf(120.0, sent).toLong(), TimeUnit.SECONDS)) System.err.println("[azure] 等太久，先用目前的結果")
        } finally {
            runCatching { transcriber.stopTranscribingAsync().get(30, TimeUnit.SECONDS) }
            transcriber.close()
            config.close()
        }
        failure.get()?.let { throw IllegalStateException(it) }

        val sorted = raw.toList().sortedBy { it.start }
        val ids = sorted.map { r -> r.guest?.let { SpeakerId(it - 1) } }
        val letters = lettersInOrder(ids)
        return sorted.mapIndexed { i, r -> Segment(r.start, r.end, ids[i]?.let { letters[it] }, r.text) }
    }
}
