# 整體架構

最後更新：2026-11-29

即時字幕是一套「把身邊的說話聲即時變成字幕」的 App，有 Android、iPhone／iPad、電腦版（Windows／Mac）三種。三個平台共用同一個核心，辨識引擎可以選裝置上的離線引擎或 Azure 雲端引擎。

![整體架構](images/architecture/overview.svg)

## 三層結構

| 層 | 內容 | 為什麼這樣分 |
| --- | --- | --- |
| App（各平台） | 畫面、收音、設定、檔案存放、金鑰保管 | 每個平台的收音方式和畫面寫法不同，只有這一層各自寫 |
| 共用核心 `:core` | 斷句、說話者、接行、文字處理、逐字稿、延遲紀錄 | 字幕「長什麼樣子」的規則只寫一次，三個平台行為一致；未來移植到智慧眼鏡也只要接這一層 |
| 辨識引擎 | 實作 `SpeechEngine` 介面：離線 sherpa-onnx、雲端 Azure | 引擎可以換，畫面不用改；雲端失敗時可以直接改用離線 |

### 共用核心（Kotlin Multiplatform）

`core` 用 Kotlin Multiplatform 寫，同一份程式編成兩種形式：

- JVM 版：給 Android（`:app`）、電腦版（`pc/`）和測試工具（`:desktop`）用。
- iOS framework：給 iPhone／iPad 的 SwiftUI App 呼叫（ADR-017）。

主要元件：

| 元件 | 做什麼 |
| --- | --- |
| `SpeechEngine` | 引擎介面。輸入辨識設定，輸出一串 `TranscriptEvent`（中間結果、定稿、音量、錯誤），每個結果帶說話者和 `CaptionTiming`（延遲資料）。 |
| `StreamingPipeline` | 離線引擎的心臟：把聲音同時送給人聲偵測（VAD）和串流辨識，靜音 0.6 秒且文字 0.2 秒沒變就斷句，每句算一個聲紋。 |
| `SpeakerClusterer`／`SpeakerPolicy` | 即時把聲紋分成 A、B、C。人數「自動」時字母一出現就不改；使用者選了人數才重新分組（ADR-039）。太短的句子沿用上一個人的字母（ADR-040）。 |
| `CaptionAssembler` | 把中間結果和定稿組成畫面上的字幕：已確定的字（黃）和可能還會變的字（灰）分開，減少閃動；同一個人 1.5 秒內接著說就接在同一行，中間用空白分隔（ADR-024、041）。 |
| `TextProcessor` | 全形標點、校正字典、OpenCC 簡轉繁並換成台灣用語（例如「视频」→「影片」）。 |
| `FocusTracker` | 背景過濾：比整段對話小聲很多的句子（電視、隔壁桌）標成背景，可以選關、淡化或隱藏（ADR-020）。 |
| `VoiceRegistry` | 認得的人：長按字幕命名後，存下聲紋，之後自動顯示名字。聲紋只存在裝置上（ADR-022）。 |
| `Transcript` | 每次開始到停止自動存一份逐字稿，可匯出 .txt、.srt（ADR-029）。 |
| `CloudUsage` | 雲端用量和每月費用上限（ADR-028、030）。 |
| `DualTrack` | 雙軌：畫面先出離線的字，Azure 同一段聲音定稿後依聲音位置把那幾行換成 Azure 的字，說話者字母不變（ADR-048）。 |
| `Latency` | 延遲紀錄：每段字幕比說話慢了幾秒、卡在哪裡，存成 CSV（ADR-046）。 |
| `LatencyAnalysis` | 每行字幕旁的延遲數字（`LiveLatency`），和 App 內的延遲分析：依引擎、依網路、分佈、最慢的時刻、自動結論（ADR-049）。 |
| `Proofreading` | AI 校稿（選用，使用者自己的 Claude 金鑰，ADR-026）。 |

## 聲音怎麼變成字幕

![辨識流程](images/architecture/pipeline.svg)

