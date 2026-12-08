<!-- SPDX-License-Identifier: MIT -->
# 讓 Mihon 與其他 Android App 使用 Google Drive

[English](SETUP.md) · [繁體中文使用指南](USER_GUIDE.zh-TW.md)

<a id="do-i-need-to-set-up-google-cloud-oauth"></a>

## 我需要設定 Google Cloud / OAuth 嗎？

多數只在手機使用 RSAF 的使用者**不需要**設定 Desktop OAuth；如果您安裝的是維護者已經簽署並註冊好的 APK，更**不需要自己編譯、自行簽章或碰 Google Cloud**，裝好就能直接登入。

| 使用情境 | 是否需要 Google Cloud / OAuth？ | 怎麼做 |
|---|---|---|
| **1. 安裝維護者已簽署並註冊的 APK，只在手機使用**（不用電腦版 `rclone`） | **完全不需要**（免自編、免自簽） | 直接安裝簽好的 APK，在 RSAF 點 **Connect Google Drive** 登入 Google 帳戶即可。（*若維護者的專案仍在 Testing 狀態，請維護者將您的 Google 帳戶加入 Test users。*）透過手機按 **Connect Google Drive** 登入走的是 APK 自己的 Android OAuth 用戶端，**不受**電腦版 rclone 共用 `client_id` 限流影響。您也可以直接在手機上建立 `crypt` 加密遠端，完全略過所有 Google Cloud 與 Desktop OAuth 步驟。 |
| **2. 自行編譯／自行簽署 APK，只在手機使用**（不用電腦版 `rclone`） | **只需一次（約 2 分鐘）Android Personal mode 註冊**（不需要 Desktop OAuth） | Google 以 `套件名稱 + 簽署憑證 SHA-1` 驗證 Android App，新簽署的 APK 在未註冊前會顯示 `UNREGISTERED_ON_API_CONSOLE`。只要透過 RSAF 的 **Set up this signed APK → Personal mode setup** 註冊一次並啟用 Google Drive API，日後用同一把金鑰簽署的更新都會自動沿用；這條路徑同樣不受 rclone 共用桌面 `client_id` 限流影響。 |
| **3. 需要使用電腦版 `rclone` 或從電腦匯入設定** | **強烈建議建立 Desktop app OAuth 用戶端 ID** | 從電腦匯入的設定是否受限流影響，取決於那份設定使用的是哪一個 `client_id`。rclone 維護者於 2026 年 11 月 26 日確認共用 Google Drive `client_id` 會保留，但自 **2027 年 4 月 1 日**起將受到嚴格限流（平常共用配額也可能出現 `403 userRateLimitExceeded`）。建立專屬 **Desktop app** 用戶端（`client_id` + `client_secret`）即可享有獨立 Drive API 配額。若從不使用電腦版 `rclone`，請直接略過 Desktop OAuth 章節。 |

