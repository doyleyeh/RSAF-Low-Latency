<!-- SPDX-License-Identifier: MIT -->
# 建置、驗證與發布

[English](BUILD.md) · [繁體中文首頁](../README.zh-TW.md)

要建置與 r30 簽署 APK 相同的原始碼，請切換到版本頁所附 `BUILD.json` 的完整 `commit`，並更新子模組。使用 `SHA256SUMS` 核對下載檔案。[r30 發行版](https://github.com/doyleyeh/RSAF-Low-Latency/releases/tag/v4.18-ll.r30)

<a id="clean-checkout"></a>

## 取得完整原始碼

複製專案時應取得 Git 歷史和 Go 子模組。Android 版本碼依 Git 歷史計算，Gradle 會用 `external/go` 建置專案指定的 Go 編譯器。Windows 建議使用 LF 換行與簡短的工作目錄。

```sh
git -c core.autocrlf=false clone --recurse-submodules <your-repository-url> RSAF-Low-Latency
cd RSAF-Low-Latency
git submodule update --init --recursive
```

準備 JDK 21、既有的 Go 編譯器（CI 使用 1.26.11）、Android SDK Platform 37.2、Build Tools 37.0.0 與 NDK 30.0.16248370。獨立的效能測試程式另需 Android SDK Platform 35。設定 `JAVA_HOME` 與 `ANDROID_HOME`，將 `GOROOT_BOOTSTRAP` 指向已安裝的 Go，並將原始碼目錄下的 `external/go/bin` 放在 `PATH` 第一位。

```sh
sdkmanager "platform-tools" "platforms;android-35" "platforms;android-37.2" "build-tools;37.0.0" "ndk;30.0.16248370"
./gradlew :app:assembleDebug :app:lintDebug :app:testDebugUnitTest
./gradlew -p benchmarks/client assembleDebug
./gradlew :app:connectedDebugAndroidTest
```

裝置測試會建立並移除測試用的遠端連線，請在專用模擬器上執行。在 Windows 的 PowerShell 中使用 `.\gradlew.bat`。執行 Gradle 前先將 `$env:GOROOT_BOOTSTRAP` 設為既有 Go 的安裝目錄，並執行 `$env:Path = (Join-Path (Get-Location) 'external\go\bin') + ';' + $env:Path`。

<a id="sign-and-package-a-release"></a>

## 簽署並封裝發布版

要覆蓋更新，請沿用原本安裝版本的簽署金鑰。透過建置環境提供 `RELEASE_KEYSTORE`、`RELEASE_KEY_ALIAS`、`RELEASE_KEYSTORE_PASSPHRASE` 與 `RELEASE_KEY_PASSPHRASE`。金鑰庫與密碼請保存在工作目錄外，另存一份已核對原始憑證指紋的備份。

```sh
./gradlew :app:assembleRelease
python3 tools/package_apks.py --variant release --apksigner "$ANDROID_HOME/build-tools/37.0.0/apksigner" --output dist/release
```

封裝工具需要 Python 3.11 或更新版本。在 PowerShell 請使用 `python`，並將 apksigner 路徑改為 `"$env:ANDROID_HOME\build-tools\37.0.0\apksigner.bat"`。工具會驗證 Android 簽章，將 ARM64 與通用版 APK 連同 `SHA256SUMS` 及 `BUILD.json` 一併輸出。

<a id="verify-and-install"></a>

## 驗證與安裝 APK

```sh
cd dist/release
sha256sum -c SHA256SUMS
apksigner verify --verbose --print-certs <arm64-release.apk>
adb -d install -r <arm64-release.apk>
```

Windows 可用 `Get-FileHash -Algorithm SHA256 <apk>` 取得檔案雜湊。請依 `BUILD.json` 核對 App 套件識別碼、ABI、版本碼和憑證。升級前先比較新 APK 與手機既有版本的簽署憑證。解除安裝 RSAF 會刪除私有快取，可能連同待上傳的資料一併移除。

<a id="github-actions"></a>

## 使用 GitHub Actions 發布

**Actions → Android build and test** 會建置、測試並封裝當次取出的提交。在預設分支選擇 **Run workflow** 可啟用發布簽署。先在儲存庫設定加密 secrets `RELEASE_KEYSTORE_BASE64`、`RELEASE_KEY_ALIAS`、`RELEASE_KEYSTORE_PASSPHRASE` 和 `RELEASE_KEY_PASSPHRASE`，再啟用 `sign_release`。一般工作流程會封裝偵錯版。[建置工作流程](../.github/workflows/ci.yml)

更新應從上一個已發布版本的後續提交建置，並取得完整 Git 歷史。每個版本預留八個版本碼位置給不同的 ABI。符合 `v*-ll.*` 的標籤會建立 GitHub 發布草稿。請附上同一提交建置且驗證過的 APK、雜湊清單與 `BUILD.json`，確認標籤對應的原始碼與子模組後再發布。[發布草稿工作流程](../.github/workflows/release.yml)
