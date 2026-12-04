<!-- SPDX-License-Identifier: MIT -->
# Known limitations in r24

[English setup and mode table](../README.md) · [繁體中文](LIMITATIONS.zh-TW.md)

This page records the r24 implementation. The signed reader builds subsequently added private EhViewer covers (r26), a customizable image window (r27), and prefetch of the current Mihon CBZ (r28). In r29, opening reads get priority before chapter prefetch starts. r30 can retry interrupted chapter reads. [Signed-build measurements and remaining limits](VALIDATION.md#mihon-chapter-startup)

## Switching Drive modes

The upload mode belongs to a direct Google Drive connection. All apps with access to that connection use the same write policy. A mode change checks for open files and pending or recoverable work across RSAF, including other connections. Close reader and preview screens, let eligible uploads finish, and inspect remaining entries under **Configuration → Performance and cache → Recover local writes**. Pausing transfers alone leaves that work in place. [Recovery instructions](TROUBLESHOOTING.md#resolve-an-interrupted-local-write)

Two configuration problems remain in the r24 code. The most recent physical-phone check used stock uploads with image prefetch. It did not exercise these two sequences.

| When it happens | What you may see | How to proceed |
|---|---|---|
| You selected replacement-backup folders in managed mode, then RSAF started from a cold launch in stock mode, and you switch back to managed mode. | A saved folder can be absent from the active backup policy. A same-name save can fall back to conflict handling. | Under **Performance and cache**, look for **Disable replacement backups for …** with the intended folder. If absent, select that folder again with **Add reader folder for replacement backups**. |
| A direct Drive connection explicitly sets `vfs_cache_mode=off`, `minimal`, or `writes`, then you enable **Use Drive performance profile**. | The switch can appear on even though the managed mount requires full caching. Listing or opening files may fail. The separate stock-upload prefetch switch is disabled with these overrides. | Open the connection’s **Behavior → Custom VFS options**, remove the `vfs_cache_mode` line or set `vfs_cache_mode=full`, then **Save and reload** once files are closed. A connection with no cache-mode override needs no edit. |

The [remote settings](../app/src/main/java/com/chiller3/rsaf/settings/EditRemoteScreen.kt), [reader-folder policy](../app/src/main/java/com/chiller3/rsaf/rclone/ReaderBackupFolders.kt) and [native Drive profile](../rcbridge/performance.go) implement these controls.

## Uploads, conflicts and recovery copies

| Situation | Consequence for the reader |
|---|---|
| Ordinary stock upload, with or without image prefetch | A same-name overwrite can replace another edit. Android may return from closing the file before Drive receives it. A following rename can still wait for the upload. An interruption can leave a partial reader download or temporary name. |
| A managed write finishes locally | An eligible, newly sealed page or chapter can be opened by another app on the same phone before its upload finishes. A rename onto an occupied name or an unverified partial may need more work. Other devices need the Drive commit. To confirm delivery, open the final file independently in Drive. |
| The intended Drive object changed, multiple objects have the same name, or a replacement cannot be verified | RSAF can retain a pending write, a verified conflict copy or a preserved source. Even one user can encounter this after an interrupted save. Equal file lengths do not show that two reading positions are the same. Compare and export copies before choosing which one to keep. RSAF cannot merge two gallery indexes or pick the intended reading position. |
| A reader replaces files in a selected backup folder | Where Drive supports a guarded move, the old object goes into `.rsaf-recovery` at the connection root. Its ID, links and file-specific sharing stay with that object. Backups use Drive space and may survive deleting the download in the reader. After verifying the final copy, you can remove its matching backup from Drive. |

**Test safe file replacement** tests stale updates to the same Drive file ID in a disposable subfolder. Moving an old file into recovery has a separate safety check. The basic managed policy for new files works without either the replacement test or a selected backup folder. **Clear safe cache** reclaims clean local data. Android’s **Clear storage** or uninstall can erase the only copy of an unfinished write. [Conflict and export procedures](TROUBLESHOOTING.md)

## Reading ahead and offline access

- **EhViewer and other readers that open individual images.** The same app must list the directory and read the beginning of three consecutively numbered images. RSAF can then fetch up to the configured window (1–5) of matching JPEG, PNG, WebP, GIF or AVIF files, up to 5 MiB per file. A metered or unvalidated connection, paused transfers or a different read order can suppress prefetch. It uses extra bandwidth and cache space. [Predictor implementation](../app/src/main/java/com/chiller3/rsaf/rclone/ImagePrefetch.kt)
- **Mihon and other archive readers.** RSAF sees one CBZ file. Its byte cache can help reads within that archive. Turning a page inside it gives RSAF no filename sequence to predict the next chapter. A reader that needs the next chapter in advance must request or download it itself.
- **Offline reading.** Eviction can remove clean cached bytes. A directory listing, a missing byte range or a new chapter may need the network even after earlier pages were opened. Keep a local download for an entire library or chapter you need offline. [Cache settings](PROFILES.md)

## What was tested

| Environment | Observed result | Scope |
|---|---|---|
| Earlier managed builds, controlled Drive endpoint | A native replay of an interrupted 66-page Mihon chapter completed with matching page order and hashes after a false conflict in an older build. In a separate three-page Android test with the final upload held, a second app opened the completed CBZ twice. | The 66-page replay exercised the storage layer. The separate app test exercised same-phone access while Drive was delayed. |
| Earlier managed build, physical phone and Google Drive | A fresh same-name EhViewer metadata replacement succeeded when both versions were 30 bytes. The previous content was retained in recovery. An older divergent metadata write still required reconciliation. | This covers the tested saves. An app or another device can still create genuine competing edits. |
| r24, Android 15 emulator and a controlled Drive endpoint | An independent Android file client read images 1–3. RSAF fetched 4 and 5, and opening 4 added no media request. Disabling either prefetch switch in stock mode suppressed that fetch. An ordinary overwrite kept the Drive ID. A prefetched image deleted and recreated under the same name had the expected new content. | The tests check requests, file identity and bytes. They do not measure real-Drive page-turn speed. [Storage regression tests](../rcbridge/performance_test.go) |
| r24, physical ARM64 Android phone | The installed upgrade retained the reader folder grants. Stock uploads with image prefetch were configured and the queue was empty at inspection. | A full managed-mode run with both readers on this build, an interrupted upload followed through phone reboot to an independent Drive read, and a matched comparison of real-Drive latency remain unverified. |
