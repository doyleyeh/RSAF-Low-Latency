<!-- SPDX-License-Identifier: MIT -->
# Using Google Drive with Mihon and other Android apps

RSAF makes a Google Drive folder available in Android’s system file picker. This walkthrough uses [Mihon 0.21.3](https://github.com/mihonapp/mihon/releases/tag/v0.21.3). EhViewer and other apps that use Android’s Storage Access Framework (SAF) can select folders from the same RSAF connection.

## First-time setup

1. **Check who registered the APK.** If you downloaded a signed release from its maintainer, you use your own Google account and the maintainer's registered Android client. If the maintainer is still testing, ask them to add your Gmail address under **Google Auth Platform → Audience → Test users**. If you are building and signing your own copy, follow the [maintainer steps](SETUP.md#phone-only-authorization) first.
2. **Choose a library folder.** In Drive, create or choose a writable folder such as `Reader Library` and create a `Mihon` subfolder inside it. To expose only the library through RSAF, open `Reader Library` in a browser and copy the ID after `/folders/` in its URL, stopping before any `?`.
3. **Install the APK.** Use an ARM64 APK for a modern ARM64 phone or a universal APK for another supported architecture. Open the APK on the phone, allow installation from that source if Android asks, and tap **Install → Open**. Use a release signed by the same maintainer for future updates. [Install and verify an APK](SETUP.md#install)
4. **Connect Drive in RSAF.** In the main screen, under **Remotes**, tap **Connect Google Drive**. Give the connection a stable **Remote name**, such as `GalleryDrive`. The initial suggestion is `Drive`. Paste the ID into **Drive folder ID (optional)**, or leave it empty to expose My Drive. Tap **Choose Google account**, select your account, and approve Drive access. Google grants this app broad Drive read/write permission. The folder ID limits what RSAF exposes through this connection. [Google Drive scopes](https://developers.google.com/workspace/drive/api/guides/api-specific-auth)
5. **Verify the connection.** Return to RSAF's main screen, tap the new remote by name, then **Open remote**. In the system file manager, check that you can see a file or subfolder you recognize. An empty new folder is fine. For dependable screen-off transfers, see the battery and notification settings below.
6. **Give Mihon its folder.** On first launch, choose **Select a folder** during setup. In an existing installation, open **More → Settings → Data and storage → Storage location**. In Android’s picker, open the side menu, select your RSAF remote, open `Mihon`, and choose **Use this folder → Allow**. Select the parent that will contain `local`, `downloads`, and `autobackup`. Mihon can see RSAF with **Pretend to be local storage** off. [Mihon storage guide](https://mihon.app/docs/faq/storage)
7. **Read a chapter that can only come from your folder.** On your computer, put a CBZ you own in `Reader Library/Mihon/local/Example Series/Chapter 01.cbz`. A CBZ is a ZIP of ordered page images such as `001.png` and `002.png`. In Mihon, open **Browse → Sources → Local source**, open **Example Series**, then the chapter. A local-source chapter has no website fallback. If you just added it from a computer, allow time for RSAF’s directory cache to refresh. [Mihon local source guide](https://mihon.app/docs/guides/local-source/)

Mihon keeps downloaded chapters under `downloads/` and automatic backups under `autobackup/`. Keep your own CBZ library under `local/`. Changing the selected folder does not move an existing library. To check whether a file reached Drive, wait for **Pending** and **Uploading** in RSAF to reach zero, then open the file in Drive from another device.

**Check a write without a manga source.** In Mihon, choose **More → Settings → Data and storage → Create backup → Create**. In the save picker, select your RSAF remote and the `Mihon` folder, then tap **Save**. After the upload finishes, check that the `.tachibk` file appears in Drive on another device. The backup contains library information. Keep it in a private folder.

**Download a chapter.** In a series from a source you already use, tap the download icon next to a chapter. With Mihon’s default CBZ option, look for the finished archive in `Mihon/downloads/<source>/<series>/`. A chapter can finish in Mihon while RSAF still has work to upload. Open the final CBZ from Drive on another device to check the cloud copy.

**What was tested.** The maintainer reports successful use of Mihon with their Drive connection on a physical phone. In a separate automated test on Android 15 with an isolated local backend, stock Mihon 0.21.3 retained read/write access, displayed three local CBZ pages and produced a readable backup. Its downloaded chapter contained three images that matched the test source byte for byte.

If the pages appear in Drive and the chapter stays queued, check the temporary page names and the final chapter archive before retrying. [Mihon queue troubleshooting](TROUBLESHOOTING.md#mihon-shows-downloaded-pages-but-keeps-the-chapter-queued)

## Using EhViewer or another app

**Sharing one Drive connection between readers.** Connect the parent library folder once in RSAF. In EhViewer’s picker, select its own subfolder, for example `Reader Library/Ehviewer`. In Mihon’s picker, select the sibling `Reader Library/Mihon`. Choose **Use this folder → Allow** in each app. Both readers can use their respective folder at the same time. This layout needs one RSAF remote and one Google sign-in. Granting each reader only its own folder also keeps its downloads, backups and cleanup operations within that selection.

**Stock EhViewer 2.0.2.9.** Open the EhViewer navigation drawer → **Settings → Download → Download location → Document**. In Traditional Chinese the path is **設定 → 下載 → 下載路徑 → 檔案**. Choosing **Document** opens the Android document picker. The other button, **Continue** (**繼續**), opens EhViewer's local path selector. In the Android picker, open its side menu **☰**, select `GalleryDrive` (or your remote name), browse to the intended gallery parent, and tap **Use this folder → Allow**. If the remote already starts at your gallery parent, select that folder where the picker permits it. Keep RSAF's **Add file extension** switch on.

For an existing stock gallery library, open **Settings → Download → Restore download items** (**回復下載的檔案**), then open **Downloads** in the drawer. Restore scans the selected folder's immediate children for recognizable gallery metadata. For a fresh library just download one small gallery. When RSAF shows zero pending and uploading files, open the same folder in Google Drive on a computer and preview a downloaded image. This confirms the page reached Drive even if the reader could otherwise have fetched it online.

Changing EhViewer's download location affects future downloads and its view of the selected folder. Its database, settings and reader cache stay on the phone. Existing local downloads may need to be copied and restored. Stock EhViewer also offers local album and archive import. An ordinary folder of unrelated images may need the local album workflow.

**For a second app**, choose its **Open**, **Save as**, **Choose folder**, or **Download location** action that opens Android's document picker. Select the same remote and grant access from that app. A selection of one file gives access to that file. A folder selection can be remembered if the app takes a persistent permission. Apps that require a literal path such as `/storage/emulated/0` cannot use RSAF as a mounted drive. [Android document access](https://developer.android.com/training/data-storage/shared/documents-files)

## What happens after restarting the phone

After a normal restart, **unlock the phone once**. An app holding a saved folder grant can then ask Android for a file, and Android starts RSAF's provider on demand. You generally do not have to open RSAF, sign in, or select the folder after each reboot. Moving or deleting the granted folder, renaming its remote, revoking the grant, clearing app data, or reinstalling can require a new selection. [Persistent folder grants](https://developer.android.com/training/data-storage/shared/documents-files#persist-permissions) · [Android Direct Boot](https://developer.android.com/privacy-and-security/direct-boot)

RSAF also listens for normal boot completion and app updates. If transfers are enabled, it asks Android to schedule a persisted recovery job when a network is available. The job reopens remotes with pending data and resumes eligible uploads. Android chooses when the job runs. A saved pause, missing consent, low space, unavailable network, or an interrupted write needing your decision can keep files pending. After using Android's **Force stop**, open RSAF once to reactivate it. [Recovery job](../app/src/main/java/com/chiller3/rsaf/rclone/UploadRecoveryJob.kt) · [Android background restrictions](https://developer.android.com/topic/performance/background-optimization)

Your reader controls when chapter downloads start or resume. RSAF uploads files after the reader has finished writing them.

On the RSAF main screen, **Permissions → Disable battery optimization** opens Android's approval prompt. Granting the exemption lets RSAF use its foreground keep-alive service during file activity. **Allow notifications** shows transfer activity and errors where notification permission is required. Both are useful for long downloads with the screen off. If a Galaxy regularly delays transfers, check **Android Settings → Battery → Background usage limits** for RSAF in **Deep sleeping apps**. Samsung also offers **Never auto sleeping apps** on supported versions. [Samsung battery settings](https://www.samsung.com/us/support/answer/ANS10002534/)

## Google account maintenance

With an **External** project in **Testing**, Google expires a test user's authorization seven days after consent for the full Drive scope. This also affects the APK's phone-account sign-in. If consent is needed, reopen **RSAF → Connect Google Drive** and enter the **same remote name, account and folder ID** used originally, including an empty folder ID if you originally left it empty. Approve Google's prompt and use **Retry failed uploads** if work is still waiting. The reader’s existing folder grant can continue pointing to the same folder. [Google's audience and expiration rules](https://support.google.com/cloud/answer/15549945)

The maintainer can choose **Google Auth Platform → Audience → Publish app** when ready to move an External project to **In production**. That removes the testing-specific weekly expiry. Google can still require consent again after revocation or an account change. Public distribution with the full Drive scope can require restricted-scope verification and can show an unverified-app warning or a user cap until approved. This publishing setting is independent of GitHub repository visibility. **Personal mode** is a creator-only option for a new project and cannot be selected on an existing External project. [Google audience settings](https://support.google.com/cloud/answer/15549945) · [Restricted-scope verification and exceptions](https://developers.google.com/identity/protocols/oauth2/production-readiness/restricted-scope-verification)

## Main settings

| Where to tap in RSAF | What the setting does |
|---|---|
| **Permissions** | Lists missing system grants. Battery and notifications are explained above. **Allow local network access** is for remotes on your LAN, such as a home server, on Android versions requiring that permission. A Google Drive connection uses the internet. |
| **Remotes → Connect Google Drive** | Creates a direct Drive connection using the Google account on the device, or renews consent for a matching connection. **Set up this signed APK** shows the package and certificate SHA-1 for the maintainer. |
| **Remotes → Add a remote** | Opens rclone's configuration wizard for other supported storage services or wrappers such as `crypt`. Its prompts depend on the backend. Each configured remote has its own entry on the main screen. |
| **Configuration → Import configuration / Export configuration** | Imports or exports an rclone configuration file. Import replaces the current remote definitions. An encrypted import asks for its password. Set an export password to protect credentials. Leaving the password empty makes a plaintext export. On a phone without a working Google account chooser, you can import a working desktop rclone configuration. [Desktop setup](SETUP.md#desktop-authorization-and-private-import) |
| **Configuration → Save logs** | Writes a redacted diagnostic summary for troubleshooting, including build and storage information and available counters. The separate debug logging option can put sensitive details in Android's device log. |
| **Configuration → Performance and cache** | Opens the queue, disk use, performance profiles, safe cache cleanup and recovery actions described below. |
| **Behavior → Add file extension** | On by default. When a client creates a file, RSAF uses its MIME type to add an extension where needed. Leave this on for EhViewer. |
| **Behavior → Pretend to be local storage** | Off by default. Lets an app that filters the picker to local providers see RSAF's roots. The data still lives on the remote and uncached reads still need internet. |
| **Behavior → Allow local storage access** | Gives rclone access to shared phone storage for configurations that use it, such as a wrapper pointing under `/sdcard`. Google Drive alone works without Android's all-files permission. |
| **App lock → Require authentication / Inactivity timeout / Lock now** | Authentication is off by default. When enabled, biometrics or the configured device PIN/password guard RSAF settings. The default timeout is 60 seconds, minimum 15. Use **Lock now** for immediate locking. Configure a secure device lock before relying on this. Remote access while RSAF is locked is controlled separately below. |
| **Advanced → Allow Android backups** | Off by default. Allows settings and remote configuration to be backed up if Android reports an encrypted backup transport or a direct device transfer. Pending uploads and the file cache need their own recovery. |
| **About → Version / Debug** | Tap the version for project information. Long-press it to toggle the hidden Debug section. **Verbose rclone logs** is off by default and can record sensitive data. **Add rclone internal cache remote** exposes the private cache for troubleshooting. Ordinary use needs neither. |

## Settings for one remote

Tap the remote name on RSAF's main screen. **Open remote** launches the system file manager. It can browse, create, rename, delete, move or copy files and folders when the client and backend support those operations. A delete in the selected library can delete the corresponding Drive file; RSAF's safe cache cleanup is a different action.

| Control | Default and effect |
|---|---|
| **Configure remote / Rename remote / Duplicate remote / Delete remote** | Edit the rclone definition, change its name, make a copy of its configuration, or remove the connection. Duplicating a remote does not copy its cloud files. Renaming can break existing picker grants and references from other remotes. Removing the connection leaves its remote library on the service. Finish pending writes before changes. |
| **Allow external app access** | On. Makes the remote available through Android's picker. Turn it off for a backend that another configured remote uses internally. |
| **Allow access while locked** | On. A client with a grant can keep accessing files while RSAF's settings are locked. If disabled, RSAF blocks new operations while its app lock is active. Files already open can finish their current operations. |
| **Show in launcher shortcuts** | Off. Includes the remote among the shortcuts shown by long-pressing the RSAF launcher icon. |
| **Enable thumbnails** | On. Allows preview images for images, video, and music artwork. Browsing with thumbnails can increase traffic. |
| **Report filesystem usage** | Off. Where supported, reports the backend's free and total space to clients. Querying those figures can slow the picker. |
| **Use Drive performance profile** | On for direct Drive remotes. Applies the managed cache and write-back settings. Other backends, including wrapper remotes, use their own file I/O settings. |
| **Custom VFS options** | Advanced per-remote overrides, entered one `key=value` per line. **Save only** stores them for the next load; **Save and reload** also attempts to apply them now. [Performance settings](PROFILES.md) |

## What the dashboard means

When a reader saves a file to a managed Drive remote, RSAF buffers the bytes in its private disk cache. Closing the file makes it eligible for background upload. A reader can reopen the cached file before that upload finishes. To check a cloud copy, open it directly in Drive on another device.

| Dashboard item | How to use it |
|---|---|
| **Cached / Free** | Cached is accounted cache usage. Free is available phone storage. The cache budget is a cleanup target. Open files, pending writes and recovery data can temporarily keep usage over budget. |
| **Pending / Uploading / Completed** | Pending counts files awaiting verified upload or recovery, including files currently uploading. Uploading counts active transfers. Completed is the cumulative count of verified Drive commits across the app. |
| **Recent upload failures** | The displayed number counts entries with a current issue. Recent error categories may remain visible after the current count reaches zero. |
| **Pause transfers / Resume transfers / Retry failed uploads** | Pause stops admission of new background transfers and persists after restart. A transfer already in flight can finish. Resume enables transfers again. Retry rechecks eligible writes after connectivity, consent or quota has recovered. |
| **Clear safe cache** | Frees eligible, clean local bytes. RSAF protects open files, pending writes and uncertain data. Google Drive files remain available for a later download. Android's system **Clear storage** or an uninstall can erase pending local files. |
| **Recover local writes** | Close the file, pause transfers, and wait for zero uploading. Select the entry by its remote and folder. **Export copy** saves available bytes elsewhere. A partial export can have gaps. For a recognized interrupted writer, **Discard local write…** shows the path, size and SHA-256 before permanent removal of that local edit. Then resume transfers. [Recovery instructions](TROUBLESHOOTING.md#resolve-an-interrupted-local-write) |
| **Test safe file replacement** | Optional for workloads that overwrite existing files. Choose a disposable folder in the managed Drive remote. RSAF tests that Drive rejects a stale edit before enabling eligible conditional replacements for that Drive identity. An ambiguous replacement can produce a conflict sibling for review. New gallery downloads do not require this test. [Conflict recovery](TROUBLESHOOTING.md#reconcile-a-verified-conflict-copy) |

**Profiles.** Balanced is the default, with a 2 GiB starting budget and two concurrent uploads. Low Latency starts at 5 GiB and three uploads. Storage Saver starts at 512 MiB and one upload. All three have a five-second default write-back delay after close. A metered connection limits managed upload concurrency. Select a preset, edit values if necessary, then tap **Apply profile**.

**Reader folders that frequently rewrite files.** Under **Performance and cache**, choose **Add reader folder for replacement backups** and select the exact reader folder. Repeat for a second reader. Keep the recovery directory outside both selections. If Drive supports the guarded operation, RSAF can keep the old file in `.rsaf-recovery` at the root of the connection and publish the completed write at the reader's filename. Links and file-specific permissions follow the old file. People with access to the recovery folder may see backups. To stop new backups, tap **Disable replacement backups** for that folder. Previously protected conflicts remain available for recovery.

For a resumed page, the reader may finish `001.tmp` and rename it to `001.png`. If Drive cannot verify moving the old partial, RSAF can publish the completed image at the vacant final name and keep the original partial on Drive. The dashboard reports `preserved-source` until that partial has been moved or removed and the final file has been verified again.

The same protection covers a completed `Chapter.cbz_tmp` that Mihon renames to `Chapter.cbz`. If an upload reply was lost, RSAF can publish the completed file under its final name after it verifies its own original upload. For a same-name save such as EhViewer's `.ehviewer`, RSAF needs Drive to enforce either a conditional content update or a conditional move of the old file. If neither can be verified, the old file keeps its name and RSAF retains the new bytes for recovery. File length and displayed timestamps cannot distinguish two saves of the same reading position file.

When Mihon asks to remove a working folder while one of its pages is already uploading, the finished CBZ remains readable. In a selected reader folder, RSAF can verify the pages and move that working directory into `.rsaf-recovery`. This can leave a second copy of the chapter's pages. After checking the CBZ, you can remove the matching backup in Drive.

| Adjustable field | What it changes |
|---|---|
| Cache budget / maximum cache age | How much eligible clean data RSAF aims to retain, and for how long. |
| Minimum available storage / cleanup interval | The free-space reserve on the phone and how often the running engine checks for eligible eviction. |
| Read ahead per file | Extra bytes fetched ahead of the current position within an open file. |
| Write-back delay / concurrent uploads | How long eligible writes wait after close and how many uploads can run at once. A busy queue may take longer than the configured delay. |
| Directory cache lifetime / Drive change polling interval | How long folder listings stay cached and how often RSAF checks for external changes while active. Zero polling relies on expiry and local changes. |
| Enable speculative image prefetch / image prefetch window | Prefetch is off by default. When enabled, a sequence of numbered page reads can trigger fetching upcoming pages. It uses extra data and cache space. Metered or unvalidated networks suppress speculation. |

The exact values and allowed ranges for all three profiles are in the [profile table](PROFILES.md). RSAF downloads content on demand. Some recently cached pages can reopen offline, but an uncached file, a missing part of a file or a folder listing can still require Drive. If a client reports an interrupted write, check the dashboard before clearing app storage. [Recovery instructions](TROUBLESHOOTING.md)
