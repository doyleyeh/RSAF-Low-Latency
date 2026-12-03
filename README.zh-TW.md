<!-- SPDX-License-Identifier: MIT -->
# RSAF Low-Latency Edition

[English](README.md) · **繁體中文**

RSAF 讓 Google Drive 資料夾出現在 Android 的系統檔案選擇器。你可以把一個資料夾交給 Mihon 放漫畫，另一個交給 EhViewer 放圖庫。r24 提供兩種寫入方式。普通寫入沿用 rclone 的上傳行為。受管理寫入能讓同一支手機提早讀到已完成的檔案，並在 Drive 同名檔案可能被覆蓋時保留資料。

本專案沿用 RSAF v4.18 與 rclone v1.76.0，支援 Android 9 以上，可與上游 RSAF 並裝。以下畫面名稱對應 Mihon 0.21.3 與原版 EhViewer 2.0.2.9。[上游 RSAF](https://github.com/chenxiaolong/RSAF/tree/v4.18) · [Mihon](https://github.com/mihonapp/mihon/releases/tag/v0.21.3) · [EhViewer](https://github.com/xiaojieonly/Ehviewer_CN_SXJ/releases/tag/2.0.2.9)

[專案首頁](https://doyleyeh.github.io/projects/rsaf-low-latency/) · [隱私權政策](https://doyleyeh.github.io/projects/rsaf-low-latency/privacy/) · [服務條款](https://doyleyeh.github.io/projects/rsaf-low-latency/terms/)

## 連上 Google Drive

若要試裝，開啟目標版本綠勾的 GitHub Actions 執行紀錄，登入 GitHub，在 **Artifacts** 下載 `rsaf-low-latency-…`，解壓後選擇符合手機架構的 debug APK（多數現代手機選 ARM64）。要就地更新已安裝的版本，APK 的套件名稱和簽署憑證必須相同。[Android 測試版建置](https://github.com/doyleyeh/RSAF-Low-Latency/actions/workflows/ci.yml)

1. 在 Drive 建立一個書庫資料夾，在裡面分別建立 `Mihon` 和 `EhViewer`。安裝本專案的 APK，開啟 RSAF，在首頁點 **Connect Google Drive**。
2. 替連線取名，例如 `AndroidDrive`。若只想讓閱讀器看到書庫，在 **Drive folder ID (optional)** 填入該資料夾 Drive 網址中 `/folders/` 後面的 ID。選 **Choose Google account** 並授權。資料夾 ID 限制這條連線顯示的範圍。Google 授予 App 的權限仍是 Drive 讀寫。
3. 回首頁點連線名稱，再點 **開啟遠端儲存**，確認看得到兩個子資料夾。直接登入需要發行者向 Google 登記 APK 的套件名稱與簽署憑證。自行簽署 APK 或想匯入電腦上加密的 rclone 設定時，可參考[連線指南](docs/SETUP.md)。

### 讓閱讀器取得自己的資料夾

| 閱讀器 | 在 App 內選擇 | 在 Android 系統選擇器內操作 |
|---|---|---|
| **Mihon** | 第一次啟動選 **Select a folder**。已完成設定則開啟 **More → Settings → Data and storage → Storage location**。 | 從側邊選單選 `AndroidDrive`，進入 `Mihon`，點 **使用這個資料夾 → 允許**。選會包含 `local`、`downloads`、`autobackup` 的上一層。 |
| **EhViewer** | 開啟 **設定 → 下載 → 下載路徑 → 檔案**。「繼續」會開啟 EhViewer 自己的本機路徑選擇器。 | 從側邊選單選 `AndroidDrive`，進入 `EhViewer`，點 **使用這個資料夾 → 允許**。原有圖庫可再到 **設定 → 下載 → 回復下載的檔案** 掃描。保留 RSAF 的 **新增檔案副檔名** 設定。 |

試讀 Mihon 時，可以把自己的 `第 01 話.cbz` 放到 `Mihon/local/作品名稱/`，再到 **Browse → Sources → Local source** 開啟。EhViewer 可以下載一個小圖庫。想驗證下載已寫到雲端，請在另一台裝置從 Drive 開啟正式的 CBZ 或圖片。只改變閱讀器選取的資料夾不會搬移現有下載。[首次使用與資料夾說明](docs/USER_GUIDE.md)

## 選擇寫入方式與圖片預取

**先設定連線。** 在 RSAF **首頁 → AndroidDrive（或你的直接 Drive 連線名稱）→ 行為**，找到 **使用 Drive 效能設定檔**。開啟後，這條連線採用受管理寫入。關閉後，會顯示 **使用原版寫入時預取圖片**。每個開關切換成功就會儲存。這些選項只適用於直接的 Google Drive 連線，並需開啟 **允許外部應用程式存取（Allow external app access）**。兩個閱讀器若共用這條連線，也會共用寫入模式。需要分開時，可建立兩條不同名稱的直接 Drive 連線，讓各閱讀器重選自己的資料夾。

**再設定全域預取。** 回到 RSAF **首頁 → 設定 → 效能與快取（Performance and cache）**，先選預設檔，再調整 **啟用圖片預取** 和 **Image prefetch window (0 disables)**，最後按 **Apply profile**。選取預設檔會重新帶入該組數值。新建直接 Drive 連線預設使用受管理模式，全域預設為 Balanced，圖片預取預設關閉。

| 想要的組合 | 連線的「使用 Drive 效能設定檔」 | 連線的「使用原版寫入時預取圖片」 | 全域「啟用圖片預取」與張數 |
|---|---|---|---|
| ① 普通寫入，無圖片預取 | 關 | 關 | 任意（這條連線不參與） |
| ② 普通寫入，加圖片預取 | 關 | 開 | 開，1～5 張 |
| ③ 受管理寫入，加圖片預取 | 開 | 隱藏 | 開，1～5 張 |
| ④ 受管理寫入，無圖片預取 | 開 | 隱藏 | 關，或將張數設為 0（同時影響其他參與預取的連線） |

**方式 ① 的操作順序**是先關閉「使用 Drive 效能設定檔」，再將出現的「使用原版寫入時預取圖片」關閉。這樣可在本專案使用原版式寫入。要使用原版 RSAF App 本身，可以另外安裝上游 v4.18。

**普通寫入**適合希望同名存檔直接更新的人。如果另一台裝置同時修改同一份閱讀進度，普通覆寫可能蓋掉那次修改。**受管理寫入**會檢查檔案身分與內容。對新建、已完整關閉的章節，同機的閱讀器可以在 Drive 完成提交前開啟正式檔。對無法確認安全的覆寫，RSAF 會保留待處理資料。

| 全域預設檔 | 快取空間目標 | 受管理上傳並行數 | 啟用圖片預取後的預設張數 |
|---|---:|---:|---:|
| Balanced（預設） | 2 GiB | 2 | 3 |
| Low Latency | 5 GiB | 3 | 5 |
| Storage Saver | 512 MiB | 1 | 0 |

普通寫入加圖片預取需要 full 讀取快取，普通上傳仍依該連線的 VFS 設定執行。調整全域預設檔不會把普通上傳變成受管理上傳。快取是空間目標，已開啟或等待復原的檔案可能使使用量暫時超過目標。[快取參數與儀表板](docs/PROFILES.md)

**若切換時顯示忙碌**，先讓正在下載或寫入的工作完成，關閉已開啟的檔案、閱讀及預覽畫面，再查看 **pending** 和 **uploading**。其他連線的開啟檔案或待復原寫入也可能阻擋切換。**Pause transfers** 只會暫停接收新的受管理傳輸。若既有寫入卡住，請按以下復原流程核對。

### 圖片、CBZ 與離線閱讀

EhViewer 若從同一份目錄清單依序讀取三張編號圖片，RSAF 可在未計量且 Android 已驗證連線的網路上，先讀取同目錄的後續圖片。可預取 JPEG、PNG、WebP、GIF、AVIF，每個檔案上限 5 MiB；暫停傳輸也會暫停預取。讀者若從自己的快取取頁，RSAF 可能看不到讀取序列。Mihon 翻閱 CBZ 時，RSAF 看到的是一個壓縮檔。full 快取可重用已讀區段，單檔 read-ahead 可先讀後續位元組。跨圖片預取無法指定下一個 CBZ 或預先抓取壓縮檔內的幾頁。要整部作品離線可讀，請另外保留完整的本機副本。[圖片預取條件](docs/PROFILES.md)

## 受管理寫入的替換備份與復原

以下兩個按鈕都在 **首頁 → 效能與快取**，各自選擇資料夾。一般新檔下載可以直接開始。

1. **Add reader folder for replacement backups** 用來選取會反覆改寫檔案的實際閱讀器子資料夾。例如 `Mihon/downloads` 或 `EhViewer/download`，連線根目錄及復原目錄都不能選。每個子資料夾各選一次，並在畫面確認 **Disable replacement backups for …** 後面是預期的路徑。若 Drive 能安全移動舊檔，RSAF 可將舊版本保留在連線根目錄的 `.rsaf-recovery`，再以原檔名發布新版。檔案連結與個別權限會留在舊物件上，有權存取復原資料夾的人也可能讀到備份。刪除 Mihon 下載後，先前的備份仍會占用 Drive 空間。
2. **Test safe file replacement** 用來驗證同一個 Drive 檔案能否安全地原地更新。開啟傳輸，在同一條受管理連線內另選一個可拋棄的測試子資料夾。RSAF 會建立測試檔並確認 Drive 能否拒絕過期的修改。能否安全移動舊檔另有檢查。即使原地更新測試未通過，已選讀者資料夾仍可能使用替換備份。

Drive 已有多個同名檔、另一台裝置改過原檔，或中斷時只寫了半張圖片，通常需要人工核對。保留各版本，查明正式路徑與完整內容，再決定要留哪份。需要匯出本機資料時，先關閉檔案、暫停傳輸並等 **uploading** 歸零，到 **Recover local writes → Export copy** 將可用內容存到 RSAF 以外的位置。中斷寫入的匯出檔可能不完整。清除 Android 的應用程式儲存空間或解除安裝可能刪除唯一的本機副本。[復原與衝突處理](docs/TROUBLESHOOTING.md)

## r24 已知限制與驗證範圍

以下兩項設定限制來自 r24 的設定與掛載程式。實機驗收使用普通寫入加圖片預取，尚未逐項重現這兩種切換情境。

- **從普通寫入切回受管理模式。** 如果 RSAF 曾以普通寫入模式冷啟動，先前選好的讀者備份目錄可能尚未套用。切回後到「效能與快取」核對 **Disable replacement backups for …** 顯示的路徑。若清單缺少該目錄，用 **Add reader folder for replacement backups** 重選。
- **曾自訂 VFS 快取模式。** 若自訂選項明訂 `vfs_cache_mode=off`、`minimal` 或 `writes`，r24 的受管理開關可能顯示開啟，卻在閱讀器開資料夾時掛載失敗。進入該連線的 **行為 → 自訂 VFS 選項**，移除這一行或改為 `vfs_cache_mode=full`，再按 **Save and reload**。沿用預設設定的人無須新增這一行。
- **實測範圍。** r24 已在 Android 實機以普通寫入加圖片預取完成安裝與設定驗收。Android 15 模擬器配合受控 Drive 端點驗證了預取、普通覆寫與同名重建。較早受管理版有 Mihon 續傳及 EhViewer 真 Drive 下載紀錄。r24 實機仍缺兩個 App 在受管理模式下的完整重跑，也未驗證帶著待傳檔案重新開機後能完成真 Drive 上傳。[版本限制與驗證範圍](docs/LIMITATIONS.md)

## 從原始碼建置

請用 Git 完整複製專案並取得子模組。建置會讀取 Git 版本資料與專案釘選的 Go 原始碼。準備 JDK 21、可作為 bootstrap 的 Go 工具鏈（支援 Go 1.26.11）、Android SDK Platform 37.2、Build Tools 37.0.0 及 NDK 30.0.16248370，並設定 `JAVA_HOME`、`ANDROID_HOME` 和 `GOROOT_BOOTSTRAP`。Linux 或 macOS 可執行以下指令。

```sh
git -c core.autocrlf=false clone --recurse-submodules https://github.com/doyleyeh/RSAF-Low-Latency.git
cd RSAF-Low-Latency
export PATH="$PWD/external/go/bin:$PATH"
./gradlew :app:assembleDebug
```

在 Windows，將專案的 `external\go\bin` 加到 `PATH` 前方，再執行 `gradlew.bat :app:assembleDebug`。產出的 APK 位於 `app/build/outputs/apk/`。自行簽署的版本要直接登入 Google Drive，請參考 [Android 用戶端登記步驟](docs/SETUP.md#phone-only-authorization)。

## 問題回報

請附上 RSAF 版本、Android 版本，以及使用可拋棄測試檔的重現步驟。請從公開回報中移除帳號資料、私人檔名與匯出的 rclone 設定。[專案問題追蹤](https://github.com/doyleyeh/RSAF-Low-Latency/issues)

## 致謝與授權

Andrew Gunnerson 開發了 RSAF，並將作品獻給他的貓 Meow-Meow。Android 應用程式及其修改採用 GPL-3.0-only，rclone 採用 MIT 授權。標示 `SPDX-License-Identifier: MIT` 的獨立指南與工具採用 MIT 授權。各項相依套件保留原有授權與聲明。EhViewer 是另外安裝的 Android 應用程式。[Meow-Meow](https://github.com/chenxiaolong/RSAF/tree/v4.18#dedication) · [GPL-3.0-only](LICENSE) · [rclone 授權](https://rclone.org/licence/) · [MIT 授權](LICENSES/MIT.txt)
