package tw.captions.pc

import com.sun.jna.Memory
import tw.captions.pc.audio.AudioQueue
import tw.captions.pc.audio.Resampler
import tw.captions.pc.audio.WindowsLoopback
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AudioTest {
    private fun sine(freq: Double, rate: Int, seconds: Double, channels: Int = 2): FloatArray {
        val frames = (rate * seconds).toInt()
        return FloatArray(frames * channels) { i -> (0.5 * sin(2 * PI * freq * (i / channels) / rate)).toFloat() }
    }

    private fun rms(x: FloatArray, from: Int = x.size / 4, to: Int = x.size * 3 / 4): Double =
        sqrt((from until to).sumOf { x[it].toDouble() * x[it] } / (to - from))

    /** Feeds [input] in uneven chunks, like a sound card would. */
    private fun resample(r: Resampler, input: FloatArray, channels: Int): FloatArray {
        val out = ArrayList<Float>()
        var i = 0
        var step = 441 * channels
        while (i < input.size) {
            val n = minOf(step, input.size - i)
            out += r.process(input.copyOfRange(i, i + n)).toList()
            i += n
            step = if (step == 441 * channels) 1000 * channels else 441 * channels
        }
        return out.toFloatArray()
    }

    @Test
    fun speechBandPassesAt48kAnd44k() {
        for (rate in listOf(48_000, 44_100)) {
            val out = resample(Resampler(rate, 2), sine(1000.0, rate, 2.0), 2)
            assertTrue(abs(out.size - 32_000) < 200, "length ${out.size} at $rate")
            assertEquals(0.5 / sqrt(2.0), rms(out), 0.01, "1 kHz level at $rate")
        }
    }

    @Test
    fun aboveEightKilohertzIsRemoved() {
        // 12 kHz would fold back to 4 kHz with a plain linear resampler.
        val out = resample(Resampler(48_000, 2), sine(12_000.0, 48_000, 2.0), 2)
        assertTrue(rms(out) < 0.01, "12 kHz leaked: ${rms(out)}")
    }

    @Test
    fun stereoIsAveragedToMono() {
        val frames = 1000
        val x = FloatArray(frames * 2) { if (it % 2 == 0) 0.4f else 0.2f }
        val out = Resampler(16_000, 2).process(x)
        assertEquals(frames, out.size)
        assertTrue(out.all { abs(it - 0.3f) < 1e-6 })
    }

    @Test
    fun queueHandsOverInOrderAndEnds() {
        val q = AudioQueue()
        q.push(floatArrayOf(1f, 2f, 3f))
        q.push(floatArrayOf(4f, 5f))
        q.end()
        val buf = FloatArray(4)
        assertEquals(4, q.read(buf))
        assertEquals(listOf(1f, 2f, 3f, 4f), buf.toList())
        assertEquals(1, q.read(buf))
        assertEquals(5f, buf[0])
        assertEquals(-1, q.read(buf))
    }

    @Test
    fun readsExtensibleFloatMixFormat() {
        // WAVEFORMATEXTENSIBLE, 48 kHz stereo float (what Windows usually reports).
        val m = Memory(40)
        m.clear()
        m.setShort(0, 0xFFFE.toShort())
        m.setShort(2, 2)
        m.setInt(4, 48_000)
        m.setInt(8, 48_000 * 8)
        m.setShort(12, 8)
        m.setShort(14, 32)
        m.setShort(16, 22)
        m.setInt(24, 3) // KSDATAFORMAT_SUBTYPE_IEEE_FLOAT starts with 0x00000003
        val f = WindowsLoopback.WaveFormat.read(m)
        assertEquals(2, f.channels)
        assertEquals(48_000, f.sampleRate)
        assertTrue(f.isFloat)
        val data = Memory(16)
        data.setFloat(0, 0.25f); data.setFloat(4, -0.5f); data.setFloat(8, 1f); data.setFloat(12, 0f)
        assertEquals(listOf(0.25f, -0.5f, 1f, 0f), f.toFloats(data, 2).toList())
    }
}
