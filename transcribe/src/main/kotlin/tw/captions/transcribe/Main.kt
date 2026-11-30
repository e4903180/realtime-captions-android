package tw.captions.transcribe

import kotlinx.coroutines.runBlocking
import tw.captions.pc.engine.ModelStore
import java.io.File
import java.util.Locale
import kotlin.system.exitProcess

private const val USAGE = """用法：captions-transcribe [選項] 檔案...

把影片或音檔（mp4、mkv、webm、mov、mp3、m4a、wav…）轉成逐字稿，預設寫出同名的 .txt 和 .srt。
中文為主（台灣用語、繁體），可夾雜英文。

選項：
  -o, --out 資料夾       逐字稿寫到這個資料夾（預設：和影片同一個資料夾）
  --engine offline|azure 辨識引擎（預設 offline：在這台電腦上辨識，不用網路與金鑰）
                         azure：較準，需要環境變數 AZURE_SPEECH_KEY（和 AZURE_SPEECH_REGION，預設 eastasia）
  --speakers auto|off|N  說話者字母（預設 auto；off 不分人、比較快；N：已知人數，分得較準）
  --vocab 檔案           自訂詞彙（人名、地名、專有名詞），一行一個
  --words "甲,乙"        自訂詞彙，用逗號分隔
  --format txt,srt,json  要寫出的格式（預設 txt,srt）
  --merge-gap 秒         同一人停頓不到這麼久就接在同一行（預設 1.5，和字幕畫面一樣；0 表示每句一行）
  --stdout               另外把 txt 逐字稿印到標準輸出
  --models 資料夾        離線模型放哪裡（預設：環境變數 CAPTIONS_MODELS，或電腦版字幕的模型資料夾）
  --jobs N               離線辨識同時用幾個 CPU 核心（預設：全部，最多 8）；長影片會切段同時辨識
  --download-models      只下載離線模型（約 170 MB）就結束
  -h, --help             顯示這段說明

輸出：標準輸出每行一個寫好的檔案路徑；進度和摘要寫在標準錯誤。失敗時結束代碼不是 0。"""

fun main(args: Array<String>) {
    val code = try {
        run(args.toList())
    } catch (e: UsageError) {
        System.err.println("錯誤：${e.message}\n")
        System.err.println(USAGE)
        2
    }
    // The Azure SDK keeps non-daemon threads alive.
    System.out.flush()
    exitProcess(code)
}

class UsageError(msg: String) : Exception(msg)

data class Options(
    val inputs: List<File>,
    val outDir: File? = null,
    val engine: String = "offline",
    val speakers: SpeakerMode = SpeakerMode.Auto,
    val vocabulary: List<String> = emptyList(),
    val formats: Set<String> = setOf("txt", "srt"),
    val stdout: Boolean = false,
    val modelsDir: File? = null,
    val jobs: Int = OfflineTranscriber.defaultJobs(),
    val downloadOnly: Boolean = false,
    /** Lines by the same person closer than this join, like the caption screen; 0 keeps every line. */
    val mergeGapSec: Double = 1.5,
    val help: Boolean = false,
)

