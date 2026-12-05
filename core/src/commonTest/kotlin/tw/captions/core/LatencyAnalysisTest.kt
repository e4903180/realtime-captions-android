package tw.captions.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LatencyAnalysisTest {

    private fun sample(atMs: Long, lag: Double, first: Boolean = true, final: Boolean = false, backlog: Double = 0.0, cloud: Boolean = true, network: String = "wifi") =
        LatencySample(
            atMs = atMs, elapsedSec = atMs / 1000.0, final = final, first = first,
            sentSec = 10.0, resultEndSec = if (cloud) 10.0 - (lag - backlog) else null,
            backlogSec = backlog, lagSec = lag, chars = 3, network = network,
        )

    private fun session(engine: String, startedMs: Long, vararg samples: LatencySample) =
        LatencySession(mapOf("engine" to engine, "started_ms" to startedMs.toString()), samples.toList())

    @Test
    fun liveLatencyGivesEachFinishedLineItsFirstTextDelay() {
        val live = LiveLatency()
        live.onSample(sample(1_000, 0.8))
        live.onSample(sample(1_500, 0.3, first = false))
        assertEquals(0.8, live.pendingSec)
        live.onLineFinished(0)
        assertNull(live.pendingSec)
        live.onSample(sample(5_000, 2.0))
        // Joined the previous line: that line keeps its own first delay.
        live.onLineFinished(0)
        assertEquals(0.8, live.lineSec(0))
        live.onSample(sample(9_000, 1.1))
        live.onLineFinished(1)
        assertEquals(1.1, live.lineSec(1))
        assertEquals(3, live.lines)
        assertEquals((0.8 + 2.0 + 1.1) / 3, live.averageSec!!, 1e-9)
        assertEquals(2.0, live.maxSec)
        live.onSample(null)
        assertEquals(3, live.lines)
        live.clearLines()
        assertNull(live.lineSec(1))
        assertEquals(2.0, live.maxSec)
        live.reset()
        assertNull(live.averageSec)
        assertNull(live.maxSec)
    }

    @Test
    fun labelRoundsToTenths() {
        assertEquals("0.8s", LiveLatency.label(0.84))
        assertEquals("1.0s", LiveLatency.label(0.96))
    }

    @Test
    fun groupsByEngineAndNetworkAndBuildsAHistogram() {
        val azure = session(
            "azure", 1_000,
            sample(1_000, 0.6), sample(2_000, 0.9), sample(3_000, 1.2, network = "cellular"),
            sample(4_000, 4.0, network = "cellular"),
            // A finished line after text in progress: the engine waiting, not counted.
            sample(5_000, 6.0, first = false, final = true),
        )
        val offline = session("sherpa-onnx", 100_000, sample(100_000, 0.1, cloud = false), sample(101_000, 0.2, cloud = false))
        val r = LatencyAnalysis.analyze(listOf(azure, offline))
        assertEquals(2, r.sessions)
        assertEquals(6, r.lines)
        assertEquals(listOf("azure", "sherpa-onnx"), r.byEngine.map { it.key })
        val a = r.byEngine.first()
        assertEquals(4, a.lines)
        assertEquals(0.9, a.medianSec)
        assertEquals(4.0, a.maxSec)
        assertEquals(0.25, a.slowShare, 1e-9)
        // Only cloud lines are grouped by network.
        assertEquals(setOf("wifi", "cellular"), r.byNetwork.map { it.key }.toSet())
        assertEquals(2, r.byNetwork.first { it.key == "wifi" }.lines)
        assertEquals(6, r.histogram.sumOf { it.lines })
        assertEquals(2, r.histogram.first { it.fromSec == 0.0 }.lines)
        assertEquals(1, r.histogram.first { it.fromSec == 3.0 }.lines)
        assertEquals("5 秒以上", r.histogram.last().label)
        assertEquals("0.5–1 秒", r.histogram[1].label)
        assertEquals(1, r.slowMoments.size)
        assertTrue(r.findings.isNotEmpty())
        assertTrue(r.findings.any { it.contains("不能直接和雲端比") })
    }

    @Test
    fun slowMomentsSayWhereTheTimeWent() {
        val s = session(
            "azure", 0,
            sample(1_000, 0.5),
            sample(2_000, 3.5, backlog = 0.2), sample(3_000, 4.8, first = false, backlog = 0.3),
            sample(4_000, 0.7),
            sample(9_000, 3.2, backlog = 3.0),
        )
        val m = LatencyAnalysis.slowMoments(s)
        assertEquals(2, m.size)
        assertEquals(2_000, m[0].atMs)
        assertEquals(1.0, m[0].lastedSec, 1e-9)
        assertEquals(4.8, m[0].worstSec)
        assertEquals(4.5, m[0].afterSentSec!!, 1e-9)
        assertEquals("卡在網路或雲端", m[0].place)
        assertEquals("卡在手機", m[1].place)
        val r = LatencyAnalysis.analyze(listOf(s))
        assertEquals(4.8, r.slowMoments.first().worstSec)
        assertTrue(r.findings.any { it.contains("1 段卡在網路或雲端，1 段卡在手機") })
    }

    @Test
    fun filtersByStartTimeAndHandlesNothing() {
        val old = session("azure", 1_000, sample(1_000, 1.0))
        val new = session("azure", 50_000, sample(50_000, 2.0))
        assertEquals(1, LatencyAnalysis.analyze(listOf(old, new), sinceMs = 10_000).sessions)
        val empty = LatencyAnalysis.analyze(emptyList())
        assertEquals(0, empty.lines)
        assertNull(empty.overall)
        assertTrue(empty.findings.isEmpty())
    }

    @Test
    fun comparesNetworksWhenThereAreEnoughLines() {
        val wifi = (0 until 6).map { sample(it * 1_000L, 0.8) }
        val cell = (0 until 6).map { sample(10_000 + it * 1_000L, 1.5, network = "cellular") }
        val r = LatencyAnalysis.analyze(listOf(session("azure", 0, *(wifi + cell).toTypedArray())))
        assertTrue(r.findings.any { it.contains("行動網路比Wi-Fi一般慢 0.7 秒") }, r.findings.toString())
    }

    @Test
    fun timelineThinsLongSessionsButKeepsSlowPoints() {
        val many = (0 until 2_000).map { sample(it * 100L, if (it == 1_234) 6.0 else 0.5, first = it % 10 == 0) }
        val t = LatencyAnalysis.timeline(session("azure", 0, *many.toTypedArray()), maxPoints = 200)
        assertTrue(t.size in 190..210, t.size.toString())
        assertEquals(6.0, t.maxOf { it.lagSec })
    }
}
