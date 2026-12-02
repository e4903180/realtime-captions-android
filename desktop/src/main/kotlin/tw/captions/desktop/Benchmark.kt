package tw.captions.desktop

import org.json.JSONObject
import tw.captions.core.SpeakerClusterer
import tw.captions.core.CaptionAssembler
import tw.captions.core.PipelineConfig
import tw.captions.core.TextProcessor
import tw.captions.core.TranscriptEvent
import java.io.File
import java.time.LocalDate
import java.util.Locale

/**
 * Streams every test wav through the sherpa-onnx pipeline and scores it. By default with the
 * shipped Android app's settings (20 ms chunks, 4 threads, line end 0.6 s, line joining 1.5 s;
 * see [BenchDefaults]); `--legacy-config` gives the older reports' settings.
 *
 * Timing follows a real-time clock: chunk k becomes available at (k+1)·chunk of audio time, and
 * the engine can only start on it once it has finished the previous chunk. So an event's wall time
 * is max(previous finish, chunk arrival) + processing time, exactly what a listener would see with
 * a live microphone. Pass --realtime to also sleep for real.
 *
 * Usage: gradlew :desktop:run --args="--models C:/code/sherpa-cache [--quick] [--realtime]"
 *        gradlew :desktop:run --args="--models C:/code/sherpa-cache --real datasets/prepared"
 * The second form scores real recordings (see testdata/real) and writes docs/benchmark-real.md.
 * Config flags (any mode): --legacy-config, --vad-end <s>, --merge-gap <s, 0 = off>, --chunk-ms <ms>, --threads <n>.
 */
