package tw.captions.app.ui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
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
import tw.captions.core.LatencySession
import tw.captions.core.LatencySummary
import java.io.File

private val Sub: Color @Composable get() = LocalPalette.current.sub
private val Danger: Color @Composable get() = LocalPalette.current.error

/**
 * 延遲紀錄 (ADR-046): how late captions were in each session, and a way to send the logs to the
 * developer for analysis (tools/latency_report.py). Only looks; never changes the engine.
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
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier.fillMaxSize().background(LocalPalette.current.surface).safeDrawingPadding().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("延遲紀錄", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                TextButton(onClick = onDismiss) { Text("完成", color = Ink, fontSize = 18.sp) }
            }
            Text(
                "每次開始字幕，手機都會記下每段字幕比說話慢了幾秒，用來找出變慢的原因。" +
                    "只記時間、字數和網路種類，不記字幕內容和聲音，也不會自動上傳。",
                color = Sub, fontSize = 14.sp,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { share(context, export()) }, enabled = sessions.isNotEmpty()) { Text("分享紀錄檔", color = Ink) }
                OutlinedButton(onClick = { confirmDelete = true }, enabled = sessions.isNotEmpty()) { Text("全部刪除", color = Danger) }
            }
            if (sessions.isEmpty()) {
                Text("還沒有紀錄。開始字幕並說幾句話後再回來看。", color = Sub, fontSize = 16.sp)
            }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(sessions) { SessionCard(it) }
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

@Composable
private fun SessionCard(s: LatencySession) {
    val sum = s.summary()
    fun sec(x: Double?) = x?.let { "%.1f 秒".format(it) } ?: "—"
    Column(
        Modifier.fillMaxWidth().border(1.dp, Sub.copy(alpha = 0.4f), RoundedCornerShape(10.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text("${LatencyStore.title(s)}・${engineName(s.engine)}・${minutes(s.durationSec)}", color = Ink, fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Text("開口到出字：一般 ${sec(sum.firstMedianSec)}，較慢時 ${sec(sum.firstP90Sec)}（共 ${sum.lines} 句）", color = Ink, fontSize = 15.sp)
        val worst = sum.maxAtMs?.let { "最慢 ${sec(sum.maxSec)}（${LatencyStore.clock(it)}）" } ?: "最慢 —"
        Text(worst + "，慢 ${LatencySummary.SLOW_SEC.toInt()} 秒以上 ${sum.slowStretches} 次", color = if (sum.slowStretches > 0) Danger else Sub, fontSize = 15.sp)
        Latency.cause(s)?.let { Text(it, color = Sub, fontSize = 14.sp) }
        if (s.samples.all { it.resultEndSec == null }) {
            Text("離線只量得到手機來不及處理的時間，量不到模型本身多慢，不能直接和雲端比。", color = Sub, fontSize = 13.sp)
        }
        val net = s.samples.map { it.network }.distinct().joinToString("、") { networkName(it) }
        if (net.isNotEmpty()) Text("網路：$net", color = Sub, fontSize = 14.sp)
    }
}

private fun engineName(id: String) = when {
    id == "azure" -> "Azure 雲端"
    id.startsWith("sherpa") -> "離線"
    else -> id
}

private fun networkName(n: String) = when (n) {
    "wifi" -> "Wi-Fi"
    "cellular" -> "行動網路"
    "ethernet" -> "有線網路"
    "none" -> "沒有網路"
    else -> "其他"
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
