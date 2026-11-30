package tw.captions.transcribe

import tw.captions.core.SpeakerId
import tw.captions.pc.audio.SAMPLE_RATE
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TranscribeTest {
    private val result = TranscriptResult(
        source = File("會議.mp4"),
        engine = "離線",
        durationSec = 75.0,
        processingSec = 5.0,
        segments = listOf(
            Segment(1.2, 3.0, "A", "大家好。"),
            Segment(4.0, 6.5, "B", "今天討論預算。"),
            Segment(62.0, 64.0, null, "好。"),
        ),
    )

    @Test
    fun textHasVideoTimesAndSpeakers() {
        val t = Output.text(result)
        assertTrue("逐字稿：會議.mp4" in t)
        assertTrue("說話者 A、B" in t)
        assertTrue("[00:01] A：大家好。" in t)
        assertTrue("[00:04] B：今天討論預算。" in t)
        assertTrue("[01:02] 好。" in t)
    }

    @Test
    fun srtUsesFileTimes() {
        val srt = Output.srt(result)
        assertTrue(srt.startsWith("1\n00:00:01,200 --> 00:00:04,000\nA：大家好。\n\n"), srt)
        assertTrue("3\n00:01:02,000 --> 00:01:05,000\n好。" in srt, srt)
    }

    @Test
    fun jsonKeepsNullSpeaker() {
        val j = org.json.JSONObject(Output.json(result))
        assertEquals(3, j.getJSONArray("segments").length())
        assertTrue(j.getJSONArray("segments").getJSONObject(2).isNull("speaker"))
    }

    @Test
    fun hoursShownForLongFiles() {
        assertEquals("01:02:03", Output.clock(3723.4, true))
        assertEquals("02:03", Output.clock(123.0, false))
    }

    @Test
    fun lettersFollowFirstAppearance() {
        val ids = listOf(SpeakerId(2), null, SpeakerId(0), SpeakerId(2))
        assertEquals(mapOf(SpeakerId(2) to "A", SpeakerId(0) to "B"), lettersInOrder(ids))
    }

    @Test
    fun shortFilesAreNotSplit() {
        assertEquals(listOf(0 to SAMPLE_RATE * 100), splitPoints(ShortArray(SAMPLE_RATE * 100), 8))
    }

    @Test
    fun cutsLandInSilence() {
        // 10 minutes of tone with a 1 s gap at 4:50; two parts should be cut inside the gap.
        val n = SAMPLE_RATE * 600
        val gap = SAMPLE_RATE * 290 until SAMPLE_RATE * 291
        val audio = ShortArray(n) { i -> if (i in gap) 0 else (8000 * sin(i * 0.05)).toInt().toShort() }
        val parts = splitPoints(audio, 2)
        assertEquals(2, parts.size)
        assertEquals(0, parts[0].first)
        assertEquals(n, parts[1].second)
        assertEquals(parts[0].second, parts[1].first)
        assertTrue(parts[0].second in gap, "cut at ${parts[0].second / SAMPLE_RATE.toDouble()} s")
    }

    @Test
    fun floatsDecodeLittleEndian() {
        val bytes = java.nio.ByteBuffer.allocate(12).order(java.nio.ByteOrder.LITTLE_ENDIAN).putFloat(0.5f).putFloat(-0.25f).putFloat(1f).array()
        val buf = FloatArray(4)
        assertEquals(3, readFloats(ByteArrayInputStream(bytes), buf, ByteArray(16)))
        assertEquals(listOf(0.5f, -0.25f, 1f), buf.take(3))
        assertEquals(-1, readFloats(ByteArrayInputStream(ByteArray(0)), buf, ByteArray(16)))
    }

    @Test
    fun parsesOptions() {
        val o = parseArgs(listOf("a.mp4", "--speakers", "3", "--words", "林怡君、台積電", "--format", "txt,json", "-o", "out", "b.mkv"))
        assertEquals(listOf(File("a.mp4"), File("b.mkv")), o.inputs)
        assertEquals(SpeakerMode.Count(3), o.speakers)
        assertEquals(listOf("林怡君", "台積電"), o.vocabulary)
        assertEquals(setOf("txt", "json"), o.formats)
        assertEquals(File("out"), o.outDir)
        assertEquals(SpeakerMode.Off, parseArgs(listOf("x", "--speakers", "off")).speakers)
        assertFailsWith<UsageError> { parseArgs(listOf("x", "--engine", "google")) }
        assertFailsWith<UsageError> { parseArgs(listOf("x", "--bogus")) }
    }

    @Test
    fun joinsSamePersonShortPauses() {
        val merged = mergeLines(
            listOf(
                Segment(0.0, 4.5, "A", "我已經把電視的那個按鍵關掉"),
                Segment(5.0, 5.4, "A", "了"),
                Segment(5.6, 7.0, "B", "真的嗎？"),
                Segment(10.0, 11.0, "B", "好。"),
            ),
        )
        assertEquals(listOf("我已經把電視的那個按鍵關掉 了", "真的嗎？", "好。"), merged.map { it.text })
        assertEquals(5.4, merged[0].end)
        assertEquals(4, mergeLines(merged + Segment(11.5, 12.0, "B", "嗯"), gapSec = 0.0).size)
    }
}
