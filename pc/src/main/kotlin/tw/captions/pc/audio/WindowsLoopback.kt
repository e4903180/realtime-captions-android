package tw.captions.pc.audio

import com.sun.jna.Function
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.Guid
import com.sun.jna.platform.win32.Ole32
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.LongByReference
import com.sun.jna.ptr.PointerByReference

/**
 * What Windows is playing on the default output (speakers or headphones), through WASAPI
 * loopback capture. No virtual audio cable or "Stereo Mix" needed. Called through JNA, so there is
 * no native code to build.
 *
 * Windows sends no loopback packets while nothing plays. The recognizer needs that silence to end
 * the last line, so gaps are filled with zeros by the clock.
 */
class WindowsLoopback : AudioSource {
    private val queue = AudioQueue()
    @Volatile private var running = true
    private val ready = java.util.concurrent.CountDownLatch(1)
    @Volatile private var startError: Throwable? = null
    private val thread = Thread(::captureLoop, "wasapi-loopback").apply {
        isDaemon = true
        priority = Thread.MAX_PRIORITY
        start()
    }

    init {
        ready.await()
        startError?.let { throw IllegalStateException("無法擷取電腦播放的聲音：${it.message}", it) }
    }

    override fun read(buffer: FloatArray): Int = queue.read(buffer)

    override fun close() {
        running = false
        thread.join(2000)
    }

    private fun captureLoop() {
        val ole = Ole32.INSTANCE
        ole.CoInitializeEx(null, Ole32.COINIT_MULTITHREADED)
        var enumerator: Pointer? = null
        var device: Pointer? = null
        var client: Pointer? = null
        var capture: Pointer? = null
        var mixFormat: Pointer? = null
        try {
            val pEnum = PointerByReference()
            check(ole.CoCreateInstance(CLSID_MMDeviceEnumerator, null, CLSCTX_ALL, IID_IMMDeviceEnumerator, pEnum).toInt(), "CoCreateInstance")
            enumerator = pEnum.value
            val pDevice = PointerByReference()
            val hr = com(enumerator, 4, E_RENDER, E_CONSOLE, pDevice) // GetDefaultAudioEndpoint
            if (hr == E_NOTFOUND) throw IllegalStateException("找不到播放裝置（喇叭或耳機）")
            check(hr, "GetDefaultAudioEndpoint")
            device = pDevice.value
            val pClient = PointerByReference()
            check(com(device, 3, IID_IAudioClient, CLSCTX_ALL, null, pClient), "Activate") // IMMDevice::Activate
            client = pClient.value
            val pFormat = PointerByReference()
            check(com(client, 8, pFormat), "GetMixFormat")
            mixFormat = pFormat.value
            val format = WaveFormat.read(mixFormat!!)
            // 200 ms buffer, shared mode, loopback of the render endpoint.
            check(com(client, 3, SHAREMODE_SHARED, STREAMFLAGS_LOOPBACK, 2_000_000L, 0L, mixFormat, null), "Initialize")
            val pCapture = PointerByReference()
            check(com(client, 14, IID_IAudioCaptureClient, pCapture), "GetService")
            capture = pCapture.value
            check(com(client, 10), "Start")
            ready.countDown()

            val resampler = Resampler(format.sampleRate, format.channels)
            val pData = PointerByReference()
            val frames = IntByReference()
            val flags = IntByReference()
            val packet = IntByReference()
            val devicePos = LongByReference()
            val startNs = System.nanoTime()
            var deliveredFrames = 0L // input frames handed on, real or filled-in silence
            while (running) {
                Thread.sleep(10)
                var got = false
                while (true) {
                    check(com(capture, 5, packet), "GetNextPacketSize")
                    if (packet.value == 0) break
                    check(com(capture, 3, pData, frames, flags, devicePos, null), "GetBuffer")
                    val n = frames.value
                    val samples = if (flags.value and BUFFERFLAGS_SILENT != 0) FloatArray(n * format.channels)
                    else format.toFloats(pData.value, n)
                    check(com(capture, 4, n), "ReleaseBuffer")
                    queue.push(resampler.process(samples, n))
                    deliveredFrames += n
                    got = true
                }
                if (!got) {
                    // Nothing playing: keep time moving with silence once we are 50 ms behind the clock.
                    val expected = (System.nanoTime() - startNs) * format.sampleRate / 1_000_000_000L
                    val behind = expected - deliveredFrames
                    if (behind > format.sampleRate / 20) {
                        val n = behind.toInt()
                        queue.push(resampler.process(FloatArray(n * format.channels), n))
                        deliveredFrames += n
                    }
                } else {
                    // Real audio sets the pace again (the device clock drifts from ours).
                    val expected = (System.nanoTime() - startNs) * format.sampleRate / 1_000_000_000L
                    if (deliveredFrames < expected - format.sampleRate) deliveredFrames = expected - format.sampleRate / 10
                }
            }
            com(client, 11) // Stop
            queue.end()
        } catch (e: Throwable) {
            if (ready.count > 0) startError = e
            queue.end(IllegalStateException("擷取播放的聲音中斷：${e.message}", e))
        } finally {
            ready.countDown()
            capture?.let { com(it, 2) }
            client?.let { com(it, 2) }
            device?.let { com(it, 2) }
            enumerator?.let { com(it, 2) }
            mixFormat?.let { ole.CoTaskMemFree(it) }
            ole.CoUninitialize()
        }
    }

