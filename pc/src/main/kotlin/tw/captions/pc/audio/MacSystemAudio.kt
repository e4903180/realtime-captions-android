package tw.captions.pc.audio

import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * What the Mac is playing, read from the bundled `captions-audio-tap` helper (macos/SystemAudioTap.swift,
 * a Core Audio process tap, macOS 14.2+). The helper writes its sample rate, then mono floats.
 */
class MacSystemAudio(helper: File = findHelper()) : AudioSource {
    private val process: Process = ProcessBuilder(helper.path).redirectError(ProcessBuilder.Redirect.PIPE).start()
    private val queue = AudioQueue()
    private val errors = StringBuilder()
    @Volatile private var running = true
    private val thread: Thread

    init {
        Thread({ process.errorStream.bufferedReader().forEachLine { synchronized(errors) { errors.appendLine(it) } } }, "audio-tap-stderr")
            .apply { isDaemon = true; start() }
        val input = DataInputStream(process.inputStream.buffered(1 shl 14))
        val rate = try {
            Integer.reverseBytes(input.readInt())
        } catch (e: EOFException) {
            process.waitFor()
            throw IllegalStateException(helperError() ?: "無法擷取 Mac 播放的聲音")
        }
        thread = Thread({ pump(input, rate) }, "mac-audio-tap").apply { isDaemon = true; start() }
    }

    private fun helperError(): String? {
        val line = synchronized(errors) { errors.toString() }.lineSequence().lastOrNull { it.isNotBlank() }?.removePrefix("captions-audio-tap: ") ?: return null
        return if ("NO_PERMISSION" in line) NO_PERMISSION else line
    }

    private fun pump(input: DataInputStream, rate: Int) {
        val resampler = Resampler(rate, 1)
        val bytes = ByteArray(rate / 50 * 4) // 20 ms
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        try {
            while (running) {
                input.readFully(bytes)
                buf.rewind()
                val samples = FloatArray(bytes.size / 4) { buf.float }
                queue.push(resampler.process(samples))
            }
            queue.end()
        } catch (e: Exception) {
            queue.end(if (running) IllegalStateException(helperError() ?: "擷取 Mac 播放的聲音中斷") else null)
        }
    }

    override fun read(buffer: FloatArray): Int = queue.read(buffer)

    override fun close() {
        running = false
        runCatching { process.outputStream.close() } // the helper exits when its stdin closes
        if (!process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) process.destroy()
    }

    companion object {
        const val HELPER = "captions-audio-tap"
        const val NO_PERMISSION = "Mac 還沒允許「Captions」錄製系統聲音。請到「系統設定 > 隱私權與安全性 > 螢幕與系統錄音」，在「系統聲音錄製」打開 Captions，再按開始。"

        /** Inside the app bundle (Compose app resources), or next to the build output when run from Gradle. */
        fun findHelper(): File {
            val candidates = listOfNotNull(
                System.getProperty("compose.application.resources.dir")?.let { File(it, HELPER) },
                File("pc/build/mac-resources/macos/$HELPER"),
                File("build/mac-resources/macos/$HELPER"),
            )
            val found = candidates.firstOrNull { it.isFile }
                ?: throw IllegalStateException("找不到 Mac 聲音擷取元件，請重新安裝即時字幕")
            if (found.canExecute()) return found
            // Packaging can drop the executable bit: run a copy from the app's data folder instead.
            val copy = File(tw.captions.pc.AppDirs.data, HELPER)
            if (!copy.isFile || copy.length() != found.length()) found.copyTo(copy, overwrite = true)
            copy.setExecutable(true)
            return copy
        }
    }
}
