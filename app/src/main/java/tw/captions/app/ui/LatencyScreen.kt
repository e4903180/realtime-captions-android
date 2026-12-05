package tw.captions.app.ui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import tw.captions.app.history.LatencyStore
import tw.captions.core.Latency
import tw.captions.core.LatencyAnalysis
import tw.captions.core.LatencyGroup
import tw.captions.core.LatencyReport
import tw.captions.core.LatencySession
import tw.captions.core.LatencySummary
import kotlin.math.roundToInt
import java.io.File

private val Sub: Color @Composable get() = LocalPalette.current.sub
private val Danger: Color @Composable get() = LocalPalette.current.error

/**
 * 延遲分析與紀錄 (ADR-046, ADR-049): the analysis of all saved sessions on the phone itself
 * (shared core [LatencyAnalysis]: conclusions, per engine, histogram, per network, slow moments),
 * then each session, which opens to a chart of its delay over time. Sharing the logs stays as an
 * option. Only looks; never changes the engine.
 */
@Composable
fun LatencyScreen(
    load: () -> List<LatencySession>,
    export: () -> File,
    onDeleteAll: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var sessions by remember { mutableStateOf(load()) }
    var confirmDelete by remember { mutableStateOf(false) }
    var range by remember { mutableStateOf(Range.WEEK) }
    var tab by remember { mutableStateOf(0) }
    val report = remember(sessions, range) { LatencyAnalysis.analyze(sessions, range.since(System.currentTimeMillis())) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier.fillMaxSize().background(LocalPalette.current.surface).safeDrawingPadding().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("延遲分析", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                TextButton(onClick = onDismiss) { Text("完成", color = Ink, fontSize = 18.sp) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("分析", "每次紀錄").forEachIndexed { i, label ->
                    if (tab == i) Button(onClick = { tab = i }) { Text(label) }
                    else OutlinedButton(onClick = { tab = i }) { Text(label, color = Ink) }
                }
            }
            if (sessions.isEmpty()) {
                Text("還沒有紀錄。開始字幕並說幾句話後再回來看。", color = Sub, fontSize = 16.sp)
            }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
                if (tab == 0 && sessions.isNotEmpty()) {
                    item {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Range.entries.forEach { r ->
                                FilterChip(selected = r == range, onClick = { range = r }, label = { Text(r.label) })
                            }
                        }
                    }
                    item { Analysis(report) }
                }
                if (tab == 1) {
                    item {
                        Text(
                            "每次開始字幕，手機都會記下每段字幕比說話慢了幾秒。只記時間、字數和網路種類，" +
                                "不記字幕內容和聲音，也不會自動上傳。點一次紀錄可以看延遲的變化。",
                            color = Sub, fontSize = 14.sp,
                        )
                    }
                    item {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { share(context, export()) }, enabled = sessions.isNotEmpty()) { Text("分享紀錄檔", color = Ink) }
                            OutlinedButton(onClick = { confirmDelete = true }, enabled = sessions.isNotEmpty()) { Text("全部刪除", color = Danger) }
                        }
                    }
                    items(sessions) { SessionCard(it) }
                }
            }
        }
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("刪除所有延遲紀錄？") },
            text = { Text("刪除後無法復原。正在進行中的這一次會保留。") },
            confirmButton = { TextButton(onClick = { onDeleteAll(); sessions = load(); confirmDelete = false }) { Text("刪除", color = Danger) } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("取消") } },
        )
    }
}

private enum class Range(val label: String, val days: Int) {
    WEEK("最近 7 天", 7), MONTH("最近 30 天", 30), ALL("全部", 0);

    fun since(nowMs: Long): Long = if (days == 0) 0L else nowMs - days * 86_400_000L
}

private fun sec(x: Double?) = x?.let { "%.1f 秒".format(it) } ?: "—"

private fun pct(x: Double) = "${(x * 100).roundToInt()}%"