fun main(args: Array<String>) {
    val opts = args.toList()
    BenchDefaults.applyArgs(opts)
    System.err.println("config: ${EngineSetup(File(".")).configSummary}")
    fun opt(name: String) = opts.indexOf(name).takeIf { it >= 0 }?.let { opts[it + 1] }
    val modelsDir = File(opt("--models") ?: System.getenv("SHERPA_MODELS") ?: error("pass --models <dir>"))
    opt("--clips")?.let { dir ->
        // Caption every clip with the default engine and dump the lines (for the listening report).
        val d = File(dir)
        val arr = org.json.JSONArray()
        SherpaStack(EngineSetup(modelsDir)).use { stack ->
            for (t in loadTruths(d)) {
                val r = runFile(stack, t, d, false)
                arr.put(JSONObject().put("id", t.id).put("lines", org.json.JSONArray(r.utterances.map {
                    JSONObject().put("text", it.text).put("speaker", it.speaker?.let { s -> ('A' + s).toString() } ?: JSONObject.NULL)
                        .put("first", it.firstPartialAt).put("final", it.finalAt)
                })))
            }
        }
        File(opt("--out") ?: "build/report/xasr.json").writeText(arr.toString(1), Charsets.UTF_8)
        return
    }
    if ("--voice-sweep" in opts) {
        voiceSweep(modelsDir, File(opt("--noise") ?: "datasets/noise_bench"), File(opt("--out") ?: "docs/benchmark-voices.md"))
        return
    }
    if ("--latency-breakdown" in opts) {
        latencyBreakdown(modelsDir, File(opt("--out") ?: "docs/latency.md"))
        return
    }
    if ("--hotwords-test" in opts) {
        hotwordsTest(
            modelsDir, File(opt("--names") ?: "datasets/hotwords_names"), File(opt("--testdata") ?: "testdata"),
            File(opt("--hotwords") ?: "datasets/hotwords_names/vocabulary.txt"), File(opt("--out") ?: "docs/benchmark-hotwords.md"),
        )
        return
    }
    if ("--decode-sweep" in opts) {
        decodeSweep(
            modelsDir, File(opt("--real") ?: "datasets/prepared"), File(opt("--testdata") ?: "testdata"), File(opt("--names") ?: "datasets/hotwords_names"),
            File(opt("--hotwords") ?: "testdata/hotwords/taiwan.txt"), File(opt("--vocabulary") ?: "datasets/hotwords_names/vocabulary.txt"),
            File(opt("--out") ?: "docs/benchmark-decoding.md"), quick = "--quick" in opts,
        )
        return
    }
    if ("--hotwords-sweep" in opts) {
        // Taiwan word list as hotwords (modified beam search) vs greedy and plain beam search.
        val dir = File(opt("--real") ?: "datasets/prepared")
        val files = loadTruths(dir).filter { it.language == "zh-TW" }
        val base = EngineSetup(modelsDir)
        val list = File(opt("--hotwords") ?: "testdata/hotwords/taiwan.txt")
        val setups = listOf(base, base.copy(beamSearch = true), base.copy(hotwords = list))
        val pool = java.util.concurrent.Executors.newFixedThreadPool(setups.size)
        val results = setups.map { s -> pool.submit<Pair<EngineSetup, List<FileResult>>> { SherpaStack(s).use { st -> s to files.map { runFile(st, it, dir, false) } } } }.map { it.get() }
        pool.shutdown()
        val o = File(opt("--out") ?: "build/hotwords.md")
        o.writeText(buildString {
            appendLine(configLine(base) + " Rows change only the decoding.")
            appendLine()
            appendLine("| Decoding | Dataset | CER | CER (numbers) | CER (no fillers) | RTF |")
            appendLine("|---|---|---|---|---|---|")
            for ((s, rs) in results) for ((ds, g) in rs.groupBy { datasetOf(it.truth) }) {
                val name = when { s.hotwords != null -> "beam search + Taiwan hotwords (${list.readLines().count { it.isNotBlank() }} words)"; s.beamSearch -> "beam search"; else -> "greedy (default)" }
                appendLine("| $name | ${DATASETS[ds] ?: ds} | ${pct(errRate(g))} | ${pct(errRateNumbers(g))} | ${pct(errRateNoFiller(g))} | ${f2(g.sumOf { it.rtf * it.truth.duration } / g.sumOf { it.truth.duration })} |")
            }
        })
        System.err.println("wrote $o")
        return
    }
    if ("--speaker-recluster" in opts) {
        speakerReclusterBenchmark(modelsDir, File(opt("--real") ?: "datasets/prepared"), File(opt("--out") ?: "docs/benchmark-speakers.md"), quick = "--quick" in opts)
        return
    }
    if ("--interjection-test" in opts) {
        interjectionTest(modelsDir, File(opt("--real") ?: "datasets/interjections"), File(opt("--out") ?: "docs/benchmark-interjections.md"))
        return
    }
    if ("--second-pass-check" in opts) {
        secondPassCheck(modelsDir, File(opt("--real") ?: "datasets/prepared"), File(opt("--out") ?: "build/second-pass-check.md"))
        return
    }
    if ("--second-pass" in opts) {
        secondPassBenchmark(modelsDir, File(opt("--real") ?: "datasets/prepared"), File(opt("--out") ?: "docs/benchmark-second-pass.md"), quick = "--quick" in opts)
        return
    }
    if ("--focus-sweep" in opts) {
        focusSweep(modelsDir, File(opt("--noise") ?: "datasets/noise_bench"), File(opt("--out") ?: "docs/benchmark-focus.md"))
        return
    }
    opt("--noise")?.let { dir ->
        noiseBenchmark(modelsDir, File(dir), File(opt("--out") ?: "docs/benchmark-noise.md"), quick = "--quick" in opts)
        return
    }
    val realDir = opt("--real")?.let(::File)
    val testdata = realDir ?: File(opt("--testdata") ?: "testdata")
    val out = File(opt("--out") ?: if (realDir != null) "docs/benchmark-real.md" else "docs/benchmark.md")
    val quick = "--quick" in opts
    val realTime = "--realtime" in opts

    val truths = loadTruths(testdata)
    require(truths.isNotEmpty()) { "no test data in $testdata; run testdata/generate.ps1 first" }
    if (realDir != null) {
        val base = EngineSetup(modelsDir)
        // Main configuration on everything; alternatives only on the Taiwan-accent set, which decides model choice.
        val taiwan = truths.filter { it.language == "zh-TW" }
        if ("--sweep-new-speaker" in opts) {
            // Speaker-splitting trade-off: short read sentences (Common Voice) vs real meetings.
            val files = truths.filter { it.id.startsWith("cvtw_") || it.id.startsWith("alimeeting_") }
            val results = listOf(0.6f, 1.0f, 1.5f).map { v ->
                val setup = base.copy(pipeline = base.pipeline.copy(minNewSpeakerSec = v))
                System.err.println("== minNewSpeakerSec $v")
                SherpaStack(setup).use { stack -> setup to files.map { runFile(stack, it, testdata, realTime) } }
            }
            out.parentFile.mkdirs()
            out.writeText(buildString {
                appendLine(configLine(base) + " Rows change only the new-speaker length.")
                appendLine()
                appendLine("| Lines that may start a new speaker | Dataset | Speaker accuracy | Speakers found / true |")
                appendLine("|---|---|---|---|")
                for ((setup, rs) in results) for ((ds, g) in rs.groupBy { datasetOf(it.truth) }) {
                    appendLine("| ≥ ${setup.pipeline.minNewSpeakerSec} s | ${DATASETS[ds] ?: ds} | ${pct(speakerAcc(g))} | " +
                        "${f1(g.map { it.speakers }.average())} / ${f1(g.map { r -> r.truth.segments.map { it.speaker }.distinct().size }.average())} |")
                }
            })
            System.err.println("wrote $out")
            return
        }
        val runs = listOf(base to truths) + if (quick) emptyList() else listOf(
            base.copy(asrModel = AsrModel.XASR_480) to taiwan,
            base.copy(asrModel = AsrModel.BILINGUAL_2023) to taiwan,
            base.copy(speakerModel = SpeakerModel.ERES2NET_BASE) to taiwan,
        )
        val results = runs.map { (setup, files) ->
            System.err.println("== ${setup.label} (${files.size} real files)")
            SherpaStack(setup).use { stack -> setup to files.map { runFile(stack, it, testdata, realTime) } }
        }
        out.parentFile.mkdirs()
        out.writeText(realReport(results, realTime))
        System.err.println("wrote $out")
        return
    }
    val clean = truths.filter { it.noise == "clean" }

    val base = EngineSetup(modelsDir)
    val runs = mutableListOf<Pair<EngineSetup, List<Truth>>>()
    runs += base to truths
    if (!quick) {
        runs += base.copy(asrModel = AsrModel.XASR_480) to truths
        runs += base.copy(asrModel = AsrModel.BILINGUAL_2023) to truths
        runs += base.copy(useVad = false) to clean
        runs += base.copy(pipeline = base.pipeline.copy(vadEndpointSilenceSec = null)) to clean
        runs += base.copy(pipeline = base.pipeline.copy(vadEndpointSilenceSec = 0.3f)) to truths
        runs += base.copy(vadThreshold = 0.5f) to truths
        runs += base.copy(speakerModel = SpeakerModel.ERES2NET_BASE) to truths
        for (t in listOf(0.35f, 0.45f, 0.55f, 0.65f)) runs += base.copy(speakerThreshold = t) to truths
    }

    val results = runs.map { (setup, files) ->
        System.err.println("== ${setup.label} (${files.size} files)")
        SherpaStack(setup).use { stack -> setup to files.map { runFile(stack, it, testdata, realTime) } }
    }
    val extra = AsrModel.ALL.associateWith { m ->
        val dir = File(modelsDir, "${m.dir}/test_wavs")
        SherpaStack(base.copy(asrModel = m, speakerModel = null)).use { stack ->
            dir.listFiles { f -> f.extension == "wav" }.orEmpty().sortedBy { it.name }.mapNotNull { f ->
                runCatching { f.name to decodeAll(stack, readWav16k(f)) }.getOrNull()
            }
        }
    }
    out.parentFile.mkdirs()
    out.writeText(report(results, extra, realTime))
    System.err.println("wrote $out")
}

