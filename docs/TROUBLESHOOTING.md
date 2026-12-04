<!-- SPDX-License-Identifier: MIT -->
# Troubleshooting and recovery

[繁體中文](TROUBLESHOOTING.zh-TW.md)

| Symptom | What to check |
|---|---|
| EhViewer shows only local folders | Choose **Document** in the download-location chooser. Open the system picker's navigation drawer and select the RSAF remote. Confirm that the provider is unlocked and the remote enabled. |
| Gallery imports finish with missing pages | Keep MIME filename extension handling enabled. Select a nested folder and compare actual file count, names and checksums. EhViewer can report a partially successful import. |
| Google account selection or consent fails | Check the Google account authenticator, network, Drive API enablement, package and signing fingerprint. Make sure the consent configuration permits this account. Encrypted PC import uses a separate OAuth path. |
| Google reports `UNREGISTERED_ON_API_CONSOLE` | Google could not match the requesting app to an Android OAuth client. Copy the exact package and SHA-1 shown by the installed app, select your intended Cloud project and register the pair under **Google Auth Platform → Clients**. Confirm the Drive API and test-user settings in that project, then retry after registration takes effect. [Android client authentication](https://developers.google.com/android/guides/client-auth) |
| A previously authorized phone needs consent | Reopen **Connect Google Drive** with the same remote name, folder and account. For a PC-imported remote, preserve pending data before replacing credentials. |
| Uploads stay pending | Check pause state, network, battery restrictions, device space and Drive quota. Open RSAF after a force-stop. Retry after resolving the cause. Use the current pending and failed counts to monitor progress. A saved recent error category can remain visible after recovery. Check remote size and checksum before removing a local copy. |
| Disk usage exceeds the budget | The app counts active and inactive caches from every rclone backend. Open readers, pending writes and recovery data pin files. Close readers and let uploads complete, then use **Clear safe cache**. Android **Clear storage** and uninstall remove the entire private cache. |
| Drive asks for consent again after a week | An External project in Testing has a seven-day test-user authorization for the Drive scope. For a phone-connected remote, use **Connect Google Drive** with the same remote name, account and folder ID. For a desktop-imported remote, renew the desktop authorization and protect pending data before importing a replacement configuration. [Google audience and expiry rules](https://support.google.com/cloud/answer/15549945) · [Longer-term setup options](USER_GUIDE.md#google-account-maintenance) |
| Quota or throttling persists | Free Drive storage for a storage-quota error. For request throttling, allow backoff or reduce concurrency. Check the user's API quota dashboard. |
| A conflict or partial file appears | Preserve both versions. Compare the Drive ID, revision, size and checksum. Close open files, pause transfers and let in-flight uploads finish before exporting. A partial export has the local file’s logical length. Missing sparse ranges appear as zeroes and interrupted bytes can be uncertain. It contains no validity map. Keep the source installation until recovery is verified. |
| Offline pages are missing | The reader can need metadata or uncached ranges. Reconnect and retry. Check whether the working set fits the configured budget. |
| A downloaded chapter keeps its temporary name | RSAF can publish a sealed page's new local name while it uploads. A move that still requires Drive verification can return “busy.” Keep the temporary file, resume transfers and retry the chapter. If another file already has the intended name, check both files. |
| APK update fails | Compare package, ABI, version code and signing certificate. Locate the original key before considering reinstallation. |

## Mihon pages still need Drive while reading

- **Check the archive and both settings.** Open a finished `.cbz` through Mihon's RSAF storage folder. With r28 or later, enable **Prefetch whole chapters in Mihon** and tap **Apply profile**. A direct Drive remote using standard uploads also needs **Prefetch images with stock uploads** and full VFS caching. EhViewer's numbered-image window can stay at its current value. [Mihon setup](USER_GUIDE.md#read-a-mihon-chapter-from-google-drive)
- **Check the connection and pause state.** Android must report internet access on an unmetered network. In **Performance and cache**, use **Resume transfers** if transfers are paused. Leave the chapter open. The first page still needs its uncached bytes from Drive and time to decode. With r29 the background worker gives the opening reads at least five seconds, then runs when the startup reads have also been quiet for a second.
- **Check phone space.** Compare **Cached / Free** with the cache budget and minimum available storage. The missing archive bytes must fit alongside existing cached data while preserving the free-space reserve. Closing the chapter stops new requests. On a later visit Mihon may also need metadata or bytes evicted since your last read. **Pending / Uploading** counts writes and cannot tell you how much of a chapter has been cached.

The r29 run that stopped near 55 MB has no client-side error code. If a background read is interrupted while Mihon still has the chapter open, RSAF retries from the last confirmed offset. Completed ranges stay in its private cache, and foreground page reads keep priority. After consecutive failures, the three retries wait 1, 2 and 4 seconds. If the third retry fails, prefetch pauses for that chapter. A successful foreground read of the chapter at least 30 seconds later can start another round. Loss of access, an active writer or insufficient cache or device space stops prefetch for that open chapter. Reopen it after resolving the cause. [Recovery test](VALIDATION.md#mihon-prefetch-recovery)

To capture a future interruption, run `adb logcat -s ChapterPrefetch` from a computer authorized for USB debugging, then reproduce the issue. The r30 tag records the failed operation, errno, confirmed byte offset and retry decision. Its messages omit filenames and Drive IDs.

## Mihon shows downloaded pages but keeps the chapter queued

Mihon writes pages into a chapter folder ending in `_tmp`. It renames each numbered `.tmp` file to its image filename, checks the page count, then creates the final chapter folder or CBZ. Images can already be visible in Drive while the chapter is still at one of those steps. [Mihon’s download and completion checks](https://github.com/mihonapp/mihon/blob/feadad5e1e2bf638be6e2ca317d11657b09d4596/app/src/main/java/eu/kanade/tachiyomi/data/download/Downloader.kt#L654)

A new, fully written page can be listed and reopened under its final name while another app occupies the upload slots. For a resumed page, a verified conditional update or a selected reader-folder backup policy lets RSAF defer eligible replacements. Other moves may need a transfer slot before the rename can finish. If Android reports **File busy**, check **Performance and cache** and retry after the relevant uploads finish. A `conflict-copy` at the same page path needs the recovery procedure below.

1. Pause the download queue in Mihon. In RSAF, open **Performance and cache** and wait for **Uploading** to reach zero before updating the APK in place. Keep the app installed to preserve pending bytes and folder grants.
2. If RSAF reports `conflict-copy`, compare the protected file’s path with the affected chapter. Follow [conflict recovery](#reconcile-a-verified-conflict-copy) for a matching file. If a verified extra copy is still inside the chapter’s working folder, keep it in a separate backup folder before retrying Mihon. Renaming it within the chapter folder still affects Mihon’s page count. A numbered `.tmp` file can be a partial download. Its name or presence alone cannot establish that the image is complete.
3. With transfers enabled in RSAF, resume the chapter in Mihon. Check that it leaves the queue. With **Save as CBZ** enabled, open the final `.cbz` at the series level after RSAF finishes uploading. In folder mode, look for the final chapter folder without the `_tmp` suffix.

## Resolve an interrupted local write

If you used an alias on an older build, an existing pending item may appear under the underlying remote’s name. Older builds sometimes stored data from both connections together. If RSAF cannot identify which connection owns those bytes, use **Recover local writes → Export copy**, verify the file, and put it in the intended folder. A single direct Drive connection serving two reader subfolders uses one cache owner.

If an app stops while writing a page, RSAF may retain a partial copy on the phone. The page can stay pending even when the upload count is zero. Use the recovery screen when you want to save those bytes elsewhere or give up that one local write.

1. Close the file in the reader. Open **Settings → Performance and cache**, pause transfers, and wait for **Uploading** to reach zero.
2. Choose **Recover local writes**. Find the entry by its remote and folder, especially when several files have the same name.
3. To keep the available bytes, choose **Export copy** and select a destination outside RSAF, such as **Downloads**. An exported partial file can contain gaps that read as zeroes. Check the exported file before relying on it. Exporting leaves the pending entry available.
4. If you decide to give up this write, choose **Discard local write…** for that entry. Review the path, size and SHA-256, then confirm with **Discard local write**. This permanently removes the selected local write. A file already on Drive keeps its current contents. Any changes that existed only in the discarded copy must be obtained again from their source.
5. Resume transfers. Other queued files can then continue uploading. If the entry changed or is in use, reopen the recovery list after the writer finishes and review it again.

The discard action applies to a recognized interrupted writer. Use the conflict procedure below if RSAF created a conflict copy.

If the interruption happened while the file was growing or shrinking, its on-disk length can differ from the last saved size. Export the partial copy to another provider first. In the discard dialog, tap **Verify exported copy** and choose that saved file. RSAF compares its SHA-256 with the protected bytes and enables **Discard local write** when the two match. The final confirmation checks that the local entry still matches the one you reviewed.

RSAF reads the selected file once to show its checksum and again when you confirm. A very large file can briefly delay other file requests during either read. If the app reports that the bytes were removed but cleanup needs a restart, close open files and reopen RSAF after restarting it. RSAF will use its saved recovery record to finish cleanup.

## Reconcile a verified conflict copy

**Two items share the same name.** Drive can keep two distinct files with the same name in one folder. If the dashboard shows `duplicate-name`, keep the local copy and compare both Drive items from another device. Rename the competing item to a distinct name. Once the intended file has an unambiguous path, choose **Retry failed uploads**.

**A reader created an empty file before it wrote the contents.** RSAF recognizes an untouched empty file it created and can put the finished contents at the requested name. On a Drive connection where RSAF cannot verify conditional metadata updates, it can keep the original object under a name beginning with `.rsaf-empty-`. If another device edited that object, the sibling can contain that device’s changes. Open both files in Drive and check their contents before removing either one.

The finished file can have a different Drive file ID from the empty one. If you need a link to a chapter or want to share it individually, wait until the upload finishes and share the completed file from Drive. A link, comment or permission attached to the empty file stays with that object. The reader’s Android permission applies to its selected folder and continues to cover the completed file.

Under the default policy, when Drive cannot safely update an existing binary, RSAF preserves the original and writes the local version to a sibling with `(conflict …)` in its name. For a folder with replacement backups enabled, also check `.rsaf-recovery` at the connection root. It can contain the staged local version or the previous remote revision. The dashboard can continue to show a pending write for the intended filename. Subsequent edits may be refused while the entry is protected.

If Drive later passes the guarded move test, RSAF can finish a previously staged replacement in a selected reader folder. It verifies the original ID and revision and checks the staged copy before moving either file. A removed staging file, a newer independent revision, or another file occupying the final name still requires review.

**`preserved-source` after a page rename.** If Drive cannot confirm a safe move of the old partial, RSAF can still publish a verified page at a vacant final filename in a selected reader folder. The old `.tmp` remains on Drive, and the reader can reopen the finished page. Compare both in Drive. To retain the partial, move it outside the chapter, then choose **Retry failed uploads**. RSAF verifies the finished file again before clearing the pending entry. `source-changed` means that the original partial changed independently. Keep that revision for review.

1. Close open files, pause background transfers, wait for active uploads to finish, and export the complete local recovery file to a destination outside RSAF. Keep independent copies of both versions you want to retain. A partial recovery export cannot complete this procedure.
2. Use an independent Drive client to compare the original with the conflict sibling by size and checksum. If the locally written version is the version you want at the original path, place those exact bytes at that path. Keep the older remote version under a separate name when you need both.
3. Resume transfers and choose **Retry failed uploads**. RSAF rechecks the actual Drive object's identity, name, parent, size and checksum against the protected local file before clearing its pending state. If the original still differs or the check fails, the local entry stays protected. A process restart preserves the outstanding conflict.
4. Reopen the original through SAF and verify the intended contents. Keep the independent copies until you have checked the library in its reader.

A public issue should include the app revision, Android version, profile, backend and a synthetic reproduction. Keep credentials, tokens, private filenames, folder IDs and rclone configuration exports out of public issues.
