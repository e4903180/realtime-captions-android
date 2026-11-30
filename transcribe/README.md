# 影片／音檔轉逐字稿（指令列）

把沒有字幕的影片或錄音轉成逐字稿：`.txt`（每行 `[時間] 說話者：文字`）和 `.srt` 字幕，也可以加 `.json`。
用的是 App 的同一套辨識：離線 X-ASR（sherpa-onnx）＋人聲偵測＋說話者分組＋台灣用語繁體；也可以改用 Azure（較準，要金鑰）。
不需要畫面，Linux（雲端容器）、Windows、Mac 都能跑。**只讀檔案，不會播放聲音。** 設計見 [ADR-047](../docs/decisions.md)。

## 需要

- JDK 17（建置用；比 17 新很多的 JDK，例如 25，Gradle 可能無法建置，請把 JAVA_HOME 指到 17）
- ffmpeg（讀影片與 mp3／m4a 等；沒有 ffmpeg 只能讀 .wav）
- 第一次會從 GitHub 下載離線模型約 170 MB（檢查 SHA-256），放在電腦版字幕的模型資料夾，或環境變數 `CAPTIONS_MODELS` 指定的位置

## 用法

Linux／Mac：

```bash
transcribe/run.sh 影片.mp4                      # 第一次會先建置（1～3 分鐘）和下載模型
transcribe/run.sh 影片.mp4 -o 逐字稿/ --speakers 3 --words "林怡君,台積電"
transcribe/run.sh 影片.mp4 --stdout --format txt   # 逐字稿也印到畫面
```

Windows（PowerShell）：

```powershell
# 建置要用 JDK 17：JAVA_HOME 指到其他版本（例如 Android Studio 帶的 JDK 25）會失敗
$env:JAVA_HOME = "C:\Program Files\Microsoft\jdk-17.0.21.102-hotspot"
.\gradlew.bat -PcoreOnly=true :transcribe:installDist
transcribe\build\install\captions-transcribe\bin\captions-transcribe.bat 影片.mp4
```

完整選項：`transcribe/run.sh --help`。重點：

| 選項 | 說明 |
| --- | --- |
| `-o 資料夾` | 輸出位置（預設和影片同資料夾，檔名相同） |
| `--speakers auto\|off\|N` | 說話者字母。`auto` 和 App 的「自動」一樣；知道人數就給 N，分得較準；`off` 不分人 |
| `--engine azure` | 用 Azure（環境變數 `AZURE_SPEECH_KEY`，區域 `AZURE_SPEECH_REGION`，預設 eastasia）；照音檔長度計費 |
| `--words` ／ `--vocab 檔案` | 自訂詞彙（人名、專有名詞），和 App 的自訂詞彙同一套 |
| `--merge-gap 秒` | 同一人停頓不到這麼久就接成一行（預設 1.5，和字幕畫面一樣） |
| `--jobs N` | 同時用幾個 CPU 核心（預設全部，最多 8） |

標準輸出每行一個寫好的檔案路徑；進度和摘要（長度、花多久、幾倍速、說話者）在標準錯誤；失敗時結束代碼不是 0。

## 輸出範例

```
逐字稿：上課.mp4
長度 00:11:33，辨識：離線 X-ASR（sherpa-onnx），說話者 A、B
（自動辨識，可能有錯字；時間是影片中的位置）

[00:01] A：昨天是 Monday
[00:04] A：today is 禮拜二，the day after tomorrow 是星期三
[00:12] B：這是第一種第二種叫呃與 always，always 什麼意思啊
```

## 速度與準確度

- 速度（2026-11-30，雲端容器 4 核心）：11 分半的音檔 36 秒（19 倍速）；只用 1 核心 6.5 倍速。長影片會在安靜處切成幾段同時辨識，各段的說話者再合併成同一組字母。
- 準確度：模型和 App 相同（480 ms 版本，見 [docs/benchmark-real.md](../docs/benchmark-real.md)）：台灣腔朗讀錯字率約 10%，YouTube 演講與台大上課錄音約 14%。噪音、背景音樂、多人同時說話時會變差；需要更準時用 `--engine azure`（台灣腔朗讀約 5%）。

## 和 App 的差別

整個檔案一次處理，沒有人在等第一個字，所以：用 480 ms 模型（準確度相同、運算少一半）；句子結束後多給 1 秒靜音讓模型把最後的字吐完（0.4 秒會把句尾的「了」切成另一行）；長檔案切段平行處理。

## 建置失敗時

有些雲端網路連 Maven Central 會隨機回 404。`run.sh` 失敗時會自動改用 Google 的 Maven Central 鏡像（`transcribe/maven-mirror.gradle`）再試一次。