/** The analysis of every saved session in the chosen range (ADR-049). */
@Composable
private fun Analysis(r: LatencyReport) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (r.lines == 0) {
            Text("這段時間沒有紀錄。", color = Sub, fontSize = 16.sp)
            return
        }
        Card {
            Heading("結論")
            r.findings.forEach { Text("・$it", color = Ink, fontSize = 15.sp) }
            Text("「出字延遲」是每句從開口到第一個字出現的時間；「一般」是中位數，「九成」是 90% 的句子在這之內。", color = Sub, fontSize = 13.sp)
        }
        Card {
            Heading("依引擎")
            r.byEngine.forEach { g -> GroupRow(g) }
        }
        Card {
            Heading("出字延遲分佈（${r.lines} 句）")
            val most = r.histogram.maxOf { it.share }.coerceAtLeast(0.01)
            r.histogram.forEach { b ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(b.label, color = Ink, fontSize = 13.sp, modifier = Modifier.width(92.dp))
                    Box(Modifier.weight(1f).height(16.dp)) {
                        Box(
                            Modifier.fillMaxWidth((b.share / most).toFloat().coerceIn(0f, 1f)).fillMaxHeight()
                                .background(if (b.fromSec >= LatencySummary.SLOW_SEC) Danger else LocalPalette.current.accent, RoundedCornerShape(3.dp)),
                        )
                    }
                    Text("${b.lines}（${pct(b.share)}）", color = Sub, fontSize = 13.sp, modifier = Modifier.padding(start = 6.dp).width(80.dp))
                }
            }
        }
        if (r.byNetwork.isNotEmpty()) {
            Card {
                Heading("雲端依網路")
                r.byNetwork.forEach { g -> GroupRow(g) }
            }
        }
        Card {
            Heading("最慢的時刻")
            if (r.slowMoments.isEmpty()) Text("沒有慢到 ${LatencySummary.SLOW_SEC.toInt()} 秒以上的時候。", color = Sub, fontSize = 15.sp)
            r.slowMoments.take(10).forEach { m ->
                Text("${LatencyStore.dayClock(m.atMs)}・${LatencyAnalysis.engineName(m.engine)}・最慢 ${sec(m.worstSec)}", color = Ink, fontSize = 15.sp)
                val parts = buildString {
                    append(m.place)
                    append("（手機 ${sec(m.phoneSec)}")
                    m.afterSentSec?.let { append("、送出後 ${sec(it)}") }
                    append("）・${LatencyAnalysis.networkName(m.network)}")
                    if (m.lastedSec >= 1) append("・持續 ${sec(m.lastedSec)}")
                }
                Text(parts, color = Sub, fontSize = 13.sp)
            }
            if (r.slowMoments.size > 10) Text("…另外 ${r.slowMoments.size - 10} 次", color = Sub, fontSize = 13.sp)
        }
    }
}