fun loadTruths(dir: File): List<Truth> =
    File(dir, "truth").listFiles { f -> f.extension == "json" }.orEmpty().sortedBy { it.name }
        .map { parseTruth(it) }
        .filter { File(dir, "wavs/${it.id}.wav").isFile }

data class Truth(val id: String, val dialog: String, val language: String, val noise: String, val snr: Int?, val duration: Double, val segments: List<Segment>)

fun parseTruth(f: File): Truth {
    val j = JSONObject(f.readText(Charsets.UTF_8))
    val segs = j.getJSONArray("segments")
    return Truth(
        j.getString("id"), j.getString("dialog"), j.getString("language"), j.getString("noise"),
        if (j.isNull("snr_db")) null else j.getInt("snr_db"), j.getDouble("duration"),
        List(segs.length()) {
            val s = segs.getJSONObject(it)
            Segment(s.getDouble("start"), s.getDouble("end"), s.getString("speaker"), s.getString("text"), s.optString("kind", ""), s.optString("gap", ""))
        },
    )
}

data class FileResult(
    val truth: Truth,
    val utterances: List<Utterance>,
    val captionText: String,
    val errors: Int,
    val refTokens: Int,
    /** Errors and reference size after dropping filler sounds (嗯, 啊, 呃 ...) from both sides. */
    val errorsNoFiller: Int,
    val refNoFiller: Int,
    /** Errors and reference size with numbers written one way (一百二十 = 120; [NumberForm.ARABIC]). */
    val errorsNumbers: Int,
    val refNumbers: Int,
    val firstPartialLatency: List<Double>,
    val finalLatency: List<Double>,
    val speakerAcc: Double,
    val speakers: Int,
    val rtf: Double,
    /** Times a line already on screen changed its speaker letter (what readers notice). */
    val labelFlips: Int = 0,
)

