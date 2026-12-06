package tw.captions.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import tw.captions.app.Glasses
import tw.captions.app.UiState
import tw.captions.app.engine.AzureSpeechEngine

/** How to send the Azure key to the glasses over Wi-Fi (see GlassesKeyReceiver). */
data class GlassesKeySetup(val address: String?, val port: Int, val code: String)

/**
 * 眼鏡模式 (ADR-050). The Rokid display is a small green monochrome screen (480×640) with no
 * touch screen: black background (black is see-through), large text, only the newest lines, and
 * everything driven by one tap and a swipe on the temple touchpad.
 */
@Composable
fun GlassesScreen(
    ui: UiState,
    scrollBack: Int,
    keySetup: GlassesKeySetup?,
    onTap: () -> Unit,
    onScroll: (older: Boolean) -> Unit,
) {
    val bright = Color.White
    val dim = Color(0xFF9E9E9E)
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) { detectTapGestures(onTap = { onTap() }) }
            .pointerInput(Unit) {
                var total = 0f
                detectDragGestures(
                    onDragStart = { total = 0f },
                    onDrag = { change, drag ->
                        change.consume()
                        total += if (kotlin.math.abs(drag.y) >= kotlin.math.abs(drag.x)) drag.y else drag.x
                        val step = 60f
                        while (total > step) { total -= step; onScroll(true) }
                        while (total < -step) { total += step; onScroll(false) }
                    },
                )
            }
            .padding(horizontal = 16.dp, vertical = 20.dp),
    ) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Bottom) {
            Text(status(ui, scrollBack), color = dim, fontSize = 16.sp, lineHeight = 20.sp)
            // While a key is still missing, the address and code stay visible (small) during captions.
            if (keySetup?.address != null && (ui.running || ui.modelDownload != null)) {
                Text("傳金鑰：${keySetup.address}:${keySetup.port} 代碼 ${keySetup.code}", color = dim, fontSize = 14.sp, lineHeight = 18.sp)
            }
            Spacer(Modifier.height(8.dp))
            if (keySetup != null && ui.azureKeyHint == null && !ui.running && ui.modelDownload == null) {
                KeySetup(keySetup, bright, dim)
                Spacer(Modifier.weight(1f))
                return@Column
            }
            Spacer(Modifier.weight(1f))
            val lines = remember(ui.captions.lines, scrollBack) {
                Glasses.window(ui.captions.lines, scrollBack, if (scrollBack == 0) VISIBLE - 1 else VISIBLE)
            }
            lines.forEach { line ->
                val who = line.speakerName ?: line.speaker?.label?.toString()
                Text(
                    buildAnnotatedString {
                        if (who != null && ui.speakersOn) withStyle(SpanStyle(color = dim, fontSize = 20.sp)) { append("$who  ") }
                        append(line.text)
                    },
                    color = if (line.background) dim else bright,
                    fontSize = TEXT_SP.sp,
                    lineHeight = (TEXT_SP + 6).sp,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                )
            }
            val c = ui.captions
            if (scrollBack == 0 && (c.stableText.isNotEmpty() || c.tentativeText.isNotEmpty())) {
                Text(
                    buildAnnotatedString {
                        withStyle(SpanStyle(fontWeight = FontWeight.Medium)) { append(c.stableText) }
                        withStyle(SpanStyle(color = dim)) { append(c.tentativeText) }
                    },
                    color = bright,
                    fontSize = TEXT_SP.sp,
                    lineHeight = (TEXT_SP + 6).sp,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun KeySetup(s: GlassesKeySetup, bright: Color, dim: Color) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.Start) {
        Text("設定雲端金鑰", color = bright, fontSize = 24.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(8.dp))
        if (s.address == null) {
            Text("眼鏡還沒連上 Wi-Fi。連上後這裡會顯示位址。", color = dim, fontSize = 18.sp, lineHeight = 24.sp)
        } else {
            Text("從同一個 Wi-Fi 的電腦傳送：", color = dim, fontSize = 18.sp, lineHeight = 24.sp)
            Text("${s.address}:${s.port}", color = bright, fontSize = 22.sp, lineHeight = 28.sp)
            Text("代碼 ${s.code}", color = bright, fontSize = 30.sp, lineHeight = 36.sp, fontWeight = FontWeight.Medium)
        }
        Spacer(Modifier.height(12.dp))
        Text("可一起傳 Claude 校稿金鑰。或點一下：改用離線辨識（第一次要下載約 160 MB）", color = dim, fontSize = 16.sp, lineHeight = 22.sp)
    }
}

private fun status(ui: UiState, scrollBack: Int): String {
    val engine = if (ui.engineId == AzureSpeechEngine.ID) "雲端" else "離線"
    val c = ui.captions
    return when {
        ui.modelDownload != null && ui.modelUnpacking != null -> "解壓縮離線模型 ${((ui.modelUnpacking ?: 0f) * 100).toInt()}%"
        ui.modelDownload != null -> "下載離線模型 ${((ui.modelDownload ?: 0f) * 100).toInt()}%（要連 Wi-Fi）"
        c.error != null -> c.error.orEmpty()
        ui.cloudNotice != null -> ui.cloudNotice.orEmpty()
        ui.idlePaused -> "太久沒聲音，已暫停。點一下繼續"
        scrollBack > 0 -> "往回看 $scrollBack 行。往前滑回到最新"
        ui.micSilenced -> "麥克風被其他 App 占用"
        ui.running -> "● 聆聽中（$engine）· 點一下暫停"
        else -> "已暫停 · 點一下開始"
    }
}

private const val VISIBLE = 3
private const val TEXT_SP = 26
