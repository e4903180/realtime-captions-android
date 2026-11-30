package tw.captions.pc.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

// Audio types without any capture code, so the file transcriber (transcribe/) can build them too.

const val SAMPLE_RATE = 16_000

/** 16 kHz mono audio for the recognizer. */
interface AudioSource : AutoCloseable {
    /**
     * Blocks until [buffer] is filled, the source ends, or about 0.3 s passes without sound arriving.
     * Returns the number of samples (0 when nothing arrived, so callers can check for stop), or -1 at the end.
     */
    fun read(buffer: FloatArray): Int
}

/**
 * Turns interleaved audio at any rate and channel count into 16 kHz mono: channels are averaged,
 * then a windowed-sinc low-pass resampler (cut-off just under 8 kHz) avoids the aliasing a plain
 * linear resampler adds. Streaming: keeps a little history between calls.
 */
class Resampler(private val inRate: Int, private val channels: Int, private val outRate: Int = SAMPLE_RATE) {
    private val step = inRate.toDouble() / outRate
    /** Cut-off as a fraction of the input rate (0.45 of the output's Nyquist band edge). */
    private val cutoff = minOf(1.0, outRate.toDouble() / inRate) * 0.9 * 0.5
    private val halfTaps = if (inRate == outRate) 0 else 16 * maxOf(1, (inRate / outRate))
    private var history = FloatArray(0)
    /** Position of the next output sample, in input samples relative to the start of [history]. */
    private var pos = 0.0

    fun process(interleaved: FloatArray, frames: Int = interleaved.size / channels): FloatArray {
        val mono = FloatArray(frames)
        for (f in 0 until frames) {
            var s = 0f
            for (c in 0 until channels) s += interleaved[f * channels + c]
            mono[f] = s / channels
        }
        if (inRate == outRate) return mono
        val x = history + mono
        val out = ArrayList<Float>((frames / step).toInt() + 2)
        // The first output needs halfTaps samples of history before it, the last halfTaps after it.
        if (pos < halfTaps) pos = halfTaps.toDouble()
        while (pos + halfTaps < x.size) {
            val center = floor(pos).toInt()
            val frac = pos - center
            var acc = 0.0
            var norm = 0.0
            for (k in -halfTaps + 1..halfTaps) {
                val t = k - frac
                val w = kernel(t)
                acc += x[center + k] * w
                norm += w
            }
            out += (acc / norm).toFloat()
            pos += step
        }
        // Keep what the next call still needs.
        val keepFrom = maxOf(0, floor(pos).toInt() - halfTaps)
        history = x.copyOfRange(keepFrom, x.size)
        pos -= keepFrom
        return out.toFloatArray()
    }

    private fun kernel(t: Double): Double {
        val sinc = if (abs(t) < 1e-9) 2 * cutoff else sin(2 * PI * cutoff * t) / (PI * t)
        val window = 0.5 + 0.5 * cos(PI * t / halfTaps) // Hann
        return sinc * window
    }
}
