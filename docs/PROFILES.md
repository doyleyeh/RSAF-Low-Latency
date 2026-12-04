<!-- SPDX-License-Identifier: MIT -->
# Performance and cache settings

[繁體中文](PROFILES.zh-TW.md)

The table lists the current preset defaults and allowed values.

On the RSAF home screen, open **Configuration → Performance and cache**, choose a preset, edit any values, and tap **Apply profile**. The **Use Drive performance profile** switch applies the preset’s file I/O settings to a direct Drive remote. A direct Drive remote using stock uploads can opt into image prefetch separately. Other opted-out remotes, aliases, crypt wrappers and other backends use their own VFS I/O settings. [Implementation](../app/src/main/java/com/chiller3/rsaf/rclone/PerformanceOptions.kt)

| setting | Balanced | Low Latency | Storage Saver | allowed |
|---|---:|---:|---:|---|
| Cache budget, MiB | 2048 | 5120 | 512 | 256–20480 |
| Maximum cache age, hours | 72 | 96 | 12 | 1–8760 |
| Minimum available storage, MiB | 512 | 1024 | 256 | 0–20480 |
| Read ahead per file, MiB | 1 | 2 | 0 | 0–64 |
| Write-back delay, seconds | 5 | 5 | 5 | 1–3600 |
| Concurrent uploads | 2 | 3 | 1 | 1–8 |
| Cleanup interval, seconds | 60 | 60 | 20 | 5–3600 |
| Directory cache lifetime, seconds | 120 | 180 | 60 | 5–3600 |
| Drive change polling interval, seconds | 60 | 60 | 60 | 0–3600 |
| Numbered-image prefetch window (pages) | 3 | 5 | 0 | Any nonnegative integer |

A MiB is 1,048,576 bytes. The reserve is free space on the app’s filesystem. The app-wide sweep counts active and inactive rclone VFS caches, including opted-out remotes and other backends. It evicts the oldest eligible clean entries to meet the budget or reserve. Open descriptors, pending uploads and uncertain recovery data can keep usage above the target. A new allocation can fail when space runs low. Change polling must fit within the directory lifetime. Set polling to zero to rely on expiry and local invalidation.

**Enable speculative image prefetch** starts off. With it enabled, the provider waits for a client to read three consecutive numbered pages in the same directory. A page counts when the first foreground read that delivers bytes on its read-only descriptor starts at offset zero. It considers files up to 5 MiB, uses one background worker, and stops a superseded sequence between reads. A metered or unvalidated connection suppresses speculation. Ordinary reads and byte read-ahead within an opened file also work with speculation disabled. The relative benefits of the presets depend on the device, Drive latency and the reader's own cache.

For an EhViewer gallery stored as individual images, you can keep stock uploads and warm upcoming images on the same connection. In the remote's settings, turn off **Use Drive performance profile** and turn on **Prefetch images with stock uploads**. Then turn on **Enable speculative image prefetch** under **Performance and cache**, choose a positive image prefetch window, and apply the profile. The connection needs full VFS caching for this option. Close open files and settle pending writes before changing modes. A reader opening a CBZ exposes one archive to RSAF, so turning pages inside it does not trigger the numbered-image predictor.

<a id="numbered-images-in-later-builds"></a>

## Numbered images

Since r25 the predictor can resolve the next numbered image directly under the caller's folder grant. The stock-upload prefetch connection also uses the selected directory-cache lifetime and Drive polling interval. Low Latency keeps the listing for up to 180 seconds by default. Expiration can trigger another metadata lookup while locally cached image bytes remain available. Since r27 the image window accepts any nonnegative whole number. Entering 17 permits reading up to the next 17 eligible images, one image at a time. Zero disables the numbered-image predictor.

## Preload a Mihon CBZ chapter

From r28, in **Performance and cache**, enable **Prefetch whole chapters in Mihon** and tap **Apply profile**. On a direct Google Drive connection, enable **Use Drive performance profile** or, for standard uploads, **Prefetch images with stock uploads** with full VFS caching. The chapter option starts off and works even when the numbered-image window is zero.

