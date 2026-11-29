即時字幕電腦版：把電腦**正在播放的聲音**（YouTube、串流、線上課程、會議軟體）即時轉成字幕，顯示在可拖動、永遠在最上層的半透明字幕列。

**下載**
- Windows：`Captions-1.0.0.msi`（安裝版，只裝給目前使用者）或 `Captions-windows-portable.zip`（免安裝）
- Mac（Apple 晶片，macOS 14.2 以上）：`Captions-mac-arm64.dmg`

**第一次打開**
- Windows 出現「Windows 已保護您的電腦」：按「其他資訊」→「仍要執行」。
- Mac 出現「無法驗證開發者」：到「系統設定 > 隱私權與安全性」按「仍要打開」。第一次開始字幕時允許「錄製系統聲音」。
- 辨識方式選「離線」並按「下載模型」（約 160 MB，只要一次）。

**功能**：離線辨識（中英文、標出說話者、台灣用語）或 Azure 雲端（自己的金鑰）、自訂詞彙、字幕列字體／深淺／行數可調、逐字稿自動存成 .txt 與 .srt。

完整說明：[docs/install-desktop.md](https://github.com/e4903180/realtime-captions-android/blob/main/docs/install-desktop.md)

已知限制：背景有音樂時離線辨識可能漏句；Mac 影片的全螢幕空間不會顯示字幕列（請用視窗或劇院模式）。
