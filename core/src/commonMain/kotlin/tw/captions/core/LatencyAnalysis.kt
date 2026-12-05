package tw.captions.core

/*
 * 延遲顯示與 App 內分析 (ADR-049), on top of the latency log (ADR-046).
 * - [LiveLatency]: the delay of each caption line while listening, for the small number in the
 *   corner of a line and the average / slowest of this session.
 * - [LatencyAnalysis]: what tools/latency/latency_report.py printed, now worked out on the phone
 *   from the saved logs: per engine, per network, a histogram and the slow moments.
 * Only looks at the numbers. Nothing here changes which engine runs (ADR-046).
 */

/**
 * The delay of each line while listening: how long from speaking until the line's first text
 * showed up (the "first" sample of [LatencyRecorder]). Offline engines only measure the phone's
 * own waiting, so their numbers are small and not comparable with the cloud (see ADR-046).
 */
class LiveLatency {
    private val byLine = LinkedHashMap<Long, Double>()
    private var count = 0
    private var sum = 0.0

    /** Delay of the line still in progress (its first text), seconds; null before it starts. */
    var pendingSec: Double? = null
        private set

    /** Slowest first text this session, seconds. */
    var maxSec: Double? = null
        private set

    val lines: Int get() = count
    val averageSec: Double? get() = if (count == 0) null else sum / count

    /** A sample from [LatencyRecorder.record]: the first text of a line opens it. */
    fun onSample(sample: LatencySample?) {
        if (sample == null || !sample.first) return
        pendingSec = sample.lagSec
        count++
        sum += sample.lagSec
        maxSec = maxOf(maxSec ?: sample.lagSec, sample.lagSec)
    }

    /**
     * The line in progress was finished and is now the caption line [lineId]. A line that joined
     * the previous one (same speaker, short pause) keeps the delay of its own first words only if
     * that line had none yet.
     */
    fun onLineFinished(lineId: Long) {
        val lag = pendingSec ?: return
        pendingSec = null
        if (lineId < 0 || byLine.containsKey(lineId)) return
        byLine[lineId] = lag
        while (byLine.size > MAX_LINES) byLine.remove(byLine.keys.first())
    }

    /** Delay of a finished caption line, seconds, or null when it is not known. */
    fun lineSec(lineId: Long): Double? = byLine[lineId]

    /** Captions cleared: drop line numbers, keep the session's average and slowest. */
    fun clearLines() {
        byLine.clear()
        pendingSec = null
    }

    /** New listening session. */
    fun reset() {
        clearLines()
        count = 0
        sum = 0.0
        maxSec = null
    }

    companion object {
        private const val MAX_LINES = 400

        /** "0.8s", the corner label of a caption line. */
        fun label(sec: Double): String = "${(sec * 10).let { kotlin.math.round(it) / 10 }}s"
    }
}

/** First-text delays of a group of lines (an engine, a network, everything). */
data class LatencyGroup(
    /** Engine id or network name, as stored in the log. */
    val key: String,
    /** Display name in Chinese. */
    val name: String,
    val sessions: Int,
    val lines: Int,
    val medianSec: Double?,
    val p90Sec: Double?,
    val maxSec: Double?,
    /** Share of lines whose first text took [LatencySummary.SLOW_SEC] or more, 0..1. */
    val slowShare: Double,
)

/** One bar of the delay histogram: lines whose first text took [fromSec] up to [toSec] (null: no upper end). */
data class LatencyBucket(val fromSec: Double, val toSec: Double?, val lines: Int, val share: Double) {
    val label: String get() = if (toSec == null) "${fmt(fromSec)} 秒以上" else "${fmt(fromSec)}–${fmt(toSec)} 秒"

    private fun fmt(x: Double) = if (x == kotlin.math.floor(x)) x.toInt().toString() else x.toString()
}

/** A stretch where captions were slow, with where the time went. */
data class SlowMoment(
    val atMs: Long,
    val engine: String,
    /** How long the slow stretch lasted, seconds (0 for a single caption update). */
    val lastedSec: Double,
    val worstSec: Double,
    /** Part of [worstSec] still waiting on the phone. */
    val phoneSec: Double,
    /** Part of [worstSec] after the audio left the phone (network and service); null offline. */
    val afterSentSec: Double?,
    val network: String,
) {
    val onPhone: Boolean get() = phoneSec >= worstSec / 2
    val place: String get() = if (onPhone) "卡在手機" else "卡在網路或雲端"
}

/** Everything the in-app analysis screen shows, from all saved sessions. */
data class LatencyReport(
    val sessions: Int,
    val minutes: Double,
    val lines: Int,
    val overall: LatencyGroup?,
    val byEngine: List<LatencyGroup>,
    /** Cloud engines only: offline lines are not affected by the network. */
    val byNetwork: List<LatencyGroup>,
    val histogram: List<LatencyBucket>,
    /** Slowest stretches first. */
    val slowMoments: List<SlowMoment>,
    /** Plain-language conclusions, most useful first. */
    val findings: List<String>,
)

