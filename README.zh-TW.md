<!-- SPDX-License-Identifier: MIT -->
# RSAF Low-Latency Edition

[English](README.md) · **繁體中文**

RSAF 讓使用 Android 系統檔案選擇器的 App 開啟、儲存或管理 rclone 遠端的檔案。只要 App 的「開啟檔案」、「另存新檔」或「選擇資料夾」會叫出系統選擇器，就可以在側邊欄尋找 RSAF 的連線。這是 Android 的儲存空間存取架構（Storage Access Framework，SAF）。

上游 RSAF v4.18 已提供這項跨 App 的檔案存取能力。這個 fork 著重於 **Google Drive 檔案何時可讀、遇到覆寫時如何保留資料，以及哪些讀取值得預先載入**。本專案使用 rclone v1.76.0，支援 Android 9 以上，可與上游版本並裝。[上游專案](https://github.com/chenxiaolong/RSAF/tree/v4.18) · [專案首頁](https://doyleyeh.github.io/projects/rsaf-low-latency/) · [隱私權政策](https://doyleyeh.github.io/projects/rsaf-low-latency/privacy/) · [服務條款](https://doyleyeh.github.io/projects/rsaf-low-latency/terms/)

## 這個版本改了什麼

- **連接 Drive。** 可直接在手機選擇 Google 帳號建立連線，也可以匯入電腦上已授權的 rclone 設定。
- **控制寫入和覆寫。** 在直接的 Google Drive 連線上，可以沿用普通寫入，也可以啟用受管理寫入。後者讓同一支手機上的另一個 App 能在符合條件的新檔完整關閉後、雲端上傳完成前，開啟正式檔名。遇到有歧義的覆寫時，RSAF 會保留可復原的資料。
- **調整讀取快取與圖片預取。** 可設定快取預算、單檔預讀量，以及是否預取同一目錄接下來幾張編號圖片。圖片預取可搭配普通或受管理寫入。
- **查看傳輸與復原寫入。** 儀表板可查看待傳與上傳中的檔案、暫停及恢復受管理傳輸，或匯出中斷寫入的可用內容。也可針對指定子資料夾啟用替換備份。[效能參數](docs/PROFILES.zh-TW.md) · [復原指南](docs/TROUBLESHOOTING.zh-TW.md)

## 哪些 App 用得到

| App 的檔案操作 | RSAF 能提供什麼 |
|---|---|
| 檔案管理器、文字編輯器或文件檢視器，從系統選擇器開檔或另存新檔 | 可瀏覽有權存取的遠端、選一份檔案開啟，或在可寫的連線另存文件。支援哪些操作取決於 App。 |
| 匯出或備份工具，會詢問儲存檔案的位置或輸出資料夾 | 可將 App 產生的匯出檔寫到 Drive。單次匯出只需選擇目的檔。若要反覆使用同一個資料夾，App 可另外請求並保留資料夾授權。 |
| 圖庫或圖片檢視器逐張開圖 | 先列出資料夾後，依序開啟兩張相鄰圖片即可沿瀏覽方向預取。直接依檔名開圖時，則需連續向前讀三張連號圖片。 |
| PDF、ZIP 或 CBZ 檢視器，每次開啟一個文件或封裝檔 | 單檔快取可以重用已讀區段。App 在文件內翻頁時，RSAF 看見的是同一個檔案，因此不會據此預取下一份文件或下一章。 |

若 App 只接受 `/storage/emulated/0/…` 這類本機路徑、只用 Android 相片挑選器，或只能輸入網址，這些入口無法直接選取 RSAF。若另有「瀏覽」或「檔案」，可從那裡開啟系統檔案選擇器。App 也可能限制系統選擇器可顯示的檔案類型或位置。有些 App 的「匯入」只會將檔案複製到私有空間，之後在 App 裡編輯時，原本的 Drive 檔案不一定會跟著更新。

## 在 Mihon 與 EhViewer 閱讀

r30 的簽署 APK 與對應原始碼可從同一個版本頁取得。一般 ARM64 手機請選擇檔名含有 `arm64-v8a-release.apk` 的檔案。[下載 APK](https://github.com/doyleyeh/RSAF-Low-Latency/releases/tag/v4.18-ll.r30)

- **Mihon 的 CBZ 章節（r28 起）。** 維持 Mihon 既有的 Drive 資料夾授權，在 RSAF 的 **效能與快取 → 預讀 Mihon 整個章節** 打開開關，按 **Apply profile**。若連線使用原版寫入，也要啟用「使用原版寫入時預取圖片」和 full VFS 快取。RSAF 會在未計量網路上將目前章節缺少的位元組補進私有儲存空間，再由 Mihon 解壓、解碼和顯示。[章節預讀操作](docs/USER_GUIDE.zh-TW.md#read-a-mihon-chapter-from-google-drive)
- **EhViewer 的封面與頁面。** r26 起可在「效能與快取」選取 EhViewer 下載總目錄，掃描各圖庫的 `.thumb` 並保留私有封面。清除一般快取後，封面仍可使用。r27 起可將獨立編號圖片的預取張數設為任意非負整數，例如 17。設為 0 會停用圖片預取。Mihon 的整章開關獨立運作。[封面和預取設定](docs/PROFILES.zh-TW.md)

r30 沿用 r29 的開章等待時間。第一次成功讀取後至少等 5 秒，且距離最近一次啟動讀取至少 1 秒，兩段時間重疊計算。遇到暫時性讀取錯誤時，只要 Mihon 仍開著章節，RSAF 就會從上次確認的位置重試。已完成的區段保留在私有快取，翻頁仍有優先權。[中斷與續讀實測](docs/VALIDATION.zh-TW.md#mihon-prefetch-recovery)

## 連上 Google Drive

1. **安裝。** 從版本頁下載已簽署的 ARM64 或通用版 APK。覆蓋安裝既有版本時，套件名稱與簽署憑證必須相同。[r30 下載](https://github.com/doyleyeh/RSAF-Low-Latency/releases/tag/v4.18-ll.r30)
2. **連線。** 在 RSAF 首頁點 **Connect Google Drive**，替連線取名，例如 `MyDrive`，再點 **Choose Google account**。若只想顯示某個資料夾，可在 **Drive folder ID (optional)** 填入 Drive 網址中 `/folders/` 後的 ID。這會縮小 RSAF 顯示的範圍，Google 授予的權限仍是 Drive 讀寫。手機登入需要發行者已向 Google 登記這個 APK 的套件名稱和簽署憑證。未登記的版本可匯入已授權的加密 rclone 設定，自行簽署時也可自行登記。[連線指南](docs/SETUP.zh-TW.md)
3. **在 App 選檔案或資料夾。** 先回 RSAF 首頁，點連線名稱 → **開啟遠端儲存**，確認可看到預期的檔案。然後從要使用的 App 點「開啟」、「另存新檔」或「選擇資料夾」，在系統選擇器側邊欄選 `MyDrive`。開檔時點選檔案，另存時輸入檔名。若要授權整個子資料夾，進入該資料夾後點 **使用這個資料夾 → 允許**。
4. **確認能讀也能寫。** 例如在支援 SAF 的文字編輯器另存 `rsaf-test.txt`，寫入一段容易辨認的文字並關檔。要確認雲端已收到，可以在另一台裝置直接從 Drive 開啟並核對內容。同機另一個 App 能開啟檔案，只能證明檔案已在手機上可讀。[完整使用指南](docs/USER_GUIDE.zh-TW.md)

## 端對端加密隱私（`rclone crypt`）與縮圖快取

> [!NOTE]
> 以下 `crypt` 的 **讀取快取與預取（原版同步寫入）** 開關、私有持久化縮圖快取（預設 256 MiB，可調整 64–2048 MiB）與 **媒體縮圖快取與預熱** 皆為 **r30 之後**新增的功能；若目前安裝的是 r30 發行版，這些開關不會出現，需從較新的原始碼建置（或等待後續新版發行檔）。

若想避免 Google 或任何檢視 Google Drive 的人看到檔案內容、檔名與資料夾名稱，可在 Google Drive 遠端儲存之上再包一層 `rclone crypt`。

- **一律採用原版同步寫入：** `crypt` 遠端儲存永遠不會啟用 Drive 受管理非同步寫回，寫入一律維持原版同步上傳。
- **仍享有完整 Drive 讀取加速：** 在以 Google Drive 為底層的 `crypt` 遠端開啟 **讀取快取與預取（原版同步寫入）** 後，仍支援 Drive VFS 讀取快取、目錄快取與 `ChangeNotify` 變更輪詢、統一的雙向 2 張連讀圖片預取（單張上限 15 MiB，支援 `heic`/`heif`）、Mihon CBZ 整章預讀、私有持久化縮圖快取（預設 256 MiB，可調整 64–2048 MiB）、**EhViewer 離線封面**，以及不占用 VFS 快取的 **媒體縮圖快取與預熱**。
- **推薦檔案管理器：** 建議搭配 **Material Files**，它完整支援 Android 標準的 `openDocumentThumbnail`，可直接快速顯示已快取的圖片與影片縮圖。

完整的 Google Cloud Drive API OAuth 註冊、雙層隔離 `crypt` 設定、應用程式鎖定與金鑰備份步驟，請參閱 [端對端隱私加密設定指南](docs/SETUP.zh-TW.md#end-to-end-privacy-with-rclone-crypt-on-google-drive)。

## 搭配工具：Move Tasker

- **[Move Tasker](https://github.com/doyleyeh/move_tasker)：** 姊妹專案 Android 自動化搬檔工具，可將手機上大批本機檔案與資料夾自動搬移或複製至 Google Drive（包含透過 RSAF SAF 掛載的 `crypt` 加密遠端儲存），輕鬆完成自動化加密雲端備份。
- **搬遷既有大量雲端資料夾：** 建議在電腦使用搭配個人 Drive API Desktop OAuth 用戶端的 `rclone copy` 與 `rclone cryptcheck`，避免耗費手機電量與行動網路流量。[備份與雲端搬遷指南](docs/SETUP.zh-TW.md#automated-backups-and-migrating-existing-cloud-folders)

## 選擇寫入方式與圖片預取

**先設定連線。** 在 RSAF **首頁 → 你的直接 Drive 連線 → 行為**，找到 **使用 Drive 效能設定檔**。開啟後，這條連線採用受管理寫入。關閉後，會顯示 **使用原版寫入時預取圖片**。每個開關切換成功就會儲存。這些選項只適用於直接的 Google Drive 連線，並需開啟 **允許外部應用程式存取（Allow external app access）**。共用同一條連線的 App 會使用相同寫入模式。若要為不同工作選擇不同模式，可建立兩條名稱不同的直接 Drive 連線，在各 App 選擇對應的位置。

**再設定全域預取。** 回到 RSAF **首頁 → 設定 → 效能與快取（Performance and cache）**，先選預設檔，再調整 **啟用圖片預取** 和 **Image prefetch window (0 disables)**，最後按 **Apply profile**。選取預設檔會重新帶入該組數值。新建直接 Drive 連線預設使用受管理模式，全域預設為 Balanced，圖片預取預設關閉。

| 想要的組合 | 連線的「使用 Drive 效能設定檔」 | 連線的「使用原版寫入時預取圖片」 | 全域「啟用圖片預取」與張數 |
|---|---|---|---|
| ① 普通寫入，無圖片預取 | 關 | 關 | 任意（這條連線不參與） |
| ② 普通寫入，加圖片預取 | 關 | 開 | 開，張數大於 0 |
| ③ 受管理寫入，加圖片預取 | 開 | 隱藏 | 開，張數大於 0 |
| ④ 受管理寫入，無圖片預取 | 開 | 隱藏 | 關，或將張數設為 0（同時影響其他參與預取的連線） |

**方式 ① 的操作順序**是先關閉「使用 Drive 效能設定檔」，再將出現的「使用原版寫入時預取圖片」關閉。這樣可在本專案使用原版式寫入。要使用原版 RSAF App 本身，可以另外安裝上游 v4.18。

**普通寫入**適合希望同名存檔直接更新的人。如果另一台裝置同時修改同一份文件，普通覆寫可能蓋掉那次修改。Android 有時會在上傳前返回關檔結果，後續重新命名仍可能要等待。**受管理寫入**會檢查檔案身分與內容。符合條件的新檔完整關閉後，同機的其他 App 可以在 Drive 收到完整檔案之前開啟它。對無法確認安全的覆寫，RSAF 會保留待處理資料。

| 全域預設檔 | 快取空間目標 | 受管理上傳並行數 | 啟用圖片預取後的預設張數 |
|---|---:|---:|---:|
| Balanced（預設） | 2 GiB | 2 | 3 |
| Low Latency | 5 GiB | 3 | 5 |
| Storage Saver | 512 MiB | 1 | 0 |

普通寫入加圖片預取需要 full 讀取快取，普通上傳仍依該連線的 VFS 設定執行。調整全域預設檔不會把普通上傳變成受管理上傳。快取是空間目標，已開啟或等待復原的檔案可能使使用量暫時超過目標。[快取參數與儀表板](docs/PROFILES.zh-TW.md)

**若切換時顯示忙碌**，先讓正在下載或寫入的工作完成，關閉已開啟的檔案、閱讀及預覽畫面，再查看 **pending** 和 **uploading**。其他連線的開啟檔案或待復原寫入也可能阻擋切換。**Pause transfers** 只會暫停接收新的受管理傳輸。若既有寫入卡住，請按以下復原流程核對。

### 圖片預取與離線使用

目前原始碼支援 JPEG、PNG、WebP、GIF、AVIF、HEIC 與 HEIF，每張上限 15 MiB。圖片預取需要經 Android 驗證且未計量的網路。暫停傳輸或 App 從自己的快取取圖，都可能讓預取無法觸發。需要完全離線使用的檔案，請另存完整的本機副本。[圖片預取條件](docs/PROFILES.zh-TW.md)

## 受管理寫入的替換備份與復原

以下兩個按鈕都在 **首頁 → 效能與快取**，各自選擇資料夾。建立一般新檔不需要先使用這兩項功能。

1. **Add reader folder for replacement backups** 用來指定希望保留被替換檔案的 App 子資料夾，例如 `Projects/Exports`。應選擇直接受管理 Drive 連線內的子資料夾，連線根目錄及復原目錄均不適用。每個子資料夾各選一次，並在畫面確認 **Disable replacement backups for …** 後面是預期的路徑。若 Drive 能安全移動舊檔，RSAF 可將舊版本保留在連線根目錄的 `.rsaf-recovery`，再以原檔名發布新版。檔案連結與個別權限會留在舊物件上，有權存取復原資料夾的人也可能讀到備份。即使 App 刪除了正式檔，先前的備份仍會占用 Drive 空間。
2. **Test safe file replacement** 用來驗證同一個 Drive 檔案能否安全地原地更新。開啟傳輸，在同一條受管理連線內另選一個可拋棄的測試子資料夾。RSAF 會建立測試檔並確認 Drive 能否拒絕過期的修改。能否安全移動舊檔另有檢查。即使原地更新測試未通過，選定的子資料夾仍可能使用替換備份。

Drive 已有多個同名檔、另一台裝置改過原檔，或中斷時只寫入部分內容，通常需要人工核對。保留各版本，查明正式路徑與完整內容，再決定要留哪份。需要匯出本機資料時，先關閉檔案、暫停傳輸並等 **uploading** 歸零，到 **Recover local writes → Export copy** 將可用內容存到 RSAF 以外的位置。中斷寫入的匯出檔可能不完整。清除 Android 的應用程式儲存空間或解除安裝可能刪除唯一的本機副本。[復原與衝突處理](docs/TROUBLESHOOTING.zh-TW.md)

## r24 已知限制與驗證範圍

以下兩項設定限制來自 r24 的設定與掛載程式。實機驗收使用普通寫入加圖片預取，尚未逐項重現這兩種切換情境。

- **從普通寫入切回受管理模式。** 如果 RSAF 曾以普通寫入模式冷啟動，先前選好的替換備份目錄可能尚未套用。切回後到「效能與快取」核對 **Disable replacement backups for …** 顯示的路徑。若清單缺少該目錄，用 **Add reader folder for replacement backups** 重選。
- **曾自訂 VFS 快取模式。** 若自訂選項明訂 `vfs_cache_mode=off`、`minimal` 或 `writes`，r24 的受管理開關可能顯示開啟，卻在 App 開資料夾時掛載失敗。進入該連線的 **行為 → 自訂 VFS 選項**，移除這一行或改為 `vfs_cache_mode=full`，再按 **Save and reload**。沿用預設設定的人無須新增這一行。
- **實測範圍。** r24 已在 Android 實機以普通寫入加圖片預取完成安裝與設定驗收。Android 15 模擬器配合受控 Drive 端點驗證了預取、普通覆寫與同名重建。較早受管理版有 Mihon 續傳及 EhViewer 真 Drive 下載紀錄。r24 實機仍缺兩個 App 在受管理模式下的完整重跑，也未驗證帶著待傳檔案重新開機後能完成真 Drive 上傳。[版本限制與驗證範圍](docs/LIMITATIONS.zh-TW.md)

### 兩個閱讀器範例

EhViewer 以獨立圖片儲存圖庫，下載位置可從 **設定 → 下載 → 下載路徑 → 檔案** 選取。Mihon 使用 CBZ 時，則可從 **More → Settings → Data and storage → Storage location** 授權存放封裝檔的資料夾。EhViewer 可觸發獨立圖片預取，Mihon 讀取 CBZ 時則可受益於單檔快取。[使用指南中的操作範例](docs/USER_GUIDE.zh-TW.md#optional-examples-for-mihon-and-ehviewer) · [Mihon 0.21.3](https://github.com/mihonapp/mihon/releases/tag/v0.21.3) · [EhViewer 2.0.2.9](https://github.com/xiaojieonly/Ehviewer_CN_SXJ/releases/tag/2.0.2.9)

## 繁體中文文件

[使用指南](docs/USER_GUIDE.zh-TW.md) · [設定與授權](docs/SETUP.zh-TW.md) · [效能與快取](docs/PROFILES.zh-TW.md) · [疑難排解](docs/TROUBLESHOOTING.zh-TW.md)

[版本紀錄](CHANGELOG.zh-TW.md) · [閱讀實測](docs/VALIDATION.zh-TW.md) · [架構](docs/ARCHITECTURE.zh-TW.md) · [建置驗證](docs/BUILD.zh-TW.md) · [測試方法](benchmarks/README.zh-TW.md) · [上游維護](docs/UPSTREAM_CHANGES.zh-TW.md)

## 從原始碼建置

請用 Git 完整複製專案並取得子模組。建置會讀取 Git 版本資料與專案釘選的 Go 原始碼。準備 JDK 21、可作為 bootstrap 的 Go 工具鏈（支援 Go 1.26.11）、Android SDK Platform 37.2、Build Tools 37.0.0 及 NDK 30.0.16248370，並設定 `JAVA_HOME`、`ANDROID_HOME` 和 `GOROOT_BOOTSTRAP`。Linux 或 macOS 可執行以下指令。

```sh
git -c core.autocrlf=false clone --recurse-submodules https://github.com/doyleyeh/RSAF-Low-Latency.git
cd RSAF-Low-Latency
export PATH="$PWD/external/go/bin:$PATH"
./gradlew :app:assembleDebug
```

在 Windows，將專案的 `external\go\bin` 加到 `PATH` 前方，再執行 `gradlew.bat :app:assembleDebug`。產出的 APK 位於 `app/build/outputs/apk/`。自行簽署的版本要直接登入 Google Drive，請參考 [Android 用戶端登記步驟](docs/SETUP.zh-TW.md#phone-only-authorization)。

## 問題回報

請附上 RSAF 版本、Android 版本，以及使用可拋棄測試檔的重現步驟。請從公開回報中移除帳號資料、私人檔名與匯出的 rclone 設定。[專案問題追蹤](https://github.com/doyleyeh/RSAF-Low-Latency/issues)

## 致謝與授權

Andrew Gunnerson 開發了 RSAF，並將作品獻給他的貓 Meow-Meow。Android 應用程式及其修改採用 GPL-3.0-only，rclone 採用 MIT 授權。標示 `SPDX-License-Identifier: MIT` 的獨立指南與工具採用 MIT 授權。各項相依套件保留原有授權與聲明。[Meow-Meow](https://github.com/chenxiaolong/RSAF/tree/v4.18#dedication) · [GPL-3.0-only](LICENSE) · [rclone 授權](https://rclone.org/licence/) · [MIT 授權](LICENSES/MIT.txt)
