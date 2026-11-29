# 即時字幕 iPhone／iPad 版：安裝說明

iPhone／iPad 版沒有上架 App Store，也沒有可以直接下載的安裝檔。iOS 只允許安裝經過 Apple 簽章的 App，所以要用自己的 Mac 和 Apple ID（免費即可）從原始碼建置後裝到自己的裝置。

## 需要什麼

- 一台 Mac（macOS 14.5 以上），裝好 Xcode、JDK 17、XcodeGen
- iPhone 或 iPad，iOS／iPadOS 16 以上，和一條 USB 線
- 一個 Apple ID（免費即可）

## 步驟

1. 下載原始碼：到 GitHub 專案的 Releases 頁，下載最新 iOS 版的「Source code (zip)」並解壓縮，或用 `git clone`。
2. 照 [ios/README.md](../ios/README.md) 的「在 Mac 上建置」和「用免費 Apple ID 裝到 iPhone」操作：
   - 執行 `ios/scripts/build-core.sh`、`ios/scripts/fetch-deps.sh`，再到 `ios/` 執行 `xcodegen generate`。
   - 在 `ios/Config/Signing.local.xcconfig` 填入自己的 Team ID 和一個只屬於你的 bundle ID。
   - 用 USB 接上裝置，按「信任這部電腦」，在 Xcode 選你的裝置按 ▶︎。
3. 第一次裝的裝置要：
   - 打開「設定 > 隱私權與安全性 > 開發者模式」（在最下面的「安全性」區；要先讓 Mac 認到裝置才會出現），裝置會重新開機。
   - 第一次打開 App 時，到「設定 > 一般 > VPN 與裝置管理」信任你的 Apple ID。

## 免費 Apple ID 的限制

- App 每 7 天會過期打不開，要接上 Mac 再裝一次。字幕紀錄、認得的人和設定都會保留。
- 一個 Apple ID 同時最多 3 個自己簽的 App，最多登記 3 台裝置。
- 只能裝在自己登記的裝置上，不能把建好的 App 傳給別人安裝。

## 使用

和 Android 版一樣，見 [user-guide.md](user-guide.md)。隱私說明見 [privacy.md](privacy.md)。
