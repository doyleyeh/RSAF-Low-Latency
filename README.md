<!-- SPDX-License-Identifier: MIT -->
# RSAF Low-Latency Edition

[繁體中文](README.zh-TW.md)

RSAF puts rclone storage connections in Android’s system file picker. An app can open a document, save an export or use a folder through the Storage Access Framework (SAF). Look for **Open**, **Save as**, **Export** or **Choose folder** showing the Android picker’s storage locations. A feature that requires a filesystem path such as `/storage/emulated/0` needs local storage.

Upstream RSAF already provides the picker integration and rclone backends. This fork adds Google Drive sign-in on the phone and, for direct Drive connections, configurable read-cache profiles that reuse downloaded byte ranges, optional prefetch of numbered images, and a choice between ordinary uploads and managed writes with verification and recovery. It uses rclone v1.76.0, supports Android 9 and newer, and installs alongside upstream. [Upstream RSAF v4.18](https://github.com/chenxiaolong/RSAF/tree/v4.18)

[App homepage](https://doyleyeh.github.io/projects/rsaf-low-latency/) · [Privacy policy](https://doyleyeh.github.io/projects/rsaf-low-latency/privacy/) · [Terms of service](https://doyleyeh.github.io/projects/rsaf-low-latency/terms/)

## Which features fit your app?

| What the app does | What RSAF can do |
|---|---|
| Edits documents or exports backups | A new export can use either upload mode. If the app repeatedly saves the same document, stock uploads can overwrite an intervening edit. Managed uploads check the existing file and preserve the new bytes if a replacement cannot be verified. |
| Browses or organizes files | A SAF file manager can list folders and request create, rename, copy, move or delete operations where the backend supports them. Deleting a cloud file here can delete it in Drive. |
| Reads a sequence of separate images | After listing a folder, reading two adjacent images can warm more images in the same direction. Opening numbered files directly requires three consecutive forward reads. |
| Opens a ZIP or CBZ archive | The app sees one file and can seek within it. Full read caching can reuse previously fetched byte ranges. The app controls when to open the next archive. |

Image prefetch accepts JPEG, PNG, WebP, GIF, AVIF, HEIC and HEIF files up to 15 MiB each. It waits for a stable, validated, unmetered network and enabled transfers. A cache can contain only part of a file. Keep a local copy of anything you need to open fully offline. [Read caching and prefetch](docs/PROFILES.md)

## Reading with Mihon and EhViewer

The r30 release includes signed APKs and the matching source revision. For an ARM64 phone, choose the file ending in `arm64-v8a-release.apk`. [Download the APK](https://github.com/doyleyeh/RSAF-Low-Latency/releases/tag/v4.18-ll.r30)

- **Mihon CBZ chapters (r28+).** Keep Mihon pointed at its Drive folder. In RSAF, enable **Performance and cache → Prefetch whole chapters in Mihon** and tap **Apply profile**. Standard Drive uploads also require **Prefetch images with stock uploads** and full VFS caching. RSAF fills missing bytes of the open chapter in private storage. In r29 it waits at least five seconds after the first successful read and one second after the latest startup read. The timers overlap. Mihon decodes and displays the page. [Reader setup](docs/USER_GUIDE.md#read-a-mihon-chapter-from-google-drive)
- **EhViewer downloads.** On r26 and later, select the parent gallery folder under **EhViewer offline covers** to save the existing `.thumb` files privately. The saved covers survive **Clear safe cache**. On r27 and later you can enter any nonnegative whole number for the numbered-image window, such as 17. Zero disables image prefetch. Mihon's chapter option works independently. [Cover and image settings](docs/PROFILES.md)

r30 keeps the r29 startup delay. The five seconds after the first successful read and the one second after the latest startup read overlap. If a background read is interrupted while Mihon still has the chapter open, RSAF retries from the last confirmed offset. Completed ranges stay in its private cache, and foreground page reads keep priority. [Recovery test](docs/VALIDATION.md#mihon-prefetch-recovery)

<a id="connect-a-library"></a>

## Connect storage and try a file

Install the signed ARM64 APK for a recent phone, or the universal APK for another supported architecture. An in-place update requires the same package and signing certificate. [r30 downloads](https://github.com/doyleyeh/RSAF-Low-Latency/releases/tag/v4.18-ll.r30)

1. **Connect Drive.** Tap **Remotes → Connect Google Drive**, name the connection, choose your account and approve access. An optional folder ID limits what RSAF exposes. Phone sign-in requires a registered APK package and signing certificate. You can also import an authorized desktop rclone configuration. [Drive setup](docs/SETUP.md)
2. **Open a file.** In your app, choose **Open**. Select the RSAF connection from the Android picker’s side menu, then a file your app supports. If you see only a photo gallery, look for **Browse** or **Files**. To browse from RSAF itself, tap the connection name and **Open remote**.
3. **Save and verify.** Choose **Save as** or **Export**, select the connection and save a small test file under a new name. An app that imports a private copy may require an explicit export for later edits. Open the saved file independently in Drive on the web or another device and check its contents. The save dialog can close before the upload finishes.
4. **Grant a folder.** Choose **Select folder** or **Backup location**, open a dedicated subfolder and tap **Use this folder → Allow**. Each app needs its own grant and can retain it by requesting persistent permission. [RSAF user guide](docs/USER_GUIDE.md) · [Android document access](https://developer.android.com/training/data-storage/shared/documents-files)

## End-to-end privacy (`rclone crypt`) and thumbnails

> [!NOTE]
> The Drive-backed `crypt` **Read cache and prefetch (stock writes)** switch, configurable persistent thumbnail cache (default 256 MiB, adjustable 64–2048 MiB), and **Media thumbnails** pre-warming are newer than the **r30** release and require building from the current source (or installing a newer build).

To prevent Google or anyone inspecting Google Drive from viewing file contents, filenames, or folder names, wrap a Google Drive remote with `rclone crypt`.

- **Synchronous writes only:** `crypt` remotes always use stock synchronous uploads—Drive managed async writeback is never enabled on `crypt` connections.
- **Full Drive read acceleration:** Enabling **Read cache and prefetch (stock writes)** on a Drive-backed `crypt` remote still gives you Drive VFS read caching, directory cache + `ChangeNotify`, unified 2-read bidirectional image prefetch (up to 15 MiB, including `heic`/`heif`), Mihon CBZ chapter prefetch, the persistent private thumbnail cache (default 256 MiB, adjustable 64–2048 MiB), **EhViewer offline covers**, and opt-in VFS-bypassing **Media thumbnails** pre-warming.
- **Recommended file manager:** Use **Material Files** for full standard `openDocumentThumbnail` support so cached image and video thumbnails display immediately.

Follow the step-by-step guide—covering Google Cloud Drive API OAuth setup, the isolated two-layer `crypt` layout, App lock, and key backup—in [Setup: End-to-end privacy with `rclone crypt`](docs/SETUP.md#end-to-end-privacy-with-rclone-crypt-on-google-drive).

## Companion tool: Move Tasker

- **[Move Tasker](https://github.com/doyleyeh/move_tasker):** Companion Android automation app for moving or copying large batches of on-device files and folders into Google Drive—including encrypted `crypt` remotes mounted via RSAF SAF—for automated encrypted backups.
- **Migrating large existing cloud folders:** Use desktop `rclone copy` + `rclone cryptcheck` with a personal Drive API Desktop OAuth client to avoid using phone battery and bandwidth. [Backup and migration guide](docs/SETUP.md#automated-backups-and-migrating-existing-cloud-folders)

## Choose how Drive writes and prefetch work

Open **Remotes → your connection name → Behavior**. **Use Drive performance profile** selects the upload mode for every app on that connection. Turning it off reveals **Prefetch images with stock uploads**. Each change saves immediately. These switches require a direct `drive` connection with **Allow external app access** enabled.

| Setup | Use Drive performance profile (connection) | Prefetch images with stock uploads (connection) | Enable speculative image prefetch (global) |
|---|---|---|---|
| ① Stock uploads only | Off | Off | Either setting |
| ② Stock uploads with image prefetch | Off | On | On, positive window |
| ③ Managed uploads with image prefetch | On | Hidden | On, positive window |
| ④ Managed uploads without image prefetch (fresh install default) | On | Hidden | Off, or window 0 |

For **①**, turn off both connection switches, starting with **Use Drive performance profile**. For the global column, open **Configuration → Performance and cache**, choose a preset, set **Enable speculative image prefetch** and **Image prefetch window (0 disables)**, then tap **Apply profile**. This affects every eligible connection. The window accepts any nonnegative whole number. [Presets and cache budgets](docs/PROFILES.md)

Before changing upload mode, close files, finish transfers and resolve protected work **across RSAF**. For different modes in two apps, create two named direct Drive connections and select one in each app.

Stock uploads can overwrite the same Drive file ID. A rename after saving can wait for the upload. Managed uploads seal eligible completed writes in private storage and verify the Drive commit. Another app on the phone can sometimes open the final name before Drive receives it.

## Managed uploads, backups and recovery

Under **Configuration → Performance and cache**, two optional actions apply to managed Drive connections.

- **Add reader folder for replacement backups** selects a subfolder where an app replaces files. Choose each folder separately, below the root and outside `.rsaf-recovery`. If Drive supports a guarded move, RSAF can keep the old file in `.rsaf-recovery` at the connection root and publish the new one under a new ID. Links and file-specific shares follow the old file. People with access to the recovery folder may see it.
- **Test safe file replacement** checks whether Drive rejects a stale update to the same ID. Resume transfers and choose a disposable subfolder. New files can upload without the test. Moving old files to recovery has a separate check.

If a file changed on Drive or several objects share its name, a managed write may remain pending or leave a verified conflict copy. Compare the versions before choosing which to keep. **Recover local writes** exports the available bytes of an interrupted write. **Clear safe cache** reclaims eligible clean data on the phone. Cloud backups continue to use Drive space until removed. Check the final file before removing its corresponding backup. [Recovery guide](docs/TROUBLESHOOTING.md)

## r24 limitations and validation

- **Backup folders after switching modes.** Starting RSAF with stock uploads, then switching back to managed uploads, can leave saved backup folders inactive. In **Performance and cache**, check for **Disable replacement backups for …** next to the intended path. If missing, select it again with **Add reader folder for replacement backups**.
- **Custom cache mode.** With `vfs_cache_mode=off`, `minimal` or `writes`, the managed switch can appear enabled while the connection fails to open. In **Behavior → Custom VFS options**, remove the override or set it to `full`, then **Save and reload**. This also enables the stock-upload prefetch option when managed uploads are off.
- **Device checks.** On an Android 15 emulator with a controlled Drive service, an independent SAF client opened a prefetched fourth image without another media request, and an ordinary overwrite kept its Drive ID. Galaxy S23 Ultra checks covered r24 installation, the configured upload and prefetch mode, folder grants and queue state. Real-Drive speed, a full r24 managed run on that phone and delivery of a real pending upload after reboot still need separate measurements. [Validation scope and limitations](docs/LIMITATIONS.md)

### Optional examples from reader testing

- **Mihon 0.21.3** uses **More → Settings → Data and storage → Storage location** to select a folder. A CBZ under `Mihon/local/Series name/` can be opened in **Browse → Sources → Local source**. [Mihon version used](https://github.com/mihonapp/mihon/releases/tag/v0.21.3)
- **EhViewer 2.0.2.9** opens the system picker from **Settings → Download → Download location → Document**. For an existing gallery, use **Restore download items** after granting its parent folder. [EhViewer version used](https://github.com/xiaojieonly/Ehviewer_CN_SXJ/releases/tag/2.0.2.9) · [Step-by-step reader examples](docs/USER_GUIDE.md#optional-examples-for-mihon-and-ehviewer)

## Reader documentation

[User guide](docs/USER_GUIDE.md) · [Profiles](docs/PROFILES.md) · [Troubleshooting](docs/TROUBLESHOOTING.md) · [Signed-build results](docs/VALIDATION.md) · [Changelog](CHANGELOG.md)

[Architecture](docs/ARCHITECTURE.md) · [Build and verification](docs/BUILD.md) · [Benchmark methods](benchmarks/README.md) · [Upstream maintenance](docs/UPSTREAM_CHANGES.md)

## Build from source

Use a full Git clone with submodules. The build uses Git metadata and the pinned Go source tree. Install JDK 21, a Go bootstrap toolchain (Go 1.26.11 is supported), Android SDK platform 37.2, Build Tools 37.0.0 and NDK 30.0.16248370. Set `JAVA_HOME`, `ANDROID_HOME` and `GOROOT_BOOTSTRAP` for your environment. In a shell on Linux or macOS, run the following commands.

```sh
git -c core.autocrlf=false clone --recurse-submodules https://github.com/doyleyeh/RSAF-Low-Latency.git
cd RSAF-Low-Latency
export PATH="$PWD/external/go/bin:$PATH"
./gradlew :app:assembleDebug
```

On Windows, use `gradlew.bat` and prepend the checkout's `external\go\bin` to `PATH`. APKs are written under `app/build/outputs/apk/`. To connect a build you signed yourself, follow the [Android client registration instructions](docs/SETUP.md#phone-only-authorization).

## Support

For a bug report, include the RSAF revision, Android version and steps to reproduce with a disposable file. Keep account details, private file names and exported rclone configurations out of the report. [Project issues](https://github.com/doyleyeh/RSAF-Low-Latency/issues)

## Credits and licenses

Andrew Gunnerson created RSAF and dedicated it to his cat [Meow-Meow](https://github.com/chenxiaolong/RSAF/tree/v4.18#dedication). The Android application and its changes use [GPL-3.0-only](LICENSE). [rclone uses the MIT license](https://rclone.org/licence/). Independently authored guides and standalone tools marked `SPDX-License-Identifier: MIT` use the [MIT license](LICENSES/MIT.txt). Dependencies retain their respective licenses and notices.
