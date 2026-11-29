package tw.captions.pc

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import tw.captions.core.CaptionAssembler
import tw.captions.core.CaptionState
import tw.captions.core.CloudUsage
import tw.captions.core.RecognitionConfig
import tw.captions.core.SpeakerClusterer
import tw.captions.core.SpeakerPolicy
import tw.captions.core.SpeechEngine
import tw.captions.core.TextProcessor
import tw.captions.core.Transcript
import tw.captions.core.TranscriptEvent
import tw.captions.core.TranscriptRecorder
import tw.captions.pc.audio.SoundSource
import tw.captions.pc.audio.openSource
import tw.captions.pc.engine.AzureSpeechEngine
import tw.captions.pc.engine.ModelStore
import tw.captions.pc.engine.OfflineEngine
import java.io.File
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.Date
import java.util.Locale

data class UiState(
    val captions: CaptionState = CaptionState(),
    val running: Boolean = false,
    val modelsReady: Boolean = false,
    /** 0..1 while the offline models download, else null. */
    val downloadProgress: Float? = null,
    val downloadError: String? = null,
    /** The transcript being written now (or the last one). */
    val transcriptFile: File? = null,
    val azureMonthSeconds: Double = 0.0,
    val azureMonthCost: Double = 0.0,
)

/**
 * One caption session at a time: picks the engine and sound source from [Settings], turns engine
 * events into caption lines with the shared [CaptionAssembler] (same text clean-up, line joining
 * and speaker rules as the phones), and saves the transcript as .txt and .srt.
 */
class CaptionSession(private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)) {
    private val _settings = MutableStateFlow(Settings.load())
    val settings: StateFlow<Settings> = _settings.asStateFlow()
    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    val models = ModelStore(AppDirs.models)
    private val clusterer = SpeakerClusterer(0.5f)
    private val assembler = CaptionAssembler(TextProcessor.default(converter = OpenCcTaiwan), mergeGapSec = 1.5)
    private var job: Job? = null
    private var downloadJob: Job? = null
    private var recorder: TranscriptRecorder? = null
    private var usage = loadUsage()

    init {
        _ui.update { it.copy(modelsReady = models.isInstalled(OfflineEngine.PACKS)) }
        refreshUsage()
        // Warm up the converter so the first line is not late.
        scope.launch { OpenCcTaiwan.toTraditional("预热") }
    }

    fun update(change: (Settings) -> Settings) {
        val next = change(_settings.value)
        _settings.value = next
        Settings.save(next)
    }

    fun azureKey(): String? = SecretStore.get("azureKey")
    fun setAzureKey(key: String?) = SecretStore.put("azureKey", key?.trim())

    private fun engine(s: Settings): SpeechEngine {
        val input = { openSource(s.source) }
        return if (s.engine == Settings.ENGINE_AZURE) {
            AzureSpeechEngine(credentials = { azureKey()?.takeIf { it.isNotBlank() }?.let { it to s.azureRegion } }, openInput = input, speakersOn = { s.speakersOn })
        } else {
            OfflineEngine(models, input, speakersOn = { s.speakersOn }, clusterer = clusterer)
        }
    }

    fun toggle() = if (job != null) stop() else start()

    fun start() {
        if (job != null) return
        val s = _settings.value
        if (s.engine == Settings.ENGINE_OFFLINE && !models.isInstalled(OfflineEngine.PACKS)) {
            _ui.update { it.copy(captions = it.captions.copy(error = "請先下載離線模型")) }
            return
        }
        val engine = engine(s)
        assembler.reset()
        val startedMs = System.currentTimeMillis()
        recorder = if (s.saveTranscripts) TranscriptRecorder(id = startedMs.toString(), startedMs = startedMs, engine = engine.displayName, existing = emptyList()) else null
        _ui.update { it.copy(running = true, captions = CaptionState(isListening = false), transcriptFile = if (s.saveTranscripts) transcriptFile(startedMs) else null) }
        lateinit var self: Job
        self = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val meter = if (engine.requiresNetwork) launch { countCloudSeconds() } else null
            try {
                engine.transcribe(RecognitionConfig(languageTag = "zh-TW", hotwords = s.vocabulary)).collect { event ->
                    var captions = assembler.onEvent(event)
                    if (event is TranscriptEvent.Final && s.speakersOn) {
                        captions = SpeakerPolicy.afterFinal(assembler, clusterer.takeIf { !engine.requiresNetwork }, 0)
                    }
                    if (captions.hint == CaptionAssembler.NO_SPEECH_HINT && s.source == SoundSource.SYSTEM) {
                        captions = captions.copy(hint = SYSTEM_SILENT_HINT)
                    }
                    _ui.update { it.copy(captions = captions) }
                    if (event is TranscriptEvent.Final) record(false)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                System.err.println("engine failed: $e")
                _ui.update { it.copy(captions = it.captions.copy(error = "辨識發生錯誤，字幕已停止：${e.message ?: e}")) }
            } finally {
                meter?.cancel()
                withContext(kotlinx.coroutines.NonCancellable) { record(true) }
                _ui.update { it.copy(running = false, captions = it.captions.copy(isListening = false)) }
                if (job === self) job = null
            }
        }
        job = self
        self.start()
    }

