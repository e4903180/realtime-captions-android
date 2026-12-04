# 文件索引

| 文件 | 內容 |
| --- | --- |
| [introduction.md](introduction.md) | **專案完整介紹**：使用說明、系統架構與技術、模型選擇、延遲報告、資料集來源、台灣腔優化（作品集用的單一完整版，數字皆附出處） |
| [report.md](report.md) | **專案報告**：總覽、平台與版本、功能、歷程、限制（可分享的完整版從這裡開始） |
| [architecture.md](architecture.md) | 整體架構：共用核心、三個平台、離線與雲端辨識流程（附圖） |
| [latency-analysis.md](latency-analysis.md) | 延遲的架構與分析評價：逐段拆解、實測、改善空間 |
| [test-results.md](test-results.md) | 測試結果總覽：引擎、說話者、噪音、自訂詞彙、實測 |
| [user-guide.md](user-guide.md) | 使用說明（含截圖） |
| install-android／ios／desktop.md | 各平台安裝說明 |
| [requirements.md](requirements.md) | 產品需求與限制：為誰做、要解決什麼、優先順序 |
| [decisions.md](decisions.md) | 技術決策紀錄（ADR）：做了什麼選擇、為什麼、放棄了哪些選項 |
| [devlog/](devlog/) | 開發日誌，依日期記錄做了什麼、遇到的問題和怎麼解決 |
| [roadmap.md](roadmap.md) | 路線圖：已完成、進行中、之後要做的 |
| benchmark*.md、latency.md | 辨識準確度、延遲、說話者分辨、噪音測試的原始數據（由 `:desktop` 產生） |
| `tools/report/build_report.py` | 把上面四份文件組成可分享的完整版 HTML／PDF，也輸出 introduction.html |
| `tools/report/intro_charts.py` | 產生 introduction.md 用的圖（docs/images/intro/） |

## 維護規則

- 每完成一個階段，或做出一個會影響之後方向的決定，就更新 `devlog/` 和 `decisions.md`。
- 決策一旦寫下就不刪除；改變方向時新增一條，並在舊的那條標註「已被 ADR-xxx 取代」。
- 數字都要附上來源（哪個測資、哪個 commit 或哪份 benchmark）。
- 用詞：所有文件、報告和 App 文字都不提「聽障」或類似字眼，只寫成「即時字幕」「讓使用者用看的跟上對話」。
