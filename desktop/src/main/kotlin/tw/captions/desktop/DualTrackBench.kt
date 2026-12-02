package tw.captions.desktop

import org.json.JSONArray
import tw.captions.core.AudioSpan
import tw.captions.core.CaptionAssembler
import tw.captions.core.DualTrack
import tw.captions.core.SpeakerClusterer
import tw.captions.core.TextProcessor
import tw.captions.core.TranscriptEvent
import java.io.File
import java.time.LocalDate
import java.util.Locale

/**
 * 雙軌 (ADR-048) measured on recorded files: the offline pipeline runs on a simulated real-time
 * clock exactly like [runFile], and Azure's finished sentences, recorded once by
 * tools/dual/azure_finals.py with the moment each one arrived, are handed to [DualTrack] at that
 * moment. So no cloud money is spent here, and every setting can be tried on the same answers.
 *
 * Scores, per dataset: error rate of the offline captions alone, of Azure alone, and of what the
 * screen shows in the end with 雙軌; how many lines were replaced; time to the first words (the
 * offline engine's, unchanged); and how long after the end of speech a line got its cloud text.
 *
 * Usage: gradlew :desktop:run --args="--models C:/code/sherpa-cache --dual tools/dual/results/azure_finals.json"
 */
fun dualTrackBenchmark(modelsDir: File, finalsFile: File, out: File) {
    val cloudRuns = JSONArray(finalsFile.readText(Charsets.UTF_8))
    val setup = EngineSetup(modelsDir)
    val rows = ArrayList<DualResult>()
    SherpaStack(setup).use { stack ->
        for (k in 0 until cloudRuns.length()) {
            val run = cloudRuns.getJSONObject(k)
            if (run.has("error")) continue
            val dir = File(run.getString("dir"))
            val truthFile = File(dir, "truth/${run.getString("id")}.json")
            if (!truthFile.isFile) {
                System.err.println("skip ${run.getString("id")}: no $truthFile")
                continue
            }
            val finals = run.getJSONArray("finals").let { a ->
                List(a.length()) { a.getJSONObject(it) }.map { CloudFinal(it.getString("text"), it.getDouble("start"), it.getDouble("end"), it.getDouble("at")) }
            }
            val r = runDual(stack, parseTruth(truthFile), dir, finals)
            System.err.println("${r.truth.id}: offline ${pct(r.offlineErr, r.ref)}, azure ${pct(r.azureErr, r.ref)}, dual ${pct(r.dualErr, r.ref)}; replaced ${r.replaced}/${r.replaced + r.kept}")
            rows += r
        }
    }
    out.parentFile?.mkdirs()
    out.writeText(dualReport(setup, finalsFile, rows), Charsets.UTF_8)
    System.err.println("wrote $out")
}

data class CloudFinal(val text: String, val start: Double, val end: Double, val at: Double)

class DualResult(
    val truth: Truth,
    val ref: Int,
    val offlineErr: Int,
    val azureErr: Int,
    val dualErr: Int,
    val replaced: Int,
    val kept: Int,
    /** Offline first words per truth segment, seconds after it started. */
    val firstWords: List<Double>,
    /** Offline finished line per truth segment, seconds after it ended. */
    val offlineFinal: List<Double>,
    /** Cloud text on screen per replaced line, seconds after the end of its speech. */
    val corrected: List<Double>,
)

