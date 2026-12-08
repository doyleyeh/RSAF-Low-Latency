<!-- SPDX-License-Identifier: MIT -->
# 透過 Android 系統選檔器使用 Google Drive

[English](USER_GUIDE.md) · [繁體中文首頁](../README.zh-TW.md)

RSAF 把 Drive 連線加入 Android 系統檔案選擇器。支援儲存空間存取架構（SAF）的 App 可開啟文件、儲存匯出檔，或取得整個資料夾的存取權。每個 App 提供的操作不同。初次設定時，可以先用系統檔案管理器和一個小檔案驗證連線。

<a id="first-time-setup"></a>

## 首次設定

1. **安裝 APK。** 現代 ARM64 手機可用 ARM64 版。不確定架構時可安裝 universal 版。開啟 APK 並按「安裝 → 開啟」。後續更新需使用相同的簽署身分。[安裝與驗證 APK](SETUP.zh-TW.md#install)
2. **挑選 Drive 資料夾。** 建立可寫入的資料夾，例如 `Phone Files`。若要限制 RSAF 只顯示這個資料夾，請從 Drive 網址複製 `/folders/` 後、第一個 `?` 前的 ID。
3. **建立連線。** 在 RSAF 主畫面選「遠端儲存 → Connect Google Drive」，輸入固定的遠端名稱，例如 `MyDrive`，可選填資料夾 ID，留白會顯示「我的雲端硬碟」。按 **Choose Google account** 選取帳戶、同意授權。Google 會授予完整 Drive 讀寫權限，資料夾 ID 則限制 RSAF 透過此連線顯示的範圍。[Google Drive 權限範圍](https://developers.google.com/workspace/drive/api/guides/api-specific-auth)
4. **測試連線。** 點「MyDrive → 開啟遠端儲存」。Android 的檔案管理器應顯示指定資料夾。先在其中建立名為 `Test` 的子資料夾供下方測試。日後可為各 App 分別建立子資料夾，區分其匯出、下載與清理操作。

手機登入使用 APK 發布者註冊的 Android 用戶端。若 Google 專案仍在測試，請發布者將你的帳戶列入測試使用者。自行簽署時需註冊套件名稱與憑證。另一種方式是從電腦匯入已加密的 rclone 設定。[註冊簽署版 APK](SETUP.zh-TW.md#phone-only-authorization) · [從電腦匯入](SETUP.zh-TW.md#desktop-authorization-and-private-import)

<a id="open-save-or-choose-a-folder"></a>

## 開檔、儲存、選取資料夾

從要使用的 App 執行下列其中一種操作。在系統選檔器打開側邊選單 ☰，選你在 RSAF 設定的遠端名稱。若 App 只有 `/storage/emulated/0` 等本機路徑欄位，請找其他「檔案」、「瀏覽」或「選擇資料夾」按鈕。單純接受檔案系統路徑的欄位無法存取 RSAF。[Android 文件存取方式](https://developer.android.com/training/data-storage/shared/documents-files)

| 操作 | 如何選取 | 授權範圍與效果 |
|---|---|---|
| 用檔案管理器瀏覽或複製 | 在 RSAF 選「MyDrive → 開啟遠端儲存」，或用支援系統目的地選擇器的檔案管理器按「複製到…」，挑選 MyDrive 下可寫入的資料夾。 | 檔案管理器可執行該位置支援的操作。複製會建立獨立檔案。 |
| 開啟或編輯文件 | 在編輯器選「開啟」，於 MyDrive 選一份文件。建立新檔時選「另存新檔」或「建立文件」，再命名儲存。 | App 取得該文件的權限。部分編輯器會匯入本機副本，請確認「儲存」或「匯出」實際寫入何處。 |
| 匯出備份或其他檔案 | 從 App 的「匯出」或「備份成檔案」開啟儲存視窗，選 MyDrive 中的私人位置。「匯入」或「從檔案還原」可能會要求選取既有檔案。 | 選一個匯出檔只授權該檔案。備份的內容與能否還原由匯出它的 App 決定。 |
| 授權 App 管理資料夾 | 在 App 的「選擇資料夾」或「儲存位置」進入 MyDrive，選其專用子資料夾，按「使用這個資料夾 → 允許」。 | App 可在授權範圍內存取該資料夾及子項目。取得持久授權後，重開仍可取用。各 App 分別請求授權。 |

<a id="verify-a-round-trip"></a>

## 確認檔案能寫入並讀回

1. 在手機 Downloads 挑一個容易核對的小檔案，例如有特定文字的文字檔。在系統檔案管理器按「複製到…」，選 **MyDrive → Test**。也可用支援 SAF 的編輯器建立一份有辨識度的 `round-trip.txt`，以「另存新檔」存入相同位置。
2. 關閉文件，在 RSAF 選「MyDrive → 開啟遠端儲存 → Test」重開副本。無法預覽的備份先核對名稱和大小。這一步驗證手機端可見的內容。
3. 使用受管理寫入時，在「設定 → 效能與快取」查看待傳或錯誤。無論上傳模式為何，都可以從另一台裝置直接在 Google Drive 打開同一路徑，看內容是否與原文相符。二進位檔可下載後比較校驗碼。這一步才能獨立驗證雲端副本。

若 App 經常儲存同名檔案，可用同一份測試檔試一次日常工作流程：在 App 開啟、修改、儲存並關閉，再到另一台裝置檢查。以新名稱匯出驗證的是建立檔案。再次修改既有檔案也能測出 App 如何處理覆寫。

<a id="choose-the-fork-features-your-app-can-use"></a>

## 選擇符合 App 使用方式的功能

在 RSAF 主畫面點直接連到 Drive 的連線，進入「行為」決定整個連線的寫入策略。所有使用這個連線的 App 都會採用該策略。全域快取和預取則在「設定 → 效能與快取」調整。先選預設設定檔，再修改數值並按 **Apply profile**。[上傳模式與搭配方式](../README.zh-TW.md) · [設定檔](PROFILES.zh-TW.md)

| App 如何存取檔案 | 可以使用的設定 |
|---|---|
| 編輯器對同一路徑反覆存檔 | 「使用 Drive 效能設定檔」會啟用受管理寫入及衝突檢查。無法驗證安全替換時，該次存檔可能待處理。原版上傳允許普通覆寫，可能覆蓋另一台裝置的修改。 |
| 每次匯出成新檔 | 在受管理模式，寫完並關閉的新檔案在雲端上傳尚未完成時，就可能被手機上的另一個 App 開啟。若要在別處使用這次匯出，請先獨立確認 Drive 上的版本。 |
| 圖片檢視器依序開啟個別圖片 | 先列出資料夾、順向或逆向讀兩張相鄰圖片後，RSAF 會沿該方向預取。未列目錄時需向前讀三張連號圖片。請開啟圖片預取、設定正數張數，並使用完整 VFS 快取及經驗證的未計量網路。採原版同步上傳的連線，另需在該連線開啟讀取加速。 |
| App 在 ZIP、CBZ 或其他大檔內跳讀 | RSAF 接到的是同一檔案上不同位置的讀取。完整快取可重用已下載區段，單檔預讀可取得目前位置以後的資料。編號圖片預取只辨識個別圖檔。r28 起，原版 Mihon 可另行啟用整章預讀來讀取目前的 CBZ。會先複製整個封存檔到本機的 App，其讀取行為可能不同。 |

r24 的模擬器測試以獨立 SAF 用戶端檢查請求與檔案內容。相容性和速度會隨各 App 的開檔、讀取及儲存方式改變。[驗證範圍與限制](LIMITATIONS.zh-TW.md)

<a id="private-encrypted-storage-with-rclone-crypt"></a>

## 使用 `rclone crypt` 建立私人加密雲端空間

如果您希望 Google Drive 上只存放加密後的檔名、資料夾名稱與檔案內容，可在 RSAF 內以 `rclone crypt` 包裝 Google Drive 連線。建立完成後，**EhViewer**、**Mihon** 與其他 SAF 檔案管理器都能像一般 Drive 遠端一樣直接選用其中的資料夾。

- **維持原版同步寫入，同時保留完整讀取加速：** `crypt` 遠端一律採用原版同步上傳（不會啟用 Drive 受管理非同步寫回）。在該 `crypt` 遠端設定中開啟 **讀取快取與預取（原版同步寫入）**，仍可享有 Drive VFS 讀取快取、目錄快取與變更輪詢、雙向圖片預取（單張上限 15 MiB，支援 `heic`/`heif`）、Mihon CBZ 整章預讀、**EhViewer 離線封面**，以及私有持久化縮圖快取（預設 256 MiB，可調整 64–2048 MiB）與不占用 VFS 快取的 **媒體縮圖快取與預熱**。
- **瀏覽加密相片與影片：** 建議使用 **Material Files** 作為 SAF 檔案管理器，它完整支援 Android 標準的 `openDocumentThumbnail` API，可直接快速顯示 RSAF 私有快取中的圖片與影片縮圖，不需下載整個檔案。
- **手機端自動化加密備份：** 搭配開源姊妹工具 [Move Tasker](https://github.com/doyleyeh/move_tasker)，可透過 Android SAF 將手機上的大批檔案與資料夾自動搬移或複製到 `crypt` 加密遠端儲存。
- **務必備份密碼：** 建立完成後請立即使用 RSAF 的 **匯出設定**（加密保護），並將明文的 `password` 與 `password2` 存進密碼管理器；遺失密碼將無法解密雲端上的檔案。

完整的雙層隔離設定步驟（建立專用 `Android_Crypt` 資料夾、隱藏底層原始遠端、選用應用程式鎖定與電腦端搬遷），請參閱 [設定指南：使用 `rclone crypt` 實現端對端隱私加密](SETUP.zh-TW.md#end-to-end-privacy-with-rclone-crypt-on-google-drive)。

<a id="what-happens-after-restarting-the-phone"></a>

## 手機重新開機後

正常重開機後，**先解鎖手機一次**。持有資料夾授權的 App 可向 Android 要求檔案，系統會按需啟動 RSAF 提供者。通常無須再次開啟 RSAF、登入或重選書庫。若移動或刪除資料夾、更改遠端名稱、撤銷授權、清除 App 儲存空間或重新安裝，就可能需要重新選取。[持久資料夾授權](https://developer.android.com/training/data-storage/shared/documents-files#persist-permissions) · [Android Direct Boot](https://developer.android.com/privacy-and-security/direct-boot)

RSAF 會接收開機完成及 App 更新事件。若已啟用傳輸，會請 Android 安排可跨重開機保留的復原工作，在網路可用時重新開啟有待傳資料的遠端，接續符合條件的上傳。實際啟動時間由 Android 決定。已暫停傳輸、授權失效、空間不足、無網路或中斷寫入需要人工處理時，檔案可能繼續待傳。在 Android 執行「強制停止」後，要手動開啟 RSAF 一次。[上傳復原工作](../app/src/main/java/com/chiller3/rsaf/rclone/UploadRecoveryJob.kt) · [Android 背景執行限制](https://developer.android.com/topic/performance/background-optimization)

一項佇列為空的模擬器測試中，Android 重開機後執行了復原工作，用戶端也保留了資料夾授權。實機重開機後能否完成原本待傳的 Drive 上傳仍需測試。各 App 自行控制何時續傳下載或匯出。[重開機測試範圍](LIMITATIONS.zh-TW.md)

在 RSAF 主畫面選「權限 → 停用電池最佳化」，同意後 RSAF 可在檔案操作時使用前景服務。允許通知後，在需要通知權限的 Android 版本上也能收到傳輸與錯誤提示。若關閉螢幕後長時間傳輸經常中斷，可檢查手機的電池設定是否另有限制背景使用。

<a id="google-account-maintenance"></a>

## 維護 Google 帳戶授權

**External** 專案若仍為 **Testing**，Google 會在同意完整 Drive 權限七天後讓測試帳戶的授權到期。APK 在手機上登入也適用。若需要重新同意，開啟 **RSAF → Connect Google Drive**，填入**相同的遠端儲存名稱、帳戶和資料夾 ID**。原本 ID 留白就繼續留白。完成後若仍有待傳檔案，可按 **Retry failed uploads**。閱讀器的資料夾授權可繼續指向同一位置。[Google 的授權期限](https://support.google.com/cloud/answer/15549945)

維護者準備好後，可在 **Google Auth Platform → Audience → Publish app** 將 External 專案改為 **In production**，移除測試狀態特有的每週到期限制。撤銷授權或變更帳戶時仍可能需要重新同意。公開發行且要求完整 Drive 權限時，可能需要通過限制範圍驗證，通過前 Google 可能顯示未驗證提示或限制使用者數量。這項設定獨立於 GitHub 儲存庫的公開狀態。新專案若僅供建立者使用，可選 **Personal mode**。既有 External 專案不能直接切換到這個模式。[目標對象設定](https://support.google.com/cloud/answer/15549945) · [限制範圍驗證與例外](https://developers.google.com/identity/protocols/oauth2/production-readiness/restricted-scope-verification)

<a id="main-settings"></a>

## RSAF 主畫面設定

| 項目 | 用途 |
|---|---|
| **權限** | 列出尚未取得的系統授權。電池和通知見上節。部分 Android 版本會要求允許區域網路存取，供家用伺服器等 LAN 連線使用。Google Drive 透過網際網路連線。 |
| **遠端儲存 → Connect Google Drive** | 使用裝置上的 Google 帳戶建立直接連線，或為既有相符連線重新授權。**Set up this signed APK** 會顯示維護者註冊時所需的套件名稱與憑證 SHA-1。 |
| **遠端儲存 → 新增遠端儲存** | 開啟 rclone 精靈設定其他服務或 `crypt` 等包裝後端。提問隨後端而異。建好的每個連線都會出現在主畫面。 |
| **設定 → 匯入設定／匯出設定** | 匯入會取代目前的連線定義。加密設定需輸入密碼。匯出時請設定密碼保護憑證，留白會產生明文。手機無法使用 Google 帳戶選擇器時，可匯入已在電腦確認可用的 rclone 設定。[桌面匯入](SETUP.zh-TW.md#desktop-authorization-and-private-import) |
| **設定 → 儲存紀錄** | 匯出已遮蔽敏感資訊的診斷摘要，含版本、儲存與可用的統計資料。另行啟用詳細偵錯紀錄時，Android 系統紀錄可能含有敏感資訊。 |
| **設定 → 效能與快取** | 檢視佇列、磁碟用量、效能設定檔、安全清理與復原操作。 |
| **行為 → 新增檔案副檔名** | 預設開啟。App 建立檔案時，RSAF 依 MIME 類型補上需要的副檔名。這能讓其他 App 依副檔名辨識新檔。 |
| **行為 → 偽裝成本機儲存** | 預設關閉。開啟後，只顯示本機儲存的選檔器也能看見 RSAF。資料仍在遠端，未快取內容仍需上網取得。 |
| **行為 → 允許本機儲存存取** | 讓需要共享手機儲存空間的 rclone 設定存取該位置，例如指向 `/sdcard` 的包裝連線。只使用 Drive 時無需授予 Android 的所有檔案存取權。 |
| **應用程式鎖定 → 需要驗證／閒置逾時／立即鎖定** | 預設關閉驗證。設定安全螢幕鎖定後，可用生物辨識或裝置 PIN／密碼保護 RSAF 設定。預設逾時 60 秒，最短 15 秒，也可立即鎖定。鎖定時是否允許檔案存取，在個別連線中設定。 |
| **進階 → 允許 Android 備份** | 預設關閉。當 Android 回報備份傳輸已加密或正進行裝置直傳時，允許備份設定和遠端定義。待傳檔案與檔案快取需另外復原。 |
| **關於 → 版本／偵錯** | 點版本可查看專案資訊，長按可切換隱藏的「偵錯」區段。預設關閉「詳細的 rclone 紀錄」，啟用後可能記錄敏感資料。r24 的偵錯捷徑可顯示內部快取連線。從 r26 起，RSAF 封鎖該捷徑與舊授權，把檔案快取保留在 App 私有儲存區。 |

<a id="settings-for-one-remote"></a>

## 單一遠端儲存設定

在主畫面選遠端儲存名稱，點「開啟遠端儲存」可用系統檔案管理器瀏覽。在用戶端與後端支援的範圍內，可建立、重新命名、刪除、移動或複製檔案與資料夾。在書庫內手動刪檔可能會連同 Drive 原檔一起刪除。若要釋放手機快取，請使用 **Clear safe cache**。

| 項目 | 預設值與效果 |
|---|---|
| **設定／重新命名／複製／刪除遠端儲存** | 編輯 rclone 定義、變更名稱、複製設定或移除連線。複製的是連線設定。移除連線後，雲端書庫仍在原服務。改名可能影響既有選檔器授權及其他連線的引用，請先等待寫入完成。 |
| **允許外部應用程式存取** | 預設開啟，使此連線在 Android 選檔器中可見。若只供其他連線當內部後端，可關閉。 |
| **允許鎖定時存取** | 預設開啟。RSAF 設定鎖定時，已授權 App 仍能存取。若關閉，鎖定期間會擋下新操作。已開啟的檔案可完成當前操作。 |
| **顯示於啟動器捷徑中** | 預設關閉。啟用後長按 RSAF 圖示即可在捷徑找到該遠端。 |
| **啟用縮圖** | 預設開啟。可顯示圖片、影片及音樂封面，瀏覽時可能增加網路流量。 |
| **回報檔案系統使用量** | 預設關閉。支援的後端會向用戶端回報可用與總空間，查詢可能讓選檔器變慢。 |
| **使用 Drive 效能設定檔** | 直接 Drive 連線預設開啟，提供受管理的背景佇列與讀者資料夾備份策略。關閉後整個連線採原版式寫入，App 可直接覆寫 Drive 既有檔案。Android 可能先從關檔呼叫返回，之後改名仍可能需要等上傳。切換前需關檔並處理待寫入項目。 |
| **使用原版寫入時預取圖片** | 讓採標準上傳的直接 Drive 連線使用「效能與快取」中的預讀功能。Mihon CBZ 可啟用整章預讀。編號圖片需開啟圖片預取並設正整數張數。 |
| **讀取快取與預取（原版同步寫入）** | 顯示於以 Google Drive 為底層的加密（`crypt`）連線。維持原版同步上傳（`crypt` 不支援 Drive 非同步寫回），同時套用 Drive 讀取快取、目錄快取與變更輪詢，並允許使用「效能與快取」中的預讀功能。 |
| **自訂 VFS 選項** | 每行一個 `key=value`，用來覆寫個別連線設定。「僅儲存」下次載入時生效。「儲存並重新載入」會嘗試立刻套用。[效能設定](PROFILES.zh-TW.md) |

<a id="what-the-dashboard-means"></a>

## 判讀儀表板

App 寫入受管理的 Drive 連線時，RSAF 會在私有磁碟快取緩衝資料。符合條件且已寫完、關閉的新檔，可能在等候上傳時便以正式檔名出現在同一支手機。續寫部分檔或替換既有檔案可能還需額外檢查或等候上傳名額。請從另一台裝置直接開啟 Drive 上的正式檔確認雲端副本。

| 項目 | 讀法與操作 |
|---|---|
| **Cached / Free** | 已計入的快取用量／手機剩餘空間。預算是清理目標，開啟檔案、待寫入和復原資料可能讓用量暫時超過它。 |
| **Pending / Uploading / Completed** | 待處理數包含正在上傳、等待驗證或復原的檔案。上傳數只計進行中的傳輸。完成數累計整個 App 已驗證的 Drive 寫入。 |
| **Recent upload failures** | 數字是目前有問題的項目數。數字歸零後，仍可能看見最近的錯誤類別。 |
| **Pause transfers / Resume transfers / Retry failed uploads** | 暫停後不再安排新的背景傳輸，重開後仍維持暫停。已發出的傳輸可繼續完成。恢復會重新啟用傳輸。網路、授權或配額恢復後，可重試符合條件的寫入。 |
| **Clear safe cache** | 釋放合適的乾淨本機資料，保護開啟中的檔案、待傳及狀態未明的資料。需要時可再從 Drive 下載。Android 的「清除儲存空間」或解除安裝則可能刪除手機上僅有的待傳資料。 |
| **Recover local writes** | 先關檔、暫停傳輸，等上傳數變成零。依遠端與路徑選取，**Export copy** 可把現有位元組另存他處，部分匯出檔可能有空缺。若是可辨識的中斷寫入，**Discard local write…** 在永久移除本機變更前會顯示路徑、大小與 SHA-256。處理完再恢復傳輸。[復原步驟](TROUBLESHOOTING.zh-TW.md#resolve-an-interrupted-local-write) |
| **Test safe file replacement** | 經常覆寫既有檔案的 App 可依需要使用。保持傳輸啟用，在同一個受管理連線中選可供測試的子資料夾。RSAF 會建立測試檔，確認 Drive 是否拒絕對同一物件套用過期更新。無法確認的替換可能產生需要檢查的衝突副本。[衝突復原](TROUBLESHOOTING.zh-TW.md#reconcile-a-verified-conflict-copy) |

**效能設定檔。** 預設 **Balanced** 的初始預算為 2 GiB、同時上傳 2 個檔案。**Low Latency** 為 5 GiB、3 個。**Storage Saver** 為 512 MiB、1 個。三種預設都在關檔後延遲 5 秒才寫回。在計量付費網路，受管理上傳的同時傳輸數會受限。先選預設，再調整數值，最後按 **Apply profile**。

<a id="repeated-saves-and-recovery-copies"></a>

### 反覆儲存與復原副本

若 App 經常覆寫工作資料夾內的檔案，可在「效能與快取」選 **Add reader folder for replacement backups**。指定受管理 Drive 連線內該 App 的子資料夾，並確認出現 **Disable replacement backups for …** 及正確路徑。可以為多個 App 分別指定。連線根目錄、`.rsaf-recovery` 及其子資料夾都不能選取。

若 Drive 能安全移動舊檔，RSAF 可將該版本留在根目錄的 `.rsaf-recovery`，再以預期的檔名發布完成版。連結和個別權限跟隨舊物件，能存取復原目錄的人也可能看到備份。關閉替換備份後，既有備份與受保護的寫入仍會留存。資料夾替換備份與 **Test safe file replacement** 各自檢查不同的操作。[模式切換與已知限制](LIMITATIONS.zh-TW.md)

若存檔仍待處理，請比對正式檔和衝突或復原副本的實際內容。大小相同也可能屬於不同修訂版本。顯示 `preserved-source` 時，完成版可能已發布，舊部分檔仍以暫存名稱存在，核對前請保留兩者。App 中斷且手機持有僅存資料時，在清除儲存空間或解除安裝前，先用 **Recover local writes → Export copy** 匯出。部分檔匯出後仍可能不完整。[衝突與復原操作](TROUBLESHOOTING.zh-TW.md#reconcile-a-verified-conflict-copy)

<a id="adjustable-cache-fields"></a>

### 可調整的快取欄位

| 可調欄位 | 用途 |
|---|---|
| 快取預算／最長留存時間 | 決定可保留多少符合條件的乾淨資料，以及可保留多久。 |
| 最低剩餘空間／清理間隔 | 決定手機要預留多少空間，以及引擎運作時多久檢查一次可回收項目。 |
| 每個檔案的預讀量 | 在同一個已開啟檔案中，預先取得目前位置之後的位元組。 |
| 預讀 Mihon 整個章節 | 預設關閉。開章讀取後，RSAF 可在不按流量計費的網路上將目前 CBZ 缺少的區段補入私有快取。[操作與等候時間](#read-a-mihon-chapter-from-google-drive) |
| 延遲寫回／同時上傳數 | 控制關檔後符合條件的寫入要等多久及可同時上傳多少檔。佇列繁忙時可能等得更久。 |
| 目錄快取期限／Drive 變更輪詢間隔 | 設定資料夾清單留存時間，以及執行中多久檢查一次雲端變更。輪詢為 0 時，仰賴清單過期及本機操作使清單失效。 |
| 啟用圖片預取／圖片預取張數 | 預設關閉。啟用後，連續編號的圖片讀取可觸發預取，占用流量和快取。計量付費或未驗證可上網的網路會停用預取。 |

RSAF 按需下載內容。近期快取檔有機會離線重開，但尚未快取的檔案、檔案空缺與資料夾清單仍可能需要 Drive。[設定檔一覽](PROFILES.zh-TW.md) · [已知限制與裝置測試範圍](LIMITATIONS.zh-TW.md)

<a id="optional-examples-for-mihon-and-ehviewer"></a>

## Mihon 與 EhViewer 範例

兩個閱讀器可使用同一個連線，但各自獲得不同子資料夾的授權。以下範例中，`Mihon` 和 `EhViewer` 都在 `MyDrive` 下。改選儲存位置後，既有下載仍留在原處。

<a id="mihon-0213"></a>

### Mihon 0.21.3

1. 首次啟動選 **Select a folder**。既有安裝開啟 **More → Settings → Data and storage → Storage location**。在系統選檔器選「MyDrive → Mihon → 使用這個資料夾 → 允許」。請選擇包含 `local`、`downloads` 與 `autobackup` 的上層資料夾。「偽裝成本機儲存」關閉時，Mihon 仍可取得 RSAF 資料夾。[Mihon 0.21.3](https://github.com/mihonapp/mihon/releases/tag/v0.21.3) · [儲存配置](https://mihon.app/docs/faq/storage)
2. 將自備的 CBZ 放到 `Mihon/local/Example Series/`，從 **Browse → Sources → Local source → Example Series** 開啟。本機來源會從指定資料夾讀取。剛從電腦加入的檔案，可能要等目錄清單刷新才會出現。[Mihon 本機來源](https://mihon.app/docs/guides/local-source/)
3. 測試寫入可選 **More → Settings → Data and storage → Create backup → Create**，將 `.tachibk` 備份存到 MyDrive 內的私人資料夾。要下載章節時，在你已追蹤的系列按下載圖示。開啟 **Save as CBZ** 時，上傳完成後可從另一台裝置直接在 Drive 開啟 `Mihon/downloads/<來源>/<系列>/` 下的正式 CBZ。

若 Drive 已有頁面、章節仍在佇列中，請保留暫存檔並檢查正式封存檔。對已指定替換備份的受管理資料夾，RSAF 可以將已完成章節的工作目錄移到 `.rsaf-recovery`。在 Mihon 刪除章節時，這份復原副本仍會留在 Drive。[Mihon 下載佇列排解](TROUBLESHOOTING.zh-TW.md#mihon-shows-downloaded-pages-but-keeps-the-chapter-queued)

<a id="read-a-mihon-chapter-from-google-drive"></a>

### 從 Google Drive 閱讀 Mihon 章節

r28 起，RSAF 可以在你閱讀時，將目前開啟的 `.cbz` 缺少的部分讀進手機。這項功能預設關閉。Mihon 的儲存位置繼續使用原有的 RSAF Drive 資料夾。

1. 在 RSAF 打開直接連到 Google Drive 的遠端儲存。如果已開啟「使用 Drive 效能設定檔」，可直接進行下一步。若沿用原版上傳，請在該連線開啟「使用原版寫入時預取圖片」。這個選項需要 full VFS 快取。
2. 開啟「設定 → 效能與快取」，勾選「預讀 Mihon 整個章節」，再按 **Apply profile**。即使「圖片預取張數」設為 0，Mihon 的整章預讀也能獨立使用。
3. 在不按流量計費的網路上，用 Mihon 開啟下載完成的 CBZ 或本機來源提供的 CBZ，閱讀時讓章節保持開啟。

自 r29 起，從第一次成功讀到章節資料起，至少等 5 秒，且最近至少 1 秒沒有新的啟動讀取，才開始在背景補檔。兩段時間重疊計算。第一頁由 Mihon 自行解碼並繪製，RSAF 只能從檔案讀取狀況決定啟動時間。開始預讀後，每一段背景要求之間仍會優先讓前景讀取。

遇到暫時性讀取錯誤時，只要 Mihon 仍開著章節，RSAF 就會從上次確認的位置重試。已完成的區段保留在私有快取，翻頁仍有優先權。

CBZ 原檔在 Drive。RSAF 將取得的位元組放在手機的 App 私有儲存區，一般相簿和媒體索引無法瀏覽這些檔案。跳頁時 Mihon 可以直接讀取已有的區段，再解碼顯示。章節最後一個開啟的檔案控制代碼關閉後，RSAF 便停止排入新的預讀要求。快取太舊或空間不足時，可以回收已同步的乾淨資料。[開章實測](VALIDATION.zh-TW.md#mihon-chapter-startup) · [整章預讀疑難排解](TROUBLESHOOTING.zh-TW.md#mihon-pages-still-need-drive-while-reading)

<a id="ehviewer-2029"></a>

### EhViewer 2.0.2.9

1. 原版 EhViewer 的路徑為「設定 → 下載 → 下載路徑 → 檔案」。選「繼續」會打開 EhViewer 的本機路徑選擇畫面。「檔案」則會開啟 Android 系統選檔器，在此選「MyDrive → EhViewer → 使用這個資料夾 → 允許」。RSAF 的「新增檔案副檔名」請保持開啟。
2. 若資料夾已有 EhViewer 圖庫，請使用「設定 → 下載 → 回復下載的檔案」，然後開啟下載清單。此功能會查看第一層子資料夾有無可辨識的圖庫資訊。新書庫可先下載一個小圖庫，並從另一台裝置直接用 Drive 開啟其中一張圖片。
3. EhViewer 將自己的資料庫、設定與閱讀快取保留在手機。已有的本機下載可能需要先複製到新位置再執行還原。只有一般圖片的資料夾可使用本機圖冊匯入流程。

**下載清單封面。** r26 起，可在 RSAF「效能與快取 → EhViewer 離線封面 → 選擇下載資料夾」選取包含各圖庫的上層 Drive 資料夾。RSAF 會掃描各圖庫已有的 `.thumb` 並顯示已存入手機的封面數。EhViewer 透過 RSAF 寫完新圖庫的 `.thumb` 後，RSAF 會自動將這一本的封面存到手機。從其他裝置或 App 加入的封面可等日常掃描，或點「立即更新封面」提早收錄。已保存的副本在目錄清單過期或執行 **Clear safe cache** 後仍保留。[離線封面設定](PROFILES.zh-TW.md#keep-ehviewer-download-covers-on-the-device)

**圖片預取。** 在「效能與快取」勾選「啟用圖片預取」，輸入大於 0 的「圖片預取張數」，例如 `17`，並按 **Apply profile**。r27 起可輸入任意非負整數。當檔案管理器或閱讀器先列出資料夾時，順向或逆向連續讀取兩張相鄰圖片即可沿瀏覽方向依目錄排序觸發預取，能跨過缺號並支援相機照片檔名；若 App 未先列目錄而直接依檔名開圖，則退回順向連續讀取三張編號圖片、遇缺號或結尾時停止。設為 0 會關閉這項預取。使用原版上傳的連線，也要打開前面提到的「使用原版寫入時預取圖片」。[圖片預取設定與限制](PROFILES.zh-TW.md)

較早的受管理模式版本已用這兩個閱讀器測試過。r24 實機檢查涵蓋安裝、資料夾授權留存，以及採原版上傳並開啟圖片預取的連線。另有獨立 Android 用戶端使用可控制的服務端點，測試預取和一般寫入。[測試條件與待驗證項目](LIMITATIONS.zh-TW.md)
