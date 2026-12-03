<!-- SPDX-License-Identifier: MIT -->
# RSAF Low-Latency Edition

[繁體中文](README.zh-TW.md)

RSAF makes a cloud library available in Android’s system file picker. Mihon can open chapter archives there, and EhViewer can read and save individual gallery pages. On a direct Google Drive connection, r24 lets you choose how files are uploaded and whether RSAF fetches upcoming numbered images before the reader opens them.

This fork of [RSAF v4.18](https://github.com/chenxiaolong/RSAF/tree/v4.18) uses rclone v1.76.0, supports Android 9 and newer, and installs alongside upstream RSAF. The walkthrough covers [Mihon 0.21.3](https://github.com/mihonapp/mihon/releases/tag/v0.21.3) and [stock EhViewer 2.0.2.9](https://github.com/xiaojieonly/Ehviewer_CN_SXJ/releases/tag/2.0.2.9).

[App homepage](https://doyleyeh.github.io/projects/rsaf-low-latency/) · [Privacy policy](https://doyleyeh.github.io/projects/rsaf-low-latency/privacy/) · [Terms of service](https://doyleyeh.github.io/projects/rsaf-low-latency/terms/)

## Connect a library

For a test install, open a successful run for the source revision you want and download the `rsaf-low-latency-…` artifact under **Artifacts**. Unzip it and choose the debug APK for your phone, usually ARM64. GitHub requires sign-in to download workflow artifacts. For an in-place update, use an APK with the same package name and signing certificate as your installed app. [Android builds](https://github.com/doyleyeh/RSAF-Low-Latency/actions/workflows/ci.yml)

1. Install an APK built from this project. In RSAF, tap **Remotes → Connect Google Drive**, give the connection a name, choose your Google account and approve access. You can enter a Drive folder ID to expose just your library. Phone sign-in requires the APK’s package and signing certificate to be registered with Google. You can also import an authorized desktop rclone configuration. [Drive setup](docs/SETUP.md)
2. **Mihon.** Choose **Select a folder** during setup, or **More → Settings → Data and storage → Storage location**. In Android’s picker, select the RSAF connection and its `Mihon` folder, then **Use this folder → Allow**. To try a chapter, put a CBZ in `Mihon/local/Series name/` and open it in **Browse → Sources → Local source**.
3. **EhViewer.** Open the navigation drawer and choose **Settings → Download → Download location → Document**. In Android’s picker, select the connection and its `EhViewer` folder, then **Use this folder → Allow**. For an existing gallery collection, choose **Settings → Download → Restore download items**. [Reader walkthrough](docs/USER_GUIDE.md)

## Choose how Drive writes and prefetch work

On RSAF’s main screen, tap your connection name under **Remotes**, then scroll to **Behavior**. The **Use Drive performance profile** switch selects the upload mode for every app using that connection. Turning it off reveals **Prefetch images with stock uploads**. Each successful change saves immediately. These controls require a direct `drive` connection with **Allow external app access** enabled.

| Setup | Use Drive performance profile (connection) | Prefetch images with stock uploads (connection) | Enable speculative image prefetch (global) |
|---|---|---|---|
| ① Stock uploads only | Off | Off | Either setting |
| ② Stock uploads with image prefetch | Off | On | On, window 1–5 |
| ③ Managed uploads with image prefetch | On | Hidden | On, window 1–5 |
| ④ Managed uploads without image prefetch (fresh install default) | On | Hidden | Off, or window 0 |

For **①**, turn off **Use Drive performance profile**, then turn off **Prefetch images with stock uploads** when it appears. This selects stock-style writes in this fork. To run the original RSAF app itself, install upstream v4.18 separately. For **②–④**, change the global controls under **Configuration → Performance and cache**. Choose a preset, set **Enable speculative image prefetch** and **Image prefetch window (0 disables)**, then tap **Apply profile**. The global setting affects every eligible connection. **Balanced** starts with a 2 GiB cache target and two managed uploads, **Low Latency** with 5 GiB and three, and **Storage Saver** with 512 MiB and one. [Profile settings](docs/PROFILES.md)

Switching a connection’s mode requires open files and protected pending work **across the app** to be settled. Close readers using RSAF, let transfers finish and review remaining recovery items. To give Mihon and EhViewer different upload modes at the same time, configure two separately named direct Drive connections and select the appropriate folder in each reader. Each app needs its own Android folder grant for the connection it uses.

**What the reader sees.** Stock uploads use ordinary rclone writes. An overwrite can update the same Drive file ID and can replace another device’s intervening edit. Android’s `close()` can return before the upload finishes, and a subsequent rename can wait. With managed uploads, RSAF seals eligible completed writes in its private cache and verifies the Drive commit. A completed chapter can be readable from its final name on the same phone while the upload is pending. To check delivery in either mode, open the final file in Drive from another device.

**What gets prefetched.** On a stable, validated, unmetered network with transfers enabled, RSAF can fetch upcoming images after the same app lists a directory and reads the beginning of three consecutive numbered image files. `001.webp`, `002.webp`, `003.webp` can warm `004.webp`. Supported formats are JPEG, PNG, WebP, GIF and AVIF, up to 5 MiB per file. This fits EhViewer galleries. A CBZ opens as one file, so Mihon can benefit from cached byte ranges within the archive. Loading pages from the next chapter is up to the reader. [Read caching and prefetch](docs/PROFILES.md)

## Managed uploads, backups and recovery

Under **Configuration → Performance and cache**, two optional actions apply to managed Drive connections.

- **Add reader folder for replacement backups** selects an actual reader subfolder, such as `Mihon/downloads` or `EhViewer/download`. Select each folder separately. The connection root and the recovery directory are ineligible. Where Drive supports a guarded move, RSAF can keep the previous file in `.rsaf-recovery` at the connection root and publish the replacement under a new ID. Links and file-specific shares follow the old file. People with access to the recovery folder may see its contents.
- **Test safe file replacement** uses a disposable subfolder to check whether Drive rejects a stale update to the same file ID. Resume transfers before running it. New files can upload without this test. RSAF checks separately whether it can safely move an old file into a selected folder’s replacement backup.

If Drive has changed a file or contains duplicate names, a managed write may remain pending or leave a verified conflict copy. Compare the versions before choosing which to keep. **Recover local writes** exports the available bytes of an interrupted write. **Clear safe cache** reclaims eligible clean data on the phone. Old cloud backups can still occupy Drive space after a reader deletes a download. Check the final chapter or gallery before removing its matching backup. For an entire library you need offline, keep a separate local copy. [Recovery guide](docs/TROUBLESHOOTING.md) · [Known limitations](docs/LIMITATIONS.md)

## r24 limitations and validation

- **Backup folders after switching modes.** If RSAF started from a cold launch while a connection used stock uploads, switching back to managed uploads can leave its saved backup folders inactive. Open **Performance and cache** and check for **Disable replacement backups for …** next to the intended path. If it is missing, use **Add reader folder for replacement backups** to select it again.
- **Custom cache mode.** An explicit `vfs_cache_mode=off`, `minimal` or `writes` can leave **Use Drive performance profile** looking enabled while the reader fails to open the connection. Under the connection’s **Behavior → Custom VFS options**, remove the `vfs_cache_mode` override or set it to `full`, then choose **Save and reload**. This also makes the stock-upload prefetch switch available when managed uploads are off.
- **Device checks.** On an Android 15 emulator with a controlled Drive service, an independent reader read three numbered images and then opened the prefetched fourth image without another media request. An ordinary overwrite kept its Drive ID. Physical Galaxy S23 Ultra checks covered r24 installation, stock uploads with prefetch configured, reader grants and queue state. Real-Drive reading speed, a full r24 managed run in both readers on the phone, and a real-Drive upload resumed after reboot still need separate measurements. [Validation scope and limitations](docs/LIMITATIONS.md)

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

Andrew Gunnerson created RSAF and dedicated it to his cat [Meow-Meow](https://github.com/chenxiaolong/RSAF/tree/v4.18#dedication). The Android application and its changes use [GPL-3.0-only](LICENSE). [rclone uses the MIT license](https://rclone.org/licence/). Independently authored guides and standalone tools marked `SPDX-License-Identifier: MIT` use the [MIT license](LICENSES/MIT.txt). Dependencies retain their respective licenses and notices. EhViewer is a separately installed Android app.