fun runFile(
    stack: SherpaStack,
    truth: Truth,
    testdata: File,
    realTime: Boolean,
    /** Audio chunk handed to the engine at a time (320 = 20 ms, 1600 = 100 ms). */
    chunk: Int = stack.setup.chunkSamples,
    /** Pretend compute is free (latency then shows model + buffering only). */
    noCompute: Boolean = false,
    registry: tw.captions.core.VoiceRegistry? = null,
    /** Whole-sentence model that hears each finished line again (ADR-025); needs keepUtteranceAudioSec. */
    secondPass: SherpaOfflineAsr? = null,
    secondPassStats: SecondPassStats? = null,
    /** Regroup all lines by voice at the end (ADR-027): threshold, and fixed speaker count (0 = auto). */
    recluster: Pair<Float, Int>? = null,
    /**
     * Regroup like the app does (ADR-027): after every finished line, then hand the groups back to
     * the live clustering. Threshold, and fixed speaker count (0 = auto).
     */
    appRegroup: Pair<Float, Int>? = null,
    /** Speaker letters through [tw.captions.core.SpeakerPolicy] with this number of people (ADR-039). */
    policySpeakers: Int? = null,
): FileResult {
    val audio = readWav16k(File(testdata, "wavs/${truth.id}.wav"))
    val clusterer = SpeakerClusterer(stack.setup.speakerThreshold)
    val pipeline = stack.newPipeline(registry, clusterer)
    val shownLabel = mutableMapOf<Long, Int?>()
    var labelFlips = 0
    // Line joining (mergeGapSec) runs on the simulated listener clock, like the app's caption screen.
    // maxLines unbounded: long meetings have more than the screen's 200 lines, and all are scored.
    var clock = 0.0
    val assembler = CaptionAssembler(
        TextProcessor.default(converter = OpenCcTaiwan),
        maxLines = Int.MAX_VALUE,
        backgroundMode = if (stack.setup.hideBackground) tw.captions.core.BackgroundMode.HIDE else tw.captions.core.BackgroundMode.OFF,
        mergeGapSec = stack.setup.mergeGapSec,
        clockSec = { clock },
    )
    var wall = 0.0
    var busy = 0.0
    val utterances = mutableListOf<Utterance>()
    /** Caption line each utterance ended up on (several when the screen joins them). */
    val lineOf = mutableListOf<Int>()
    var uStartAudio = -1.0
    var uFirstPartial = -1.0
    val startNs = System.nanoTime()

    fun handle(events: List<TranscriptEvent>, audioTime: Double, at: Double) {
        clock = at
        for (e in events) {
            val linesBefore = assembler.state.lines.size
            val lastBefore = assembler.state.lines.lastOrNull()?.text
            assembler.onEvent(e)
            when (e) {
                is TranscriptEvent.Partial -> if (uStartAudio < 0) {
                    uStartAudio = audioTime
                    uFirstPartial = at
                }
                is TranscriptEvent.Final -> if (e.background && stack.setup.hideBackground) Unit else {
                    val audio = if (secondPass != null) pipeline.takeUtteranceAudio() else null
                    if (audio != null) {
                        val t0 = System.nanoTime()
                        val again = secondPass!!.recognize(audio)
                        if (System.getenv("SECOND_PASS_TRACE") != null) System.err.println("TRACE ${truth.id} ${String.format(java.util.Locale.ROOT, "%.2f", audio.size / 16000.0)}s | live=${e.text} | again=$again | kept=${tw.captions.core.SecondPass.choose(e.text, again) == null}")
                        secondPassStats?.seconds?.add((System.nanoTime() - t0) / 1e9)
                        secondPassStats?.audioSeconds?.add(audio.size / 16000.0)
                        val chosen = tw.captions.core.SecondPass.choose(e.text, again)
                        if (chosen != null) {
                            assembler.revise(assembler.lastFinalSeq, chosen)
                            secondPassStats?.let { it.replaced++ }
                        } else {
                            secondPassStats?.let { it.kept++ }
                        }
                    }
                    if (policySpeakers != null) tw.captions.core.SpeakerPolicy.afterFinal(assembler, clusterer, policySpeakers)
                    if (appRegroup != null) {
                        assembler.recluster(appRegroup.first, appRegroup.second)
                        clusterer.replaceProfiles(assembler.speakerProfiles())
                    }
                    assembler.state.lines.forEachIndexed { k, l ->
                        val id = assembler.lineId(k)
                        val now = l.speaker?.index
                        if (id in shownLabel && shownLabel[id] != now) labelFlips++
                        shownLabel[id] = now
                    }
                    val lines = assembler.state.lines
                    // This utterance's own text: a new line, or the part joined onto the last line.
                    // Empty results show nothing on screen and are not counted as lines.
                    val text = when {
                        lines.size > linesBefore -> lines.last().text
                        lastBefore != null && lines.isNotEmpty() && lines.last().text != lastBefore ->
                            lines.last().text.let { t -> if (t.startsWith(lastBefore)) t.removePrefix(lastBefore).trimStart('，', ' ') else t }
                        else -> null
                    }
                    if (text != null) {
                        utterances += Utterance(
                            text, e.speaker?.index,
                            if (uStartAudio < 0) audioTime else uStartAudio, audioTime,
                            if (uFirstPartial < 0) at else uFirstPartial, at,
                        )
                        lineOf += lines.lastIndex
                    }
                    uStartAudio = -1.0
                    uFirstPartial = -1.0
                }
                else -> {}
            }
        }
    }

    var i = 0
    while (i < audio.size) {
        val n = minOf(chunk, audio.size - i)
        val piece = audio.copyOfRange(i, i + n)
        i += n
        val arrival = i / 16000.0
        if (realTime) {
            val sleepMs = ((arrival * 1000) - (System.nanoTime() - startNs) / 1e6).toLong()
            if (sleepMs > 0) Thread.sleep(sleepMs)
        }
        val t0 = System.nanoTime()
        val events = pipeline.feed(piece)
        val proc = (System.nanoTime() - t0) / 1e9
        busy += proc
        wall = maxOf(wall, arrival) + if (noCompute) 0.0 else proc
        handle(events, arrival, wall)
    }
    val t0 = System.nanoTime()
    val tail = pipeline.flush()
    wall += (System.nanoTime() - t0) / 1e9
    handle(tail, audio.size / 16000.0, wall)

    if (recluster != null || appRegroup != null || policySpeakers != null) {
        val lines = (if (recluster != null) assembler.recluster(recluster.first, recluster.second) else assembler.state).lines
        for (k in utterances.indices) utterances[k] = utterances[k].copy(speaker = lines[lineOf[k]].speaker?.index)
    }
    for (k in utterances.indices) utterances[k] = utterances[k].copy(line = lineOf.getOrElse(k) { -1 })
    // References may be Simplified (AISHELL, AliMeeting); score both sides in Taiwan Traditional.
    val ref = truth.segments.flatMap { scoringTokens(OpenCcTaiwan.toTraditional(it.text)) }
    val hypText = assembler.state.lines.joinToString(" ") { it.text }
    val hyp = scoringTokens(hypText)
    val refNf = ref.filter { it !in FILLERS }
    val hypNf = hyp.filter { it !in FILLERS }
    val refNum = truth.segments.flatMap { scoringTokens(OpenCcTaiwan.toTraditional(it.text), NumberForm.ARABIC) }
    val hypNum = scoringTokens(hypText, NumberForm.ARABIC)

    // Latency per truth segment, using the utterances that best match it.
    val bySeg = utterances.groupBy { matchSegment(it, truth.segments) }
    val ttfp = mutableListOf<Double>()
    val fin = mutableListOf<Double>()
    // A single whole-file segment (lectures without timestamps) has no meaningful per-turn latency.
    if (truth.segments.size > 1) for ((idx, s) in truth.segments.withIndex()) {
        val us = bySeg[idx] ?: continue
        ttfp += us.minOf { it.firstPartialAt } - s.start
        fin += us.maxOf { it.finalAt } - s.end
    }
    return FileResult(
        truth, utterances, hypText, editDistance(ref, hyp), ref.size, editDistance(refNf, hypNf), refNf.size,
        editDistance(refNum, hypNum), refNum.size, ttfp, fin,
        if (truth.segments.any { it.speaker == "?" }) Double.NaN else speakerAccuracy(utterances, truth.segments),
        utterances.mapNotNull { it.speaker }.distinct().size,
        busy / (audio.size / 16000.0),
        labelFlips,
    )
}