fun parseArgs(args: List<String>): Options {
    var o = Options(emptyList())
    val inputs = mutableListOf<File>()
    var i = 0
    fun value(name: String): String = args.getOrNull(++i) ?: throw UsageError("$name 後面要接一個值")
    while (i < args.size) {
        when (val a = args[i]) {
            "-h", "--help" -> o = o.copy(help = true)
            "-o", "--out" -> o = o.copy(outDir = File(value(a)))
            "--engine" -> o = o.copy(engine = value(a).lowercase().also { if (it !in setOf("offline", "azure")) throw UsageError("--engine 只能是 offline 或 azure") })
            "--speakers" -> o = o.copy(
                speakers = when (val v = value(a).lowercase()) {
                    "auto" -> SpeakerMode.Auto
                    "off", "0", "none" -> SpeakerMode.Off
                    else -> v.toIntOrNull()?.takeIf { it in 1..26 }?.let { SpeakerMode.Count(it) } ?: throw UsageError("--speakers 只能是 auto、off 或 1～26 的人數")
                },
            )
            "--vocab" -> o = o.copy(vocabulary = o.vocabulary + File(value(a)).readLines(Charsets.UTF_8).map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") })
            "--words" -> o = o.copy(vocabulary = o.vocabulary + value(a).split(',', '，', '、').map { it.trim() }.filter { it.isNotEmpty() })
            "--format" -> o = o.copy(
                formats = value(a).lowercase().split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet().also {
                    if (it.isEmpty() || !setOf("txt", "srt", "json").containsAll(it)) throw UsageError("--format 只能是 txt、srt、json 的組合")
                },
            )
            "--merge-gap" -> o = o.copy(mergeGapSec = value(a).toDoubleOrNull()?.takeIf { it >= 0 } ?: throw UsageError("--merge-gap 要是 0 以上的秒數"))
            "--stdout" -> o = o.copy(stdout = true)
            "--models" -> o = o.copy(modelsDir = File(value(a)))
            "--jobs" -> o = o.copy(jobs = value(a).toIntOrNull()?.takeIf { it in 1..64 } ?: throw UsageError("--jobs 要是 1～64"))
            "--download-models" -> o = o.copy(downloadOnly = true)
            else -> if (a.startsWith("-") && a.length > 1) throw UsageError("不認得的選項：$a") else inputs += File(a)
        }
        i++
    }
    return o.copy(inputs = inputs)
}

private fun run(args: List<String>): Int {
    val o = parseArgs(args)
    if (o.help) {
        println(USAGE)
        return 0
    }
    if (o.inputs.isEmpty() && !o.downloadOnly) throw UsageError("請給至少一個影片或音檔")

    val models = ModelStore(o.modelsDir ?: System.getenv("CAPTIONS_MODELS")?.let(::File) ?: defaultModelsDir())
    if (o.engine == "offline" || o.downloadOnly) {
        if (!ensureModels(models)) return 1
        if (o.downloadOnly) {
            System.err.println("離線模型已就緒：${models.dir}")
            return 0
        }
    }
    val azure = if (o.engine == "azure") {
        val key = System.getenv("AZURE_SPEECH_KEY")?.trim().orEmpty()
        if (key.isEmpty()) {
            System.err.println("錯誤：用 Azure 需要先設定環境變數 AZURE_SPEECH_KEY（和 AZURE_SPEECH_REGION，預設 eastasia）")
            return 2
        }
        AzureTranscriber(key, System.getenv("AZURE_SPEECH_REGION")?.trim()?.ifEmpty { null } ?: "eastasia", speakersOn = o.speakers != SpeakerMode.Off, vocabulary = o.vocabulary)
    } else {
        null
    }

    var failed = 0
    for (file in o.inputs) {
        try {
            val result = transcribeFile(file, o, models, azure)
            val base = File(o.outDir ?: file.absoluteFile.parentFile, file.nameWithoutExtension)
            val written = Output.write(result, base, o.formats)
            written.forEach { println(it.path) }
            if (o.stdout) println("\n" + Output.text(result))
            summary(result)
        } catch (e: Exception) {
            failed++
            System.err.println("失敗：${file.path}：${e.message ?: e}")
        }
    }
    return if (failed == 0) 0 else 1
}

fun transcribeFile(file: File, o: Options, models: ModelStore, azure: AzureTranscriber?): TranscriptResult {
    val duration = AudioInput.durationSec(file)
    System.err.println("轉錄中：${file.name}" + (duration?.let { "（${Output.clock(it, true)}）" } ?: ""))
    val started = System.nanoTime()
    fun progress(sec: Double) {
        if (sec <= 0) return
        val pct = duration?.takeIf { it > 0 }?.let { String.format(Locale.ROOT, "%3.0f%%", 100 * sec / it) } ?: ""
        System.err.println("  $pct ${Output.clock(sec, true)}")
    }
    val lines = AudioInput.open(file).use { input ->
        if (azure != null) azure.run(input, ::progress)
        else OfflineTranscriber(models, o.speakers, o.vocabulary, o.jobs).run(input, duration, ::progress)
    }
    val segments = mergeLines(lines, o.mergeGapSec)
    val took = (System.nanoTime() - started) / 1e9
    val length = duration ?: segments.lastOrNull()?.end ?: 0.0
    val engine = if (azure != null) "Azure 雲端（zh-TW）" else "離線 X-ASR（sherpa-onnx）"
    return TranscriptResult(file, engine, length, took, segments)
}

private fun summary(r: TranscriptResult) {
    val speed = if (r.processingSec > 0) r.durationSec / r.processingSec else 0.0
    val speakers = r.segments.mapNotNull { it.speaker }.distinct().sorted()
    System.err.println(
        String.format(
            Locale.ROOT, "完成：%s，長度 %s，花 %.0f 秒（%.1f 倍速），%d 行%s",
            r.source.name, Output.clock(r.durationSec, true), r.processingSec, speed, r.segments.size,
            if (speakers.isEmpty()) "" else "，說話者 " + speakers.joinToString("、"),
        ),
    )
}

private fun ensureModels(models: ModelStore): Boolean {
    if (models.isInstalled(OfflineTranscriber.PACKS)) return true
    System.err.println("第一次使用：下載離線模型（約 170 MB）到 ${models.dir}")
    var shown = -1
    return try {
        runBlocking {
            models.ensure(OfflineTranscriber.PACKS) { p ->
                val pct = (p * 100).toInt()
                if (pct >= shown + 10) {
                    shown = pct
                    System.err.println("  下載 $pct%")
                }
            }
        }
        true
    } catch (e: Exception) {
        System.err.println(if (ModelStore.isNoSpace(e)) "錯誤：磁碟空間不夠（約需 330 MB）" else "錯誤：模型下載失敗：${e.message}")
        false
    }
}

/** The desktop caption app's model folder, so a computer that already has the app downloads nothing. */
fun defaultModelsDir(): File {
    val os = System.getProperty("os.name").lowercase()
    val home = System.getProperty("user.home")
    val base = when {
        os.startsWith("windows") -> System.getenv("LOCALAPPDATA")?.let(::File) ?: File(home, "AppData/Local")
        os.startsWith("mac") -> File(home, "Library/Application Support")
        else -> File(System.getenv("XDG_DATA_HOME") ?: "$home/.local/share")
    }
    return File(File(base, "Captions"), "models")
}
