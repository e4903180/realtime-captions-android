package tw.captions.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 雙軌 (ADR-048): the screen shows the phone's offline engine as usual (first words after about
 * 1 s, speaker letters from its voice grouping), while the same audio also goes to a cloud engine.
 * When the cloud has finished the same stretch of speech, its more accurate text replaces the
 * offline text of those lines. Speaker letters, line breaks and timing stay the offline engine's.
 *
 * The two engines cut speech into sentences differently, so finished sentences are matched by
 * where they are in the audio ([TranscriptEvent.Final.span]): sentences that overlap form a group,
 * and a group is replaced once both engines have finished everything that could still belong to it.
 * When one cloud sentence covers two offline lines, its text is split at the time between them.
 *
 * Pure logic, shared by the Android and iPhone apps; call it on one thread.
 */
class DualTrack(
    private val assembler: CaptionAssembler,
    /** Sentences must overlap by more than this (seconds) to be the same speech; their edges are estimates. */
    private val overlapSec: Double = 0.2,
) {
    private class Item(val start: Double, val end: Double, val text: String, val seq: Int = -1) {
        val offline get() = seq >= 0
    }

    private val offline = ArrayList<Item>()
    private val cloud = ArrayList<Item>()
    private var offlineUntil = 0.0
    private var cloudUntil = 0.0

    /** False once the cloud stopped (error, limit): lines keep the offline text. */
    var cloudActive = true
        private set

    /** Offline sentences whose text the cloud replaced, and ones it left alone (the cloud heard nothing there). */
    var replaced = 0
        private set
    var kept = 0
        private set

    /** Offline sentences still waiting for the cloud. */
    val waiting: Int get() = offline.size

    /** Starts a new listening session (both engines count audio from 0 again). */
    fun reset() {
        offline.clear()
        cloud.clear()
        offlineUntil = 0.0
        cloudUntil = 0.0
        cloudActive = true
        replaced = 0
        kept = 0
    }

    /**
     * The screen was cleared ([CaptionAssembler.reset]) while listening goes on: sentences still
     * waiting belong to lines that are gone. The audio clock keeps running.
     */
    fun linesCleared() {
        offline.clear()
        cloud.clear()
    }

    /** Every event of the offline engine goes through here (instead of [CaptionAssembler.onEvent]). */
    fun onOffline(event: TranscriptEvent): CaptionState {
        val state = assembler.onEvent(event)
        if (event !is TranscriptEvent.Final) return state
        val span = event.span ?: return state
        offlineUntil = max(offlineUntil, span.endSec)
        if (cloudActive && event.text.isNotBlank()) offline += Item(span.startSec, span.endSec, event.text, assembler.lastFinalSeq)
        return settle()
    }

    /**
     * Events of the cloud engine. Only finished sentences with a [TranscriptEvent.Final.span] are
     * used; everything else (its partial text, speaker labels, the meter) is ignored. Returns the
     * new state when lines changed, else null.
     */
    fun onCloud(event: TranscriptEvent): CaptionState? {
        if (!cloudActive || event !is TranscriptEvent.Final) return null
        val span = event.span ?: return null
        cloudUntil = max(cloudUntil, span.endSec)
        if (event.text.isNotBlank()) cloud += Item(span.startSec, span.endSec, event.text)
        val before = assembler.state
        val after = settle()
        return if (after === before) null else after
    }

    /** The cloud stopped for good this session: lines still waiting keep the offline text. */
    fun cloudStopped() {
        cloudActive = false
        kept += offline.size
        offline.clear()
        cloud.clear()
    }

    /** Replaces every group both engines have finished. */
    private fun settle(): CaptionState {
        var state = assembler.state
        val ready = min(offlineUntil, cloudUntil) + overlapSec
        for (group in groups()) {
            val end = group.maxOf { it.end }
            if (end > ready) break
            state = replace(group)
            offline.removeAll { it in group }
            cloud.removeAll { it in group }
        }
        return state
    }

    /** Offline and cloud sentences, in order, grouped where they overlap. */
    private fun groups(): List<List<Item>> {
        val all = (offline + cloud).sortedBy { it.start }
        val out = ArrayList<MutableList<Item>>()
        var end = Double.NEGATIVE_INFINITY
        for (item in all) {
            if (out.isNotEmpty() && item.start < end - overlapSec) {
                out.last() += item
                end = max(end, item.end)
            } else {
                out += mutableListOf(item)
                end = item.end
            }
        }
        return out
    }

    private fun replace(group: List<Item>): CaptionState {
        val lines = group.filter { it.offline }.sortedBy { it.start }
        val clouds = group.filter { !it.offline }.sortedBy { it.start }
        if (lines.isEmpty()) return assembler.state // the cloud heard speech the phone missed: no line to put it on
        if (clouds.isEmpty()) {
            kept += lines.size
            return assembler.state
        }
        // Where one offline line ends and the next begins: the middle of the pause between them.
        val cuts = lines.zipWithNext { a, b -> (a.end + b.start) / 2 }
        val texts = Array(lines.size) { StringBuilder() }
        for (c in clouds) {
            for ((k, piece) in split(c, cuts).withIndex()) {
                val t = texts[k]
                val p = piece.trim()
                if (p.isEmpty()) continue
                // English words from two cloud sentences need a space; Chinese runs on.
                if (t.isNotEmpty() && !t.last().isCjk() && !p.first().isCjk() && !t.last().isWhitespace()) t.append(' ')
                t.append(p)
            }
        }
        var state = assembler.state
        for ((k, line) in lines.withIndex()) {
            val text = texts[k].toString().trim()
            if (text.isEmpty() || !text.any { it.isLetterOrDigit() || it.isCjk() }) {
                kept++
            } else {
                state = assembler.revise(line.seq, text)
                replaced++
            }
        }
        return state
    }

    /** Cuts one cloud sentence into one piece per offline line, assuming an even speaking rate. */
    private fun split(c: Item, cuts: List<Double>): List<String> {
        val pieces = MutableList(cuts.size + 1) { "" }
        val dur = c.end - c.start
        var from = 0
        var first = 0
        for ((k, cut) in cuts.withIndex()) {
            if (cut <= c.start) first = k + 1
        }
        var last = first
        for ((k, cut) in cuts.withIndex()) {
            if (cut < c.end && k >= first) {
                val at = if (dur <= 0) from else cutPoint(c.text, ((cut - c.start) / dur).coerceIn(0.0, 1.0)).coerceAtLeast(from)
                pieces[last] = c.text.substring(from, at)
                from = at
                last = k + 1
            }
        }
        pieces[last] = c.text.substring(from)
        return pieces
    }

    /**
     * Index in [text] at [fraction] of its spoken characters, moved to a nearby punctuation mark or
     * space (within three characters) so words and sentences stay whole.
     */
    private fun cutPoint(text: String, fraction: Double): Int {
        val spoken = text.indices.filter { text[it].isLetterOrDigit() || text[it].isCjk() }
        if (spoken.isEmpty()) return text.length
        val n = (spoken.size * fraction).roundToInt()
        if (n <= 0) return 0
        if (n >= spoken.size) return text.length
        val at = spoken[n]
        // A break right after punctuation or a space, close to the estimate, reads better.
        val near = (max(1, at - 3)..min(text.length - 1, at + 3))
            .filter { !text[it - 1].isLetterOrDigit() && !text[it - 1].isCjk() }
            .minByOrNull { abs(it - at) }
        return near ?: at
    }
}
