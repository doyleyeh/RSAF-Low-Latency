<!-- SPDX-License-Identifier: MIT -->
# Connect Google Drive to Mihon and other Android apps

[繁體中文](SETUP.zh-TW.md)

<a id="do-i-need-to-set-up-google-cloud-oauth"></a>

## Do I need to set up Google Cloud / OAuth?

Most phone-only users do **not** need a Desktop OAuth client—and if you install an APK your maintainer has already signed and registered, you do **not** need to compile, self-sign, or touch Google Cloud at all.

| Your scenario | Google Cloud / OAuth needed? | What to do |
|---|---|---|
| **1. Maintainer's signed & registered APK, phone-only** (no desktop `rclone`) | **None** (no self-build / no self-signing) | Install the signed APK, tap **Connect Google Drive** in RSAF, and sign in directly. *(If the maintainer's OAuth project is in Testing mode, ask them to add your Google account under Test users.)* Phone sign-in uses the APK's own Android OAuth client and is **not affected** by rclone's shared desktop `client_id` throttling. You can also add `crypt` right in RSAF—skip all Google Cloud and Desktop OAuth sections completely. |
| **2. Self-signed / self-built APK, phone-only** (no desktop `rclone`) | **One-time (~2 min) Android Personal mode only** (no Desktop OAuth) | Google verifies every Android app by `package name + signing certificate SHA-1`. A newly self-signed APK shows `UNREGISTERED_ON_API_CONSOLE` until registered once via RSAF's **Set up this signed APK → Personal mode setup** and enabling the Google Drive API. Future updates signed with the same key reuse it automatically. This path is also unaffected by rclone's shared desktop `client_id` throttling. |
| **3. Using desktop `rclone` or importing a desktop config** | **Desktop app OAuth Client ID strongly recommended** | Whether an imported desktop config is affected depends on which `client_id` it uses. On November 26, 2026, rclone's maintainers confirmed that rclone's shared Google Drive `client_id` will remain available but will be **heavily rate-limited starting April 1, 2027** (in addition to shared-quota `403 userRateLimitExceeded` errors). Add a personal **Desktop app** OAuth client (`client_id` + `client_secret`) for dedicated Drive API quota. If you never use desktop `rclone`, skip the Desktop OAuth section entirely. |