/** Delay of one session over time, for the small chart in its details. */
data class LatencyPoint(val elapsedSec: Double, val lagSec: Double, val backlogSec: Double, val first: Boolean)

object LatencyAnalysis {
    /** Histogram edges, seconds. */
    val EDGES = listOf(0.0, 0.5, 1.0, 1.5, 2.0, 3.0, 5.0)

    fun engineName(id: String): String = when {
        id == "azure" -> "Azure 雲端"
        id == "dual-azure" -> "雙軌（離線＋Azure）"
        id.startsWith("sherpa") -> "離線"
        id.isEmpty() -> "未知引擎"
        else -> id
    }

    fun networkName(n: String): String = when (n) {
        "wifi" -> "Wi-Fi"
        "cellular" -> "行動網路"
        "ethernet" -> "有線網路"
        "none" -> "沒有網路"
        else -> "其他"
    }

    /** Offline-only sessions measure the phone's waiting, not the model (ADR-046). */
    fun phoneOnly(s: LatencySession): Boolean = s.samples.all { it.resultEndSec == null }

    /** Every update that counts, in order, for [session]'s chart. */
    fun timeline(session: LatencySession, maxPoints: Int = 600): List<LatencyPoint> {
        val live = session.samples.filter(Latency::counts)
        if (live.size <= maxPoints) return live.map { LatencyPoint(it.elapsedSec, it.lagSec, it.backlogSec, it.first) }
        // Keep the shape (and every slow point) when thinning a long session.
        val step = live.size.toDouble() / maxPoints
        val out = ArrayList<LatencyPoint>(maxPoints)
        var i = 0.0
        while (i < live.size) {
            val chunk = live.subList(i.toInt(), minOf(live.size, (i + step).toInt().coerceAtLeast(i.toInt() + 1)))
            val worst = chunk.maxBy { it.lagSec }
            out += LatencyPoint(worst.elapsedSec, worst.lagSec, worst.backlogSec, chunk.any { it.first })
            i += step
        }
        return out
    }

    /** Slow stretches of one session (runs of updates at or above [slowSec]). */
    fun slowMoments(session: LatencySession, slowSec: Double = LatencySummary.SLOW_SEC): List<SlowMoment> {
        val out = ArrayList<SlowMoment>()
        var run = ArrayList<LatencySample>()
        fun close() {
            if (run.isEmpty()) return
            val worst = run.maxBy { it.lagSec }
            out += SlowMoment(
                atMs = run.first().atMs,
                engine = session.engine,
                lastedSec = (run.last().atMs - run.first().atMs) / 1000.0,
                worstSec = worst.lagSec,
                phoneSec = worst.backlogSec,
                afterSentSec = worst.resultEndSec?.let { (worst.lagSec - worst.backlogSec).coerceAtLeast(0.0) },
                network = worst.network,
            )
            run = ArrayList()
        }
        for (s in session.samples) {
            if (!Latency.counts(s)) continue
            if (s.lagSec >= slowSec) run += s else close()
        }
        close()
        return out
    }

    private fun group(key: String, name: String, sessions: Int, firsts: List<Double>, slowSec: Double): LatencyGroup {
        val sorted = firsts.sorted()
        return LatencyGroup(
            key = key,
            name = name,
            sessions = sessions,
            lines = sorted.size,
            medianSec = Latency.percentile(sorted, 0.5),
            p90Sec = Latency.percentile(sorted, 0.9),
            maxSec = sorted.lastOrNull(),
            slowShare = if (sorted.isEmpty()) 0.0 else sorted.count { it >= slowSec } / sorted.size.toDouble(),
        )
    }

    private fun firsts(s: LatencySession) = s.samples.filter { it.first }.map { it.lagSec }

    fun histogram(firsts: List<Double>): List<LatencyBucket> {
        val total = firsts.size
        return EDGES.indices.map { i ->
            val from = EDGES[i]
            val to = EDGES.getOrNull(i + 1)
            val n = firsts.count { it >= from && (to == null || it < to) }
            LatencyBucket(from, to, n, if (total == 0) 0.0 else n / total.toDouble())
        }
    }

    /**
     * The analysis of [sessions] (any order). [sinceMs] keeps only sessions started at or after it
     * (0: all of them).
     */
    fun analyze(
        sessions: List<LatencySession>,
        sinceMs: Long = 0L,
        slowSec: Double = LatencySummary.SLOW_SEC,
    ): LatencyReport {
        val picked = sessions.filter { it.samples.isNotEmpty() && it.startedAtMs >= sinceMs }
        val allFirsts = picked.flatMap(::firsts)
        val byEngine = picked.groupBy { it.engine }.map { (id, ss) ->
            group(id, engineName(id), ss.size, ss.flatMap(::firsts), slowSec)
        }.sortedByDescending { it.lines }
        val cloud = picked.filterNot(::phoneOnly)
        val byNetwork = cloud.flatMap { s -> s.samples.filter { it.first } }
            .groupBy { it.network }
            .map { (net, xs) ->
                group(net, networkName(net), cloud.count { s -> s.samples.any { it.first && it.network == net } }, xs.map { it.lagSec }, slowSec)
            }.sortedByDescending { it.lines }
        val moments = picked.flatMap { slowMoments(it, slowSec) }.sortedByDescending { it.worstSec }
        val report = LatencyReport(
            sessions = picked.size,
            minutes = picked.sumOf { it.durationSec } / 60.0,
            lines = allFirsts.size,
            overall = if (allFirsts.isEmpty()) null else group("all", "全部", picked.size, allFirsts, slowSec),
            byEngine = byEngine,
            byNetwork = byNetwork,
            histogram = histogram(allFirsts),
            slowMoments = moments,
            findings = emptyList(),
        )
        return report.copy(findings = findings(report, picked, slowSec))
    }

