package tw.captions.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LatencyTest {

    private fun partial(text: String, sent: Double, end: Double?, backlog: Double = 0.0) =
        TranscriptEvent.Partial(text, timing = CaptionTiming(sent, end, backlog))

    private fun final(text: String, sent: Double, end: Double?, backlog: Double = 0.0) =
        TranscriptEvent.Final(text, timing = CaptionTiming(sent, end, backlog))

    @Test
    fun lagIsWaitingOnThePhonePlusWaitingOnTheEngine() {
        assertEquals(1.5, CaptionTiming(sentSec = 10.0, resultEndSec = 9.0, backlogSec = 0.5).lagSec, 1e-9)
        // Offline engines do not say where the text ends: only the waiting on the phone counts.
        assertEquals(0.2, CaptionTiming(sentSec = 10.0, resultEndSec = null, backlogSec = 0.2).lagSec, 1e-9)
        // A result reaching past the audio sent (rounding) is not a negative delay.
        assertEquals(0.0, CaptionTiming(sentSec = 10.0, resultEndSec = 10.1).lagSec, 1e-9)
    }

    @Test
    fun marksTheFirstTextOfEachLine() {
        val r = LatencyRecorder(startedAtMs = 1_000, info = mapOf("engine" to "azure"))
        val a = r.record(partial("我", 1.0, 0.6), nowMs = 2_000, network = "wifi")!!
        val b = r.record(partial("我已經", 1.5, 1.1), nowMs = 2_500, network = "wifi")!!
        val c = r.record(final("我已經好了。", 2.0, 1.8), nowMs = 3_000, network = "wifi")!!
        val d = r.record(partial("但是", 5.0, 0.8), nowMs = 6_000, network = "cellular")!!
        assertTrue(a.first)
        assertFalse(b.first)
        assertFalse(c.first)
        assertTrue(c.final)
        assertTrue(d.first)
        assertEquals(4.2, d.lagSec, 1e-9)
        assertEquals(5.0, d.elapsedSec, 1e-9)
        assertEquals(2, d.chars)
        assertEquals("cellular", d.network)
    }

    @Test
    fun ignoresOtherEventsAndEnginesWithoutTiming() {
        val r = LatencyRecorder(0, emptyMap())
        assertNull(r.record(TranscriptEvent.AudioLevel(0.5f), 0, "wifi"))
        assertNull(r.record(TranscriptEvent.Partial("你好"), 0, "wifi"))
        assertNull(r.record(partial("", 1.0, 1.0), 0, "wifi"))
    }

    @Test
    fun aFinalWithoutPartialsIsAlsoTheFirstText() {
        val r = LatencyRecorder(0, emptyMap())
        assertTrue(r.record(final("好。", 1.0, 0.9), 100, "wifi")!!.first)
        assertTrue(r.record(final("再見。", 3.0, 2.9), 200, "wifi")!!.first)
    }

    @Test
    fun clearingStartsANewLine() {
        val r = LatencyRecorder(0, emptyMap())
        r.record(partial("我", 1.0, 0.9), 100, "wifi")
        r.startNewLine()
        assertTrue(r.record(partial("我們", 2.0, 1.9), 200, "wifi")!!.first)
    }

    @Test
    fun csvRoundTrip() {
        val r = LatencyRecorder(startedAtMs = 1_700_000_000_000, info = mapOf("engine" to "azure", "device" to "OPPO\nFind"))
        val samples = listOf(
            r.record(partial("我", 1.0, 0.25, backlog = 0.04), 1_700_000_001_000, "wifi")!!,
            r.record(final("我好。", 2.0, 1.5), 1_700_000_002_000, "none")!!,
        )
        val text = r.header + samples.joinToString("") { Latency.csvLine(it) + "\n" }
        assertTrue(text.startsWith("# ${Latency.MAGIC}\n"))
        val back = Latency.parse(text)
        assertEquals("azure", back.engine)
        assertEquals("OPPO Find", back.info["device"])
        assertEquals(1_700_000_000_000, back.startedAtMs)
        assertEquals(2, back.samples.size)
        assertEquals(0.79, back.samples[0].lagSec, 1e-9)
        assertEquals(0.25, back.samples[0].resultEndSec!!, 1e-9)
        assertTrue(back.samples[0].first)
        assertTrue(back.samples[1].final)
        assertEquals("none", back.samples[1].network)
        assertEquals(2.0, back.durationSec, 1e-9)
    }

    @Test
    fun parseKeepsAnEmptyResultEndAndSkipsBrokenLines() {
        val text = "# engine=sherpa-onnx\n${Latency.COLUMNS}\n100,0.100,P,1,0.100,,0.020,0.020,1,wifi\nbroken line\n"
        val s = Latency.parse(text)
        assertEquals(1, s.samples.size)
        assertNull(s.samples[0].resultEndSec)
    }

    @Test
    fun summaryCountsSlowStretchesAndFirstWordDelay() {
        val r = LatencyRecorder(0, emptyMap())
        val events = listOf(
            partial("一", 1.0, 0.5) to 1_000L, // first 0.5
            final("一。", 2.0, 1.8) to 2_000L,
            partial("二", 7.0, 2.2) to 7_000L, // first 4.8: the slow moment
            partial("二三", 7.5, 4.0) to 7_500L, // 3.5, same stretch
            final("二三。", 8.0, 7.2) to 8_000L, // 0.8
            partial("四", 10.0, 9.0) to 10_000L, // first 1.0
            final("四。", 11.0, 10.5) to 11_000L,
        )
        val samples = events.mapNotNull { (e, t) -> r.record(e, t, "wifi") }
        val s = Latency.summarize(samples)
        assertEquals(7, s.updates)
        assertEquals(3, s.lines)
        assertEquals(1.0, s.firstMedianSec!!, 1e-9)
        assertEquals(4.8, s.firstP90Sec!!, 1e-9)
        assertEquals(4.8, s.maxSec!!, 1e-9)
        assertEquals(7_000L, s.maxAtMs)
        assertEquals(2, s.slowUpdates)
        assertEquals(1, s.slowStretches)
        val cause = Latency.cause(LatencySession(emptyMap(), samples))
        assertNotNull(cause)
        assertTrue(cause.contains("網路"))
    }

    @Test
    fun aSlowFinishedLineAfterPartialsIsNotCountedAsLate() {
        // Emulator run: Azure joined two phrases and finished the line 4.6 s after the audio it covers.
        val r = LatencyRecorder(0, emptyMap())
        val samples = listOfNotNull(
            r.record(partial("我們", 9.0, 8.4), 9_000, "wifi"),
            r.record(final("我們走吧，好啊。", 14.4, 9.76), 14_400, "wifi"),
        )
        assertEquals(4.64, samples[1].lagSec, 1e-9)
        val s = Latency.summarize(samples)
        assertEquals(0.6, s.maxSec!!, 1e-9)
        assertEquals(0, s.slowStretches)
        assertEquals(1, s.lines)
        assertNull(Latency.cause(LatencySession(emptyMap(), samples)))
    }

    @Test
    fun slowBecauseThePhoneFellBehind() {
        val r = LatencyRecorder(0, emptyMap())
        val samples = listOfNotNull(r.record(partial("好", 5.0, null, backlog = 4.0), 5_000, "wifi"))
        assertTrue(Latency.cause(LatencySession(emptyMap(), samples))!!.contains("手機"))
    }

    @Test
    fun nothingSlowHasNoCause() {
        val r = LatencyRecorder(0, emptyMap())
        val samples = listOfNotNull(r.record(partial("好", 1.0, 0.5), 1_000, "wifi"))
        assertNull(Latency.cause(LatencySession(emptyMap(), samples)))
        assertNull(Latency.summarize(emptyList()).firstMedianSec)
    }
}