[rclone maintainer announcement on shared Drive `client_id` throttling](https://forum.rclone.org/t/google-drive-and-google-photos-users-action-required/54005?page=2)

## Install

Install an APK from a source you trust, or [build it yourself](../README.md#build-from-source). Use the ARM64 APK on a modern ARM64 phone, or a universal APK for any supported architecture. Android may ask you to allow installation from the file manager used to open it. For a distributed APK, compare its SHA-256 with the checksum supplied by the distributor. Android SDK Build Tools can show the signing certificate with `apksigner verify --print-certs filename.apk`. An in-place update requires the same package name and signing identity.

## Phone-only authorization

**Installing an APK its maintainer has already signed and registered?** You do **not** need to compile, sign, or configure Google Cloud. Open **Connect Google Drive**, enter a remote name and optional folder ID, then choose your account and approve access. You can skip the Cloud Console steps below (see [Do I need to set up Google Cloud / OAuth?](#do-i-need-to-set-up-google-cloud-oauth)). Phone sign-in via **Connect Google Drive** uses the APK's Android OAuth client and is unaffected by rclone's shared desktop `client_id` throttling; Google applies the OAuth project's audience and test-user settings.

**Publishing your own signed APK?** Complete the registration below once for that package and signing key. You may reuse a Google Cloud project you control. Future upgrades signed with the same key retain that identity. A phone displays `UNREGISTERED_ON_API_CONSOLE` when Google cannot recognize the installed app. For desktop `rclone` configurations (and desktop configs imported into RSAF), rclone's shared Drive `client_id` will be heavily rate-limited starting April 1, 2027, so registering a personal Desktop OAuth client is strongly recommended. A working encrypted desktop configuration can be imported directly—its rate-limit behavior depends on whichever `client_id` it was configured with. [Google's Android client registration](https://developers.google.com/android/guides/client-auth) · [rclone's shared-client notice](https://rclone.org/drive/#making-your-own-client-id) · [rclone maintainer announcement](https://forum.rclone.org/t/google-drive-and-google-photos-users-action-required/54005?page=2)

For an APK you will use only with your own Google account, tap **Set up this signed APK → Personal mode setup**. Google can create the project and client together. Choose **Android**, enter the package and SHA-1 shown in the app, and complete Google's form. Enable the Drive API for that project if needed. Return to RSAF and choose your account. A Personal mode project is limited to its creator. Sharing the source on GitHub is compatible with personal use. A release intended to authorize other people's accounts needs a separate audience configuration. [Personal setup](https://console.cloud.google.com/auth/overview/personal) · [Google's Personal mode instructions](https://support.google.com/cloud/answer/15544987)

For a shared release or an existing project, use the following procedure.

1. In your own Google Cloud project, [enable the Google Drive API](https://console.cloud.google.com/apis/library/drive.googleapis.com). If Google Auth Platform is new, complete its Branding and Audience setup. For an external project in Testing, add the account you will use to **Audience → Test users**. Under **Data Access**, declare the Drive read/write scope `https://www.googleapis.com/auth/drive`. For an app that accesses your own account, see Google's [audience guidance](https://support.google.com/cloud/answer/13464323).
2. Open **RSAF Low-Latency → Connect Google Drive**. Tap **Set up this signed APK** to see the installed package and SHA-1. In [Google Auth Platform → Clients](https://console.cloud.google.com/auth/clients), choose **Create client → Android**. Register that package and SHA-1 pair and save the client. Debug and release installs use different pairs. A given pair may already belong to an existing Cloud project. For an independently registered build, use your own signing key.
3. Enter a new remote name, for example `GalleryDrive`. To share only your gallery library with SAF, enter the ID from the library's Drive folder URL. Select your Google account and approve Drive access. Arbitrary pre-existing files require the full Drive read/write scope. The folder setting restricts the filesystem RSAF exposes.
4. Open the Android Files picker and browse the new remote. Check a file previously created outside RSAF. The phone path uses the device's Google account authenticator. Reopen **Connect Google Drive** with the same remote, account and folder after revoked consent. Never post credentials, tokens or an exported rclone configuration in an issue.

## Desktop authorization and private import

### Create a Desktop OAuth client for desktop `rclone`

If you use desktop `rclone` to import a configuration or migrate large cloud folders, add a **Desktop app** OAuth client inside the same Google Cloud project (with the Google Drive API enabled, and your Google account listed under **Audience → Test users** if the project is External / Testing):

1. Open [Google Auth Platform → Clients](https://console.cloud.google.com/auth/clients) and click **Create client**.
2. Choose **Application type: Desktop app**, enter a name such as `rclone-desktop`, and click **Create**.
3. Copy the generated **Client ID** (`client_id`) and **Client secret** (`client_secret`).
4. Run `rclone config` on your PC, create (or edit) your `drive` remote, paste your own `client_id` and `client_secret` instead of leaving them blank, choose `scope = drive` (and an optional `root_folder_id`), and finish browser authorization.

### Export from desktop and import into RSAF

1. Install [rclone](https://rclone.org/downloads/) on a PC you control. Use `rclone config` to create a Drive remote with the **Desktop** OAuth client created above. Set the desired root folder ID in the advanced options. Use ordinary browser consent. Set a configuration password in the rclone config menu before transferring the file.
2. Test one pre-existing gallery with `rclone lsf GalleryDrive:`. Use `rclone config file` to find the configuration. It can contain credentials for every remote it defines. Prefer a dedicated configuration holding only the remote you intend to import.
3. Transfer the encrypted file privately to the phone. In RSAF use **Import configuration**, select the file and enter the password on the device. Import replaces the current remote configuration. Export a protected copy of your current configuration beforehand. Imports can be blocked when local writes need recovery.
4. Confirm the folder opens in the Android picker. Store the original encrypted file and its password separately. RSAF wraps its internal config encryption password using Android Keystore. A raw copy of another installation's app data will not transfer that key.

## End-to-end privacy with `rclone crypt` on Google Drive

If you want end-to-end privacy—preventing Google or anyone inspecting your Google Drive from viewing file contents, filenames, or folder names—wrap a Google Drive remote with `rclone crypt`.

### How this fork handles `crypt` on Google Drive

- **Synchronous writes only (safety rule):** `crypt` remotes **always** use stock synchronous uploads. Drive managed async writeback (`SafeWriteback`) is intentionally unavailable on `crypt` remotes so ciphertext writes are never deferred or replayed asynchronously.
- **Full read acceleration still works:** When a `crypt` remote is backed by Google Drive, enabling **Read cache and prefetch (stock writes)** still provides Drive VFS read caching, directory cache + Drive `ChangeNotify` polling, unified 2-read bidirectional image prefetch (up to 15 MiB per image, including `heic` and `heif`), Mihon CBZ chapter prefetch, the persistent private thumbnail cache (default 256 MiB, adjustable 64–2048 MiB), **EhViewer offline covers**, and opt-in VFS-bypassing **Media thumbnails** pre-warming. [Performance and cache settings](PROFILES.md)
- **Recommended SAF file manager:** Use **Material Files** when browsing encrypted photos or videos. It requests thumbnails via Android's standard `openDocumentThumbnail` API, so RSAF serves cached image and video thumbnails directly without downloading entire files.

### Recommended two-layer `crypt` setup in RSAF

Using a dedicated Drive folder for the encrypted backend keeps ciphertext isolated from any ordinary folders in your Drive.

1. **Create a dedicated Drive folder.** In Google Drive, create a new folder (for example `Android_Crypt`, sibling to any unencrypted folders) and copy its Folder ID from the URL (`https://drive.google.com/drive/folders/<ID>`).
2. **Create and hide the raw backend remote.** In RSAF, open **Connect Google Drive**, name the remote `AndroidCryptRaw`, paste the `Android_Crypt` Folder ID, and authorize your Google account. Then open `AndroidCryptRaw` in RSAF and turn **OFF** **Allow external app access** so external SAF apps never see raw encrypted filenames.
3. **Create the `crypt` wrapper remote.** In RSAF, tap **Add a remote**, name it `AndroidCrypt`, and complete the interactive configuration:
   - `type` = `crypt`
   - `remote` = `AndroidCryptRaw:` (keep the trailing colon with an empty path because `AndroidCryptRaw` is already pinned to `Android_Crypt`; if you are wrapping an existing unpinned Drive remote instead, enter `<ExistingDriveRemote>:<Subfolder>`)
   - `filename_encryption` = `standard`
   - `directory_name_encryption` = `true`
   - `password` = a strong master password
   - `password2` = a separate strong salt password (recommended)
   - `Edit advanced config?` = `false`
4. **Enable read cache, prefetch, and optional App lock.** Open `AndroidCrypt`'s settings in RSAF:
   - Confirm the **Drive async writeback unavailable** notice (this is expected; writes stay synchronous).
   - Turn **ON** **Read cache and prefetch (stock writes)** (and keep **Enable thumbnails** on if you browse images or videos).
   - *(Optional)* Under RSAF's main **App lock** section, enable **Require authentication**, and leave **Allow access while locked** turned **OFF** on `AndroidCrypt` so once RSAF is manually locked or its inactivity timeout elapses (default **60 seconds** after leaving RSAF), new SAF opens and thumbnail requests are rejected.
5. **Configure optional offline covers and thumbnail pre-warming.** Open **Performance and cache** to:
   - Enable **Enable speculative image prefetch** (and set a window such as `5` or `17`) or **Prefetch whole chapters in Mihon**, then tap **Apply profile**.
   - Select your gallery root inside `AndroidCrypt` under **EhViewer offline covers → Choose download folder**.
   - Add one or more media folders inside `AndroidCrypt` under **Media thumbnails → Choose media folder / Add media folder** (leaving out any EhViewer folder you do not browse via a file manager), optionally adjust **Thumbnail cache limit (MiB)** (`64–2048 MiB`, default `256 MiB`), or tap **Pre-warm thumbnails now** to warm the private thumbnail cache without filling the VFS cache. Note that adding a folder or tapping **Pre-warm thumbnails now** enqueues an immediate run that may use mobile data; only the **daily automatic pre-warm** requires an unmetered network (Wi-Fi) and battery not low.
6. **Back up your encryption keys immediately.**

> [!CAUTION]
> Immediately use RSAF's **Export configuration** (protected with a strong encryption password) **and** store the plaintext `password`, `password2`, `filename_encryption=standard`, and `directory_name_encryption=true` in a trusted password manager. Losing your passwords or encryption settings means your encrypted files on Google Drive can **never** be decrypted.

## Automated backups and migrating existing cloud folders

- **Automated on-device transfers with Move Tasker:** [Move Tasker](https://github.com/doyleyeh/move_tasker) is a companion Android automation tool designed to move or copy large batches of on-device files and folders into Google Drive—including encrypted `crypt` remotes mounted through RSAF's SAF provider—for automated, hands-free encrypted backups.
- **Migrating large pre-existing cloud folders on desktop:** If you already have a large unencrypted library on Google Drive and want to move it into `Android_Crypt`, use desktop `rclone` configured with your personal **Desktop app** OAuth client (see [Create a Desktop OAuth client for desktop `rclone`](#create-a-desktop-oauth-client-for-desktop-rclone)) so the migration does not drain phone battery or mobile bandwidth. Configure the matching `AndroidCrypt` remote on desktop, copy the files, and verify every encrypted file before deleting the unencrypted source:
  ```bash
  rclone copy GalleryDrive:MyLibrary AndroidCrypt:MyLibrary --progress --transfers 4 --checkers 8
  rclone cryptcheck GalleryDrive:MyLibrary AndroidCrypt:MyLibrary
  ```

## Set Mihon’s storage location

In Mihon, use **Select a folder** during onboarding or **More → Settings → Data and storage → Storage location**. Pick a dedicated `Mihon` folder under your RSAF remote, then tap **Use this folder → Allow**. Mihon creates its own `local`, `downloads`, and `autobackup` subfolders. For a quick read test, add a CBZ to `local/Series name/` and open it from Mihon’s **Browse → Sources → Local source**. [Full walkthrough](USER_GUIDE.md#first-time-setup) · [Mihon storage layout](https://mihon.app/docs/faq/storage)

With r28 or later, enable **Prefetch whole chapters in Mihon** in RSAF to fill the rest of an open CBZ on the phone. Mihon can keep using the same Drive folder. [Reader setup and r29 startup timing](USER_GUIDE.md#read-a-mihon-chapter-from-google-drive)

## Set EhViewer's download directory

In stock EhViewer 2.0.2.9, open **Settings → Download → Download location** and choose **Document**. In the system picker, open the RSAF remote, enter a dedicated subfolder, tap **Use this folder**, and grant access. Keep RSAF's option to add filename extensions enabled. Begin with a small gallery. Confirm it opens in EhViewer and appears in Drive after the transfer completes.

This redirects the selected gallery directory. EhViewer keeps its private database, settings and reader cache on-device. If you have an existing library, moving or switching a download directory may require EhViewer's own import/restore workflow. A tree grant is attached to its provider authority and path. Re-select the tree after reinstalling RSAF or changing the remote name.

## Day-to-day use

With an External OAuth project in Testing, Google's seven-day authorization expiry applies to the full Drive scope for both the phone-account flow and a desktop import. For phone authorization, repeat **Connect Google Drive** with the original remote name, account and folder ID when consent is requested. After a normal phone restart, unlock once and use your reader as usual. RSAF schedules recovery of eligible pending uploads when transfers are enabled and Android permits it. [Audience rules](https://support.google.com/cloud/answer/15549945) · [User guide and settings reference](USER_GUIDE.md)

To enable protected in-place updates where supported, open **Performance and cache → Test safe file replacement** and select a disposable subfolder of the managed Drive remote. This exercises a competing edit on a synthetic binary object. A positive result is tied to the configured Drive identity. Unverified or ambiguous replacements use conflict handling to preserve the remote original. Recheck after changing accounts or roots.

Balanced starts with 2 GiB. Storage Saver starts with 512 MiB and Low Latency with 5 GiB. Read the pending count before clearing cache, disconnecting an account or changing phones. While offline, already available bytes may be readable; uncached ranges and directory metadata can still need Drive. Android force-stop suspends automatic work until the app is explicitly opened again. For error-specific recovery, see [Troubleshooting](TROUBLESHOOTING.md).