@Composable
private fun GroupRow(g: LatencyGroup) {
    Text("${g.name}（${g.sessions} 次、${g.lines} 句）", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
    Text(
        "一般 ${sec(g.medianSec)}・九成 ${sec(g.p90Sec)}・最慢 ${sec(g.maxSec)}・慢 ${LatencySummary.SLOW_SEC.toInt()} 秒以上 ${pct(g.slowShare)}",
        color = if (g.slowShare > 0) Ink else Sub, fontSize = 14.sp,
    )
}

@Composable
private fun Heading(text: String) = Text(text, color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)

@Composable
private fun Card(content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().border(1.dp, Sub.copy(alpha = 0.4f), RoundedCornerShape(10.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) { content() }
}

/** Delay over the session: blue line = total, orange = part waiting on the phone, red dashes = 3 s. */
@Composable
private fun Timeline(s: LatencySession) {
    val points = remember(s) { LatencyAnalysis.timeline(s) }
    if (points.size < 2) return
    val total = LocalPalette.current.accent
    val phone = Color(0xFFE07B39)
    val slow = Danger
    val grid = Sub.copy(alpha = 0.3f)
    val top = maxOf(LatencySummary.SLOW_SEC + 1, points.maxOf { it.lagSec } * 1.1)
    val end = points.last().elapsedSec.coerceAtLeast(1.0)
    Canvas(Modifier.fillMaxWidth().height(120.dp)) {
        fun x(t: Double) = (t / end * size.width).toFloat()
        fun y(v: Double) = (size.height - v / top * size.height).toFloat()
        drawLine(grid, Offset(0f, size.height), Offset(size.width, size.height))
        drawLine(slow, Offset(0f, y(LatencySummary.SLOW_SEC)), Offset(size.width, y(LatencySummary.SLOW_SEC)), pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 8f)))
        val phonePath = Path().apply {
            moveTo(x(points.first().elapsedSec), size.height)
            points.forEach { lineTo(x(it.elapsedSec), y(it.backlogSec)) }
            lineTo(x(points.last().elapsedSec), size.height)
            close()
        }
        drawPath(phonePath, phone.copy(alpha = 0.5f))
        val line = Path().apply {
            points.forEachIndexed { i, p -> if (i == 0) moveTo(x(p.elapsedSec), y(p.lagSec)) else lineTo(x(p.elapsedSec), y(p.lagSec)) }
        }
        drawPath(line, total, style = Stroke(width = 2f))
        points.filter { it.first }.forEach { drawCircle(total, 3f, Offset(x(it.elapsedSec), y(it.lagSec))) }
    }
    Text("藍線：延遲；橘色：卡在手機的部分；紅虛線：${LatencySummary.SLOW_SEC.toInt()} 秒；圓點：每句第一個字。最高 ${sec(points.maxOf { it.lagSec })}，橫軸共 ${minutes(end)}。", color = Sub, fontSize = 12.sp)
}

@Composable
private fun SessionCard(s: LatencySession) {
    val sum = s.summary()
    var open by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().border(1.dp, Sub.copy(alpha = 0.4f), RoundedCornerShape(10.dp)).clickable { open = !open }.padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text("${LatencyStore.title(s)}・${LatencyAnalysis.engineName(s.engine)}・${minutes(s.durationSec)}", color = Ink, fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Text("開口到出字：一般 ${sec(sum.firstMedianSec)}，較慢時 ${sec(sum.firstP90Sec)}（共 ${sum.lines} 句）", color = Ink, fontSize = 15.sp)
        val worst = sum.maxAtMs?.let { "最慢 ${sec(sum.maxSec)}（${LatencyStore.clock(it)}）" } ?: "最慢 —"
        Text(worst + "，慢 ${LatencySummary.SLOW_SEC.toInt()} 秒以上 ${sum.slowStretches} 次", color = if (sum.slowStretches > 0) Danger else Sub, fontSize = 15.sp)
        Latency.cause(s)?.let { Text(it, color = Sub, fontSize = 14.sp) }
        if (s.samples.all { it.resultEndSec == null }) {
            Text("離線只量得到手機來不及處理的時間，量不到模型本身多慢，不能直接和雲端比。", color = Sub, fontSize = 13.sp)
        }
        val net = s.samples.map { it.network }.distinct().joinToString("、") { LatencyAnalysis.networkName(it) }
        if (net.isNotEmpty()) Text("網路：$net", color = Sub, fontSize = 14.sp)
        if (open) {
            Timeline(s)
            LatencyAnalysis.slowMoments(s).take(5).forEach { m ->
                Text("${LatencyStore.clock(m.atMs)} 最慢 ${sec(m.worstSec)}，${m.place}", color = Sub, fontSize = 13.sp)
            }
        } else {
            Text("點一下看延遲變化", color = Sub, fontSize = 12.sp)
        }
    }
}

private fun minutes(sec: Double): String = if (sec < 60) "${sec.toInt()} 秒" else "${(sec / 60).toInt()} 分鐘"

private fun share(context: Context, file: File) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/csv"
        putExtra(Intent.EXTRA_SUBJECT, file.nameWithoutExtension)
        putExtra(Intent.EXTRA_STREAM, uri)
        // The share sheet itself (for its preview) and the receiving app both get read access.
        clipData = android.content.ClipData.newRawUri("", uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(send, "分享延遲紀錄"))
}
