package tw.captions.app

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.SocketTimeoutException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 眼鏡模式 (ADR-050): the glasses have no keyboard, so the Azure key is sent to them once over
 * Wi-Fi instead of typed. The key is never part of the APK (it is public on GitHub).
 *
 * While no key is stored, the glasses screen shows `http://<address>:8765` and a 4-digit code.
 * A computer on the same Wi-Fi sends:
 *
 *     curl -X POST "http://<address>:8765/key?code=1234" --data-binary @azure.env
 *
 * where the file holds `AZURE_SPEECH_KEY=…` and `AZURE_SPEECH_REGION=…` lines and/or an
 * `ANTHROPIC_API_KEY=…` line (AI proof-reading, ADR-026; switched on when it arrives). A wrong
 * code is refused; the listener stops once both keys are stored. tools/glasses/send-key.sh asks
 * for the values and sends them without writing a file.
 */
class GlassesKeyReceiver(private val onKeys: (Keys) -> Unit) {

    /** What a request carried; blank values are left out. */
    data class Keys(val azureKey: String?, val azureRegion: String?, val anthropicKey: String?)


    val code: String = (1000..9999).random().toString()
    private var server: ServerSocket? = null
    private var job: Job? = null

    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) {
            val socket = runCatching { ServerSocket(PORT).apply { soTimeout = 1000 } }.getOrNull() ?: return@launch
            server = socket
            try {
                while (isActive) {
                    val client = try {
                        socket.accept()
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: java.io.IOException) {
                        break // closed by stop(): an uncaught error here used to crash the app
                    }
                    // One bad connection must never take the app down.
                    runCatching {
                        client.use { c ->
                            c.soTimeout = 5000
                            val reply = runCatching { handle(BufferedReader(InputStreamReader(c.getInputStream(), Charsets.UTF_8))) }
                                .getOrElse { 400 to "bad request" }
                            val body = reply.second.toByteArray()
                            c.getOutputStream().write(
                                ("HTTP/1.1 ${reply.first} ${if (reply.first == 200) "OK" else "Error"}\r\n" +
                                    "Content-Type: text/plain; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray() + body,
                            )
                        }
                    }
                }
            } finally {
                runCatching { socket.close() }
            }
        }
    }

    /** Stops listening. The socket is closed by the listening coroutine itself (within a second). */
    fun stop() {
        job?.cancel()
        job = null
        server = null
    }

    private fun handle(reader: BufferedReader): Pair<Int, String> {
        val requestLine = reader.readLine() ?: return 400 to "empty"
        var length = 0
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            if (line.lowercase().startsWith("content-length:")) length = line.substringAfter(':').trim().toIntOrNull() ?: 0
        }
        val parsed = parse(requestLine, length.coerceAtMost(MAX_BODY), reader) ?: return 400 to "expected POST /key?code=NNNN"
        if (parsed.code != code) return 403 to "wrong code"
        val keys = keysFrom(parseEnv(parsed.body)) ?: return 400 to "no AZURE_SPEECH_KEY or ANTHROPIC_API_KEY"
        onKeys(keys)
        return 200 to "saved"
    }

    private class Request(val code: String?, val body: String)

    private fun parse(requestLine: String, length: Int, reader: BufferedReader): Request? {
        val parts = requestLine.split(' ')
        if (parts.size < 2 || parts[0] != "POST" || !parts[1].startsWith("/key")) return null
        val code = parts[1].substringAfter("code=", "").takeWhile { it.isDigit() }.ifEmpty { null }
        val buf = CharArray(length)
        var read = 0
        while (read < length) {
            val n = reader.read(buf, read, length - read)
            if (n < 0) break
            read += n
        }
        return Request(code, String(buf, 0, read))
    }

    companion object {
        const val PORT = 8765
        private const val MAX_BODY = 4096

        /** The keys in an env file, or null when it has neither. */
        fun keysFrom(env: Map<String, String>): Keys? {
            val azure = env["AZURE_SPEECH_KEY"]?.takeIf { it.isNotBlank() }
            val anthropic = env["ANTHROPIC_API_KEY"]?.takeIf { it.isNotBlank() }
            if (azure == null && anthropic == null) return null
            return Keys(azure, env["AZURE_SPEECH_REGION"]?.takeIf { it.isNotBlank() }, anthropic)
        }

        /** `NAME=value` lines; blank lines, comments and quotes are ignored. */
        fun parseEnv(text: String): Map<String, String> = text.lines().mapNotNull { l ->
            val t = l.trim()
            if (t.isEmpty() || t.startsWith("#") || '=' !in t) return@mapNotNull null
            t.substringBefore('=').trim() to t.substringAfter('=').trim().trim('"', '\'')
        }.toMap()

        /** The glasses' Wi-Fi IPv4 address, or null when not on a network. */
        fun address(): String? = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
        }.getOrNull()
    }
}
