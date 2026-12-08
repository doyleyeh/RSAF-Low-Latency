<!-- SPDX-License-Identifier: MIT -->
# Performance and cache settings

[繁體中文](PROFILES.zh-TW.md)

The table lists the current preset defaults and allowed values.

On the RSAF home screen, open **Configuration → Performance and cache**, choose a preset, edit any values, and tap **Apply profile**. The **Use Drive performance profile** switch applies the preset’s file I/O settings to a direct Drive remote. A direct Drive remote using stock uploads can opt into reader prefetch with **Prefetch images with stock uploads**. An encrypted (`crypt`) remote backed by Google Drive cannot use Drive managed async writeback—writes always use stock synchronous uploads—but can opt into **Read cache and prefetch (stock writes)** to apply the read cache, directory cache, and reader prefetch settings with full VFS caching ([`rclone crypt` setup guide](SETUP.md#end-to-end-privacy-with-rclone-crypt-on-google-drive)). Both stock-write switches allow gallery image prefetch and Mihon CBZ chapters on the connection; each feature has its own control under **Performance and cache**. Other opted-out remotes, aliases, non-Drive crypt wrappers and other backends use their own VFS I/O settings. [Implementation](../app/src/main/java/com/chiller3/rsaf/rclone/PerformanceOptions.kt)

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
| Candidate image prefetch window, pages | 3 | 5 | 0 | Any nonnegative whole number |

The image prefetch window accepts any nonnegative whole number. With speculative image prefetch enabled, a window of 17 lets RSAF read up to the next 17 subsequent images in the active reading direction. Zero disables this predictor. RSAF resolves one candidate at a time and stops at the end of the folder listing (or numbered sequence when opening directly without a listing).

A MiB is 1,048,576 bytes. The reserve is free space on the app’s filesystem. The app-wide sweep counts active and inactive rclone VFS caches, including opted-out remotes and other backends. It evicts the oldest eligible clean entries to meet the budget or reserve. Open descriptors, pending uploads and uncertain recovery data can keep usage above the target. A new allocation can fail when space runs low. Change polling must fit within the directory lifetime. Set polling to zero to rely on expiry and local invalidation.

**Enable speculative image prefetch** starts off. With it enabled, when an app lists a folder first (such as EhViewer, MiXplorer, or Material Files), reading two consecutive adjacent images in either direction—forward or backward—starts prefetching upcoming images in that sorted listing order, crossing numbering gaps and supporting camera or burst photo filenames (`jpg`, `jpeg`, `png`, `webp`, `gif`, `avif`, `heic`, and `heif`). When a reader opens pages directly by filename without listing the folder first, RSAF falls back to requiring three consecutive forward numbered images (including `heic` and `heif`) and stops at a missing or oversized file. A page counts on its first successful read from offset zero on a read-only descriptor. Before opening a candidate, RSAF checks the reader's access. Images up to 15 MiB qualify. One background worker yields to foreground reads and carries forward pages that are still ahead as the reader advances. A metered or unvalidated connection suppresses speculation.

For an EhViewer gallery stored as individual images, you can keep stock uploads and warm upcoming images on the same connection. In the remote's settings, turn off **Use Drive performance profile** and turn on **Prefetch images with stock uploads** (or on an encrypted Drive `crypt` remote, turn on **Read cache and prefetch (stock writes)**; Drive async writeback cannot be used on `crypt` remotes, and writes always stay synchronous). Then turn on **Enable speculative image prefetch** under **Performance and cache**, choose a positive image prefetch window, and apply the profile. The connection needs full VFS caching for this option. Close open files and settle pending writes before changing modes. A reader opening a CBZ exposes one archive to RSAF, so turning pages inside it does not trigger the image predictor.

<a id="numbered-images-in-later-builds"></a>

## Numbered images

On a Drive connection with **Prefetch images with stock uploads** or an encrypted Drive (`crypt`) connection with **Read cache and prefetch (stock writes)**, the selected directory cache lifetime and Drive change polling interval also apply. For ordinary EhViewer downloads, repeated lookups of a gallery’s `.thumb` can reuse the cached folder listing. Low Latency keeps listings for up to 180 seconds by default. When a listing expires, RSAF can fetch updated names and metadata. Cover bytes already in the VFS cache or saved under **EhViewer offline covers** can still be served locally. [Offline cover settings](#keep-ehviewer-download-covers-on-the-device)

## Preload a Mihon CBZ chapter

In **Performance and cache**, enable **Prefetch whole chapters in Mihon** and tap **Apply profile**. On a direct Google Drive connection, enable **Use Drive performance profile** or, for standard uploads, **Prefetch images with stock uploads** with full VFS caching. On an encrypted Drive (`crypt`) connection, enable **Read cache and prefetch (stock writes)** with full VFS caching (Drive async writeback is not used and writes remain synchronous). The chapter option starts off and works even when the image prefetch window is zero.

Open a CBZ in Mihon. From r29, RSAF waits until at least five seconds have passed since Mihon's first successful archive read **and** at least one second has passed since its latest startup read. Android's storage interface reports file reads. The first page is decoded and displayed inside Mihon, which can take longer on a slow device. With transfers enabled and a validated, unmetered connection, RSAF then uses idle time to fill missing parts of the archive in its private disk cache. Foreground reads keep priority between chunks. [Measured first-page and background request times](VALIDATION.md#mihon-chapter-startup)

If a background read is interrupted while Mihon still has the chapter open, RSAF retries from the last confirmed offset. Completed ranges stay in its private cache, and foreground page reads keep priority. After consecutive failures, the three retries wait 1, 2 and 4 seconds. If the third retry fails, prefetch pauses for that chapter. A successful foreground read of the chapter at least 30 seconds later can start another round. Loss of access, an active writer or insufficient cache or device space stops prefetch for that open chapter. Reopen it after resolving the cause.

RSAF stops scheduling work when Mihon closes its last handle to the archive. Mihon can also open an archive briefly to inspect chapter metadata. Large chapters need room within the cache budget and free-space reserve. As with other clean cache data, the archive remains eligible for eviction.

## Keep EhViewer download covers on the device

Under **EhViewer offline covers**, tap **Choose download folder** and select the Google Drive or encrypted Drive (`crypt`) folder containing your gallery folders, one level above the individual books. RSAF scans the immediate, non-hidden folders and saves each existing `.thumb` file up to 5 MiB. The saved count shows how many covers are ready. Imported archives and galleries whose cover exists only on a website have no `.thumb` for this scan. When EhViewer writes and closes `.thumb` through RSAF in one of these folders, RSAF reads back that file and saves it privately. Other galleries are skipped during this operation. Android schedules a daily scan on an unmetered network (when battery is not low) to find existing or externally added covers. Large libraries run in resumable 6-minute batches chained via a short continuation delay so background scans stay within Android JobScheduler limits. Tap **Refresh covers now** to request that scan sooner. Changes made directly on Drive become visible after Drive polling or the folder listing expires.

Stock EhViewer can reopen these saved covers locally through its existing folder grant, including after RSAF restarts or its directory cache expires. RSAF also remembers the selected folder's metadata for the download-location check that EhViewer performs at startup. A changed cover can keep its previous image until a refresh succeeds. These copies occupy RSAF's private internal storage and survive **Clear safe cache**. **Remove saved covers** stops refreshes and frees the copies on the phone.

RSAF stores its ordinary page and file caches in internal app storage as well. These files stay outside Android's photo and video library. RSAF also blocks the internal-cache shortcut from older versions, including previously granted access to that shortcut. The offline cover shortcut is restricted to EhViewer and RSAF. A different app that you explicitly grant access to a Drive folder can still open the original files through that grant.

## Media thumbnail cache and background pre-warming

When a file manager requests SAF thumbnails, RSAF caches generated JPEG thumbnails in private internal storage (configurable from **64 to 2048 MiB**, default **256 MiB**, with LRU eviction, keyed by document identity, size, modification time, and resolution bucket). Lowering the limit trims the oldest cached thumbnails immediately. Re-opening a folder serves cached thumbnails locally without re-downloading media—and small thumbnail requests (256 px and below) automatically reuse a matching pre-warmed 512 px thumbnail when present. **Material Files** is recommended because it uses Android's standard `openDocumentThumbnail` API for both image and video thumbnails. **Clear safe cache** and **Clear thumbnail cache** remove cached thumbnails; retiring or reconfiguring a remote purges its thumbnails automatically.

Under **Media thumbnails**, you can optionally add **one or more** Google Drive or encrypted Drive (`crypt`) folders (with thumbnails enabled) for background pre-warming—for example, selecting only your photo and video folders while excluding an EhViewer gallery folder that already uses offline covers. RSAF incrementally walks non-hidden images and videos across all nested subfolders inside each selected folder, skipping audio files, pending local writes, and images over 25 MiB, and streams bounded byte ranges directly from rclone (up to 16 MiB per video) without touching the shared VFS disk cache. Pre-warming yields to foreground reads, checkpoints pending folders and files across resumable 6-minute batches, and stops cleanly without evicting existing entries if the configured thumbnail cache limit is reached. **Network policy:** adding a folder or tapping **Pre-warm thumbnails now** immediately enqueues a run that **may use metered mobile data**; only the **daily automatic pre-warm** requires an unmetered network (Wi-Fi) and battery not low. Removing a folder stops background pre-warming for that folder while keeping existing cached thumbnails until cleared.

## Reading the dashboard

When an Android app saves a file to a managed Drive folder, RSAF writes the bytes to its private disk cache. Closing the file makes it eligible for upload after the configured delay. A chapter may be readable in the app while RSAF still has pending uploads.

- **Cached** is the engine's accounted cache usage. **Free** is available capacity on the app's filesystem. The configured budget does not preallocate disk.
- **Pending** counts files whose local writes still need a verified upload or recovery. A file can remain pending during its upload. **Uploading** counts transfers currently in flight. **Completed** counts verified Drive commits across the app and survives an app restart. **Failed** counts current entries with an issue. Recent error categories can remain visible after an issue clears.
- **Pause transfers** suspends background admission. A transfer already dispatched can finish. **Retry failed uploads** reschedules eligible entries after connectivity, authorization or quota has recovered.
- **Clear safe cache** evicts eligible clean content. It leaves open data, dirty writes and uncertain recovery files protected. To export a recoverable file, close open files, pause transfers, wait for active uploads to finish, and choose a destination outside the provider. A partial export copies the local file at its logical length. Missing sparse ranges read as zeroes, and the exported file carries no map of which ranges are valid.

The recovery screen lets you inspect one interrupted local write, export its available bytes, or discard that entry after confirming its identity. [Resolve an interrupted local write](TROUBLESHOOTING.md#resolve-an-interrupted-local-write)

The diagnostic export records foreground bytes delivered by managed Drive VFS handles and how many were already cached. Both counters reset when the provider process restarts. Android UID network totals, where available, accumulate since boot. [Benchmark instructions](../benchmarks/README.md) · [Recovery guide](TROUBLESHOOTING.md)
