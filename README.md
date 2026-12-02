<!-- SPDX-License-Identifier: MIT -->
# RSAF Low-Latency Edition

RSAF Low-Latency Edition makes cloud storage available in Android's system file picker. Select a Google Drive folder in EhViewer or another app that supports the Storage Access Framework (SAF). The reader can reopen cached pages immediately, and RSAF uploads completed writes in the background.

This fork of [RSAF v4.18](https://github.com/chenxiaolong/RSAF/tree/v4.18) uses rclone v1.76.0 and supports Android 9 and newer. It installs alongside upstream RSAF. The EhViewer instructions cover [stock EhViewer 2.0.2.9](https://github.com/xiaojieonly/Ehviewer_CN_SXJ/releases/tag/2.0.2.9).

[App homepage](https://doyleyeh.github.io/projects/rsaf-low-latency/) · [Privacy policy](https://doyleyeh.github.io/projects/rsaf-low-latency/privacy/) · [Terms of service](https://doyleyeh.github.io/projects/rsaf-low-latency/terms/)

## Connect a library

1. Install an APK built from this project. In RSAF, open **Connect Google Drive**, enter a name, select your Google account and approve access. To expose a single folder, enter its Drive folder ID. Direct sign-in requires the APK's package and signing certificate to be registered with Google. An encrypted desktop rclone configuration is another option. [Drive setup](docs/SETUP.md)
2. In EhViewer, choose **Settings → Download → Download location → Document**. Open the remote in Android's file picker, select the folder that will hold your galleries and tap **Use this folder → Allow**. Other compatible apps can select the same folder independently. [First-time walkthrough and settings](docs/USER_GUIDE.md)
3. Download a small gallery. In RSAF, open **Performance and cache**. When **Pending** and **Uploading** reach zero, open a downloaded image in Google Drive on another device. EhViewer saves each page to the phone's cache before RSAF completes its upload. [Dashboard and profile settings](docs/PROFILES.md)

## Cache and recovery

| Profile | Starting cache budget | Concurrent uploads |
|---|---:|---:|
| Balanced (default) | 2 GiB | 2 |
| Low Latency | 5 GiB | 3 |
| Storage Saver | 512 MiB | 1 |

Profiles tune participating direct Drive connections. The app can discard clean cached bytes to recover disk space. Open files, pending writes and data awaiting recovery can keep usage above the cache budget. To guarantee offline access to an entire library, keep a separate local copy. When an upload is interrupted, **Recover local writes** lets you export the bytes available on the phone. [Troubleshooting and recovery](docs/TROUBLESHOOTING.md)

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
