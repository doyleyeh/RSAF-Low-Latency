<!-- SPDX-License-Identifier: MIT -->
# Performance and cache settings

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
| Candidate image prefetch window | 3 | 5 | 0 | 0–5 |

A MiB is 1,048,576 bytes. The reserve is free space on the app’s filesystem. The app-wide sweep counts active and inactive rclone VFS caches, including opted-out remotes and other backends. It evicts the oldest eligible clean entries to meet the budget or reserve. Open descriptors, pending uploads and uncertain recovery data can keep usage above the target. A new allocation can fail when space runs low. Change polling must fit within the directory lifetime. Set polling to zero to rely on expiry and local invalidation.

**Enable speculative image prefetch** starts off. With it enabled, the provider waits for a client to read three consecutive numbered pages from a directory listing returned to that client. A page counts when the first foreground read that delivers bytes on its read-only descriptor starts at offset zero. It considers files up to 5 MiB, uses one background worker, and stops a superseded sequence between reads. A metered or unvalidated connection suppresses speculation. Ordinary reads and byte read-ahead within an opened file also work with speculation disabled. The relative benefits of the presets depend on the device, Drive latency and the reader's own cache.

For an EhViewer gallery stored as individual images, you can keep stock uploads and warm upcoming images on the same connection. In the remote's settings, turn off **Use Drive performance profile** and turn on **Prefetch images with stock uploads**. Then turn on **Enable speculative image prefetch** under **Performance and cache**, choose a positive image prefetch window, and apply the profile. The connection needs full VFS caching for this option. Close open files and settle pending writes before changing modes. A reader opening a CBZ exposes one archive to RSAF, so turning pages inside it does not trigger the numbered-image predictor.

## Reading the dashboard

When an Android app saves a file to a managed Drive folder, RSAF writes the bytes to its private disk cache. Closing the file makes it eligible for upload after the configured delay. A chapter may be readable in the app while RSAF still has pending uploads.

- **Cached** is the engine's accounted cache usage. **Free** is available capacity on the app's filesystem. The configured budget does not preallocate disk.
- **Pending** counts files whose local writes still need a verified upload or recovery. A file can remain pending during its upload. **Uploading** counts transfers currently in flight. **Completed** counts verified Drive commits across the app and survives an app restart. **Failed** counts current entries with an issue. Recent error categories can remain visible after an issue clears.
- **Pause transfers** suspends background admission. A transfer already dispatched can finish. **Retry failed uploads** reschedules eligible entries after connectivity, authorization or quota has recovered.
- **Clear safe cache** evicts eligible clean content. It leaves open data, dirty writes and uncertain recovery files protected. To export a recoverable file, close open files, pause transfers, wait for active uploads to finish, and choose a destination outside the provider. A partial export copies the local file at its logical length. Missing sparse ranges read as zeroes, and the exported file carries no map of which ranges are valid.

The recovery screen lets you inspect one interrupted local write, export its available bytes, or discard that entry after confirming its identity. [Resolve an interrupted local write](TROUBLESHOOTING.md#resolve-an-interrupted-local-write)

The diagnostic export records foreground bytes delivered by managed Drive VFS handles and how many were already cached. Both counters reset when the provider process restarts. Android UID network totals, where available, accumulate since boot. [Benchmark instructions](../benchmarks/README.md) · [Recovery guide](TROUBLESHOOTING.md)