    fun stop() {
        job?.cancel()
    }

    fun clear() {
        assembler.reset()
        _ui.update { it.copy(captions = CaptionState(isListening = it.captions.isListening)) }
    }

    fun downloadModels() {
        if (downloadJob?.isActive == true) return
        downloadJob = scope.launch {
            _ui.update { it.copy(downloadProgress = 0f, downloadError = null) }
            try {
                models.ensure(OfflineEngine.PACKS) { p -> _ui.update { it.copy(downloadProgress = p) } }
                _ui.update { it.copy(modelsReady = true, downloadProgress = null) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                _ui.update { it.copy(downloadProgress = null) }
                throw e
            } catch (e: Throwable) {
                val msg = if (ModelStore.isNoSpace(e)) "磁碟空間不夠（約需 330 MB）" else "下載失敗，請確認網路後再試一次"
                _ui.update { it.copy(downloadProgress = null, downloadError = msg) }
            }
        }
    }

    fun cancelDownload() = downloadJob?.cancel()

    fun deleteModels() {
        if (job != null) return
        OfflineEngine.PACKS.forEach { models.delete(it) }
        _ui.update { it.copy(modelsReady = false) }
    }

    // --- transcripts ---

    private fun transcriptFile(startedMs: Long): File =
        File(AppDirs.transcripts, SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.TAIWAN).format(Date(startedMs)) + ".txt")

    private fun record(finished: Boolean) {
        val rec = recorder ?: return
        val now = System.currentTimeMillis()
        val lines = assembler.state.lines.mapIndexed { i, l -> Triple(assembler.lineId(i), l.speakerName ?: l.speaker?.label, l.text) }
        val changed = rec.update(lines, now, recording = true)
        if (finished) rec.finish(now)
        if (!changed && !finished) return
        val t = rec.transcript
        if (t.lines.isEmpty()) return
        val txt = _ui.value.transcriptFile ?: return
        runCatching {
            txt.parentFile.mkdirs()
            txt.writeText(plainText(t), Charsets.UTF_8)
            File(txt.path.removeSuffix(".txt") + ".srt").writeText(t.srt(), Charsets.UTF_8)
        }.onFailure { System.err.println("transcript not saved: $it") }
        if (finished) recorder = null
    }

    private fun plainText(t: Transcript): String {
        val date = SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.TAIWAN).format(Date(t.startedMs))
        val clock = SimpleDateFormat("HH:mm:ss", Locale.TAIWAN)
        return t.plainText("即時字幕逐字稿　$date（${t.engine}，${Transcript.minutes(t.durationSec)}）") { clock.format(Date(it)) }
    }

    // --- cloud usage (ADR-028): audio seconds sent to Azure, by day ---

    private suspend fun countCloudSeconds() {
        var unsaved = 0
        while (scope.isActive) {
            delay(1000)
            usage = usage.add(LocalDate.now().toString(), 1.0)
            if (++unsaved >= 10) {
                saveUsage()
                unsaved = 0
            }
            refreshUsage()
        }
    }

    private fun refreshUsage() {
        val today = LocalDate.now().toString()
        _ui.update {
            it.copy(
                azureMonthSeconds = usage.seconds(CloudUsage.Range.MONTH, today),
                azureMonthCost = usage.azureCost(CloudUsage.Range.MONTH, today, CloudUsage.Prices()),
            )
        }
    }

    private fun loadUsage(): CloudUsage = runCatching {
        val o = JSONObject(Settings.getString("azureUsage", "{}"))
        CloudUsage(o.keySet().associateWith { o.getDouble(it) })
    }.getOrDefault(CloudUsage())

    private fun saveUsage() = Settings.putString("azureUsage", JSONObject(usage.azureSecondsByDay).toString())

    fun shutdown() {
        job?.cancel()
        saveUsage()
    }

    companion object {
        val SYSTEM_SILENT_HINT = "沒有聽到說話聲：請確認影片正在播放、電腦沒有靜音" +
            if (tw.captions.pc.audio.Platform.isMac) "，並在「系統設定 > 隱私權與安全性 > 螢幕與系統錄音」允許 Captions 錄製系統聲音" else ""
    }
}
