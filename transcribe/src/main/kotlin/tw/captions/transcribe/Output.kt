package tw.captions.transcribe

import org.json.JSONArray
import org.json.JSONObject
import tw.captions.core.Transcript
import java.io.File
import java.util.Locale
import kotlin.math.roundToLong

/** One finished line: seconds from the start of the file. */
data class Segment(
    val start: Double,
    val end: Double,
    /** "A", "B", … or null (speakers off, or too short to tell). */
    val speaker: String?,
    val text: String,
)

data class TranscriptResult(
    val source: File,
    val engine: String,
    val durationSec: Double,
    val processingSec: Double,
    val segments: List<Segment>,
)

object Output {
    /** "01:02:03" (or "02:03" for files under an hour). */
    fun clock(sec: Double, hours: Boolean): String {
        val s = sec.coerceAtLeast(0.0).roundToLong()
        return if (hours) String.format(Locale.ROOT, "%02d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
        else String.format(Locale.ROOT, "%02d:%02d", s / 60, s % 60)
    }

    fun text(r: TranscriptResult): String = buildString {
        val hours = r.durationSec >= 3600
        val speakers = r.segments.mapNotNull { it.speaker }.distinct().sorted()
        append("逐字稿：").append(r.source.name).append('\n')
        append("長度 ").append(clock(r.durationSec, true)).append("，辨識：").append(r.engine)
        if (speakers.isNotEmpty()) append("，說話者 ").append(speakers.joinToString("、"))
        append("\n（自動辨識，可能有錯字；時間是影片中的位置）\n\n")
        for (s in r.segments) {
            append('[').append(clock(s.start, hours)).append("] ")
            s.speaker?.let { append(it).append('：') }
            append(s.text).append('\n')
        }
    }

    fun srt(r: TranscriptResult): String = Transcript(
        id = r.source.name,
        startedMs = 0,
        endedMs = (r.durationSec * 1000).roundToLong(),
        engine = r.engine,
        lines = r.segments.mapIndexed { i, s -> Transcript.Line(i.toLong(), s.speaker, s.text, s.start, s.end) },
    ).srt()

    fun json(r: TranscriptResult): String = JSONObject()
        .put("source", r.source.name)
        .put("engine", r.engine)
        .put("duration_sec", round2(r.durationSec))
        .put("processing_sec", round2(r.processingSec))
        .put(
            "segments",
            JSONArray(
                r.segments.map {
                    JSONObject().put("start", round2(it.start)).put("end", round2(it.end))
                        .put("speaker", it.speaker ?: JSONObject.NULL).put("text", it.text)
                },
            ),
        )
        .toString(1)

    /** Writes the chosen formats next to each other as [base].txt / .srt / .json; returns the files. */
    fun write(r: TranscriptResult, base: File, formats: Set<String>): List<File> {
        base.absoluteFile.parentFile?.mkdirs()
        val out = mutableListOf<File>()
        fun put(ext: String, body: String) {
            val f = File(base.path + "." + ext)
            f.writeText(body, Charsets.UTF_8)
            out += f
        }
        if ("txt" in formats) put("txt", text(r))
        if ("srt" in formats) put("srt", srt(r))
        if ("json" in formats) put("json", json(r))
        return out
    }

    private fun round2(x: Double) = Math.round(x * 100) / 100.0
}

/**
 * Same line joining as the caption screen (ADR-024, ADR-041): a line by the same person starting
 * less than [gapSec] after the previous one ends joins it, until the line has [maxChars]
 * characters. Joined pieces are separated by a space, as the apps do, not by a comma.
 */
fun mergeLines(segments: List<Segment>, gapSec: Double = 1.5, maxChars: Int = 80): List<Segment> {
    if (gapSec <= 0) return segments
    val out = mutableListOf<Segment>()
    for (s in segments) {
        val last = out.lastOrNull()
        if (last != null && s.speaker == last.speaker && s.start - last.end <= gapSec && last.text.length < maxChars) {
            out[out.size - 1] = last.copy(end = maxOf(last.end, s.end), text = joinText(last.text, s.text))
        } else {
            out += s
        }
    }
    return out
}

internal fun joinText(a: String, b: String): String {
    if (a.isEmpty()) return b
    val start = b.firstOrNull() ?: return a
    fun word(c: Char) = c.isLetterOrDigit() || c in '一'..'鿿' || c in '㐀'..'䶿'
    return if (word(a.last()) && word(start)) "$a $b" else a + b
}
