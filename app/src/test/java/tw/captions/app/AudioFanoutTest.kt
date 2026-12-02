package tw.captions.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tw.captions.app.engine.AudioFanout
import tw.captions.app.engine.AudioInput

/** 雙軌 (ADR-048): both engines must hear the same audio from the same first sample. */
class AudioFanoutTest {
    private class Counter(private val total: Int) : AudioInput {
        private var next = 0
        @Volatile var closed = false
        override fun read(buffer: FloatArray): Int {
            if (next >= total) return -1
            val n = minOf(buffer.size, total - next)
            for (i in 0 until n) buffer[i] = (next + i).toFloat()
            next += n
            return n
        }
        override fun close() { closed = true }
    }

    private fun readAll(input: AudioInput): List<Float> {
        val out = ArrayList<Float>()
        val buf = FloatArray(100)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            for (i in 0 until n) out += buf[i]
        }
        return out
    }

    @Test
    fun everyBranchGetsEverySampleFromTheStartEvenWhenTakenLater() {
        val source = Counter(5_000)
        val fan = AudioFanout({ source }, count = 2, chunkSamples = 64)
        val first = fan.branch()
        Thread.sleep(100) // the second engine connects later (the cloud's handshake)
        val second = fan.branch()
        val a = readAll(first)
        val b = readAll(second)
        val expected = (0 until 5_000).map { it.toFloat() }
        assertEquals(expected, a)
        assertEquals(expected, b)
        first.close()
        assertFalse(source.closed)
        second.close()
        assertTrue(source.closed)
    }

    @Test
    fun aClosedBranchDoesNotHoldUpTheOther() {
        val source = Counter(200_000)
        val fan = AudioFanout({ source }, count = 2, chunkSamples = 320)
        val offline = fan.branch()
        fan.branch().close() // the cloud failed right away
        assertEquals(200_000, readAll(offline).size)
        offline.close()
        assertTrue(source.closed)
    }
}