    private fun sec(x: Double?) = x?.let { "${kotlin.math.round(it * 10) / 10} 秒" } ?: "—"

    private fun pct(x: Double) = "${kotlin.math.round(x * 100).toInt()}%"

    private fun findings(r: LatencyReport, sessions: List<LatencySession>, slowSec: Double): List<String> {
        if (r.lines == 0) return emptyList()
        val out = ArrayList<String>()
        val o = r.overall!!
        out += "共 ${r.sessions} 次、${r.lines} 句：每句開口到出字一般 ${sec(o.medianSec)}，九成在 ${sec(o.p90Sec)} 以內，最慢 ${sec(o.maxSec)}。"
        val slowLines = (o.slowShare * o.lines).let { kotlin.math.round(it).toInt() }
        out += if (slowLines == 0) "沒有一句慢到 ${slowSec.toInt()} 秒以上。"
        else "慢到 ${slowSec.toInt()} 秒以上的有 $slowLines 句（${pct(o.slowShare)}）。"

        val cloudGroups = r.byEngine.filter { g -> sessions.any { it.engine == g.key && !phoneOnly(it) } && g.lines >= MIN_LINES }
        val offlineGroups = r.byEngine.filter { g -> sessions.filter { it.engine == g.key }.all(::phoneOnly) }
        cloudGroups.forEach { g ->
            out += "${g.name}：一般 ${sec(g.medianSec)}，九成 ${sec(g.p90Sec)} 以內，最慢 ${sec(g.maxSec)}（${g.lines} 句）。"
        }
        if (offlineGroups.isNotEmpty()) {
            out += "離線只量得到手機來不及處理的時間（不含模型本身約 0.9 秒），不能直接和雲端比。"
        }

        if (r.slowMoments.isNotEmpty()) {
            val phone = r.slowMoments.count { it.onPhone }
            val net = r.slowMoments.size - phone
            out += when {
                net == 0 -> "${r.slowMoments.size} 段變慢都卡在手機（聲音還沒送出或還沒處理完），可能是手機太忙或省電。"
                phone == 0 -> "${r.slowMoments.size} 段變慢都卡在聲音送出手機之後（網路或雲端服務），手機本身跟得上。"
                else -> "${r.slowMoments.size} 段變慢：$net 段卡在網路或雲端，$phone 段卡在手機。"
            }
            val oneOff = r.slowMoments.count { it.lastedSec < 5 }
            if (oneOff == r.slowMoments.size && r.slowMoments.size <= 3) {
                out += "變慢都是偶發、很快恢復，比較像網路或服務瞬間卡住，不是一直慢。"
            }
        }

        val nets = r.byNetwork.filter { it.lines >= MIN_LINES }
        if (nets.size >= 2) {
            val fast = nets.minBy { it.medianSec ?: Double.MAX_VALUE }
            val slow = nets.maxBy { it.medianSec ?: 0.0 }
            val diff = (slow.medianSec ?: 0.0) - (fast.medianSec ?: 0.0)
            out += if (diff >= 0.2) "雲端用${slow.name}比${fast.name}一般慢 ${sec(diff)}。"
            else "雲端用${fast.name}和${slow.name}差不多（相差不到 0.2 秒）。"
        }

        // Is it getting worse? Compare the newer half of the cloud sessions with the older half.
        val cloudSessions = sessions.filterNot(::phoneOnly).sortedBy { it.startedAtMs }
        if (cloudSessions.size >= 4) {
            val half = cloudSessions.size / 2
            val old = Latency.percentile(cloudSessions.take(half).flatMap(::firsts).sorted(), 0.5)
            val new = Latency.percentile(cloudSessions.drop(half).flatMap(::firsts).sorted(), 0.5)
            if (old != null && new != null && kotlin.math.abs(new - old) >= 0.2) {
                out += if (new > old) "雲端最近幾次比之前慢（一般 ${sec(old)} → ${sec(new)}）。"
                else "雲端最近幾次比之前快（一般 ${sec(old)} → ${sec(new)}）。"
            }
        }
        return out
    }

    /** Groups with fewer lines than this are too few to compare. */
    private const val MIN_LINES = 5
}
