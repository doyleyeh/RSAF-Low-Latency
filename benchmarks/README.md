<!-- SPDX-License-Identifier: MIT -->
# Reproduce storage benchmarks

[繁體中文](README.zh-TW.md)

The host generator uses Python's standard library to create deterministic lossless RGB PNGs, a ZIP containing those images, and a SHA-256 manifest. Use Python 3.11 or newer and a fresh destination for each corpus.

```sh
python benchmarks/fixtures.py benchmarks/generated/100 --count 100
python benchmarks/fixtures.py benchmarks/generated/500 --count 500
python benchmarks/fixtures.py benchmarks/generated/1000 --count 1000
./gradlew -p benchmarks/client assembleDebug
adb -s <serial> install -r <probe-debug.apk>
```

Provision each full corpus in a dedicated folder through your authorized Drive remote. Verify the uploaded corpus independently, outside measurement windows. For a phone-only Drive remote, install the debug probe, select the destination test folder with the probe's picker and run `python benchmarks/seed.py benchmarks/generated/100 --serial <serial>`. It verifies the source, stages it briefly in the probe's private storage, writes a new uniquely named subfolder through SAF, and remembers that subfolder for subsequent runs. This step acknowledges local writes. Wait for the upload queue to drain and verify the folder independently in Drive before timing a cold run. For a local control, push the generated folder under Android Downloads. Open **RSAF benchmark** and select the exact fixture folder through the desired provider. Re-select it through the other RSAF authority when changing builds. Confirm the authority in the output.

```sh
python benchmarks/run.py --serial <serial> --label "baseline Wi-Fi 100" --output results/baseline-100-1.json
python benchmarks/run.py --serial <serial> --label "Balanced Wi-Fi 100" --output results/balanced-100-1.json
```

The probe times five directory listings. Each file read is timed from open through first byte and through full content verification. It records monotonic nanoseconds, checks every SHA-256, memory-maps and decodes the first and last images, and seeks to the archive end record. Results contain medians and nearest-rank P95 in milliseconds. Timing includes client-side hashing. Stock EhViewer page turns are measured separately.

Add `--provider-package dev.yeh.rsaf.lowlatency` to collect sampled peak PSS; a debuggable provider can additionally expose cache allocation through run-as. For write-back timing, grant the probe write access to the dedicated corpus folder and run `python benchmarks/upload.py --serial <serial> --remote GalleryDrive:bench100 --output results/upload.json`. It writes a unique 1 MiB object, fsyncs and reads it back immediately. The PC then polls Drive independently for matching size and MD5. The end-to-end time includes instrumentation startup and polling delay. The synthetic object stays in the selected folder for inspection.

## Check an EhViewer download without turning off the network

Connect the phone with USB debugging. After downloading a gallery, run the read-only check below on your computer with Python 3.11+ and Android SDK Platform Tools. It locates stock EhViewer's persisted read/write RSAF tree grant, reads the gallery's `.ehviewer` header and checks for one numbered image filename with a positive reported size per expected page. It requires the phone to permit an ADB shell query of the provider. The output contains counts and omits gallery names, tokens and images. A successful check establishes the page sequence in RSAF's current listing, which can include pending uploads. Verifying the actual Drive copy requires an independent read of that album's remote files.

```sh
python benchmarks/check_download.py --all-recent --within-minutes 30
```

The time window uses the modification times of immediate child folders. If the grant points directly at an album, the script checks that album. Use `--latest` for the most recently modified candidate without typing its name. An unrelated folder update can make that selection ambiguous or select a folder with no readable header. Use `--album "exact folder name"` to check a specific gallery. That argument can remain in your shell history. Use `--adb` to specify the path to adb or `--serial` to select a device. The check supports the stock VERSION2 header and Android user 0. Exit status 0 means the checked sequences are complete, 1 indicates a page mismatch and 2 means the check could not establish a result.

## Paired trials

For Mihon CBZ prefetch, measure the first **visible page** and the first **background archive request** separately. The separate signed r29 build was tested with stock Mihon on a simulated Drive. That test recorded when a screenshot showed the known page image, then compared that time with the fixture's first 256 KiB background range request. It also recorded unique archive bytes served while the reader stayed on page 1. To check reuse, the test blocked media downloads for the chapter, restarted both apps and jumped to a previously unread page while metadata remained available. The results include the trial that fetched only part of the archive. [r29 measurements](../docs/measurements/api35-r29-mihon-first-page.json) · [Test conditions and findings](../docs/VALIDATION.md#mihon-chapter-startup)

1. Record build SHA, device, Android version, free disk, network and EhViewer's cache/preload settings. Confirm the upload queue has drained before safe eviction. Call the first pass cold only when the provider cache was observed empty for those files. Repeat with cache intact for warm latency.
2. Alternate baseline/fork order on the same device over at least three trials. Record fast Wi-Fi, high-latency, metered mobile, interruption and offline conditions separately. Identify emulator network shaping and competing host workloads in the results.
3. For requests, use isolated time windows on the same personal Google Cloud project, grouped by Drive method and response status. Establish a known nonzero control, wait for delayed metrics, and separate fixture seeding and verification traffic. Run `python benchmarks/drive_requests.py --project <project-id> --start <UTC-minute> --end <UTC-minute> --output results/api.json` using an authenticated Google Cloud CLI with Monitoring read access. Missing series are unmeasured. [Google API metrics](https://developers.google.com/workspace/guides/monitor-metrics)
4. Sample provider PSS with `adb shell dumpsys meminfo <package>`. Record allocated disk bytes and free space before, during and after. On the fork, export diagnostics immediately before and after a trial and subtract `uid_received_bytes_since_boot` and `uid_sent_bytes_since_boot`. They count all traffic for the app UID. Keep both snapshots on the same device boot and record any other active remote. For managed Drive files, divide the change in `foregroundCachedBytes` by the change in `foregroundReadBytes` to measure the share of foreground bytes already present in the VFS cache. Both exports need the same `process_start_elapsed_ms` and a positive read denominator. Speculative opens are excluded.
5. Time each upload from the beginning of the write until independent remote verification. Test EhViewer's regular Download and its synthetic album import separately. In a disposable test destination, interrupt an upload, restart both apps, reboot, compare hashes, test safe clearing and repeat after network restoration.

Compare the second (warm) passes with `python benchmarks/compare.py --baseline baseline1.json baseline2.json baseline3.json --fork fork1.json fork2.json fork3.json`. Pair trials in matching order and give each network condition its own comparison. The output includes each latency, the median of paired improvements, and whether both reports include a matching manifest digest.

The sequential improvement is `1 - fork_p95 / baseline_p95`. The metadata improvement uses the same expression with repeated listing/lookup counts. Report unavailable measurements explicitly. Pair identical backends and settings. Two passes on Android's local provider validate the harness and do not establish a Drive optimization result.
