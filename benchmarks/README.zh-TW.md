<!-- SPDX-License-Identifier: MIT -->
# 重現儲存效能測試

[English](README.md) · [繁體中文首頁](../README.zh-TW.md)

電腦端的產生器會用 Python 標準函式庫產生內容可重現的無損 RGB PNG、一份包含這些圖片的 ZIP，以及 SHA-256 雜湊清單。請使用 Python 3.11 或更新版本，每組測試資料各用一個新的目的目錄。

```sh
python benchmarks/fixtures.py benchmarks/generated/100 --count 100
python benchmarks/fixtures.py benchmarks/generated/500 --count 500
python benchmarks/fixtures.py benchmarks/generated/1000 --count 1000
./gradlew -p benchmarks/client assembleDebug
adb -s <serial> install -r <probe-debug.apk>
```

透過已授權的 Drive 遠端連線，將每組完整的測試資料放入各自的專用資料夾。上傳後，請在計時前獨立驗證資料。如果 Drive 連線只設定在手機上，先安裝偵錯版測試程式，在其選檔器選取目的資料夾，再執行 `python benchmarks/seed.py benchmarks/generated/100 --serial <serial>`。指令碼會核對來源，將檔案暫存在測試程式的私有空間，再透過 SAF 寫入一個名稱唯一的新子資料夾，並記住該位置供後續測試使用。這一步完成時只確認已寫入本機。冷快取測試應等到上傳佇列清空，並從 Drive 端獨立驗證資料夾內容後才開始計時。

要做本機對照，請將產生的資料夾傳到 Android 的 Downloads 目錄。開啟 **RSAF benchmark**，透過要測試的檔案提供者選取該組資料的確切資料夾。若切換到使用另一個 RSAF 提供者識別名稱（authority）的版本，需要重新選取，並核對輸出列出的 authority。

```sh
python benchmarks/run.py --serial <serial> --label "baseline Wi-Fi 100" --output results/baseline-100-1.json
python benchmarks/run.py --serial <serial> --label "Balanced Wi-Fi 100" --output results/balanced-100-1.json
```

測試程式會計時五次目錄列舉。對每個檔案，它分別記錄從開檔到取得第一個位元組、以及到內容全部驗證完畢的時間。程式使用單調時鐘記錄奈秒，核對每份檔案的 SHA-256，透過記憶體映射解碼第一張與最後一張圖片，並定位到 ZIP 結尾紀錄。結果以毫秒列出中位數及依最近排名法計算的第 95 百分位數（P95）。計時包含用戶端計算雜湊的時間。原版 EhViewer 的實際翻頁時間另行量測。

加上 `--provider-package dev.yeh.rsaf.lowlatency` 可透過取樣取得 PSS 峰值。對於可偵錯的檔案提供者，還可透過 `run-as` 取得快取的磁碟用量。要量測寫回時間，請授予測試程式對專用資料夾的寫入權限，執行 `python benchmarks/upload.py --serial <serial> --remote GalleryDrive:bench100 --output results/upload.json`。程式會寫入一個名稱唯一、大小為 1 MiB 的物件，呼叫 `fsync` 並立即讀回。電腦再獨立輪詢 Drive，核對大小與 MD5。端對端時間包含裝置測試啟動與輪詢延遲，測試物件會留在選定的資料夾供檢查。

<a id="check-an-ehviewer-download-without-turning-off-the-network"></a>

## 保持連線時檢查 EhViewer 下載

開啟手機的 USB 偵錯並連接電腦。下載一本漫畫後，可在已安裝 Python 3.11 以上版本及 Android SDK Platform Tools 的電腦執行下列唯讀檢查。指令碼會找出原版 EhViewer 持久保存的 RSAF 資料夾樹讀寫授權，讀取漫畫的 `.ehviewer` 標頭，再為每個預期頁碼檢查是否有一個對應編號的圖片檔，且其回報的大小大於零。手機必須允許 ADB shell 查詢該檔案提供者。輸出僅含統計數字，不列出漫畫名稱、權杖或圖片。檢查成功代表 RSAF 目前列出的頁碼齊全，其中可能包括待上傳的檔案。要驗證 Drive 上的副本，請從 Drive 端另外讀取該本漫畫的檔案。

```sh
python benchmarks/check_download.py --all-recent --within-minutes 30
```