1. **收音。** 統一轉成 16 kHz 單聲道浮點數，切成每 20 毫秒一塊，放進緩衝佇列（最多 30 秒）。佇列讓收音不會因為辨識一時忙不過來而掉聲音。
2. **辨識。** 兩條路擇一：
   - **離線（sherpa-onnx）：** Silero VAD 判斷有沒有人在說話；X-ASR zipformer 每 160 毫秒解一次碼，邊聽邊出字；斷句後用 3D-Speaker CAM++ 算這句的聲紋，和已知的人比對（餘弦相似度 0.5）。
   - **雲端（Azure ConversationTranscriber）：** 每 100 毫秒把聲音推送到 Azure 東亞資料中心，Azure 自己斷句、分人，回傳中間結果和定稿，每個結果附上它在聲音裡的位置（offset＋duration）。
3. **共用核心處理。** 兩條路的結果都變成 `TranscriptEvent`，之後的步驟完全相同：文字處理 → 說話者規則 → 接行 → 背景過濾、認得的人 → 畫面、逐字稿、延遲紀錄。

雲端連線失敗，或這個月超過使用者設定的費用上限時，App 用同一個收音直接改走離線那條路，字幕不中斷（ADR-028、030）。

## 三個平台

| | Android | iPhone／iPad | 電腦版 |
| --- | --- | --- | --- |
| 畫面 | Jetpack Compose | SwiftUI | Compose Desktop：設定視窗＋永遠置頂的半透明字幕列 |
| 收音 | `AudioRecord`（VOICE_RECOGNITION），可選有線／USB 麥克風；系統降噪預設開 | `AVAudioEngine`，`.measurement` 模式（不經系統語音處理） | 擷取電腦正在播放的聲音：Windows WASAPI loopback、Mac Core Audio process tap；也可選麥克風 |
| 背景執行 | 前台服務，螢幕關掉也繼續聽 | — | — |
| 金鑰保管 | Android Keystore 加密 | 鑰匙圈 | Windows DPAPI／Mac 鑰匙圈 |
| 發布 | 正式簽章 APK，GitHub Releases（最新 v0.2.180） | 原始碼發布 ios-v0.2.0，用 Xcode 自己安裝（ADR-045） | desktop-v1.0.0：MSI、免安裝 zip、Mac DMG（ADR-043） |

三個平台用同一組 sherpa-onnx 模型（第一次使用時下載約 165 MB，檢查 SHA-256），所以離線辨識的結果一致。

## 離線引擎的組成

| 元件 | 模型 | 大小 | 角色 |
| --- | --- | --- | --- |
| 串流辨識 | X-ASR zipformer zh-en，160 ms 區塊，int8 | 134 MB | 中英夾雜、含標點；測過的中文串流模型裡第一個字最快 |
| 人聲偵測 | Silero VAD，門檻 0.65 | 0.6 MB | 決定一句什麼時候結束，換人時能馬上換行 |
| 聲紋 | 3D-Speaker CAM++ zh-en | 28 MB | 每句一個向量，用來分 A、B、C 和認人 |
| 台灣用語 | OpenCC s2twp 字典 | 小 | 簡體輸出轉台灣繁體與用語 |
| 自訂詞彙 | 熱詞（先轉簡體、逐字分開） | — | 人名地名錯字率 13.5% → 8.2%（ADR-038） |

設定：每 20 毫秒送一次聲音、4 個 CPU 執行緒、斷句靜音 0.6 秒（ADR-021、024）。

## 測試與建置

- `:desktop` 用同一套核心在電腦上跑 benchmark：台灣腔朗讀（Common Voice zh-TW）、YouTube、課程、多人會議、噪音、說話者、熱詞、插話等，報告在 `docs/benchmark*.md`。
- GitHub Actions：每次推送跑核心測試、編 Android APK、iPhone 模擬器建置與端對端測試、電腦版打包。
- 測試音檔放在開發電腦，不進 GitHub。

## 設計取捨

- **速度第一。** 選第一個字最快的串流模型，邊說邊出灰字，定稿再變黃字。
- **離線優先、雲端選用。** 離線免費、不用網路、聲音不離開裝置；Azure 比較準（錯字率 5.1% 對 11.7%）但要金鑰和網路，由使用者自己決定。
- **規則只寫一次。** 說話者、接行、標點這類「怎麼呈現」的規則都在核心，平台之間不會一邊改了一邊沒改。
- **改善若讓別的地方變差就不採用。** 整句重聽（ADR-025）、短插話偵測（ADR-042）都量測過，因為整體變差而沒有採用。

相關文件：[延遲架構與分析](latency-analysis.md)、[技術決策](decisions.md)、[測試結果總覽](test-results.md)。