/** Filler sounds that captions (and subtitle editors) often drop; ignored by the "no fillers" CER. */
val FILLERS = setOf("嗯", "啊", "呃", "欸", "誒", "喔", "哦", "唉", "哎", "噢", "呀", "啦", "嘛", "um", "uh")

fun decodeAll(stack: SherpaStack, audio: FloatArray): String {
    val p = stack.newPipeline()
    val texts = mutableListOf<String>()
    var i = 0
    while (i < audio.size) {
        val n = minOf(1600, audio.size - i)
        p.feed(audio.copyOfRange(i, i + n)).filterIsInstance<TranscriptEvent.Final>().forEach { texts += it.text }
        i += n
    }
    repeat(10) { p.feed(FloatArray(1600)).filterIsInstance<TranscriptEvent.Final>().forEach { texts += it.text } }
    p.flush().filterIsInstance<TranscriptEvent.Final>().forEach { texts += it.text }
    return TextProcessor.default(converter = OpenCcTaiwan).process(texts.joinToString(" "))
}

private fun f1(x: Double) = if (x.isNaN()) "–" else String.format(Locale.ROOT, "%.1f", x)
private fun f2(x: Double) = if (x.isNaN()) "–" else String.format(Locale.ROOT, "%.2f", x)
private fun pct(x: Double) = if (x.isNaN()) "–" else String.format(Locale.ROOT, "%.1f%%", 100 * x)

