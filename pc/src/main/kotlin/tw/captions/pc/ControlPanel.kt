package tw.captions.pc

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tw.captions.pc.audio.Platform
import tw.captions.pc.audio.SoundSource
import tw.captions.pc.engine.AzureSpeechEngine
import java.awt.Desktop

/** The settings window: start/stop, sound source, engine, caption bar look, vocabulary, transcripts. */
@Composable
fun ControlPanel(session: CaptionSession, settings: Settings, ui: UiState, onResetBar: () -> Unit) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Start / stop
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    onClick = session::toggle,
                    colors = if (ui.running) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error) else ButtonDefaults.buttonColors(),
                    modifier = Modifier.height(48.dp),
                ) { Text(if (ui.running) "停止字幕" else "開始字幕", fontSize = 18.sp) }
                Column(Modifier.weight(1f)) {
                    Text(
                        when {
                            ui.running && settings.source == SoundSource.SYSTEM -> "正在聽電腦播放的聲音"
                            ui.running -> "正在聽麥克風"
                            else -> "已停止"
                        },
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (ui.running) LinearProgressIndicator(progress = { ui.captions.audioLevel }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
                }
            }
            ui.captions.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }

            Section("聲音來源")
            SoundSource.entries.forEach { src ->
                Choice(settings.source == src, src.label, src.detail, enabled = !ui.running) { session.update { it.copy(source = src) } }
            }
            if (settings.source == SoundSource.SYSTEM && Platform.isMac) {
                Hint("第一次開始時 macOS 會詢問是否允許錄製系統聲音，請按「允許」。之後可在「系統設定 > 隱私權與安全性 > 螢幕與系統錄音」調整。需要 macOS 14.2 以上。")
            }

            Section("辨識方式")
            Choice(settings.engine == Settings.ENGINE_OFFLINE, "離線（在這台電腦上辨識）", "不用網路、不花錢，聲音不離開電腦。中英文，會標出不同說話者。", enabled = !ui.running) {
                session.update { it.copy(engine = Settings.ENGINE_OFFLINE) }
            }
            if (settings.engine == Settings.ENGINE_OFFLINE) OfflineModels(session, ui)
            Choice(settings.engine == Settings.ENGINE_AZURE, "雲端：Azure 語音服務", "台灣口音最準，需要網路與你自己的 Azure 金鑰。", enabled = !ui.running) {
                session.update { it.copy(engine = Settings.ENGINE_AZURE) }
            }
            if (settings.engine == Settings.ENGINE_AZURE) AzureSettings(session, settings, ui)

            Section("字幕列")
            Labeled("字體大小：${settings.fontSize}") {
                Slider(settings.fontSize.toFloat(), { v -> session.update { it.copy(fontSize = v.toInt()) } }, valueRange = 14f..72f)
            }
            Labeled("背景深淺：${(settings.opacity * 100).toInt()}%") {
                Slider(settings.opacity, { v -> session.update { it.copy(opacity = v) } }, valueRange = 0.05f..1f)
            }
            Labeled("顯示幾行舊字幕：${settings.lines}") {
                Slider(settings.lines.toFloat(), { v -> session.update { it.copy(lines = v.toInt()) } }, valueRange = 0f..6f, steps = 5)
            }
            SwitchRow("標出說話者（A、B、C…）", settings.speakersOn, enabled = !ui.running) { on -> session.update { it.copy(speakersOn = on) } }
            Hint("字幕列可以用滑鼠拖到任何地方，拖右下角可以改大小。滑鼠移到字幕列上會出現開始／停止與字體按鈕。")
            OutlinedButton(onClick = onResetBar) { Text("字幕列回到螢幕下方") }

            Section("自訂詞彙")
            Hint("人名、地名、節目名稱等常出現的詞，一行一個，辨識時會優先選它們。下次開始時生效。")
            var vocab by remember { mutableStateOf(settings.vocabulary.joinToString("\n")) }
            OutlinedTextField(
                vocab,
                { vocab = it; session.update { s -> s.copy(vocabulary = it.lines().map(String::trim).filter(String::isNotEmpty)) } },
                modifier = Modifier.fillMaxWidth().height(110.dp),
                placeholder = { Text("例如：\n林怡君\n大稻埕") },
            )

            Section("逐字稿")
            SwitchRow("自動保存逐字稿（文字檔＋SRT 字幕檔）", settings.saveTranscripts, enabled = !ui.running) { on -> session.update { it.copy(saveTranscripts = on) } }
            Hint("存在「文件」裡的「即時字幕逐字稿」資料夾，只存文字，不存聲音。SRT 檔可以直接給影片播放器當字幕。")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { openFolder(AppDirs.transcripts) }) { Text("打開逐字稿資料夾") }
                OutlinedButton(onClick = session::clear) { Text("清除畫面上的字幕") }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun OfflineModels(session: CaptionSession, ui: UiState) {
    Column(Modifier.padding(start = 40.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val progress = ui.downloadProgress
        when {
            progress != null -> {
                Text("下載模型中… ${(progress * 100).toInt()}%")
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                TextButton(onClick = session::cancelDownload) { Text("取消（下次會接著下載）") }
            }
            ui.modelsReady -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text("模型已下載", color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(12.dp))
                TextButton(onClick = session::deleteModels, enabled = !ui.running) { Text("移除模型") }
            }
            else -> {
                Text("第一次使用要先下載辨識模型（約 160 MB，只要一次）。")
                Button(onClick = session::downloadModels) { Text("下載模型") }
            }
        }
        ui.downloadError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

@Composable
private fun AzureSettings(session: CaptionSession, settings: Settings, ui: UiState) {
    val scope = rememberCoroutineScope()
    var key by remember { mutableStateOf("") }
    var saved by remember { mutableStateOf<Boolean?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        val k = withContext(Dispatchers.IO) { session.azureKey() }
        saved = !k.isNullOrBlank()
    }
    Column(Modifier.padding(start = 40.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedTextField(
            key, { key = it },
            label = { Text(if (saved == true) "金鑰已儲存（要更換才需要再填）" else "Azure 語音服務金鑰") },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        var open by remember { mutableStateOf(false) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("區域：")
            TextButton(onClick = { open = true }) { Text(AzureSpeechEngine.REGIONS.firstOrNull { it.first == settings.azureRegion }?.second ?: settings.azureRegion) }
            DropdownMenu(open, { open = false }) {
                AzureSpeechEngine.REGIONS.forEach { (id, name) ->
                    DropdownMenuItem(text = { Text(name) }, onClick = { open = false; session.update { it.copy(azureRegion = id) } })
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = {
                status = "測試中…"
                scope.launch {
                    val k = key.trim().ifEmpty { withContext(Dispatchers.IO) { session.azureKey() }.orEmpty() }
                    val r = withContext(Dispatchers.IO) { AzureSpeechEngine.testKey(k, settings.azureRegion) }
                    if (r.isSuccess && key.isNotBlank()) {
                        withContext(Dispatchers.IO) { session.setAzureKey(key) }
                        saved = true
                        key = ""
                    }
                    status = if (r.isSuccess) "金鑰可以使用，已儲存" else r.exceptionOrNull()?.message ?: "無法連線"
                }
            }) { Text("測試並儲存") }
            if (saved == true) TextButton(onClick = { scope.launch(Dispatchers.IO) { session.setAzureKey(null); saved = false } }) { Text("刪除金鑰") }
        }
        status?.let { Text(it) }
        Hint(
            "金鑰只存在這台電腦（Windows 用帳號加密、Mac 存在鑰匙圈）。" +
                "本月已用 ${tw.captions.core.Transcript.minutes(ui.azureMonthSeconds)}，預估 %.2f 美元。".format(ui.azureMonthCost) +
                "計費：每月前 5 小時免費（免費方案），之後每小時約 1.30 美元（含說話者標籤）。",
        )
    }
}

@Composable
private fun Section(title: String) {
    HorizontalDivider()
    Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
}

@Composable
private fun Hint(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Choice(selected: Boolean, title: String, detail: String, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected, enabled = enabled, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected, onClick = null, enabled = enabled)
        Spacer(Modifier.width(8.dp))
        Column {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun SwitchRow(title: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f))
        Switch(checked, onChange, enabled = enabled)
    }
}

@Composable
private fun Labeled(label: String, content: @Composable () -> Unit) {
    Column {
        Text(label)
        content()
    }
}

private fun openFolder(dir: java.io.File) {
    dir.mkdirs()
    runCatching { Desktop.getDesktop().open(dir) }
}
