package tw.captions.desktop

import java.io.File
import java.time.LocalDate
import java.util.Locale

/**
 * `--decode-sweep` (ADR-048): decoding options for the offline X-ASR engine that might show text
 * sooner or get more of it right, against the app's greedy decoding.
 *
 * - Blank penalty: makes the transducer less willing to output "nothing yet" each frame, so
 *   characters may come out earlier; too much inserts extra characters.
 * - A built-in list of common Taiwan words (testdata/hotwords/taiwan.txt) as hotwords, written the
 *   way ADR-038 found works (Simplified, one token per character).
 *
 * Datasets: real Taiwan-accent speech ([realDir], zh-TW only), TTS dialogs in [testdata] (clean and
 * noisy, zh-TW only) and the names set ([namesDir], with the names vocabulary to check that the
 * built-in list does not crowd out the user's own words). Latency counts compute as zero so setups
 * can run side by side; RTF is measured but shared CPUs make it approximate.
 */
fun decodeSweep(modelsDir: File, realDir: File, testdata: File, namesDir: File, taiwanList: File, namesVocabulary: File, out: File, quick: Boolean) {
    data class Set(val name: String, val dir: File, val files: List<Truth>)
    fun take(l: List<Truth>) = if (quick) l.groupBy { datasetOf(it) }.values.flatMap { it.take(4) } else l
    val sets = listOf(
        Set("real", realDir, take(loadTruths(realDir).filter { it.language == "zh-TW" })),
        Set("tts", testdata, take(loadTruths(testdata).filter { it.language == "zh-TW" })),
        Set("names", namesDir, take(loadTruths(namesDir))),
    ).filter { it.files.isNotEmpty() }
    require(sets.isNotEmpty()) { "no test data found" }
    val listWords = words(taiwanList)
    val nameWords = words(namesVocabulary)

    val base = EngineSetup(modelsDir)
    val tw = base.copy(hotwords = taiwanList, hotwordsSimplified = true, hotwordsSpaced = true)
    val both = File.createTempFile("taiwan-plus-names", ".txt").apply {
        writeText((listWords + nameWords).distinct().joinToString("\n"), Charsets.UTF_8)
        deleteOnExit()
    }
    val setups = listOf(
        "Greedy (app today)" to base,
        "Greedy, blank penalty 0.5" to base.copy(blankPenalty = 0.5f),
        "Greedy, blank penalty 1.0" to base.copy(blankPenalty = 1.0f),
        "Greedy, blank penalty 2.0" to base.copy(blankPenalty = 2.0f),
        "Beam search, no hotwords" to base.copy(beamSearch = true),
        "Taiwan word list, score 1.5" to tw,
        "Taiwan word list, score 2.5" to tw.copy(hotwordsScore = 2.5f),
        "Taiwan word list, score 4.0" to tw.copy(hotwordsScore = 4.0f),
        "Names vocabulary only, score 4.0 (app with 自訂詞彙)" to base.copy(hotwords = namesVocabulary, hotwordsSimplified = true, hotwordsSpaced = true, hotwordsScore = 4.0f),
        "Taiwan list + names vocabulary, score 4.0" to tw.copy(hotwords = both, hotwordsScore = 4.0f),
    ).filter { (label, _) -> System.getenv("DECODE_ONLY")?.let { only -> only.split(',').any { label.contains(it.trim()) } } ?: true }

    val threads = (System.getenv("DECODE_PARALLEL")?.toIntOrNull() ?: 3).coerceAtLeast(1)
    val pool = java.util.concurrent.Executors.newFixedThreadPool(threads)
    val rows = setups.map { (label, s) ->
        pool.submit<Pair<String, Map<String, List<FileResult>>?>> {
            System.err.println("== $label")
            label to runCatching {
                SherpaStack(s).use { st -> sets.associate { set -> set.name to set.files.map { runFile(st, it, set.dir, false, noCompute = true) } } }
            }.onFailure { System.err.println("   $label failed: ${it.message}") }.getOrNull()
        }
    }.map { it.get() }
    pool.shutdown()

    fun pct(x: Double) = if (x.isNaN()) "–" else String.format(Locale.ROOT, "%.1f%%", 100 * x)
    fun f2(x: Double) = if (x.isNaN()) "–" else String.format(Locale.ROOT, "%.2f", x)
    fun cer(rs: List<FileResult>) = if (rs.isEmpty()) Double.NaN else rs.sumOf { it.errors }.toDouble() / rs.sumOf { it.refTokens }.coerceAtLeast(1)
    fun count(text: String, w: String): Int {
        var n = 0
        var i = text.indexOf(w)
        while (i >= 0) { n++; i = text.indexOf(w, i + w.length) }
        return n
    }
    /** Words from [list] in the captions beyond how often the reference has them. */
    fun inserted(rs: List<FileResult>, list: List<String>) = rs.sumOf { f ->
        val ref = OpenCcTaiwan.toTraditional(f.truth.segments.joinToString("") { it.text })
        list.sumOf { w -> maxOf(0, count(f.captionText, w) - count(ref, w)) }
    }
    fun hits(rs: List<FileResult>, list: List<String>): Pair<Int, Int> {
        var refN = 0
        var hit = 0
        for (f in rs) {
            val ref = OpenCcTaiwan.toTraditional(f.truth.segments.joinToString("") { it.text })
            for (w in list) { val r = count(ref, w); refN += r; hit += minOf(r, count(f.captionText, w)) }
        }
        return hit to refN
    }

    out.parentFile?.mkdirs()
    out.writeText(buildString {
        appendLine("# Decoding options: blank penalty and a built-in Taiwan word list")
        appendLine()
        appendLine("Generated by `:desktop --decode-sweep` on ${LocalDate.now()} (${System.getProperty("os.name")}, ${Runtime.getRuntime().availableProcessors()} logical CPUs). ${configLine(base)}")
        appendLine()
        appendLine("Latency counts compute as zero (model and endpointing only), so setups ran ${threads} at a time; RTF is approximate. " +
            "Taiwan list: ${listWords.size} words (${taiwanList.name}). Names vocabulary: ${nameWords.size} words.")
        appendLine()
        for (set in sets) {
            val groups = set.files.groupBy { if (set.name == "tts") "${datasetOf(it)} · ${it.noise}" else datasetOf(it) }.keys
            appendLine("## ${set.name} (${set.files.size} files: ${groups.joinToString(", ")})")
            appendLine()
            appendLine("| Decoding | CER | First text p50 / p90 (s) | Line final p50 (s) | Taiwan-list words inserted | Names right | RTF |")
            appendLine("|---|---|---|---|---|---|---|")
            for ((label, r) in rows) {
                val rs = r?.get(set.name)
                if (rs == null) { appendLine("| $label (failed) | – | – | – | – | – | – |"); continue }
                val first = rs.flatMap { it.firstPartialLatency }
                val (h, n) = hits(rs, nameWords)
                appendLine(
                    "| $label | ${pct(cer(rs))} | ${f2(percentile(first, 50.0))} / ${f2(percentile(first, 90.0))} | ${f2(percentile(rs.flatMap { it.finalLatency }, 50.0))} | " +
                        "${inserted(rs, listWords)} | ${if (n == 0) "–" else "$h / $n"} | ${f2(rs.sumOf { it.rtf * it.truth.duration } / rs.sumOf { it.truth.duration })} |",
                )
            }
            if (set.name != "names") {
                appendLine()
                appendLine("CER by group:")
                appendLine()
                val keys = set.files.map { if (set.name == "tts") "${datasetOf(it)} · ${it.noise}" else datasetOf(it) }.distinct()
                appendLine("| Decoding | " + keys.joinToString(" | ") + " |")
                appendLine("|---|" + keys.joinToString("") { "---|" })
                for ((label, r) in rows) {
                    val rs = r?.get(set.name) ?: continue
                    val g = rs.groupBy { if (set.name == "tts") "${datasetOf(it.truth)} · ${it.truth.noise}" else datasetOf(it.truth) }
                    appendLine("| $label | " + keys.joinToString(" | ") { pct(cer(g[it].orEmpty())) } + " |")
                }
            }
            appendLine()
        }
    })
    File(out.path.removeSuffix(".md") + "-captions.txt").writeText(
        rows.joinToString("\n\n") { (label, r) ->
            "== $label\n" + (r?.get("names").orEmpty() + r?.get("tts").orEmpty()).joinToString("\n") { "${it.truth.id}: ${it.captionText}" }
        },
        Charsets.UTF_8,
    )
    System.err.println("wrote $out")
}

private fun words(f: File) = f.readLines(Charsets.UTF_8).map { it.trim().removePrefix("﻿") }.filter { it.isNotEmpty() && !it.startsWith("#") }