Open a CBZ in Mihon. From r29, RSAF waits until at least five seconds have passed since Mihon's first successful archive read **and** at least one second has passed since its latest startup read. Android's storage interface reports file reads. The first page is decoded and displayed inside Mihon, which can take longer on a slow device. With transfers enabled and a validated, unmetered connection, RSAF then uses idle time to fill missing parts of the archive in its private disk cache. Foreground reads keep priority between chunks. [Measured first-page and background request times](VALIDATION.md#mihon-chapter-startup)

If a background read is interrupted while Mihon still has the chapter open, RSAF retries from the last confirmed offset. Completed ranges stay in its private cache, and foreground page reads keep priority. After consecutive failures, the three retries wait 1, 2 and 4 seconds. If the third retry fails, prefetch pauses for that chapter. A successful foreground read of the chapter at least 30 seconds later can start another round. Loss of access, an active writer or insufficient cache or device space stops prefetch for that open chapter. Reopen it after resolving the cause.

RSAF stops scheduling work when Mihon closes its last handle to the archive. Mihon can also open an archive briefly to inspect chapter metadata. Large chapters need room within the cache budget and free-space reserve. As with other clean cache data, the archive remains eligible for eviction.

## Keep EhViewer download covers on the device

From r26, under **EhViewer offline covers**, tap **Choose download folder** and select the Drive folder containing your gallery folders, one level above the individual books. RSAF scans the immediate, non-hidden folders and saves each existing `.thumb` file up to 5 MiB. The saved count shows how many covers are ready. Imported archives and galleries whose cover exists only on a website have no `.thumb` for this scan. Android schedules a daily check on an unmetered network. New galleries with a `.thumb` are eligible on the next scan. Tap **Refresh covers now** to request an earlier scan. Changes made directly on Drive become visible after Drive polling or the folder listing expires.

Stock EhViewer can reopen these saved covers locally through its existing folder grant, including after RSAF restarts or its directory cache expires. RSAF also remembers the selected folder's metadata for the download-location check that EhViewer performs at startup. A changed cover can keep its previous image until a refresh succeeds. These copies occupy RSAF's private internal storage and survive **Clear safe cache**. **Remove saved covers** stops refreshes and frees the copies on the phone.

RSAF stores its ordinary page and file caches in internal app storage as well. These files stay outside Android's photo and video library. RSAF also blocks the internal-cache shortcut from older versions, including previously granted access to that shortcut. The offline cover shortcut is restricted to EhViewer and RSAF. A different app that you explicitly grant access to a Drive folder can still open the original files through that grant.

## Reading the dashboard

When an Android app saves a file to a managed Drive folder, RSAF writes the bytes to its private disk cache. Closing the file makes it eligible for upload after the configured delay. A chapter may be readable in the app while RSAF still has pending uploads.

- **Cached** is the engine's accounted cache usage. **Free** is available capacity on the app's filesystem. The configured budget does not preallocate disk.
- **Pending** counts files whose local writes still need a verified upload or recovery. A file can remain pending during its upload. **Uploading** counts transfers currently in flight. **Completed** counts verified Drive commits across the app and survives an app restart. **Failed** counts current entries with an issue. Recent error categories can remain visible after an issue clears.
- **Pause transfers** suspends background admission. A transfer already dispatched can finish. **Retry failed uploads** reschedules eligible entries after connectivity, authorization or quota has recovered.
- **Clear safe cache** evicts eligible clean content. It leaves open data, dirty writes and uncertain recovery files protected. To export a recoverable file, close open files, pause transfers, wait for active uploads to finish, and choose a destination outside the provider. A partial export copies the local file at its logical length. Missing sparse ranges read as zeroes, and the exported file carries no map of which ranges are valid.

The recovery screen lets you inspect one interrupted local write, export its available bytes, or discard that entry after confirming its identity. [Resolve an interrupted local write](TROUBLESHOOTING.md#resolve-an-interrupted-local-write)

The diagnostic export records foreground bytes delivered by managed Drive VFS handles and how many were already cached. Both counters reset when the provider process restarts. Android UID network totals, where available, accumulate since boot. [Benchmark instructions](../benchmarks/README.md) · [Recovery guide](TROUBLESHOOTING.md)
