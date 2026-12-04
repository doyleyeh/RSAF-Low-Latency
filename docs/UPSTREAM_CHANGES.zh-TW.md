<!-- SPDX-License-Identifier: MIT -->
# 維護 RSAF Low-Latency 分支

[English](UPSTREAM_CHANGES.md) · [繁體中文首頁](../README.zh-TW.md)

修補 026 提供 Mihon 章節的原生區段預讀。更新 rclone 時，請測試讀取中斷、快取物件重新整理，以及有寫入者時的處理。

這個分支以 RSAF v4.18 與 rclone v1.76.0 為起點。更新時請保留上游 Git 歷史及固定版本的 Go 子模組。Android 命名空間維持與上游原始碼相容，安裝後的 App 與 DocumentsProvider 則各有獨立識別名稱。

| 變更 | 用途 | 更新時應重跑的驗證 |
|---|---|---|
| App 識別名稱、通用 APK 與簽章 | 可與上游版並存，支援 ARM64 手機與模擬器 | 檢查合併後的 provider authority 與簽章，同時安裝兩版 App，再覆蓋更新已簽署的分支版，確認原有資料夾授權仍有效 |
| 原生相依套件的修補與 Go 橋接層 | 保留已確認的寫入、安全保存中繼資料、驗證 Drive 提交並判定復原條件 | 在固定版本的模組重新套用修補，重跑上游及自訂的快取、寫回與 Drive 測試 |
| 效能設定、磁碟用量統計與復原排程 | 在 Android 背景執行限制下，提供完整 Drive VFS 快取、限制同時上傳量及診斷資料 | 測試空間不足、檔案開啟中、待寫回資料、暫停、網路切換、App 重新啟動與手機重開機 |
| 閱讀器預讀與離線封面（到 r29） | 在手機留存 Mihon 章節區段、EhViewer 編號頁圖與圖庫封面 | 用原版 Mihon 記錄可見第一頁與首次背景區段請求的時間，並在封鎖 Drive 檔案內容下載後開啟已預讀的頁面。用 EhViewer 測試超過五張的預取視窗，並在清除 VFS 快取後重新開啟已儲存的封面。[閱讀器實測](VALIDATION.zh-TW.md#mihon-chapter-startup) |
| 手機授權與已去除識別資訊的診斷匯出 | 讓使用者在手機完成設定並分享診斷摘要 | 驗證新登記的 Android OAuth 用戶端及授權逾期後的重新授權。使用合成機密資料，檢查匯出檔沒有包含這些測試值 |
| SAF 效能測試、建置腳本與指南 | 可重複測量外部 App 實際讀寫結果，並核對 APK 對應的原始碼 | 建置測試用戶端、驗證產生的測試資料、從全新 clone 執行 CI，並檢查文件連結 |

<a id="native-changes"></a>

## 原生層的修補

`tools/prepare-rclone.go` 下載 `rcbridge/go.mod` 固定的模組，依 `go.sum` 驗證模組及其 go.mod 的雜湊，並依檔名順序套用 `rcbridge/patches/*.patch`，在被 Git 忽略的 `rcbridge/rclone-safety` 目錄準備好建置來源。Gradle 會追蹤修補檔的變更，Go 模組快取保留原始內容。

| 修補 | 更新基底版本時要核對的行為 |
|---|---|
| `001-vfs-safety.patch` | VFS 描述符、已快取區段與待寫回狀態的附屬檔、保護未完成寫入的清理規則、上傳排程、重試與復原測試 |
| `002-drive-safe-commit.patch` | 預先配置的物件 ID、依雜湊核對上傳結果、二進位檔案的條件式更新及模擬並行修改的媒體測試 |
| `003-interrupted-writer.patch` | 捨棄中斷的寫入後，檢查仍開啟的快取描述符、可復原的條件，以及原路徑是否仍可見 |
| `010-drive-oauth.patch` | 為使用 Android 帳號的 Drive 連線建立用戶端。從電腦匯入的登入設定仍使用 rclone 的 OAuth 用戶端 |
| `026-prefetch-clean-chapter-ranges.patch` | 如果另一個讀取者在下載途中重新整理了同一個 Drive 檔案，RSAF 會丟棄該次回應。原生層會核對 Drive ID、檔案指紋及快取狀態；條件仍相符時才允許重試。檔案被替換、正在寫入或有待寫回的變更時會停止。 |

在包含整章預讀的原始碼版本（r28 起），應另外驗證前景預讀啟用時的背景區段大小、同時開啟檔案的快取預算，以及有待寫回資料或寫入者時會停止填入預讀資料。r29 還應檢查切換新章節時，開章的前景讀取會優先處理。[Mihon 實測](VALIDATION.zh-TW.md#mihon-chapter-startup)

執行 `:app:prepareRclone` 後，在專案根目錄執行原生測試。

```sh
(cd rcbridge && go test androidtransport.go androidaccount_test.go)
(cd rcbridge/rclone-safety && go test -timeout 10m ./vfs/vfscache ./vfs/vfscache/writeback ./backend/drive)
```

<a id="update-procedure"></a>

## 更新步驟

1. 從乾淨的工作目錄開始，保留上一個確認可用的簽署版本。執行 `git remote -v`。若尚未設定 `upstream`，將它指向 `https://github.com/chenxiaolong/RSAF.git`。自己的 GitHub 儲存庫通常使用 `origin`。
2. 執行 `git fetch upstream --tags`，閱讀上游版本紀錄，並建立新的更新分支。檢查 Android SDK 版本、Gradle wrapper 校驗碼、Go 子模組、rclone 版本及 VFS 行為的差異，再於該分支合併選定的發行標籤。
3. 更新子模組，將每個原生修補重新套用到原先負責的子系統。若某個區塊無法套用，先檢查上游的新實作。當上游已實作同一項保證、也有對應測試時，就可移除該修補。
4. 另行建置未加修補的新版上游作為比較基準，再重跑效能及失敗情境測試。測試資料應包含舊版的快取中繼資料及卡住的上傳。保留既有的 App 識別名稱、provider authority 和簽署金鑰。
5. 更新基準報告、測試證據和已知限制。為通過驗證的提交加上標籤並封裝。保留前一個可用版本。若仍有待傳項目，應先處理完畢再考慮降版。[建置與發行](BUILD.zh-TW.md)

平時依上游發行與 Android、Drive 的改動維護。相依套件若影響快取復原、Android 授權或 Drive 上傳前置條件，即使建置成功，仍應在裝置上驗證。RSAF 執行時可直接連到設定的儲存服務，無需另外部署伺服器。
