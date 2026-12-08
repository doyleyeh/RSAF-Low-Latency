<!-- SPDX-License-Identifier: MIT -->
# Using Google Drive through the Android file picker

[繁體中文](USER_GUIDE.zh-TW.md)

RSAF adds a Drive connection to Android’s system file picker. An app that supports the Storage Access Framework (SAF) can use it to open a document, save an export, or request access to a folder. Each app chooses which of these actions it offers. You can set up and check the connection with the system file manager and a small local file.

## First-time setup

1. **Install the APK.** Choose the ARM64 APK for a modern ARM64 phone, or the universal APK if you are unsure. Open the APK and tap **Install → Open**. Future updates need the same signing identity. [Install and verify the APK](SETUP.md#install)
2. **Choose a folder in Drive.** Create a writable folder such as `Phone Files`. To show just that folder through RSAF, copy the ID after `/folders/` in its Drive URL, stopping before any `?`.
3. **Connect from RSAF.** On the home screen, tap **Remotes → Connect Google Drive**. Enter a stable name such as `MyDrive` and, optionally, the folder ID. An empty ID exposes My Drive. Tap **Choose Google account**, select your account and approve access. This grants the app the Drive read/write scope. The folder ID limits what RSAF displays through this connection. [Google Drive scopes](https://developers.google.com/workspace/drive/api/guides/api-specific-auth)
4. **Open the connection.** On RSAF's home screen, tap **MyDrive → Open remote**. Android's system file manager should show the folder you selected. Create a subfolder called `Test` for the checks below. Give each regular app its own subfolder if you want to keep its exports and cleanup operations separate.

Phone sign-in uses the APK publisher's registered Android client. If its Google project is still in testing, the publisher must allow your account as a test user. If you sign your own APK, register its package and certificate. You can also import an encrypted desktop rclone configuration. [Register a signed APK](SETUP.md#phone-only-authorization) · [Import a desktop configuration](SETUP.md#desktop-authorization-and-private-import)

## Open, save or choose a folder

In the app you want to use, look for the action in the table. When Android's file picker opens, open its navigation drawer (☰) and select the connection name you gave RSAF. If an app only shows a local path field such as `/storage/emulated/0`, look for a separate **Document**, **Browse** or **Choose folder** option. An app that only accepts filesystem paths cannot use RSAF through that field. [Android document access](https://developer.android.com/training/data-storage/shared/documents-files)

| What you want to do | What to select | What access this gives the app |
|---|---|---|
| Browse or copy with a file manager | Open **MyDrive → Open remote** in RSAF, or use a manager whose **Copy to…** destination picker lists `MyDrive`. Choose a writable subfolder. | The manager can perform the operations supported by the selected location. Copying creates a separate file. |
| Open or edit a document | In the editor, choose **Open** and pick a file under `MyDrive`. For a new file, choose **Save as** or **Create document**, then enter a name and save. | The app receives access to that document. Some editors import a local copy when you open a file. Check where its **Save** or **Export** action writes the result. |
| Export a backup or other file | Use the app’s **Export** or **Back up to file** action. In the system save dialog choose a private destination in `MyDrive`. An **Import** or **Restore from file** action can ask you to select an existing file. | Selecting an export file grants access to that file. The exporting app determines what the backup contains and whether it supports restoring it. |
| Let an app manage a folder | Use the app’s **Choose folder** or **Storage location** action. Select its subfolder in `MyDrive`, then **Use this folder → Allow**. | The app can access that folder and its children within the grant. It can reuse the selection after restart if it keeps the permission. Each app requests its own grant. |

## Verify a round trip

1. Pick a small file with contents you will recognize, such as a text file in your phone’s Downloads. In the system file manager, select it and use **Copy to…**. Choose **MyDrive → Test** as the destination and confirm the copy. Alternatively, use a SAF-compatible editor to **Save as** a new file called `round-trip.txt` with a short, distinctive line of text.
2. Close the document. From RSAF, use **MyDrive → Open remote → Test** to open the copy again. For an exported backup you cannot preview, check the filename and size. This step checks what the phone can see.
3. In managed mode, check **Configuration → Performance and cache** for pending uploads or errors. From a computer or another device, open the same folder directly in Google Drive and inspect the final file. Compare its text with the original, or download it and compare a checksum for a binary export. This independently checks the cloud copy in either upload mode.

If an app will routinely edit the same filename, try that workflow with your test file. Open it from the app, change the contents, save, close, and look for the change in Drive from the other device. An export under a new name verifies creation. Editing the existing file also exercises the app's replacement behavior.

## Choose the fork features your app can use

Open **RSAF home → your direct Drive connection → Behavior** to choose its write policy. The policy applies to all apps using that connection. Then open **RSAF home → Configuration → Performance and cache** to adjust global cache and prefetch settings. Select a preset before changing its values, then tap **Apply profile**. [Upload modes and combinations](../README.md) · [Profile settings](PROFILES.md)

| How the app accesses files | Which setting matters |
|---|---|
| An editor saves repeatedly to one pathname | **Use Drive performance profile** enables managed writes and checks for conflicting changes. If safe replacement cannot be verified, the save can remain pending for review. Stock uploads allow ordinary overwrites, including replacement of a change from another device. |
| An exporter creates a new file each time | In managed mode, a completed new file can be readable by another app on the same phone while it awaits upload. Use the independent Drive check above before relying on the export elsewhere. |
| An image viewer opens separate images in sequence | After listing a folder, two adjacent reads start prefetch in the same direction. Without a listing, three consecutive forward numbered reads are required. Enable image prefetch, set a positive window and use full VFS caching on a validated, unmetered network. Connections using stock uploads also require their per-remote read acceleration switch. |
| An app seeks within a ZIP, CBZ or other large file | RSAF sees reads at offsets in one file. Full caching can reuse downloaded sections, and read-ahead can fetch bytes beyond the current position. The numbered-image feature cannot see entries inside a ZIP or select the next archive. Stock Mihon can prefetch the rest of its open CBZ with the separate r28 chapter option. An app that copies the entire archive locally may read it differently. |

The r24 emulator tests used an independent SAF client to check image requests and file contents. Compatibility and performance depend on how your app opens, reads and saves files. [Validation and limitations](LIMITATIONS.md)

## Private encrypted storage with `rclone crypt`

If you want Google Drive to store only encrypted filenames, folder names, and file contents, wrap a Google Drive connection with an `rclone crypt` remote inside RSAF. You can select folders from that encrypted remote in **EhViewer**, **Mihon**, or any SAF file manager just like a normal Drive remote.

- **Synchronous writes, full read acceleration:** `crypt` remotes always use stock synchronous uploads (Drive managed async writeback is never enabled on `crypt`). Turn on **Read cache and prefetch (stock writes)** in the `crypt` remote's settings to keep Drive VFS read caching, directory cache + change polling, bidirectional image prefetch (up to 15 MiB, including `heic`/`heif`), Mihon CBZ whole-chapter prefetch, **EhViewer offline covers**, and the persistent private thumbnail cache (default 256 MiB, adjustable 64–2048 MiB, plus opt-in **Media thumbnails** pre-warming that bypasses the VFS cache).
- **Browsing encrypted photos and videos:** Use **Material Files** as your SAF file manager—it calls Android's standard `openDocumentThumbnail` API, so RSAF displays cached image and video thumbnails immediately without downloading full files.
- **Automated encrypted backups from your phone:** Pair RSAF with the companion app [Move Tasker](https://github.com/doyleyeh/move_tasker) to move or copy large batches of on-device files and folders directly into your encrypted `crypt` remote through Android SAF.
- **Keep a backup of your passwords:** Immediately export your RSAF configuration (encrypted) and save your plaintext `crypt` `password` and `password2` in a password manager; without them, encrypted files on Drive cannot be recovered.

For the full two-layer setup walkthrough (creating an isolated `Android_Crypt` folder, hiding the raw backend from external apps, optional App lock, and desktop migration), see [Setup: End-to-end privacy with `rclone crypt`](SETUP.md#end-to-end-privacy-with-rclone-crypt-on-google-drive).

## What happens after restarting the phone

After a normal restart, **unlock the phone once**. An app holding a saved folder grant can then ask Android for a file, and Android starts RSAF's provider on demand. You generally do not have to open RSAF, sign in, or select the folder after each reboot. Moving or deleting the granted folder, renaming its remote, revoking the grant, clearing app data, or reinstalling can require a new selection. [Persistent folder grants](https://developer.android.com/training/data-storage/shared/documents-files#persist-permissions) · [Android Direct Boot](https://developer.android.com/privacy-and-security/direct-boot)

RSAF also listens for normal boot completion and app updates. If transfers are enabled, it asks Android to schedule a persisted recovery job when a network is available. The job reopens remotes with pending data and resumes eligible uploads. Android chooses when the job runs. A saved pause, missing consent, low space, unavailable network, or an interrupted write needing your decision can keep files pending. After using Android's **Force stop**, open RSAF once to reactivate it. [Recovery job](../app/src/main/java/com/chiller3/rsaf/rclone/UploadRecoveryJob.kt) · [Android background restrictions](https://developer.android.com/topic/performance/background-optimization)

In an emulator test with an empty upload queue, Android ran the recovery job after a reboot and a client app retained its folder grant. Completing a pending upload to Google Drive across a physical phone reboot still needs testing. Each client app controls when it resumes its own downloads or exports. [Reboot validation scope](LIMITATIONS.md)

On the RSAF main screen, **Permissions → Disable battery optimization** opens Android's approval prompt. Granting the exemption lets RSAF use its foreground keep-alive service during file activity. **Allow notifications** shows transfer activity and errors where notification permission is required. If long downloads stall when the screen is off, check your phone’s battery settings for additional background usage limits on RSAF.

## Google account maintenance

With an **External** project in **Testing**, Google expires a test user's authorization seven days after consent for the full Drive scope. This also affects the APK's phone-account sign-in. If consent is needed, reopen **RSAF → Connect Google Drive** and enter the **same remote name, account and folder ID** used originally, including an empty folder ID if you originally left it empty. Approve Google's prompt and use **Retry failed uploads** if work is still waiting. A client’s existing folder grant can continue pointing to the same folder. [Google's audience and expiration rules](https://support.google.com/cloud/answer/15549945)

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
| **Behavior → Add file extension** | On by default. When a client creates a file, RSAF uses its MIME type to add an extension where needed. This helps apps create files with names that other apps recognize. |
| **Behavior → Pretend to be local storage** | Off by default. Lets an app that filters the picker to local providers see RSAF's roots. The data still lives on the remote and uncached reads still need internet. |
| **Behavior → Allow local storage access** | Gives rclone access to shared phone storage for configurations that use it, such as a wrapper pointing under `/sdcard`. Google Drive alone works without Android's all-files permission. |
| **App lock → Require authentication / Inactivity timeout / Lock now** | Authentication is off by default. When enabled, biometrics or the configured device PIN/password guard RSAF settings. The default timeout is 60 seconds, minimum 15. Use **Lock now** for immediate locking. Configure a secure device lock before relying on this. Remote access while RSAF is locked is controlled separately below. |
| **Advanced → Allow Android backups** | Off by default. Allows settings and remote configuration to be backed up if Android reports an encrypted backup transport or a direct device transfer. Pending uploads and the file cache need their own recovery. |
| **About → Version / Debug** | Tap the version for project information. Long-press it to toggle the hidden Debug section. **Verbose rclone logs** is off by default and can record sensitive data. The r24 debug shortcut can expose an internal cache remote. From r26, RSAF blocks that shortcut, including old grants, and keeps its payload cache private. |

## Settings for one remote

Tap the remote name on RSAF's main screen. **Open remote** launches the system file manager. It can browse, create, rename, delete, move or copy files and folders when the client and backend support those operations. Deleting a document here can delete its Drive file. To free eligible local cache space, use **Performance and cache → Clear safe cache**.

| Control | Default and effect |
|---|---|
| **Configure remote / Rename remote / Duplicate remote / Delete remote** | Edit the rclone definition, change its name, make a copy of its configuration, or remove the connection. Duplicating a connection copies its settings. Renaming can break existing picker grants and references from other connections. Removing the connection leaves its cloud files on the service. Finish pending writes before changes. |
| **Allow external app access** | On. Makes the remote available through Android's picker. Turn it off for a backend that another configured remote uses internally. |
| **Allow access while locked** | On. A client with a grant can keep accessing files while RSAF's settings are locked. If disabled, RSAF blocks new operations while its app lock is active. Files already open can finish their current operations. |
| **Show in launcher shortcuts** | Off. Includes the remote among the shortcuts shown by long-pressing the RSAF launcher icon. |
| **Enable thumbnails** | On. Allows preview images for images, video, and music artwork. Browsing with thumbnails can increase traffic. |
| **Report filesystem usage** | Off. Where supported, reports the backend's free and total space to clients. Querying those figures can slow the picker. |
| **Use Drive performance profile** | On for direct Drive remotes. Turn it off for stock-style writes on that entire connection. An app can then overwrite the existing Drive file directly. Android can return from closing the file before RSAF finishes the upload, and a subsequent rename can still wait. The managed background queue and reader-folder backup policy apply while this switch is on. Changing it requires open files and pending writes to be settled. |
| **Prefetch images with stock uploads** | Allows a direct Drive connection using standard uploads to use the reader prefetch options in **Performance and cache**. Enable whole-chapter prefetch for Mihon CBZ files, or speculative image prefetch with a positive window for numbered image files. |
| **Read cache and prefetch (stock writes)** | Shown on encrypted (`crypt`) remotes backed by Google Drive. Keeps stock synchronous uploads (Drive async writeback is unavailable on `crypt`) while enabling Drive read cache, directory cache + change polling, and the reader prefetch options in **Performance and cache**. |
| **Custom VFS options** | Advanced per-remote overrides, entered one `key=value` per line. **Save only** stores them for the next load. **Save and reload** also attempts to apply them now. [Performance settings](PROFILES.md) |

## What the dashboard means

When an app saves to a managed Drive connection, RSAF buffers the bytes in its private disk cache. An eligible new file that the app has finished writing and closed can appear under its final name on the same phone while the upload is pending. Resuming a partial write or replacing an existing file may require additional checks or a free transfer slot. Open the final file from Drive on another device to verify the cloud copy.

| Dashboard item | How to use it |
|---|---|
| **Cached / Free** | Cached is accounted cache usage. Free is available phone storage. The cache budget is a cleanup target. Open files, pending writes and recovery data can temporarily keep usage over budget. |
| **Pending / Uploading / Completed** | Pending counts files awaiting verified upload or recovery, including files currently uploading. Uploading counts active transfers. Completed is the cumulative count of verified Drive commits across the app. |
| **Recent upload failures** | The displayed number counts entries with a current issue. Recent error categories may remain visible after the current count reaches zero. |
| **Pause transfers / Resume transfers / Retry failed uploads** | Pause stops admission of new background transfers and persists after restart. A transfer already in flight can finish. Resume enables transfers again. Retry rechecks eligible writes after connectivity, consent or quota has recovered. |
| **Clear safe cache** | Frees eligible, clean local bytes. RSAF protects open files, pending writes and uncertain data. Google Drive files remain available for a later download. Android's system **Clear storage** or an uninstall can erase pending local files. |
| **Recover local writes** | Close the file, pause transfers, and wait for zero uploading. Select the entry by its remote and folder. **Export copy** saves available bytes elsewhere. A partial export can have gaps. For a recognized interrupted writer, **Discard local write…** shows the path, size and SHA-256 before permanent removal of that local edit. Then resume transfers. [Recovery instructions](TROUBLESHOOTING.md#resolve-an-interrupted-local-write) |
| **Test safe file replacement** | Optional for apps that overwrite existing files. With transfers enabled, choose a disposable subfolder on the same managed Drive connection. RSAF creates a test file to check that Drive rejects stale updates to the same object. An ambiguous replacement can produce a conflict copy for review. [Conflict recovery](TROUBLESHOOTING.md#reconcile-a-verified-conflict-copy) |

**Profiles.** Balanced is the default, with a 2 GiB starting budget and two concurrent uploads. Low Latency starts at 5 GiB and three uploads. Storage Saver starts at 512 MiB and one upload. All three have a five-second default write-back delay after close. A metered connection limits managed upload concurrency. Select a preset, edit values if necessary, then tap **Apply profile**.

### Repeated saves and recovery copies

If an app repeatedly rewrites a file in its working folder, open **Performance and cache → Add reader folder for replacement backups**. Choose that app's subfolder on a direct Drive connection with **Use Drive performance profile** enabled. The connection root, `.rsaf-recovery` and its descendants are ineligible. Check for **Disable replacement backups for …** followed by the intended path. You can select more than one app's subfolder.

Where Drive can safely move the old file, RSAF can preserve that version in `.rsaf-recovery` at the connection root and publish the completed save under the expected name. Links and file-specific permissions stay with the old object. Anyone with access to the recovery folder may be able to read its contents. Turning off replacement backups for the folder leaves existing backups and protected writes in place. The folder option and **Test safe file replacement** check different operations. [Mode switching and known limitations](LIMITATIONS.md)

If a save is still pending, compare the actual contents of the canonical file and any conflict or recovery copy. Two revisions can have the same length. For `preserved-source`, a completed file may already be published while an old partial remains under its temporary name. Preserve both until you identify them. If the app is interrupted and the phone has the only available bytes, use **Recover local writes → Export copy** before clearing app storage or uninstalling. An export of a partial file can still be incomplete. [Conflict and recovery procedures](TROUBLESHOOTING.md#reconcile-a-verified-conflict-copy)

### Adjustable cache fields

| Adjustable field | What it changes |
|---|---|
| Cache budget / maximum cache age | How much eligible clean data RSAF aims to retain, and for how long. |
| Minimum available storage / cleanup interval | The free-space reserve on the phone and how often the running engine checks for eligible eviction. |
| Read ahead per file | Extra bytes fetched ahead of the current position within an open file. |
| Prefetch whole chapters in Mihon | Available from r28, off by default. On an unmetered connection RSAF can fill missing ranges of an open Mihon CBZ in its private cache. [Startup and settings](#read-a-mihon-chapter-from-google-drive) |
| Write-back delay / concurrent uploads | How long eligible writes wait after close and how many uploads can run at once. A busy queue may take longer than the configured delay. |
| Directory cache lifetime / Drive change polling interval | How long folder listings stay cached and how often RSAF checks for external changes while active. Zero polling relies on expiry and local changes. |
| Enable speculative image prefetch / image prefetch window | Prefetch is off by default. When enabled, a sequence of numbered page reads can trigger fetching upcoming pages. It uses extra data and cache space. Metered or unvalidated networks suppress speculation. |

RSAF downloads content on demand. Some recently cached files can reopen offline. An uncached file, a missing part of a file or a folder listing can still require Drive. For the cache settings and the scope of device testing, see the [profile table](PROFILES.md) and [known limitations](LIMITATIONS.md).

## Optional examples for Mihon and EhViewer

Both apps can share one connection with separate subfolders. In the examples below, `Mihon` and `EhViewer` sit side by side under `MyDrive`. Each app gets a separate folder grant. Changing a storage location leaves existing downloads in their original location.

### Mihon 0.21.3

1. On first launch choose **Select a folder**. On an existing install use **More → Settings → Data and storage → Storage location**. In the system picker choose **MyDrive → Mihon → Use this folder → Allow**. Select the parent of `local`, `downloads` and `autobackup`. Mihon can see RSAF with **Pretend to be local storage** off. [Mihon 0.21.3](https://github.com/mihonapp/mihon/releases/tag/v0.21.3) · [Storage layout](https://mihon.app/docs/faq/storage)
2. To read your own CBZ, put it in `Mihon/local/Example Series/` and open **Browse → Sources → Local source → Example Series**. The local source reads the archive from the selected folder. A folder listing can take time to refresh after you add a file on a computer. [Mihon local source](https://mihon.app/docs/guides/local-source/)
3. To test a write, choose **More → Settings → Data and storage → Create backup → Create**. Select a private folder under `MyDrive` and save the `.tachibk`. For a chapter download, use the download icon on a series you already follow. With **Save as CBZ** enabled, open the final archive in `Mihon/downloads/<source>/<series>/` directly from Drive after upload.

If pages appear in Drive but the chapter stays queued, keep the temporary files while you check the final archive. In a managed folder selected for replacement backups, RSAF can move a completed chapter's working directory to `.rsaf-recovery`. Deleting the chapter in Mihon leaves that recovery copy on Drive. [Mihon queue troubleshooting](TROUBLESHOOTING.md#mihon-shows-downloaded-pages-but-keeps-the-chapter-queued)

### Read a Mihon chapter from Google Drive

From r28, for chapters stored as `.cbz` files, RSAF can use the time you spend reading a page to fetch the rest of the open archive. Keep Mihon's storage location pointed at your existing RSAF folder on Drive. Whole-chapter prefetch starts off by default.

1. Open your direct Google Drive remote in RSAF. If **Use Drive performance profile** is already on, go to step 2. If you use standard uploads, enable **Prefetch images with stock uploads** on that remote. This option requires full VFS caching.
2. Open **Configuration → Performance and cache**, turn on **Prefetch whole chapters in Mihon**, and tap **Apply profile**. This setting works even with the numbered-image prefetch window set to zero.
3. Open a downloaded CBZ or a local-source CBZ in Mihon on an unmetered connection. Leave the chapter open while you read.

From r29 onward, RSAF waits at least five seconds after Mihon's first successful archive read and at least one second after its latest startup read. The two waits overlap. Mihon decodes and draws the page itself. RSAF can observe its file reads, so the exact moment the first page appears varies. After startup, RSAF yields to foreground reads between background requests.

If a background read is interrupted while Mihon still has the chapter open, RSAF retries from the last confirmed offset. Completed ranges stay in its private cache, and foreground page reads keep priority.

The CBZ stays on Drive. RSAF caches its bytes in private phone storage outside Android's photo library. When you jump ahead, Mihon can read any cached part locally and decode the page. Closing the chapter's last open handle stops further prefetch. Clean cached bytes can be evicted as they age or space runs low. [Chapter startup measurements](VALIDATION.md#mihon-chapter-startup) · [Troubleshoot chapter prefetch](TROUBLESHOOTING.md#mihon-pages-still-need-drive-while-reading)

### EhViewer 2.0.2.9

1. In stock EhViewer, open the navigation drawer and choose **Settings → Download → Download location → Document** (**設定 → 下載 → 下載路徑 → 檔案**). **Continue** (**繼續**) opens EhViewer's local path selector. From Android’s system picker choose **MyDrive → EhViewer → Use this folder → Allow**. Keep RSAF's **Add file extension** enabled.
2. If that folder already contains EhViewer galleries, use **Settings → Download → Restore download items** (**回復下載的檔案**) and check **Downloads**. Restore looks at the selected folder’s immediate children for gallery metadata. For a new collection, download one small gallery and open an image directly from Drive on another device.
3. EhViewer keeps its private database, settings and reader cache on the phone. Existing local galleries may need to be copied into the new folder and restored. For an ordinary folder of unrelated images, use EhViewer's local album workflow.

**Download-list covers.** In RSAF, open **Performance and cache → EhViewer offline covers → Choose download folder**. Select the Drive folder that contains all the gallery folders. RSAF scans their existing `.thumb` files and shows how many covers it has saved on the phone. When EhViewer finishes writing a gallery’s `.thumb` through RSAF, RSAF saves that cover automatically. Use **Refresh covers now** for covers added directly on Drive or copied by another app. The saved copies survive directory-listing expiry and **Clear safe cache**. [Offline cover settings](PROFILES.md#keep-ehviewer-download-covers-on-the-device)

**Image prefetch.** In **Performance and cache**, turn on **Enable speculative image prefetch**, enter a positive **Image prefetch window** such as `17`, then tap **Apply profile**. With r27 or later you can enter any nonnegative whole number. When a file manager or reader lists the folder first, reading two consecutive adjacent images in either direction—forward or backward—starts prefetching upcoming images in listing order, crossing numbering gaps and supporting camera photo names; when an app opens numbered files directly without listing the folder first, RSAF falls back to three consecutive forward numbered pages and stops at a gap or sequence end. Zero turns this predictor off. Standard Drive uploads use the same per-remote opt-in as the Mihon setup above. [Image prefetch settings and limits](PROFILES.md)

Earlier managed builds were exercised with these readers. The r24 physical phone check covered installation, retained grants and a stock-upload connection configured for image prefetch. An independent Android client tested prefetch and ordinary writes against a controlled endpoint. [Test conditions and outstanding checks](LIMITATIONS.md)
