package tw.captions.pc

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.WindowState
import tw.captions.core.CaptionLine
import tw.captions.core.CaptionState
import tw.captions.core.SpeakerId
import java.awt.Cursor

/** Speaker colours on the dark bar (A, B, C, …), readable on black. */
private val speakerColors = listOf(
    Color(0xFFFFE066), Color(0xFF7FDBFF), Color(0xFFB8F28B), Color(0xFFFFA8D9),
    Color(0xFFFFB86B), Color(0xFFC9B6FF), Color(0xFF8CF0D8), Color(0xFFFF8C8C),
)

private fun colorOf(s: SpeakerId?) = s?.let { speakerColors[it.index % speakerColors.size] } ?: Color.White

/**
 * The caption bar: a borderless, always-on-top, see-through window to put under a video. Drag it
 * anywhere to move it; drag the corner to resize. A small toolbar shows while the mouse is over it.
 */
@Composable
fun CaptionBar(
    state: CaptionState,
    settings: Settings,
    running: Boolean,
    windowState: WindowState,
    onToggle: () -> Unit,
    onFont: (Int) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    Box(
        Modifier.fillMaxSize()
            .hoverable(hover)
            .clip(RoundedCornerShape(14.dp))
            .background(Color.Black.copy(alpha = settings.opacity.coerceIn(0.05f, 1f))),
    ) {
        // Lines grow upward from the bottom; whatever does not fit is cut off at the top.
        Box(Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 10.dp).clipToBounds(), contentAlignment = Alignment.BottomStart) {
            Column(
                Modifier.fillMaxWidth().wrapContentHeight(align = Alignment.Bottom, unbounded = true),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val shown = state.lines.filter { it.text.isNotBlank() }.takeLast(settings.lines)
                val current = (state.stableText + state.tentativeText).trim()
                val joinLast = state.continuesLastLine && current.isNotEmpty() && shown.isNotEmpty()
                shown.forEachIndexed { i, line ->
                    val tail = if (joinLast && i == shown.lastIndex) state else null
                    CaptionText(line, settings, tail)
                }
                if (current.isNotEmpty() && !joinLast) {
                    CaptionText(
                        CaptionLine(current, state.currentSpeaker, state.currentBackground, state.currentSpeakerName),
                        settings, null, live = state,
                    )
                }
                val message = state.error ?: state.hint ?: when {
                    !running -> "字幕已停止。把滑鼠移到這裡，按 ▶ 開始"
                    shown.isEmpty() && current.isEmpty() -> if (state.isListening) "正在聽…" else "準備中…"
                    else -> null
                }
                if (message != null) {
                    Text(
                        message,
                        color = if (state.error != null) Color(0xFFFFB4A8) else Color.White.copy(alpha = 0.7f),
                        fontSize = (settings.fontSize * 0.6f).coerceAtLeast(13f).sp,
                    )
                }
            }
        }
        if (hovered) {
            Row(
                Modifier.align(Alignment.TopEnd).padding(6.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xCC202020)),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                BarButton(if (running) "■ 停止" else "▶ 開始", onToggle)
                BarButton("A－") { onFont((settings.fontSize - 2).coerceAtLeast(14)) }
                BarButton("A＋") { onFont((settings.fontSize + 2).coerceAtMost(72)) }
                BarButton("⚙ 設定", onOpenSettings)
            }
        }
        // Resize from the bottom-right corner (the window has no frame of its own).
        Box(
            Modifier.align(Alignment.BottomEnd).size(18.dp)
                .pointerHoverIcon(PointerIcon(Cursor(Cursor.SE_RESIZE_CURSOR)))
                .pointerInput(Unit) {
                    detectDragGestures { change, drag ->
                        change.consume()
                        val s = windowState.size
                        windowState.size = androidx.compose.ui.unit.DpSize(
                            (s.width + drag.x.toDp()).coerceAtLeast(260.dp),
                            (s.height + drag.y.toDp()).coerceAtLeast(70.dp),
                        )
                    }
                },
        ) {
            if (hovered) Text("◢", color = Color.White.copy(alpha = 0.6f), fontSize = 12.sp, modifier = Modifier.align(Alignment.BottomEnd))
        }
    }
}

@Composable
private fun BarButton(label: String, onClick: () -> Unit) {
    Text(
        label,
        color = Color.White,
        fontSize = 13.sp,
        modifier = Modifier.clip(RoundedCornerShape(6.dp))
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

/** One line: "A：text". [live] adds the utterance in progress, its unsure tail lighter. */
@Composable
private fun CaptionText(line: CaptionLine, settings: Settings, tail: CaptionState?, live: CaptionState? = null) {
    val dim = line.background
    val base = if (dim) Color.White.copy(alpha = 0.5f) else Color.White
    val text = buildAnnotatedString {
        val who = line.speakerName ?: line.speaker?.label
        if (who != null && settings.speakersOn) {
            withStyle(SpanStyle(color = colorOf(line.speaker), fontWeight = FontWeight.Bold)) { append("$who：") }
        }
        if (live != null) {
            withStyle(SpanStyle(color = base)) { append(live.stableText) }
            withStyle(SpanStyle(color = base.copy(alpha = base.alpha * 0.7f))) { append(live.tentativeText) }
        } else {
            withStyle(SpanStyle(color = base)) { append(line.text) }
            if (tail != null) {
                withStyle(SpanStyle(color = base)) { append(" " + tail.stableText) }
                withStyle(SpanStyle(color = base.copy(alpha = base.alpha * 0.7f))) { append(tail.tentativeText) }
            }
        }
    }
    Text(text, fontSize = settings.fontSize.sp, lineHeight = (settings.fontSize * 1.3f).sp, textAlign = TextAlign.Start, fontWeight = FontWeight.Medium)
}
