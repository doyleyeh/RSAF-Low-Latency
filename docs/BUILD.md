<!-- SPDX-License-Identifier: MIT -->
# Build, verify and release

[繁體中文](BUILD.zh-TW.md)

Build this fork from the revision you want to test. The reader update history describes separately signed builds, including r29. When comparing an APK with a checkout, use the full `commit` from that APK's `BUILD.json`. [Signed reader test results](VALIDATION.md#mihon-chapter-startup)

## Clean checkout

Clone with Git history and the Go submodule. Git history determines the Android version code, and Gradle builds the pinned Go compiler from `external/go`. On Windows use LF line endings and a short workspace path.

```sh
git -c core.autocrlf=false clone --recurse-submodules <your-repository-url> RSAF-Low-Latency
cd RSAF-Low-Latency
git submodule update --init --recursive
```

Use JDK 21, a bootstrap Go compiler (CI uses 1.26.11), Android SDK Platform 37.2, Build Tools 37.0.0 and NDK 30.0.16248370. The separate benchmark client also needs Android SDK Platform 35. Set `JAVA_HOME` and `ANDROID_HOME`. Point `GOROOT_BOOTSTRAP` at your existing Go installation and put the checkout's `external/go/bin` first on `PATH`.

```sh
sdkmanager "platform-tools" "platforms;android-35" "platforms;android-37.2" "build-tools;37.0.0" "ndk;30.0.16248370"
./gradlew :app:assembleDebug :app:lintDebug :app:testDebugUnitTest
./gradlew -p benchmarks/client assembleDebug
./gradlew :app:connectedDebugAndroidTest
```

Run connected tests on a dedicated emulator. They create and remove test remotes. On Windows, use `.\gradlew.bat` in PowerShell. Set `$env:GOROOT_BOOTSTRAP` to the bootstrap Go installation and set `$env:Path = (Join-Path (Get-Location) 'external\go\bin') + ';' + $env:Path` before running Gradle.

## Sign and package a release

For an in-place upgrade, use the signing key of the existing install. Supply `RELEASE_KEYSTORE`, `RELEASE_KEY_ALIAS`, `RELEASE_KEYSTORE_PASSPHRASE` and `RELEASE_KEY_PASSPHRASE` through the build environment. Store the keystore and passwords outside the checkout, and keep a backup that you have checked against the original certificate fingerprint.

```sh
./gradlew :app:assembleRelease
python3 tools/package_apks.py --variant release --apksigner "$ANDROID_HOME/build-tools/37.0.0/apksigner" --output dist/release
```

The packaging script requires Python 3.11 or newer. In PowerShell, use `python` and `"$env:ANDROID_HOME\build-tools\37.0.0\apksigner.bat"`. The script verifies the Android signatures and packages ARM64 and universal APKs with `SHA256SUMS` and `BUILD.json`.

## Verify and install

```sh
cd dist/release
sha256sum -c SHA256SUMS
apksigner verify --verbose --print-certs <arm64-release.apk>
adb -d install -r <arm64-release.apk>
```

On Windows, use `Get-FileHash -Algorithm SHA256 <apk>` to compare the file hash. Check the application ID, ABI, version code and certificate against `BUILD.json`. Compare the certificate with the one used on the phone before updating. Uninstalling RSAF deletes its private cache and can lose pending uploads.

## GitHub Actions

**Actions → Android build and test** builds, tests and packages the checked-out revision. Release signing is available through **Run workflow** on the default branch. Configure the encrypted repository secrets `RELEASE_KEYSTORE_BASE64`, `RELEASE_KEY_ALIAS`, `RELEASE_KEYSTORE_PASSPHRASE` and `RELEASE_KEY_PASSPHRASE`, and enable `sign_release`. A normal workflow run packages debug builds. [Build workflow](../.github/workflows/ci.yml)

Build updates from descendants of the previously released commit using complete Git history. Each revision reserves eight version-code slots for ABI variants. A tag matching `v*-ll.*` creates a draft GitHub release. Attach the verified APKs, checksums and `BUILD.json` from the matching revision, then check the tagged source and its submodule before publishing. [Draft release workflow](../.github/workflows/release.yml)
