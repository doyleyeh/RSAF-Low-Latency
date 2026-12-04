<!-- SPDX-License-Identifier: MIT -->
# Reader validation on signed Low-Latency builds

[繁體中文](VALIDATION.zh-TW.md)

These measurements cover signed reader builds r26–r30. The tests used synthetic media. The timings for Mihon are from an Android 15 emulator with a controlled Drive endpoint. The physical phone was used to verify the signed upgrade and settings persistence.

<a id="mihon-prefetch-recovery"></a>

## r30 chapter prefetch recovery

In the original partial r29 trial, foreground and background requests together received 54,981,755 distinct bytes. The final background request ended at byte 35,123,199. The client did not record an error code, so that trial alone cannot identify what stopped the worker.

A separate native test refreshed the same Drive object from a second reader during a range request. r30 discarded the in-flight response and retried the missing range after checking the Drive ID, fingerprint and cache state. Introducing a different object ID or a concurrent writer also discarded the response. The test passed 20 consecutive runs.

Stock Mihon 0.21.3 opened the same ten-page synthetic CBZ on Android 15 with an empty clean cache and a validated unmetered connection. Only the RSAF test APK redirected Drive to the fixture. In the fault trials, the server closed the eighth 256 KiB background response after 128 KiB. All subsequent requests were allowed. Both interruptions started at byte 3,928,064.

| Trial | Tap to first confirmed page | First page to first background GET | Outcome |
|---|---:|---:|---|
| r29, one interrupted response | 3.57 s | 2.78 s | No retry of the range during nearly 39 s of observation on page 1 |
| r30, one interrupted response | 3.75 s | 2.80 s | Same range requested again 1.19 s later and all 256 KiB returned |
| r30, healthy control | 1.97 s | 3.89 s | Served ranges covered the archive |

The r30 fault trial recorded an I/O failure (`errno=5`). After warming the chapter, the fixture denied media for the CBZ and continued serving metadata. Both apps restarted. Stock Mihon displayed the previously unread sixth page in 2.66 s with zero new media GETs. A separate SAF client then read the entire archive. All 77,014,139 bytes matched the fixture SHA-256 with zero media GETs. Counting only fully transmitted HTTP responses underestimates retained bytes because ordinary foreground reads can finish before the end of a response. Each timing is one observation on this fixture.

All 78 Android 15 instrumentation tests passed. The signed ARM64 APK upgraded a Galaxy S23 Ultra from r29 to r30 in place, with version code 1005650. [Request timings, fixture and full-file digest](measurements/api35-r30-mihon-prefetch-recovery.json)

### Mihon chapter startup

In the r28 run below, the first 256 KiB background request began 2.02 seconds after opening the chapter. Five such requests had started when the first screenshot confirmed page 1 at 4.17 seconds. The matched run with prefetch disabled had no 256 KiB requests. This shows that r28 could compete with startup reads. The measurements include time spent decoding the image and observing the frame.

Two r29 (`260fc66`) trials used stock Mihon 0.21.3, Android 15 and the same 77,014,139-byte chapter on a local Drive fixture. A screenshot had finished capturing the visible page at 1.58 and 1.83 seconds after the tap. The first background range request began at 5.52 and 5.71 seconds, respectively. Only the second trial reached verified full archive coverage. The first recorded 54,981,755 bytes before traffic stopped, for an undetermined reason.

The second trial completed the archive in 20.02 seconds. After both apps restarted with media requests blocked, Mihon displayed the unread sixth page with zero additional media requests. In the matched r29 run with prefetch disabled, the first page appeared at 2.06 seconds and jumping to page 6 required five additional media requests. [First-page frame and Drive request measurements](measurements/api35-r29-mihon-first-page.json)

All 74 Android instrumentation tests passed. The signed ARM64 APK upgraded a Galaxy S23 Ultra from r27 to r29 in place. The chapter prefetch option remained enabled after reopening settings on the phone.

### Mihon whole-chapter prefetch

Stock Mihon 0.21.3 opened a 77,014,139-byte synthetic CBZ through Android's storage picker on Android 15. The test used the r28 x86_64 release (`6883726`) with only its Drive endpoint redirected to a local fixture. With chapter prefetch enabled and an empty cache, the first page appeared after 4.17 seconds and 5,178,491 unique bytes served. While the reader stayed on that page, the server observed full archive coverage 40.91 seconds after opening. These timings are specific to the test fixture.

A matched cold-cache run with prefetch disabled used an identical archive on the same final build. The first page appeared after 1.88 seconds and 4,785,275 bytes. After 25.8 seconds without further archive traffic, total coverage was 31,917,179 of 77,014,139 bytes. Each setting was measured once.

For the warmed archive, the test stopped both apps, made the server reject media requests for the CBZ and reopened the chapter. Mihon displayed the previously unread sixth page in 4.32 seconds. Its fixture color matched 5,942 screen samples and the server received zero requests for archive bytes. Metadata remained available. With prefetch disabled and the server available, the same page took 11.01 seconds and five additional media requests. [Stock Mihon request and rendering measurements](measurements/api35-r28-mihon-cbz-prefetch.json)

All 71 Android instrumentation tests passed. Native tests with a 64 MiB foreground read-ahead verified the exact background request bounds, admission alongside a second open archive, correct cache contents after overlapping foreground reads, and rejection of an in-flight response when a writer changed the archive.

### Custom reader prefetch windows

An Android 15 emulator upgraded from r26 to r27 (`0534c83`) with its existing 3-page window. On a 50-page synthetic Drive gallery, the settings screen saved windows of 17, 40 and 999999999999999999999999 pages. Each value survived restarting RSAF. After an independent SAF client read pages 1–3, the mock recorded background image reads through page 20, 43 and 50 respectively. Opening the last warmed page in each trial returned the expected SHA-256 without another Drive media request. All 65 Android instrumentation tests passed.

### Private EhViewer download covers

On Android 15, the RSAF folder picker selected a synthetic Drive library with two gallery folders. The first background pass downloaded the two `.thumb` files. Clearing the ordinary VFS cache kept both saved covers. After restarting the apps, stock EhViewer 2.0.2.9 rendered the four-color test image in its downloads list while the Drive fixture rejected image reads. The pixel check used a gallery that EhViewer had never opened.

On the final build, a refresh picked up a replacement four-color cover that EhViewer had never seen. With the ordinary cache cleared, both apps stopped and every Drive request denied from cold launch, EhViewer opened the downloads list and displayed the replacement. Each of its four colors occupied more than 5,500 pixels in the screenshot. The mock recorded zero cover image requests. It did receive unrelated background metadata requests.

A second app with Android image permission saw only the public control photo in MediaStore, including after another client had read and cached three ordinary manga pages. It could neither browse RSAF's private files nor open the cover without a folder grant. A client explicitly granted the synthetic Drive tree opened the changed, 675-byte source image while RSAF's saved version was 731 bytes. Removing the saved covers left the changed Drive file intact. These checks used isolated emulator data.

The full Android instrumentation run for `80777ea` passed all 62 tests. The cover tests include restart, source mutations, old debug-cache grants, app lock, database errors, partial scans and resuming after low storage. The signed ARM64 APK has version code 1005618 and the same signing certificate as r25.
