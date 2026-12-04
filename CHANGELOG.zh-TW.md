<!-- SPDX-License-Identifier: MIT -->
# 版本紀錄

[English](CHANGELOG.md) · [繁體中文首頁](README.zh-TW.md)

<a id="low-latency-edition-reader-updates"></a>

## Low-Latency 簽署版本的閱讀功能

下列版本號指的是另行簽署的閱讀版本。要辨識 GitHub Actions 產生的 APK，請查看該份建置隨附的 `BUILD.json`。[建置與驗證](docs/BUILD.zh-TW.md#verify-and-install)

| 版本 | 變更 |
|---|---|
| **4.18.r30** | 遇到暫時性讀取錯誤時，只要 Mihon 仍開著章節，RSAF 就會從上次確認的位置重試。已完成的區段保留在私有快取，翻頁仍有優先權。[中斷與續讀實測](docs/VALIDATION.zh-TW.md#mihon-prefetch-recovery) |
| **4.18.r29** | 開章時優先讓 Mihon 載入目前頁面。從第一次成功讀到 CBZ 的資料起至少等五秒，而且最近一秒沒有新的啟動讀取，RSAF 才開始整章預讀。兩段等待時間可以重疊，Mihon 自行解碼並顯示頁面。[開章實測（英文）](docs/VALIDATION.md#mihon-chapter-startup) |
| **4.18.r28** | 新增可單獨啟用的「預讀 Mihon 整個章節」。用 Mihon 開啟 Drive 上的 CBZ 後，RSAF 可趁前景讀取空檔，把章節缺少的檔案區段補進裝置的私有快取。[Mihon 設定與操作](docs/USER_GUIDE.zh-TW.md) |
| **4.18.r27** | EhViewer 編號圖片的預取張數可自訂為任意非負整數，例如 17，設為 0 即關閉。此數值只作用於編號圖片。[預取設定](docs/PROFILES.zh-TW.md) |
| **4.18.r26** | 新增 EhViewer 下載清單專用的離線封面。RSAF 可將選定圖庫的封面保存在自己的私有空間，清除一般快取後仍可使用。[離線封面設定](docs/PROFILES.zh-TW.md) |

<a id="upstream-rsaf"></a>

## 上游 RSAF

上游 v4.18 及更早版本的更新項目、Issue 與 PR 連結，請參閱[完整上游版本紀錄（英文）](CHANGELOG.md#upstream-rsaf)。