private fun errRate(rs: List<FileResult>) = if (rs.isEmpty()) Double.NaN else rs.sumOf { it.errors }.toDouble() / rs.sumOf { it.refTokens }.coerceAtLeast(1)

private fun errRateNoFiller(rs: List<FileResult>) = if (rs.isEmpty()) Double.NaN else rs.sumOf { it.errorsNoFiller }.toDouble() / rs.sumOf { it.refNoFiller }.coerceAtLeast(1)

private fun errRateNumbers(rs: List<FileResult>) = if (rs.isEmpty()) Double.NaN else rs.sumOf { it.errorsNumbers }.toDouble() / rs.sumOf { it.refNumbers }.coerceAtLeast(1)

private fun speakerAcc(rs: List<FileResult>): Double {
    val w = rs.filter { !it.speakerAcc.isNaN() }
    if (w.isEmpty()) return Double.NaN
    return w.sumOf { it.speakerAcc * it.refTokens } / w.sumOf { it.refTokens }.coerceAtLeast(1)
}

private fun conditionOf(t: Truth) = if (t.noise == "clean") "clean" else "${t.noise} ${t.snr} dB"

fun report(results: List<Pair<EngineSetup, List<FileResult>>>, extra: Map<AsrModel, List<Pair<String, String>>>, realTime: Boolean): String = buildString {
    val conditions = listOf("clean", "babble 10 dB", "cafe 10 dB", "babble 5 dB", "cafe 5 dB")
    appendLine("# Offline engine benchmark (sherpa-onnx)")
    appendLine()
    appendLine(configLine(results.first().first) + " Other rows change only what their label says.")
    appendLine()
    appendLine("Generated by `:desktop` on ${LocalDate.now()} (${System.getProperty("os.name")}, ${Runtime.getRuntime().availableProcessors()} logical CPUs, " +
        "${if (realTime) "real-time playback" else "simulated real-time clock"}). Regenerate with:")
    appendLine()
    appendLine("```")
    appendLine("pwsh -File testdata/generate.ps1           # synthetic dialogs + noisy variants")
    appendLine("./gradlew :desktop:run --args=\"--models <dir with sherpa-onnx models>\"")
    appendLine("```")
    appendLine()
    appendLine("Test set: ${results.first().second.map { it.truth.dialog }.distinct().size} synthetic dialogs spoken by Windows TTS voices " +
        "(zh-TW: Yating, Hanhan, Zhiwei; en: Zira, David, Mark), 2–3 speakers each, 0.6–1.1 s pauses between turns, " +
        "each in clean, babble and café noise at 10 and 5 dB SNR. Audio is streamed in ${results.first().first.chunkSamples * 1000 / 16000} ms chunks.")
    appendLine()
    appendLine("**Metrics.** *Error rate*: character error rate for Chinese (after Traditional conversion), word error rate for English, " +
        "mixed for code-switching; punctuation ignored. *(numbers)*: the same after writing numbers one way on both sides (一百二十 = 120). *First partial*: time from when a speaker starts until the first caption text appears. " +
        "*Final*: time from when they stop until the caption line is finished (and gets its final speaker tag). " +
        "*Speaker*: share of caption characters with the right speaker tag (best one-to-one mapping of anonymous labels). " +
        "*RTF*: compute time / audio time for the whole pipeline (ASR + VAD + speaker embeddings) on this PC.")
    appendLine()
    appendLine("## Summary")
    appendLine()
    appendLine("| Configuration | Files | zh error clean | zh error clean (numbers) | zh error 10 dB | zh error 5 dB | en WER clean | en WER 10 dB | First partial p50 / p90 (s) | Final p50 / p90 (s) | Speaker clean | Speaker noisy | RTF |")
    appendLine("|---|---|---|---|---|---|---|---|---|---|---|---|---|")
    for ((setup, rs) in results) {
        fun sel(lang: String, vararg cond: String) = rs.filter { it.truth.language.startsWith(lang) && conditionOf(it.truth).let { c -> cond.any { c.endsWith(it) } } }
        val ttfp = rs.filter { it.truth.noise == "clean" }.flatMap { it.firstPartialLatency }
        val fin = rs.filter { it.truth.noise == "clean" }.flatMap { it.finalLatency }
        val noisy = rs.filter { it.truth.noise != "clean" }
        appendLine(
            "| ${setup.label} | ${rs.size} | ${pct(errRate(sel("zh", "clean")))} | ${pct(errRateNumbers(sel("zh", "clean")))} | ${pct(errRate(sel("zh", "10 dB")))} | ${pct(errRate(sel("zh", "5 dB")))} | " +
                "${pct(errRate(sel("en", "clean")))} | ${pct(errRate(sel("en", "10 dB")))} | " +
                "${f2(percentile(ttfp, 50.0))} / ${f2(percentile(ttfp, 90.0))} | ${f2(percentile(fin, 50.0))} / ${f2(percentile(fin, 90.0))} | " +
                "${pct(speakerAcc(rs.filter { it.truth.noise == "clean" }))} | ${if (noisy.isEmpty()) "–" else pct(speakerAcc(noisy))} | " +
                "${f2(rs.sumOf { it.rtf * it.truth.duration } / rs.sumOf { it.truth.duration })} |",
        )
    }
    appendLine()
    appendLine("Latency columns use the clean files. Empty cells mean that configuration was only run on part of the set.")
    appendLine()

    val (mainSetup, main) = results.first()
    appendLine("## By condition — ${mainSetup.label}")
    appendLine()
    appendLine("| Condition | zh error | en WER | First partial p50 (s) | Final p50 (s) | Speaker accuracy |")
    appendLine("|---|---|---|---|---|---|")
    for (c in conditions) {
        val rs = main.filter { conditionOf(it.truth) == c }
        if (rs.isEmpty()) continue
        appendLine(
            "| $c | ${pct(errRate(rs.filter { it.truth.language.startsWith("zh") }))} | ${pct(errRate(rs.filter { it.truth.language.startsWith("en") }))} | " +
                "${f2(percentile(rs.flatMap { it.firstPartialLatency }, 50.0))} | ${f2(percentile(rs.flatMap { it.finalLatency }, 50.0))} | ${pct(speakerAcc(rs))} |",
        )
    }
    appendLine()
    appendLine("## Per file — ${mainSetup.label}")
    appendLine()
    appendLine("| File | Error | Speakers found / true | Speaker accuracy | Captions (speaker: text) |")
    appendLine("|---|---|---|---|---|")
    for (r in main) {
        val truthSpeakers = r.truth.segments.map { it.speaker }.distinct().size
        val caps = r.utterances.joinToString(" / ") { "${it.speaker?.let { s -> ('A' + s).toString() } ?: "?"}: ${it.text}" }.replace("|", "\\|")
        appendLine("| ${r.truth.id} | ${pct(r.errors.toDouble() / r.refTokens)} | ${r.speakers} / $truthSpeakers | ${pct(r.speakerAcc)} | $caps |")
    }
    appendLine()
    appendLine("## Model test wavs (no ground truth; decoded text only)")
    appendLine()
    for ((m, list) in extra) {
        if (list.isEmpty()) continue
        appendLine("**${m.name}**")
        appendLine()
        for ((name, text) in list) appendLine("- `$name`: $text")
        appendLine()
    }
}