[rclone 維護者關於共用 Drive `client_id` 限流公告](https://forum.rclone.org/t/google-drive-and-google-photos-users-action-required/54005?page=2)

<a id="install"></a>

## 安裝 RSAF

ARM64 手機可安裝 **arm64-v8a** APK。其他支援的處理器架構或模擬器可使用 **universal** APK。將 APK 的 SHA-256 與發行者提供的值比對。可用 Android SDK Build Tools 的 `apksigner verify --print-certs filename.apk` 查看憑證，再在手機上開啟。Android 可能會要求允許該檔案管理器安裝應用程式。日後覆蓋更新時，套件名稱與簽署金鑰都必須相同。[建置、驗證與安裝](BUILD.zh-TW.md#verify-and-install)

<a id="phone-only-authorization"></a>

## 直接在手機授權

**使用維護者已簽署並註冊的 APK。** **不需自行編譯、不需自行簽章，也不用設定 Google Cloud。** 開啟 **Connect Google Drive**，填寫遠端儲存名稱，可選填根資料夾 ID，然後選擇自己的 Google 帳戶並同意授權。下方 Cloud Console 步驟可直接略過（見[我需要設定 Google Cloud / OAuth 嗎？](#do-i-need-to-set-up-google-cloud-oauth)）。手機按 **Connect Google Drive** 登入走的是 APK 的 Android OAuth 用戶端，不受 rclone 共用桌面 `client_id` 限流影響；維護者的 OAuth 專案決定哪些帳戶可用，如果仍在測試階段，帳戶必須列入測試使用者。

**自行簽署 APK。** 每組套件名稱與簽章需向 Google 註冊一次，之後用同一把金鑰簽署的更新可沿用註冊。可以使用自己管理的 Google Cloud 專案。手機顯示 `UNREGISTERED_ON_API_CONSOLE` 表示 Google 無法辨識已安裝的 App。至於電腦版 `rclone`（以及從電腦匯入 RSAF 的設定），rclone 維護者已確認共用 Drive `client_id` 雖會保留，但自 **2027 年 4 月 1 日**起會受到嚴格限流，因此新建桌面設定仍強烈建議填入個人 Desktop OAuth 用戶端；從電腦匯入的加密設定可直接沿用，但會依該份設定當初填入的 `client_id` 決定是否受限流影響。[Google 的 Android 用戶端註冊說明](https://developers.google.com/android/guides/client-auth) · [rclone 的 Drive 用戶端說明](https://rclone.org/drive/#making-your-own-client-id) · [rclone 維護者公告](https://forum.rclone.org/t/google-drive-and-google-photos-users-action-required/54005?page=2)

如果這份 APK 只供自己的 Google 帳戶使用，在 RSAF 選 **Set up this signed APK → Personal mode setup**。Google 可一併建立專案和用戶端。選 **Android**，填入 App 顯示的套件名稱及 SHA-1，完成表單。若尚未啟用 Drive API，請在專案中啟用。回到 RSAF 選擇自己的帳戶。Personal mode 僅限專案建立者授權，原始碼仍可放在 GitHub。若要讓其他帳戶登入，請依下列步驟設定目標對象。[Personal mode 設定入口](https://console.cloud.google.com/auth/overview/personal) · [Google 說明](https://support.google.com/cloud/answer/15544987)

**供多人使用的版本或既有 Cloud 專案**

1. 在自己管理的 Cloud 專案啟用 Google Drive API。首次使用 Google Auth Platform 時先設定 **Branding** 與 **Audience**。對外開放且狀態為 **Testing** 的專案，請在 **Audience → Test users** 加入要使用的帳戶，並在 **Data Access** 宣告讀寫範圍 `https://www.googleapis.com/auth/drive`。[啟用 Drive API](https://console.cloud.google.com/apis/library/drive.googleapis.com) · [Google 的目標對象設定說明](https://support.google.com/cloud/answer/13464323)
2. 在 RSAF 選 **Connect Google Drive → Set up this signed APK**，取得這份 APK 的套件名稱與憑證 SHA-1。前往 **Google Auth Platform → Clients → Create client → Android**，登記這組資料並儲存。Debug 版和 Release 版各有自己的配對。一組配對也可能已屬於其他專案。獨立發布時請使用自己的簽署金鑰。[Google 用戶端管理頁](https://console.cloud.google.com/auth/clients)
3. 在 RSAF 輸入新名稱，例如 `GalleryDrive`。若只想讓 Android 的儲存空間存取架構（SAF）顯示書庫，從 Drive 資料夾網址複製該書庫的 ID 並填入。選擇 Google 帳戶後同意授權。存取既有檔案需完整 Drive 讀寫權限。根資料夾 ID 限制的是這個連線對其他 App 顯示的範圍。
4. 開啟 Android 系統檔案選擇器，在新連線中找一個先前由其他工具建立的檔案。手機授權使用裝置上的 Google 帳戶驗證服務。若已撤銷授權，請重新開啟 **Connect Google Drive**，沿用原遠端名稱、帳戶與資料夾 ID。憑證、權杖與匯出的 rclone 設定請私下保存。

<a id="desktop-authorization-and-private-import"></a>

## 在電腦授權並私下匯入

<a id="create-a-desktop-oauth-client-for-desktop-rclone"></a>

### 為電腦端 `rclone` 建立 Desktop OAuth 用戶端

如果您要使用電腦端 `rclone` 匯入設定，或在電腦上搬遷大量既有的雲端資料夾，建議在同一個 Google Cloud 專案（已啟用 Google Drive API；若為 External / Testing 專案，請先將自己的 Google 帳號加入 **Audience → Test users**）中新增一個 **Desktop app** 用戶端：

1. 開啟 [Google Auth Platform → Clients](https://console.cloud.google.com/auth/clients)，點選 **Create client**。
2. **Application type** 選擇 **Desktop app**，填入名稱（例如 `rclone-desktop`）後點 **Create**。
3. 複製產生的 **Client ID**（`client_id`）與 **Client secret**（`client_secret`）。
4. 在電腦執行 `rclone config` 新增或編輯 `drive` 遠端儲存時，於 `client_id` 與 `client_secret` 欄位貼上這組專屬憑證（不要留空），設定 `scope = drive`（以及選填的 `root_folder_id`），再透過瀏覽器完成 OAuth 授權。

### 匯出電腦設定並匯入 RSAF

1. 在自己管理的電腦安裝 rclone。執行 `rclone config`，使用上述個人 **Desktop** OAuth 用戶端建立 Drive 連線。可在進階選項指定根資料夾 ID，並透過瀏覽器同意授權。傳送設定前先在 rclone 設定選單設定加密密碼。[下載 rclone](https://rclone.org/downloads/)
2. 用 `rclone lsf GalleryDrive:` 測試是否能列出既有的書庫，再執行 `rclone config file` 找到設定檔。它可能包含多個連線的憑證，建議使用只含本次目標連線的設定檔。
3. **先將手機目前的設定匯出並加密備份。** 匯入會取代目前的遠端儲存設定。私下將加密設定檔傳到手機，選 RSAF 的「匯入設定」，選取檔案並在裝置上輸入密碼。若未完成的本機寫入需要復原，RSAF 可能暫時禁止匯入。
4. 確認能在 Android 的選檔器開啟目標資料夾。原始加密檔與密碼請分開保存。RSAF 用 Android Keystore 保護內部設定的加密密碼，直接複製另一份安裝的 App 資料無法帶走那把金鑰。

<a id="end-to-end-privacy-with-rclone-crypt-on-google-drive"></a>

## 使用 `rclone crypt` 在 Google Drive 實現端對端隱私加密

如果您希望確保端對端隱私，讓 Google 或任何檢視 Google Drive 的人都無法看到檔案內容、檔名與資料夾名稱，可以在 Google Drive 遠端儲存之上再包一層 `rclone crypt`。

### 本分支對 Google Drive `crypt` 的架構與安全規則

- **一律採用原版同步寫入（安全規則）：** `crypt` 遠端儲存**永遠不會**使用 Drive 受管理非同步寫回（`SafeWriteback`），寫入一律維持原版同步上傳，避免密文寫入被延遲或非同步重播。
- **仍享有完整的 Drive 讀取加速與快取功能：** 只要 `crypt` 的底層為 Google Drive，開啟 **讀取快取與預取（原版同步寫入）** 後，仍支援完整 Drive VFS 讀取快取、目錄快取與 `ChangeNotify` 變更輪詢、統一的雙向 2 張連讀圖片預取（單張上限 15 MiB，支援 `heic`/`heif`）、Mihon CBZ 整章預讀、私有持久化縮圖快取（預設 256 MiB，可調整 64–2048 MiB）、**EhViewer 離線封面**，以及不占用 VFS 快取的 **媒體縮圖快取與預熱**。[效能與快取設定](PROFILES.zh-TW.md)
- **推薦的 SAF 檔案管理器：** 瀏覽加密後的相片與影片時，建議使用 **Material Files**。它完整支援 Android 標準的 `openDocumentThumbnail` API，可直接顯示 RSAF 私有快取中的圖片與影片縮圖，無需下載整個原檔。

### 建議的 RSAF 雙層 `crypt` 設定步驟（獨立資料夾架構）

為加密後端建立獨立的 Google Drive 資料夾，可讓密文與一般未加密資料夾完全隔離，管理更乾淨。

1. **在 Google Drive 建立專用資料夾。** 在 Google Drive 建立獨立資料夾（例如 `Android_Crypt`，與一般未加密資料夾同層），並從瀏覽器網址（`https://drive.google.com/drive/folders/<ID>`）複製其資料夾 ID。
2. **建立並隱藏底層原始 Drive 連線。** 在 RSAF 點 **Connect Google Drive**，遠端名稱填入 `AndroidCryptRaw`，填入剛才複製的 `Android_Crypt` 資料夾 ID 並登入授權。完成後點進 `AndroidCryptRaw` 的設定，將 **允許外部應用程式存取** 關閉，避免其他 SAF App 看到原始密文檔名。
3. **建立上層 `crypt` 加密包裝連線。** 回到 RSAF 主畫面點 **新增遠端儲存**，名稱填入 `AndroidCrypt`，依序填入以下設定：
   - `type` = `crypt`
   - `remote` = `AndroidCryptRaw:`（結尾保留冒號且不填路徑，因為 `AndroidCryptRaw` 已鎖定在 `Android_Crypt`；若改為包裝既有且未鎖定根目錄的 Drive 遠端，則填 `<既有Drive遠端>:<子資料夾>`）
   - `filename_encryption` = `standard`
   - `directory_name_encryption` = `true`
   - `password` = 高強度主密碼
   - `password2` = 另一組高強度加鹽（salt）密碼（強烈建議設定）
   - `Edit advanced config?` = `false`
4. **啟用讀取快取、預取與（選用）應用程式鎖定。** 開啟 `AndroidCrypt` 的設定頁面：
   - 確認畫面上顯示 **不支援 Drive 非同步寫回** 提示（此為正常安全設計，寫入會維持原版同步上傳）。
   - 開啟 **讀取快取與預取（原版同步寫入）**（若要瀏覽圖片與影片縮圖，請保持開啟 **啟用縮圖**）。
   - *（選用）* 在 RSAF 主設定的 **應用程式鎖定** 中啟用 **需要驗證**，並在 `AndroidCrypt` 設定中保持關閉 **允許鎖定時存取**，確保 RSAF 手動鎖定或閒置逾時（離開 App 後預設 **60 秒**）後，會拒絕新的 SAF 開啟與縮圖請求。
5. **選用：設定離線封面與媒體縮圖預熱。** 前往 **效能與快取**：
   - 視需求開啟 **啟用圖片預取**（並設定張數，例如 `5` 或 `17`）或 **預讀 Mihon 整個章節**，再點 **Apply profile**。
   - 在 **EhViewer 離線封面 → 選擇下載資料夾** 指定 `AndroidCrypt` 內的圖庫目錄。
   - 在 **媒體縮圖快取與預熱 → 選擇媒體資料夾／新增媒體資料夾** 新增一個或多個 `AndroidCrypt` 內的相片或影片資料夾（可刻意避開 EhViewer 圖庫資料夾），視需要調整 **縮圖快取上限（MiB）**（`64–2048 MiB`，預設 `256 MiB`），或點 **立即預熱縮圖**，在不占用共用 VFS 快取的情況下預先填滿私有縮圖快取。請注意：新增資料夾當下或按 **立即預熱縮圖** 會立即排程且可能使用行動數據；僅**每日自動預熱**要求非計量網路（Wi‑Fi）且電量不低。
6. **務必立即備份加密金鑰與設定！**

> [!CAUTION]
> 設定完成後，請**立刻**使用 RSAF 的 **匯出設定**（並設定高強度匯出加密密碼），同時將明文的 `password`、`password2`、`filename_encryption=standard` 與 `directory_name_encryption=true` 備份至可信賴的密碼管理器。一旦遺失密碼或加密參數，Google Drive 上的加密檔案將**永久無法解密**。

<a id="automated-backups-and-migrating-existing-cloud-folders"></a>

## 自動化備份與搬遷既有雲端資料夾

- **手機端批次自動搬移／備份（Move Tasker）：** 搭配開源姊妹專案 [Move Tasker](https://github.com/doyleyeh/move_tasker)，可自動化將手機本機的大批檔案與資料夾批次搬移或複製到 Google Drive（包含透過 RSAF SAF 掛載的 `crypt` 加密遠端儲存），輕鬆實現免手動介入的自動加密雲端備份。
- **電腦端搬遷大量既有雲端資料夾：** 若 Google Drive 上已有龐大的未加密舊資料夾，想遷移至 `Android_Crypt`，建議在電腦端使用搭配個人 **Desktop app** OAuth 用戶端的 `rclone`（見[為電腦端 `rclone` 建立 Desktop OAuth 用戶端](#create-a-desktop-oauth-client-for-desktop-rclone)），直接進行搬遷以省去手機電量與行動網路流量。在電腦建立相同密碼參數的 `AndroidCrypt` 後，先複製並用 `cryptcheck` 校驗無誤後再移除舊的未加密資料：
  ```bash
  rclone copy GalleryDrive:MyLibrary AndroidCrypt:MyLibrary --progress --transfers 4 --checkers 8
  rclone cryptcheck GalleryDrive:MyLibrary AndroidCrypt:MyLibrary
  ```

<a id="set-mihons-storage-location"></a>

## 指定 Mihon 的儲存位置

初次設定時選 **Select a folder**。已安裝者開啟 **More → Settings → Data and storage → Storage location**。在 RSAF 遠端儲存下選取專用的 `Mihon` 資料夾並按「使用這個資料夾 → 允許」。Mihon 會在裡面建立 `local`、`downloads` 和 `autobackup`。想測試閱讀，可把 CBZ 放在 `local/系列名稱/`，從 Mihon 的 **Browse → Sources → Local source** 開啟。[首次設定操作](USER_GUIDE.zh-TW.md#first-time-setup) · [Mihon 的儲存配置](https://mihon.app/docs/faq/storage)

能從這個資料夾開章後，r28 以上版本可在 RSAF 啟用「預讀 Mihon 整個章節」。Mihon 繼續使用原本的 Drive 資料夾。[啟用整章預讀](USER_GUIDE.zh-TW.md#read-a-mihon-chapter-from-google-drive)

<a id="set-ehviewers-download-directory"></a>

## 指定 EhViewer 的下載資料夾

在原版 EhViewer 2.0.2.9 選「設定 → 下載 → 下載路徑 → 檔案」。在系統選檔器開啟 RSAF 的遠端儲存，進入圖庫專用資料夾，選「使用這個資料夾」並允許存取。在 RSAF 保持開啟「新增檔案副檔名」。先試著下載一個小圖庫，確認可在閱讀器開啟，待上傳完成後再從 Drive 檢查。

切換後 EhViewer 會使用新選的圖庫目錄，自身的資料庫、設定與閱讀快取仍在手機上。搬遷既有圖庫可能還需執行 EhViewer 的匯入或「回復下載的檔案」。系統的資料夾授權與提供者識別碼和路徑綁定，重新安裝 RSAF 或更改遠端名稱後，請重新選取資料夾。

<a id="day-to-day-use"></a>

## 日常使用

若 OAuth 專案為 **External / Testing**，使用完整 Drive 權限的測試帳戶授權七天後到期。手機登入與桌面匯入都適用。手機再次要求授權時請選 **Connect Google Drive**，使用原來的名稱、帳戶和資料夾 ID。正常重新開機後，先解鎖手機一次即可使用閱讀器。傳輸已啟用且 Android 允許時，RSAF 會排程恢復符合條件的待傳檔案。[Google 授權規則](https://support.google.com/cloud/answer/15549945) · [使用指南與設定說明](USER_GUIDE.zh-TW.md)

若要保護同名檔案的更新，在「效能與快取」選 **Test safe file replacement**，指定受管理 Drive 連線內可供測試的子資料夾。RSAF 會在測試檔上模擬同時編輯，通過結果只適用於此次設定的 Drive 身分。無法確認的替換會進入衝突處理，以保留原檔。切換帳戶或根資料夾後，請重新測試。

**Balanced** 的快取預算預設為 2 GiB，**Storage Saver** 為 512 MiB，**Low Latency** 為 5 GiB。清快取、中斷連線或換手機前，先確認待傳數量。離線時可重讀仍在快取裡的部分。缺少的位元組、資料夾清單或檔案資訊仍可能需要連上 Drive。在 Android 強制停止 RSAF 後，要手動重新開啟一次才會恢復自動工作。[疑難排解](TROUBLESHOOTING.zh-TW.md)
