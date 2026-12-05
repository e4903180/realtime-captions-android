# 2026-12-05 延遲顯示與 App 內分析

- tony：每句延遲要在字幕上看得到、設定裡看平均和最慢（可開關），並且「看看要怎麼在系統中做事後分析，不用再拿回來」。
- 設計見 ADR-049。重點：
  - 共用核心新增 `LatencyAnalysis.kt`：`LiveLatency`（每行的出字延遲、這次的平均與最慢）和 `LatencyAnalysis.analyze`（把 `tools/latency/latency_report.py` 的分析搬進 App：依引擎、依網路、分佈、最慢的時刻、自動結論、每次的時間序列）。
  - 每行的延遲用「這句第一個字的延遲」，定稿時交給那一行的 id；接成同一行時保留原本那一行的數字。
  - Android：`LatencyStore.record` 回傳樣本，ViewModel 更新 `UiState.liveLatency`；字幕右上角小字；「引擎」設定的「延遲」區塊；`LatencyScreen` 改成「分析／每次紀錄」兩頁，圖用 Compose Canvas 畫。
  - iPhone：同樣的資料流（`CaptionViewModel` 的 `LiveLatency`、`Line.latency`），「辨識引擎」的「延遲」區塊，`LatencyView` 兩頁，每次紀錄的圖用 Swift Charts。
  - 仍然只顯示和分析，不切換引擎（ADR-046）。
- 測試：`LatencyAnalysisTest` 7 個（每行延遲、接行、分組、分佈、慢的時刻與原因、篩選日期、網路比較、長紀錄取點）。容器裡 core 測試通過；Android／iPhone 畫面靠 CI 編譯，還沒在模擬器或真機看過。
