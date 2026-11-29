package tw.captions.pc

import tw.captions.pc.audio.Platform
import tw.captions.pc.audio.SoundSource
import java.io.File
import java.util.Base64
import java.util.prefs.Preferences

/** Everything the user can change, kept between runs (Java Preferences: the registry on Windows, a plist on Mac). */
data class Settings(
    val source: SoundSource = SoundSource.SYSTEM,
    val engine: String = ENGINE_OFFLINE,
    val speakersOn: Boolean = true,
    val fontSize: Int = 28,
    /** Caption bar background, 0 (clear) to 1 (solid). */
    val opacity: Float = 0.65f,
    /** Finished lines shown above the current one. */
    val lines: Int = 2,
    val azureRegion: String = "eastasia",
    val vocabulary: List<String> = emptyList(),
    val saveTranscripts: Boolean = true,
    /** Caption bar position and size (screen pixels); null centres it at the bottom of the screen. */
    val barX: Int? = null,
    val barY: Int? = null,
    val barWidth: Int = 900,
    val barHeight: Int = 170,
) {
    companion object {
        const val ENGINE_OFFLINE = "sherpa-onnx"
        const val ENGINE_AZURE = "azure"
        private val prefs: Preferences = Preferences.userRoot().node("tw/captions/pc")

        fun load(): Settings = Settings().let { d ->
            Settings(
                source = runCatching { SoundSource.valueOf(prefs.get("source", d.source.name)) }.getOrDefault(d.source),
                engine = prefs.get("engine", d.engine),
                speakersOn = prefs.getBoolean("speakersOn", d.speakersOn),
                fontSize = prefs.getInt("fontSize", d.fontSize),
                opacity = prefs.getFloat("opacity", d.opacity),
                lines = prefs.getInt("lines", d.lines),
                azureRegion = prefs.get("azureRegion", d.azureRegion),
                vocabulary = prefs.get("vocabulary", "").lines().map { it.trim() }.filter { it.isNotEmpty() },
                saveTranscripts = prefs.getBoolean("saveTranscripts", d.saveTranscripts),
                barX = prefs.getInt("barX", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE },
                barY = prefs.getInt("barY", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE },
                barWidth = prefs.getInt("barWidth", d.barWidth),
                barHeight = prefs.getInt("barHeight", d.barHeight),
            )
        }

        fun save(s: Settings) {
            prefs.put("source", s.source.name)
            prefs.put("engine", s.engine)
            prefs.putBoolean("speakersOn", s.speakersOn)
            prefs.putInt("fontSize", s.fontSize)
            prefs.putFloat("opacity", s.opacity)
            prefs.putInt("lines", s.lines)
            prefs.put("azureRegion", s.azureRegion)
            prefs.put("vocabulary", s.vocabulary.joinToString("\n"))
            prefs.putBoolean("saveTranscripts", s.saveTranscripts)
            s.barX?.let { prefs.putInt("barX", it) } ?: prefs.remove("barX")
            s.barY?.let { prefs.putInt("barY", it) } ?: prefs.remove("barY")
            prefs.putInt("barWidth", s.barWidth)
            prefs.putInt("barHeight", s.barHeight)
            runCatching { prefs.flush() }
        }

        fun getDouble(key: String, default: Double) = prefs.getDouble(key, default)
        fun putDouble(key: String, value: Double) = prefs.putDouble(key, value)
        fun getString(key: String, default: String) = prefs.get(key, default)
        fun putString(key: String, value: String) = prefs.put(key, value)
    }
}

/** Folders the app writes to. Nothing goes next to the program, so updates and uninstalls are clean. */
object AppDirs {
    /** Downloaded models and other data (%LOCALAPPDATA%\即時字幕, ~/Library/Application Support/即時字幕). */
    val data: File by lazy {
        val base = when {
            Platform.isWindows -> System.getenv("LOCALAPPDATA")?.let(::File) ?: File(System.getProperty("user.home"), "AppData/Local")
            Platform.isMac -> File(System.getProperty("user.home"), "Library/Application Support")
            else -> File(System.getenv("XDG_DATA_HOME") ?: "${System.getProperty("user.home")}/.local/share")
        }
        File(base, "Captions").apply { mkdirs() }
    }
    val models: File get() = File(data, "models")

    /** Saved transcripts, where the user can find them: Documents/即時字幕逐字稿. */
    val transcripts: File by lazy {
        File(File(System.getProperty("user.home"), "Documents"), "即時字幕逐字稿")
    }
}

/**
 * The user's own cloud key, never in plain text on disk: Windows DPAPI (tied to the Windows
 * account) or the macOS Keychain. Elsewhere it is only kept in memory.
 */
object SecretStore {
    private const val SERVICE = "tw.captions.pc"
    private val memory = mutableMapOf<String, String>()

    fun get(name: String): String? = runCatching {
        when {
            Platform.isWindows -> Settings.getString("secret.$name", "").takeIf { it.isNotEmpty() }?.let {
                String(com.sun.jna.platform.win32.Crypt32Util.cryptUnprotectData(Base64.getDecoder().decode(it)), Charsets.UTF_8)
            }
            Platform.isMac -> {
                val p = ProcessBuilder("security", "find-generic-password", "-s", SERVICE, "-a", name, "-w").redirectErrorStream(false).start()
                val out = p.inputStream.bufferedReader().readText().trim()
                if (p.waitFor() == 0 && out.isNotEmpty()) out else null
            }
            else -> memory[name]
        }
    }.getOrNull()

    fun put(name: String, value: String?) {
        runCatching {
            when {
                Platform.isWindows ->
                    if (value.isNullOrEmpty()) Settings.putString("secret.$name", "")
                    else Settings.putString("secret.$name", Base64.getEncoder().encodeToString(com.sun.jna.platform.win32.Crypt32Util.cryptProtectData(value.toByteArray(Charsets.UTF_8))))
                Platform.isMac -> {
                    ProcessBuilder("security", "delete-generic-password", "-s", SERVICE, "-a", name).start().waitFor()
                    if (!value.isNullOrEmpty()) {
                        // -U updates; the key goes on the command line of a short-lived local process only.
                        ProcessBuilder("security", "add-generic-password", "-U", "-s", SERVICE, "-a", name, "-w", value).start().waitFor()
                    }
                }
                else -> if (value.isNullOrEmpty()) memory.remove(name) else memory[name] = value
            }
        }
    }
}