    /** Mix format of the output device (WAVEFORMATEX / WAVEFORMATEXTENSIBLE). */
    internal data class WaveFormat(val tag: Int, val channels: Int, val sampleRate: Int, val bits: Int, val blockAlign: Int, val isFloat: Boolean) {
        fun toFloats(data: Pointer, frames: Int): FloatArray {
            val n = frames * channels
            return when {
                isFloat && bits == 32 -> data.getFloatArray(0, n)
                !isFloat && bits == 16 -> data.getShortArray(0, n).let { s -> FloatArray(n) { s[it] / 32768f } }
                !isFloat && bits == 32 -> data.getIntArray(0, n).let { s -> FloatArray(n) { (s[it] / 2147483648.0).toFloat() } }
                !isFloat && bits == 24 -> FloatArray(n) { i ->
                    val o = i * 3L
                    val v = (data.getByte(o).toInt() and 0xff) or ((data.getByte(o + 1).toInt() and 0xff) shl 8) or (data.getByte(o + 2).toInt() shl 16)
                    v / 8388608f
                }
                else -> throw IllegalStateException("不支援的聲音格式（$bits 位元）")
            }
        }

        companion object {
            fun read(p: Pointer): WaveFormat {
                val tag = p.getShort(0).toInt() and 0xffff
                val channels = p.getShort(2).toInt() and 0xffff
                val rate = p.getInt(4)
                val blockAlign = p.getShort(12).toInt() and 0xffff
                val bits = p.getShort(14).toInt() and 0xffff
                val isFloat = when (tag) {
                    WAVE_FORMAT_IEEE_FLOAT -> true
                    WAVE_FORMAT_EXTENSIBLE -> {
                        // SubFormat GUID at offset 24; its first 4 bytes are the format tag.
                        p.getInt(24) == WAVE_FORMAT_IEEE_FLOAT
                    }
                    else -> false
                }
                return WaveFormat(tag, channels, rate, bits, blockAlign, isFloat)
            }
        }
    }

    private companion object {
        val CLSID_MMDeviceEnumerator = Guid.CLSID("{BCDE0395-E52F-467C-8E3D-C4579291692E}")
        val IID_IMMDeviceEnumerator = Guid.IID("{A95664D2-9614-4F35-A746-DE8DB63617E6}")
        val IID_IAudioClient = Guid.IID("{1CB9AD4C-DBFA-4C32-B178-C2F568A703B2}")
        val IID_IAudioCaptureClient = Guid.IID("{C8ADBD64-E71E-48A0-A4DE-185C395CD317}")
        const val CLSCTX_ALL = 0x17
        const val E_RENDER = 0
        const val E_CONSOLE = 0
        const val SHAREMODE_SHARED = 0
        const val STREAMFLAGS_LOOPBACK = 0x00020000
        const val BUFFERFLAGS_SILENT = 0x2
        const val WAVE_FORMAT_IEEE_FLOAT = 3
        const val WAVE_FORMAT_EXTENSIBLE = 0xFFFE
        const val E_NOTFOUND = 0x80070490.toInt()

        /** Calls method [index] of the COM object's vtable with [args] (the object pointer goes first). */
        fun com(obj: Pointer, index: Int, vararg args: Any?): Int {
            val vtable = obj.getPointer(0)
            val fn = Function.getFunction(vtable.getPointer(index.toLong() * Native.POINTER_SIZE), Function.ALT_CONVENTION)
            return fn.invokeInt(arrayOf<Any?>(obj, *args))
        }

        fun check(hr: Int, what: String) {
            if (hr < 0) throw IllegalStateException("$what 失敗（0x%08X）".format(hr))
        }
    }
}
