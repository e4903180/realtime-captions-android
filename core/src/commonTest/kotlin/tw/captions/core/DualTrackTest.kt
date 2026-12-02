package tw.captions.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 雙軌 (ADR-048): offline lines on screen first, the cloud's finished text replaces them by audio time. */
class DualTrackTest {
    private var now = 0.0
    private val assembler = CaptionAssembler(mergeGapSec = null, clockSec = { now })
    private val dual = DualTrack(assembler)

    private fun offline(text: String, speaker: Int, start: Double, end: Double): CaptionState {
        dual.onOffline(TranscriptEvent.Partial(text.take(1), SpeakerId(speaker)))
        return dual.onOffline(TranscriptEvent.Final(text, SpeakerId(speaker), span = AudioSpan(start, end)))
    }

    private fun cloud(text: String, start: Double, end: Double, speaker: Int? = 5) =
        dual.onCloud(TranscriptEvent.Final(text, speaker?.let { SpeakerId(it) }, span = AudioSpan(start, end)))

    private fun texts() = assembler.state.lines.map { it.text }

    @Test
    fun cloudTextReplacesTheSameSentenceAndKeepsTheOfflineSpeaker() {
        offline("今天天器很好", 0, 1.0, 3.0)
        offline("好啊", 1, 4.0, 4.6)
        assertEquals(listOf("今天天器很好", "好啊"), texts())
        // The cloud's first sentence: replaced once the cloud has moved past it.
        cloud("今天天氣很好。", 0.9, 3.1)
        assertEquals(listOf("今天天氣很好。", "好啊"), texts())
        cloud("好啊。", 3.9, 4.7)
        assertEquals(listOf("今天天氣很好。", "好啊。"), texts())
        assertEquals(listOf(SpeakerId(0), SpeakerId(1)), assembler.state.lines.map { it.speaker })
        assertEquals(2, dual.replaced)
        assertEquals(0, dual.waiting)
    }

    @Test
    fun cloudBeforeOfflineWaitsForTheOfflineLine() {
        assertNull(cloud("我們去散步。", 0.5, 2.0))
        val s = offline("我們去散布", 0, 0.6, 2.1)
        assertEquals(listOf("我們去散步。"), s.lines.map { it.text })
    }

    @Test
    fun oneCloudSentenceOverTwoOfflineLinesIsSplitAtThePause() {
        offline("今天天器很好", 0, 0.0, 2.0)
        offline("我們去散布", 1, 2.8, 4.8)
        cloud("今天天氣很好，我們去散步。", 0.0, 4.8)
        assertEquals(listOf("今天天氣很好，", "我們去散步。"), texts())
        assertEquals(listOf(SpeakerId(0), SpeakerId(1)), assembler.state.lines.map { it.speaker })
    }

    @Test
    fun twoCloudSentencesOverOneOfflineLineAreJoined() {
        offline("我明天要去台北開會", 0, 0.0, 4.0)
        cloud("我明天要去，", 0.0, 1.8)
        // Not finished yet: the cloud's second sentence may still belong to this line.
        assertEquals(listOf("我明天要去台北開會"), texts())
        cloud("台北開會。", 1.9, 4.0)
        assertEquals(listOf("我明天要去，台北開會。"), texts())
    }

    @Test
    fun waitsWhileTheCloudSentenceReachesIntoSpeechStillInProgress() {
        offline("你好", 0, 0.0, 1.0)
        cloud("你好，我是小明。", 0.0, 3.0)
        // The offline engine has not finished the second part yet.
        assertEquals(listOf("你好"), texts())
        offline("我是小名", 0, 1.6, 3.0)
        assertEquals(listOf("你好，", "我是小明。"), texts())
    }

    @Test
    fun linesTheCloudDidNotHearKeepTheOfflineText() {
        offline("嗯", 0, 0.0, 0.4)
        offline("你好嗎", 0, 2.0, 3.0)
        cloud("你好嗎？", 2.0, 3.0)
        assertEquals(listOf("嗯", "你好嗎？"), texts())
        assertEquals(1, dual.kept)
        assertEquals(1, dual.replaced)
    }

    @Test
    fun speechOnlyTheCloudHeardAddsNoLine() {
        offline("你好", 0, 3.0, 4.0)
        cloud("電視的聲音。", 0.0, 2.0)
        cloud("你好。", 3.0, 4.0)
        assertEquals(listOf("你好。"), texts())
    }

    @Test
    fun afterTheCloudStopsLinesKeepTheOfflineText() {
        offline("今天天器很好", 0, 0.0, 2.0)
        dual.cloudStopped()
        assertFalse(dual.cloudActive)
        assertNull(cloud("今天天氣很好。", 0.0, 2.0))
        offline("好啊", 1, 3.0, 3.5)
        assertEquals(listOf("今天天器很好", "好啊"), texts())
        assertEquals(0, dual.waiting)
    }

    @Test
    fun englishPiecesGetASpace() {
        offline("hello word", 0, 0.0, 3.0)
        cloud("Hello", 0.0, 1.0)
        cloud("world.", 1.2, 3.0)
        assertEquals(listOf("Hello world."), texts())
    }

    @Test
    fun joinedLinesAreRevisedPartByPart() {
        val joined = CaptionAssembler(mergeGapSec = 1.5, clockSec = { now })
        val d = DualTrack(joined)
        now = 0.0
        d.onOffline(TranscriptEvent.Partial("今", SpeakerId(0)))
        now = 2.0
        d.onOffline(TranscriptEvent.Final("今天天器很好", SpeakerId(0), span = AudioSpan(0.0, 2.0)))
        now = 2.5
        d.onOffline(TranscriptEvent.Partial("我", SpeakerId(0)))
        now = 4.0
        d.onOffline(TranscriptEvent.Final("我們去散布", SpeakerId(0), span = AudioSpan(2.6, 4.0)))
        assertEquals(listOf("今天天器很好 我們去散布"), joined.state.lines.map { it.text })
        d.onCloud(TranscriptEvent.Final("今天天氣很好。", span = AudioSpan(0.0, 2.0)))
        val s = d.onCloud(TranscriptEvent.Final("我們去散步。", span = AudioSpan(2.6, 4.0)))
        assertTrue(s != null)
        assertEquals(listOf("今天天氣很好。我們去散步。"), joined.state.lines.map { it.text })
    }

    @Test
    fun clearingTheScreenDropsSentencesStillWaiting() {
        offline("舊的一句", 0, 0.0, 1.0)
        assembler.reset()
        dual.linesCleared()
        offline("新的一句", 0, 2.0, 3.0)
        cloud("舊的一句。", 0.0, 1.0)
        cloud("新的一句。", 2.0, 3.0)
        assertEquals(listOf("新的一句。"), texts())
    }

    @Test
    fun pipelineFinalsCarryTheirPlaceInTheAudio() {
        val asr = object : StreamingAsr {
            var fed = 0
            override fun accept(samples: FloatArray) { fed += samples.size }
            override fun text() = if (fed in 8_000..40_000) "你好" else ""
            override fun isEndpoint() = fed >= 40_000
            override fun reset() { fed = 100_000 }
        }
        val p = StreamingPipeline(asr, config = PipelineConfig(vadEndpointSilenceSec = null))
        val finals = (0 until 30).flatMap { p.feed(FloatArray(1_600)) }.filterIsInstance<TranscriptEvent.Final>()
        val span = finals.single().span!!
        // Without a VAD all audio counts as speech: the line starts with the audio and ends at the endpoint.
        assertEquals(0.0, span.startSec, 0.11)
        assertEquals(2.5, span.endSec, 0.11)
    }
}
