<!-- SPDX-License-Identifier: MIT -->
# r24 使用限制與後續版本差異

[English](LIMITATIONS.md) · [繁體中文使用指南](USER_GUIDE.zh-TW.md)

r24 可將直接 Google Drive 連線提供給使用 Android 檔案選擇器的 App，支援普通寫入與受管理寫入。以下保留 r24 當時的行為。後續簽署版增加 EhViewer 私有封面（r26）、可自訂的編號圖片預取張數（r27）與 Mihon 目前章節的整章預讀（r28）。r29 會等待開章讀取穩定再開始背景下載。r30 在暫時性讀取錯誤後可以重試。[後續版本實測](VALIDATION.zh-TW.md#mihon-chapter-startup)

<a id="switching-drive-modes"></a>

## 切換 Drive 寫入模式

同一條直接 Drive 連線上的 App 共用寫入模式。切換時，其他連線若仍有開啟的檔案、待上傳或可復原的寫入，也可能讓 RSAF 顯示忙碌。先關閉閱讀和預覽畫面，等待上傳完成，再到「效能與快取」核對剩餘項目。暫停傳輸會保留這些資料。[復原步驟](TROUBLESHOOTING.zh-TW.md#resolve-an-interrupted-local-write)

| r24 的情況 | 如何處理 |
|---|---|
| 先在受管理模式選過替換備份資料夾，後來在普通寫入模式重新啟動 RSAF，再切回受管理模式 | 在「效能與快取」確認 **Disable replacement backups for …** 後面是預期的資料夾。若缺少，請用 **Add reader folder for replacement backups** 重選。 |
| 啟用 Drive 效能設定檔後，開啟遠端或列出目錄失敗 | 受管理模式需要 full 快取。若「行為 → 自訂 VFS 選項」明訂 `vfs_cache_mode=off`、`minimal` 或 `writes`，關閉開啟中的檔案後，移除該設定或改成 `vfs_cache_mode=full`，再選 **Save and reload**。 |

<a id="uploads-conflicts-and-recovery-copies"></a>

## 上傳、衝突與復原副本

- **普通寫入**可能覆蓋另一台裝置較晚的同名編輯。Android 結束關檔呼叫時，上傳可能仍在進行，接著重新命名仍可能要等待。
- **受管理寫入**完成本機封存後，其他 App 有時已能在同一手機讀取新檔。要確認雲端確實收到，請在另一台裝置直接從 Drive 開啟正式檔名。若目標檔已變更、出現多個同名物件，或中斷寫入只留下部分內容，需核對各版本再決定如何復原。檔案長度相同不足以判斷內容是否相同。
- **替換備份**可能留在 Drive 的 `.rsaf-recovery`。從閱讀器刪除下載後，這些副本仍可能占用空間。確認最終檔案完整，再處理對應的副本。Android 的「清除儲存空間」或解除安裝可能刪除未上傳寫入的唯一副本。「清除安全快取」只回收符合條件的乾淨快取。[疑難排解](TROUBLESHOOTING.zh-TW.md)

<a id="reading-ahead-and-offline-access"></a>

## 預讀與離線存取

r24 的編號圖片預取需要同一個 App 列出目錄並從檔案開頭讀取三張連號圖片。預取視窗最多 5 張，每個檔案上限 5 MiB。r24 能重用 CBZ 已取得的區段，由閱讀器決定何時開啟下一個章節。

後續版本的整章預讀同樣需要可用的網路與快取空間。Android 回收快取、目錄資訊到期或下一頁尚有缺少的區段時，仍可能需要 Drive。要確保能完整離線閱讀，可另外保存完整的本機檔案。[快取設定](PROFILES.zh-TW.md)

<a id="what-was-tested"></a>

## 驗證範圍

r24 的模擬 Drive 測試驗證了編號圖片的背景讀取、一般覆寫沿用同一 Drive ID，以及圖片刪除再建立後可取得新內容。實機驗證了 ARM64 覆蓋更新、資料夾授權與當下的傳輸狀態。這些資料不含 r24 在真實 Drive 上的配對翻頁速度測量。後續 r29 的首頁與背景下載順序另有逐次量測。[r24 完整測試表（英文）](LIMITATIONS.md#what-was-tested) · [r29 測試紀錄](VALIDATION.zh-TW.md#mihon-chapter-startup)