internal fun datasetOf(t: Truth) = t.dialog.substringBefore('_')

/** Taiwan-accent sets first: they decide model choice. */
private val DATASETS = linkedMapOf(
    "cvtw" to "Taiwan · Common Voice zh-TW (read)",
    "yttw" to "Taiwan · YouTube CC talks (real-life)",
    "ml2021" to "Taiwan · NTU ML lectures (real-life)",
    "aishell1" to "Mainland · AISHELL-1 (read)",
    "alimeeting" to "Mainland · AliMeeting (far-field meetings)",
)

/** Report for real recordings (AISHELL-1, AliMeeting). */
fun realReport(results: List<Pair<EngineSetup, List<FileResult>>>, realTime: Boolean): String = buildString {
    appendLine("# Offline engine on real speech (sherpa-onnx)")
    appendLine()
    appendLine(configLine(results.first().first) + " Other rows change only what their label says.")
    appendLine()
    appendLine("Generated by `:desktop` on ${LocalDate.now()} (${System.getProperty("os.name")}, ${Runtime.getRuntime().availableProcessors()} logical CPUs, " +
        "${if (realTime) "real-time playback" else "simulated real-time clock"}). Same metrics as [benchmark.md](benchmark.md). Regenerate with:")
    appendLine()
    appendLine("```")
    appendLine("bash testdata/real/download_real.sh datasets      # ~3.6 GB")
    appendLine("python testdata/real/prepare_real.py datasets")
    appendLine("./gradlew :desktop:run --args=\"--models <model dir> --real datasets/prepared\"")
    appendLine("```")
    appendLine()
    appendLine("## Datasets")
    appendLine()
    appendLine("| Dataset | License | What we use |")
    appendLine("|---|---|---|")
    appendLine("| [AISHELL-1](https://www.openslr.org/33/) | Apache 2.0 | Test-set speakers S0764, S0765, S0901, S0912: clean read Mandarin (mainland accent), close mic. Utterances are joined into sessions of 12 that alternate between two real speakers with 0.7–1.0 s pauses. |")
    appendLine("| [AliMeeting](https://www.openslr.org/119/) Eval | CC BY-SA 4.0 | 8 real meetings, 2–4 people, far-field 8-mic array (channel 0 only), first 10 minutes of each. Overlapping speech, room reverberation, natural pauses and fillers. |")
    appendLine()
    appendLine("Audio is not stored in git; only the download and preparation scripts are (testdata/real).")
    appendLine()
    appendLine("## Summary")
    appendLine()
    appendLine("*CER* is raw; *CER (numbers)* first writes numbers one way on both sides (一百二十 = 120, each digit one token), so 120 vs 一百二十 is not an error.")
    appendLine()
    appendLine("| Configuration | Dataset | Sessions | Minutes | CER | CER (numbers) | CER (no fillers) | First partial p50 / p90 (s) | Final p50 / p90 (s) | Speaker accuracy | Speakers found / true (avg) | RTF |")
    appendLine("|---|---|---|---|---|---|---|---|---|---|---|---|")
    for ((setup, rs) in results) {
        val groups = rs.groupBy { datasetOf(it.truth) }
        for (ds in DATASETS.keys.filter { it in groups } + groups.keys.filter { it !in DATASETS }) {
            val group = groups.getValue(ds)
            // Subtitle cue times are editorial (cues often appear before or after the words), so they
            // cannot time captions; latency for that set is left out.
            val timed = ds != "yttw"
            val ttfp = if (timed) group.flatMap { it.firstPartialLatency } else emptyList()
            val fin = if (timed) group.flatMap { it.finalLatency } else emptyList()
            val found = group.map { it.speakers }.average()
            val truthN = group.map { r -> r.truth.segments.map { it.speaker }.filter { it != "?" }.distinct().size }.average().takeIf { it > 0 } ?: Double.NaN
            appendLine(
                "| ${setup.label} | ${DATASETS[ds] ?: ds} | ${group.size} | ${f1(group.sumOf { it.truth.duration } / 60)} | ${pct(errRate(group))} | ${pct(errRateNumbers(group))} | ${pct(errRateNoFiller(group))} | " +
                    "${f2(percentile(ttfp, 50.0))} / ${f2(percentile(ttfp, 90.0))} | ${f2(percentile(fin, 50.0))} / ${f2(percentile(fin, 90.0))} | " +
                    "${pct(speakerAcc(group))} | ${f1(found)} / ${f1(truthN)} | ${f2(group.sumOf { it.rtf * it.truth.duration } / group.sumOf { it.truth.duration })} |",
            )
        }
    }
    appendLine()
    val (mainSetup, main) = results.first()
    val meetings = main.filter { datasetOf(it.truth) == "alimeeting" }
    if (meetings.isNotEmpty()) {
        appendLine("## Overlapping speech (AliMeeting)")
        appendLine()
        appendLine("Per meeting, sorted by how much of the speech has two or more people talking at once. The engine has one recognizer, " +
            "so overlapped speech comes out as one mixed line at best.")
        appendLine()
        appendLine("| Meeting | Share of speech with 2+ people talking | CER | Speaker accuracy | Speakers found / true |")
        appendLine("|---|---|---|---|---|")
        for (r in meetings.sortedBy { overlapShare(it.truth) }) {
            appendLine("| ${r.truth.id.removePrefix("alimeeting_")} | ${pct(overlapShare(r.truth))} | ${pct(r.errors.toDouble() / r.refTokens)} | ${pct(r.speakerAcc)} | " +
                "${r.speakers} / ${r.truth.segments.map { it.speaker }.distinct().size} |")
        }
        appendLine()
    }
    appendLine("## Per session — ${mainSetup.label}")
    appendLine()
    appendLine("| Session | Minutes | CER | Speakers found / true | Speaker accuracy | First captions |")
    appendLine("|---|---|---|---|---|---|")
    for (r in main) {
        val caps = r.utterances.take(6).joinToString(" / ") { "${it.speaker?.let { s -> ('A' + s).toString() } ?: "?"}: ${it.text}" }.replace("|", "\\|")
        appendLine("| ${r.truth.id} | ${f1(r.truth.duration / 60)} | ${pct(r.errors.toDouble() / r.refTokens)} | ${r.speakers} / ${r.truth.segments.map { it.speaker }.distinct().size} | ${pct(r.speakerAcc)} | $caps |")
    }
}