時間範圍依所選目錄下一層資料夾的修改時間判斷。若授權直接指向一本漫畫的資料夾，指令碼會檢查該本漫畫。使用 `--latest` 可選擇最近修改的候選資料夾，省去輸入名稱的步驟。其他資料夾也可能剛更新過，因而選錯目錄或找不到可讀的標頭。指定 `--album "exact folder name"` 可以選定要檢查的漫畫，此參數可能留在命令歷史紀錄。可用 `--adb` 指定 adb 路徑，以 `--serial` 指定裝置。此檢查支援原版 EhViewer 的 VERSION2 標頭與 Android 使用者 0。結束碼 0 表示受檢頁碼齊全，1 表示頁面不符，2 表示無法判定。

<a id="paired-trials"></a>

## 配對測試

測量 Mihon 的 CBZ 預讀時，請分別記錄**第一頁顯示在畫面上**和**首次在背景要求章節資料**的時間。另行簽署的 r29 版本使用原版 Mihon 與模擬 Drive 測試。測試先記下螢幕截圖已顯示指定頁面的時間，再與測試伺服器收到第一筆 256 KiB 背景範圍請求的時間比較。停在第一頁期間，也會計算實際送出的章節位元組數，重疊的部分只計一次。為了測試快取能否重用，測試讓資料夾與檔案中繼資料維持可查詢，封鎖該章節的內容下載，重新啟動兩個 App，並跳到先前未讀的頁面。紀錄也包含只取得部分章節的那次測試。[r29 測量資料](../docs/measurements/api35-r29-mihon-first-page.json) · [測試條件與結果（英文）](../docs/VALIDATION.md#mihon-chapter-startup)

1. 記錄建置提交的 SHA、裝置、Android 版本、可用磁碟空間、網路狀況，以及 EhViewer 的快取和預載設定。安全清除快取前先確認上傳佇列已清空。要將第一輪標為「冷快取」，需先確認提供者對該批檔案沒有快取。保留快取再跑一輪，量測暖快取時的延遲。
2. 在同一部裝置上進行至少三輪測試，交錯安排基準版與 Low-Latency 版的先後順序。高速 Wi-Fi、高延遲、計量行動網路、網路中斷及離線的結果分別記錄。註明模擬器是否有設定網路限速，以及宿主電腦當時是否還在執行其他工作。
3. 要比較請求量，請在同一個個人 Google Cloud 專案中劃分各自獨立的時段，依 Drive API 方法與回應狀態分組。先用一組確實會產生請求的對照測試，等待指標資料寫入，並將建立測試資料和事後驗證的流量排除在量測時段以外。用已登入且有 Monitoring 讀取權限的 Google Cloud CLI 執行 `python benchmarks/drive_requests.py --project <project-id> --start <UTC-minute> --end <UTC-minute> --output results/api.json`。缺少時間序列表示該項未能量測。[Google API 指標說明](https://developers.google.com/workspace/guides/monitor-metrics)
4. 用 `adb shell dumpsys meminfo <package>` 取樣提供者的 PSS，在測試前、測試中與測試後記錄實際占用及剩餘的磁碟空間。使用 Low-Latency 版時，緊接著在測試前後各匯出一次診斷資料，分別計算 `uid_received_bytes_since_boot` 與 `uid_sent_bytes_since_boot` 的差值。這些計數包含整個 App UID 的流量，請在同一次開機期間取得兩份快照，並記錄其他同時使用的遠端連線。對受管理 Drive 的檔案，以 `foregroundCachedBytes` 的差值除以 `foregroundReadBytes` 的差值，即可估算前景讀取量中已在 VFS 快取的比例。兩份快照必須有相同的 `process_start_elapsed_ms`，分母必須大於零。計數會排除推測性預取時開啟的檔案。
5. 每筆上傳從開始寫入至獨立驗證到遠端檔案為止都要計時。分別測試 EhViewer 一般下載與使用合成圖庫的匯入流程。在可捨棄的測試位置中斷一次上傳、重開兩個 App、重新開機、比對雜湊、測試安全清除快取，並在網路恢復後重試。

以 `python benchmarks/compare.py --baseline baseline1.json baseline2.json baseline3.json --fork fork1.json fork2.json fork3.json` 比較第二輪的暖快取讀取結果。請依相同順序配對每輪資料，不同的網路條件應分開比較。輸出包含每項延遲、各對改善幅度的中位數，以及配對報告內的資料清單摘要值是否相符。

循序讀取的改善幅度為 `1 - fork_p95 / baseline_p95`。目錄與檔案中繼資料的改善幅度使用同一公式，改以重複列舉或查詢的次數計算。配對測試使用相同的後端與設定，缺少的量測值請明確標註。若兩輪都使用 Android 本機檔案提供者，能據此驗證測試工具是否正常。Drive 的效能仍要另外量測。
