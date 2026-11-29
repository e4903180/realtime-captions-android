package tw.captions.pc

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.window.WindowDraggableArea
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.runBlocking
import java.awt.GraphicsEnvironment
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    if ("--test" in args) {
        runBlocking { SelfTest.run(args.toList()) }
        exitProcess(0)
    }
    val session = CaptionSession()
    application {
        val settings by session.settings.collectAsState()
        val ui by session.ui.collectAsState()
        val icon = painterResource("icon.png")
        val bar = rememberWindowState(
            position = barPosition(settings),
            size = DpSize(settings.barWidth.dp, settings.barHeight.dp),
        )
        val panel = rememberWindowState(size = DpSize(520.dp, 760.dp), position = WindowPosition(androidx.compose.ui.Alignment.Center))

        fun quit() {
            session.shutdown()
            exitApplication()
        }

        Window(onCloseRequest = ::quit, state = panel, title = "即時字幕", icon = icon) {
            // Open in front of other windows (Windows may otherwise leave it behind the active app).
            LaunchedEffect(Unit) {
                window.isAlwaysOnTop = true
                window.toFront()
                window.requestFocus()
                kotlinx.coroutines.delay(300)
                window.isAlwaysOnTop = false
            }
            AppTheme {
                ControlPanel(session, settings, ui, onResetBar = {
                    session.update { it.copy(barX = null, barY = null) }
                    bar.position = barPosition(settings.copy(barX = null, barY = null))
                })
            }
        }

        Window(
            onCloseRequest = ::quit,
            state = bar,
            title = "字幕列",
            icon = icon,
            undecorated = true,
            transparent = true,
            alwaysOnTop = true,
            resizable = true,
            focusable = false,
        ) {
            // Remember where the user put the bar.
            LaunchedEffect(Unit) {
                snapshotFlow { bar.position to bar.size }.debounce(500).collect { (pos, size) ->
                    if (pos is WindowPosition.Absolute) {
                        session.update { it.copy(barX = pos.x.value.toInt(), barY = pos.y.value.toInt(), barWidth = size.width.value.toInt(), barHeight = size.height.value.toInt()) }
                    }
                }
            }
            WindowDraggableArea {
                CaptionBar(
                    state = ui.captions,
                    settings = settings,
                    running = ui.running,
                    windowState = bar,
                    onToggle = session::toggle,
                    onFont = { f -> session.update { it.copy(fontSize = f) } },
                    onOpenSettings = {
                        panel.isMinimized = false
                        panel.placement = WindowPlacement.Floating
                        java.awt.Window.getWindows().firstOrNull { it is java.awt.Frame && it.title == "即時字幕" }?.let { it.toFront(); it.requestFocus() }
                    },
                )
            }
        }
    }
}

/** Saved position, or centred near the bottom of the main screen. */
private fun barPosition(s: Settings): WindowPosition {
    if (s.barX != null && s.barY != null) {
        // Only if it is still on a screen (a second monitor may be gone).
        val onScreen = GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.any {
            it.defaultConfiguration.bounds.contains(s.barX + 20, s.barY + 20)
        }
        if (onScreen) return WindowPosition(s.barX.dp, s.barY.dp)
    }
    val screen = GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
    return WindowPosition(((screen.width - s.barWidth) / 2 + screen.x).dp, (screen.y + screen.height - s.barHeight - 60).dp)
}

@Composable
private fun AppTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val yellow = Color(0xFFFFE066)
    MaterialTheme(
        colorScheme = if (dark) darkColorScheme(primary = yellow, onPrimary = Color(0xFF1A1A1A))
        else lightColorScheme(primary = Color(0xFF6B5A00)),
        content = content,
    )
}
