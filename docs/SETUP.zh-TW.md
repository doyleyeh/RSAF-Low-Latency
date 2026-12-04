<!-- SPDX-License-Identifier: MIT -->
# 讓 Mihon 與其他 Android App 使用 Google Drive

[English](SETUP.md) · [繁體中文使用指南](USER_GUIDE.zh-TW.md)

<a id="install"></a>

## 安裝 RSAF

ARM64 手機可安裝 **arm64-v8a** APK。其他支援的處理器架構或模擬器可使用 **universal** APK。將 APK 的 SHA-256 與發行者提供的值比對。可用 Android SDK Build Tools 的 `apksigner verify --print-certs filename.apk` 查看憑證，再在手機上開啟。Android 可能會要求允許該檔案管理器安裝應用程式。日後覆蓋更新時，套件名稱與簽署金鑰都必須相同。[建置、驗證與安裝](BUILD.zh-TW.md#verify-and-install)

<a id="phone-only-authorization"></a>

## 直接在手機授權

**使用維護者已註冊的 APK。** 開啟 **Connect Google Drive**，填寫遠端儲存名稱，可選填根資料夾 ID，然後選擇自己的 Google 帳戶並同意授權。維護者的 OAuth 專案決定哪些帳戶可用。如果仍在測試階段，帳戶必須列入測試使用者。

**自行簽署 APK。** 每組套件名稱與簽章需向 Google 註冊一次，之後用同一把金鑰簽署的更新可沿用註冊。可以使用自己管理的 Google Cloud 專案。手機顯示 `UNREGISTERED_ON_API_CONSOLE` 表示 Google 無法辨識已安裝的 App。rclone 正逐步淘汰共用的 Drive 用戶端，新建桌面設定也需要已註冊的用戶端。已有可用的加密桌面設定時，可以直接匯入。[Google 的 Android 用戶端註冊說明](https://developers.google.com/android/guides/client-auth) · [rclone 的 Drive 用戶端說明](https://rclone.org/drive/#making-your-own-client-id)

如果這份 APK 只供自己的 Google 帳戶使用，在 RSAF 選 **Set up this signed APK → Personal mode setup**。Google 可一併建立專案和用戶端。選 **Android**，填入 App 顯示的套件名稱及 SHA-1，完成表單。若尚未啟用 Drive API，請在專案中啟用。回到 RSAF 選擇自己的帳戶。Personal mode 僅限專案建立者授權，原始碼仍可放在 GitHub。若要讓其他帳戶登入，請依下列步驟設定目標對象。[Personal mode 設定入口](https://console.cloud.google.com/auth/overview/personal) · [Google 說明](https://support.google.com/cloud/answer/15544987)

**供多人使用的版本或既有 Cloud 專案**

1. 在自己管理的 Cloud 專案啟用 Google Drive API。首次使用 Google Auth Platform 時先設定 **Branding** 與 **Audience**。對外開放且狀態為 **Testing** 的專案，請在 **Audience → Test users** 加入要使用的帳戶，並在 **Data Access** 宣告讀寫範圍 `https://www.googleapis.com/auth/drive`。[啟用 Drive API](https://console.cloud.google.com/apis/library/drive.googleapis.com) · [Google 的目標對象設定說明](https://support.google.com/cloud/answer/13464323)
2. 在 RSAF 選 **Connect Google Drive → Set up this signed APK**，取得這份 APK 的套件名稱與憑證 SHA-1。前往 **Google Auth Platform → Clients → Create client → Android**，登記這組資料並儲存。Debug 版和 Release 版各有自己的配對。一組配對也可能已屬於其他專案。獨立發布時請使用自己的簽署金鑰。[Google 用戶端管理頁](https://console.cloud.google.com/auth/clients)
3. 在 RSAF 輸入新名稱，例如 `GalleryDrive`。若只想讓 Android 的儲存空間存取架構（SAF）顯示書庫，從 Drive 資料夾網址複製該書庫的 ID 並填入。選擇 Google 帳戶後同意授權。存取既有檔案需完整 Drive 讀寫權限。根資料夾 ID 限制的是這個連線對其他 App 顯示的範圍。
4. 開啟 Android 系統檔案選擇器，在新連線中找一個先前由其他工具建立的檔案。手機授權使用裝置上的 Google 帳戶驗證服務。若已撤銷授權，請重新開啟 **Connect Google Drive**，沿用原遠端名稱、帳戶與資料夾 ID。憑證、權杖與匯出的 rclone 設定請私下保存。

<a id="desktop-authorization-and-private-import"></a>

## 在電腦授權並私下匯入

1. 在自己管理的電腦安裝 rclone。執行 `rclone config`，使用自己的 **Desktop** OAuth 用戶端建立 Drive 連線。可在進階選項指定根資料夾 ID，並透過瀏覽器同意授權。傳送設定前先在 rclone 設定選單設定加密密碼。[下載 rclone](https://rclone.org/downloads/)
2. 用 `rclone lsf GalleryDrive:` 測試是否能列出既有的書庫，再執行 `rclone config file` 找到設定檔。它可能包含多個連線的憑證，建議使用只含本次目標連線的設定檔。
3. **先將手機目前的設定匯出並加密備份。** 匯入會取代目前的遠端儲存設定。私下將加密設定檔傳到手機，選 RSAF 的「匯入設定」，選取檔案並在裝置上輸入密碼。若未完成的本機寫入需要復原，RSAF 可能暫時禁止匯入。
4. 確認能在 Android 的選檔器開啟目標資料夾。原始加密檔與密碼請分開保存。RSAF 用 Android Keystore 保護內部設定的加密密碼，直接複製另一份安裝的 App 資料無法帶走那把金鑰。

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
