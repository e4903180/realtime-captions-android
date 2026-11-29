# 即時字幕 電腦版（Windows／Mac）：安裝與使用

電腦版會把電腦**正在播放的聲音**（YouTube、串流平台、線上課程、會議軟體）即時轉成字幕，顯示在一條可以拖到任何地方、永遠在最上層的字幕列。也可以改用麥克風。

## 下載

到 GitHub Releases（或收到的檔案）下載：

- **Windows：** `Captions-版本.msi`（安裝版）或 `Captions-windows-portable.zip`（免安裝，解壓縮後執行 `Captions\Captions.exe`）
- **Mac（Apple 晶片）：** `Captions-mac-arm64.dmg`，需要 macOS 14.2 以上才能擷取播放的聲音

## Windows 安裝

1. 打開 `.msi`。只會裝給目前的 Windows 帳號，不需要系統管理員密碼。
2. 如果出現藍色的「Windows 已保護您的電腦」（SmartScreen）：按「**其他資訊**」→「**仍要執行**」。這是因為程式沒有購買付費的程式碼簽章，只有第一次會出現。
3. 安裝完從「開始」功能表打開「Captions」。

免安裝版：解壓縮到任何資料夾（例如「文件」），執行 `Captions.exe`；第一次一樣可能出現 SmartScreen，處理方式同上。

## Mac 安裝

1. 打開 `.dmg`，把「Captions」拖到「應用程式」。
2. 第一次打開時，macOS 會說「無法驗證開發者」或「Apple 無法檢查是否含有惡意軟體」：先按「完成」（或「取消」），再到「**系統設定 > 隱私權與安全性**」，往下找到「Captions 已被阻擋」，按「**仍要打開**」，輸入密碼確認。只有第一次需要。
3. 第一次按「開始字幕」時，macOS 會詢問是否允許 Captions **錄製系統聲音**：按「允許」。之後可以在「系統設定 > 隱私權與安全性 > 螢幕與系統錄音」裡調整。
4. 如果改用麥克風，macOS 會另外詢問麥克風權限。

> 如果 macOS 說「已損毀，無法打開」：打開「終端機」，執行 `xattr -dr com.apple.quarantine /Applications/Captions.app`，再打開一次。

## 第一次使用

1. 打開 Captions 會出現兩個視窗：「即時字幕」設定視窗，和螢幕下方的字幕列。
2. 「辨識方式」選「離線」，按「**下載模型**」（約 160 MB，只要一次）。
3. 開始播放影片，按「**開始字幕**」。字幕列就會出現字幕，不同的人會標示 A、B、C。

## 字幕列

- **移動：** 用滑鼠按住字幕列拖到影片下方。
- **改大小：** 拖右下角。
- **滑鼠移到字幕列上：** 出現「▶ 開始／■ 停止」、「A－／A＋」（字體大小）、「⚙ 設定」。
- 設定視窗可以調整字體大小、背景深淺、顯示幾行舊字幕、要不要標出說話者。位置和大小下次打開會記住。
- 影片用「全螢幕」時：Windows 可以正常蓋在上面；Mac 的全螢幕會開一個獨立的桌面空間，字幕列不會出現在那裡，請用視窗或瀏覽器的「劇院模式」，把視窗放大即可。

## 辨識方式

- **離線（預設）：** 在電腦上辨識，不用網路、不花錢，聲音不會離開電腦。中英文都可以。
- **雲端 Azure：** 台灣口音最準，需要網路與你自己的 Azure 語音服務金鑰（在設定填入，按「測試並儲存」）。每月前 5 小時免費（免費方案），之後每小時約 1.30 美元；設定視窗會顯示本月用量與預估費用。金鑰只存在這台電腦（Windows 用帳號加密，Mac 存在鑰匙圈）。

## 逐字稿

每次「開始」到「停止」的字幕會自動存在「**文件 > 即時字幕逐字稿**」：

- `日期 時間.txt`：每行有時間與說話者
- `日期 時間.srt`：字幕檔，可以直接載入影片播放器

只存文字，不存聲音。可以在設定裡關掉自動保存。

## 有問題時

- **按了開始沒有字：** 確認影片正在播放、電腦沒有靜音。Mac 請確認「螢幕與系統錄音」裡 Captions 是打開的。
- **聲音從耳機或藍牙喇叭播放：** 可以，電腦版擷取的是「預設播放裝置」的聲音；中途換了播放裝置，請按停止再開始。
- **Windows 出現「找不到播放裝置」：** 到「設定 > 系統 > 音效」確認有選擇輸出裝置。
- **字幕列找不到：** 設定視窗按「字幕列回到螢幕下方」。

## 更新與移除

- **更新：** 安裝新版即可，設定、模型和逐字稿都會保留。
- **移除：** Windows 在「設定 > 應用程式」移除 Captions；Mac 把「應用程式」裡的 Captions 丟到垃圾桶。下載的模型在 Windows 的 `%LOCALAPPDATA%\Captions`、Mac 的 `~/Library/Application Support/Captions`，可以一起刪除。

## 從原始碼建置（開發者）

需要 JDK 17。Mac 另外需要 Xcode（編譯 Swift 擷取程式）。

```
./gradlew -PcoreOnly=true :pc:run                 # 直接執行
./gradlew -PcoreOnly=true :pc:packageMsi          # Windows 安裝檔
./gradlew -PcoreOnly=true :pc:createDistributable # Mac：build/compose/binaries/main/app/Captions.app
```

不開視窗的檢查（測試用）：

```
./gradlew -PcoreOnly=true :pc:run --args="--test --download"                      # 下載模型
./gradlew -PcoreOnly=true :pc:run --args="--test --source system --seconds 60"    # 印出電腦播放聲音的字幕
./gradlew -PcoreOnly=true :pc:run --args="--test --source system --seconds 10 --dump out.wav"  # 錄下擷取到的聲音
./gradlew -PcoreOnly=true :pc:run --args="--test --wav 檔案.wav"                   # 用音檔測試
```