fun runDual(stack: SherpaStack, truth: Truth, dir: File, cloudFinals: List<CloudFinal>): DualResult {
    val audio = readWav16k(File(dir, "wavs/${truth.id}.wav"))
    val clusterer = SpeakerClusterer(stack.setup.speakerThreshold)
    val pipeline = stack.newPipeline(null, clusterer)
    var clock = 0.0
    fun assembler() = CaptionAssembler(TextProcessor.default(converter = OpenCcTaiwan), maxLines = Int.MAX_VALUE, mergeGapSec = stack.setup.mergeGapSec, clockSec = { clock })
    // The same offline events go to both: one shows the offline engine alone, one runs 雙軌.
    val plain = assembler()
    val shown = assembler()
    val dual = DualTrack(shown)
    val pending = ArrayDeque(cloudFinals.sortedBy { it.at })
    /** Speech end (audio time) of each offline line by line id, for the correction delay. */
    val lineEnd = HashMap<Long, Double>()
    val correctedLines = HashSet<Long>()
    val corrected = ArrayList<Double>()

    /** Lines that now differ from the offline-only screen got their cloud text at [now]. */
    fun noteCorrections(now: Double) {
        shown.state.lines.forEachIndexed { k, l ->
            val id = shown.lineId(k)
            if (id in correctedLines || l.text == plain.state.lines.getOrNull(k)?.text) return@forEachIndexed
            correctedLines += id
            lineEnd[id]?.let { corrected += now - it }
        }
    }
    val utterances = ArrayList<Utterance>()
    var uStart = -1.0
    var uFirst = -1.0

    fun deliverCloud(until: Double) {
        while (pending.isNotEmpty() && pending.first().at <= until) {
            val c = pending.removeFirst()
            clock = maxOf(clock, c.at)
            dual.onCloud(TranscriptEvent.Final(c.text, span = AudioSpan(c.start, c.end))) ?: continue
            noteCorrections(c.at)
        }
    }

    fun handle(events: List<TranscriptEvent>, audioTime: Double, at: Double) {
        deliverCloud(at)
        clock = at
        for (e in events) {
            plain.onEvent(e)
            dual.onOffline(e)
            if (e is TranscriptEvent.Partial && uStart < 0) {
                uStart = audioTime
                uFirst = at
            }
            if (e is TranscriptEvent.Final) {
                e.span?.let { span -> if (shown.state.lines.isNotEmpty()) lineEnd[shown.lineId(shown.state.lines.lastIndex)] = span.endSec }
                if (e.text.isNotBlank()) utterances += Utterance(e.text, e.speaker?.index, if (uStart < 0) audioTime else uStart, audioTime, if (uFirst < 0) at else uFirst, at)
                uStart = -1.0
                uFirst = -1.0
            }
        }
        if (events.any { it is TranscriptEvent.Final }) noteCorrections(at)
    }

    var wall = 0.0
    var i = 0
    val chunk = stack.setup.chunkSamples
    while (i < audio.size) {
        val n = minOf(chunk, audio.size - i)
        val piece = audio.copyOfRange(i, i + n)
        i += n
        val arrival = i / 16000.0
        val t0 = System.nanoTime()
        val events = pipeline.feed(piece)
        wall = maxOf(wall, arrival) + (System.nanoTime() - t0) / 1e9
        handle(events, arrival, wall)
    }
    handle(pipeline.flush(), audio.size / 16000.0, wall)
    deliverCloud(Double.MAX_VALUE)

    val ref = truth.segments.flatMap { scoringTokens(OpenCcTaiwan.toTraditional(it.text)) }
    fun err(text: String) = editDistance(ref, scoringTokens(text))
    val azureText = cloudFinals.sortedBy { it.start }.joinToString(" ") { OpenCcTaiwan.toTraditional(it.text) }
    val first = ArrayList<Double>()
    val fin = ArrayList<Double>()
    if (truth.segments.size > 1) {
        val bySeg = utterances.groupBy { matchSegment(it, truth.segments) }
        for ((idx, s) in truth.segments.withIndex()) {
            val us = bySeg[idx] ?: continue
            first += us.minOf { it.firstPartialAt } - s.start
            fin += us.maxOf { it.finalAt } - s.end
        }
    }
    return DualResult(
        truth, ref.size,
        err(plain.state.lines.joinToString(" ") { it.text }),
        err(azureText),
        err(shown.state.lines.joinToString(" ") { it.text }),
        dual.replaced, dual.kept, first, fin, corrected,
    )
}

private fun dualReport(setup: EngineSetup, finalsFile: File, rows: List<DualResult>): String = buildString {
    fun rate(rs: List<DualResult>, f: (DualResult) -> Int) = rs.sumOf(f).toDouble() / rs.sumOf { it.ref }.coerceAtLeast(1)
    fun p(xs: List<Double>, q: Double) = if (xs.isEmpty()) Double.NaN else xs.sorted()[((xs.size - 1) * q).toInt()]
    fun s(x: Double) = if (x.isNaN()) "–" else String.format(Locale.ROOT, "%.2f s", x)
    fun pc(x: Double) = String.format(Locale.ROOT, "%.1f%%", 100 * x)
    appendLine("# 雙軌（離線＋Azure）量測")
    appendLine()
    appendLine("產生日期：${LocalDate.now()}。Azure 的定稿句（文字、在音訊中的位置、實際送達時間）由 `tools/dual/azure_finals.py` 錄一次（${finalsFile.name}），")
    appendLine("離線引擎在模擬即時時鐘上重跑，Azure 的每一句在它當初送達的時間點交給共用核心的 `DualTrack`（ADR-048）。")
    appendLine()
    appendLine(configLine(setup))
    appendLine()
    appendLine("| 資料集 | 檔案 | 離線錯字率 | Azure 錯字率 | 雙軌錯字率 | 換成雲端的行 | 首字（離線，中位數） | 離線定稿（中位數） | 換成雲端字（中位數 / P90） |")
    appendLine("|---|---|---|---|---|---|---|---|---|")
    val groups = rows.groupBy { datasetOf(it.truth) }.toList() + listOf("全部" to rows)
    for ((ds, g) in groups) {
        val first = g.flatMap { it.firstWords }
        val fin = g.flatMap { it.offlineFinal }
        val cor = g.flatMap { it.corrected }
        val lines = g.sumOf { it.replaced + it.kept }
        appendLine("| $ds | ${g.size} | ${pc(rate(g) { it.offlineErr })} | ${pc(rate(g) { it.azureErr })} | ${pc(rate(g) { it.dualErr })} | " +
            "${g.sumOf { it.replaced }} / $lines | ${s(p(first, 0.5))} | ${s(p(fin, 0.5))} | ${s(p(cor, 0.5))} / ${s(p(cor, 0.9))} |")
    }
    appendLine()
    appendLine("每個檔案：")
    appendLine()
    appendLine("| 檔案 | 離線 | Azure | 雙軌 | 換成雲端的行 |")
    appendLine("|---|---|---|---|---|")
    for (r in rows) {
        appendLine("| ${r.truth.id} | ${pc(r.offlineErr.toDouble() / r.ref.coerceAtLeast(1))} | ${pc(r.azureErr.toDouble() / r.ref.coerceAtLeast(1))} | " +
            "${pc(r.dualErr.toDouble() / r.ref.coerceAtLeast(1))} | ${r.replaced} / ${r.replaced + r.kept} |")
    }
}

private fun pct(err: Int, ref: Int) = String.format(Locale.ROOT, "%.1f%%", 100.0 * err / ref.coerceAtLeast(1))
