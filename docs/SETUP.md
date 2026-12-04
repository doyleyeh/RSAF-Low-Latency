<!-- SPDX-License-Identifier: MIT -->
# Connect Google Drive to Mihon and other Android apps

[繁體中文](SETUP.zh-TW.md)

## Install

Install an APK from a source you trust, or [build it yourself](../README.md#build-from-source). Use the ARM64 APK on a modern ARM64 phone, or a universal APK for any supported architecture. Android may ask you to allow installation from the file manager used to open it. For a distributed APK, compare its SHA-256 with the checksum supplied by the distributor. Android SDK Build Tools can show the signing certificate with `apksigner verify --print-certs filename.apk`. An in-place update requires the same package name and signing identity.

## Phone-only authorization

**Installing an APK its maintainer has already registered?** Open **Connect Google Drive**, enter a remote name and optional folder ID, then choose your account and approve access. You can skip the Cloud Console steps. Google applies the OAuth project's audience and test-user settings.

**Publishing your own signed APK?** Complete the registration below once for that package and signing key. You may reuse a Google Cloud project you control. Future upgrades signed with the same key retain that identity. A phone displays `UNREGISTERED_ON_API_CONSOLE` when Google cannot recognize the installed app. rclone is retiring its shared Drive client, so new desktop configurations also need a registered client. A working encrypted desktop configuration can be imported directly. [Google's Android client registration](https://developers.google.com/android/guides/client-auth) · [rclone's shared-client notice](https://rclone.org/drive/#making-your-own-client-id)

For an APK you will use only with your own Google account, tap **Set up this signed APK → Personal mode setup**. Google can create the project and client together. Choose **Android**, enter the package and SHA-1 shown in the app, and complete Google's form. Enable the Drive API for that project if needed. Return to RSAF and choose your account. A Personal mode project is limited to its creator. Sharing the source on GitHub is compatible with personal use. A release intended to authorize other people's accounts needs a separate audience configuration. [Personal setup](https://console.cloud.google.com/auth/overview/personal) · [Google's Personal mode instructions](https://support.google.com/cloud/answer/15544987)

For a shared release or an existing project, use the following procedure.

1. In your own Google Cloud project, [enable the Google Drive API](https://console.cloud.google.com/apis/library/drive.googleapis.com). If Google Auth Platform is new, complete its Branding and Audience setup. For an external project in Testing, add the account you will use to **Audience → Test users**. Under **Data Access**, declare the Drive read/write scope `https://www.googleapis.com/auth/drive`. For an app that accesses your own account, see Google's [audience guidance](https://support.google.com/cloud/answer/13464323).
2. Open **RSAF Low-Latency → Connect Google Drive**. Tap **Set up this signed APK** to see the installed package and SHA-1. In [Google Auth Platform → Clients](https://console.cloud.google.com/auth/clients), choose **Create client → Android**. Register that package and SHA-1 pair and save the client. Debug and release installs use different pairs. A given pair may already belong to an existing Cloud project. For an independently registered build, use your own signing key.
3. Enter a new remote name, for example `GalleryDrive`. To share only your gallery library with SAF, enter the ID from the library's Drive folder URL. Select your Google account and approve Drive access. Arbitrary pre-existing files require the full Drive read/write scope. The folder setting restricts the filesystem RSAF exposes.
4. Open the Android Files picker and browse the new remote. Check a file previously created outside RSAF. The phone path uses the device's Google account authenticator. Reopen **Connect Google Drive** with the same remote, account and folder after revoked consent. Never post credentials, tokens or an exported rclone configuration in an issue.

## Desktop authorization and private import

1. Install [rclone](https://rclone.org/downloads/) on a PC you control. Use `rclone config` to create a Drive remote with your personal **Desktop** OAuth client. Set the desired root folder ID in the advanced options. Use ordinary browser consent. Set a configuration password in the rclone config menu before transferring the file.
2. Test one pre-existing gallery with `rclone lsf GalleryDrive:`. Use `rclone config file` to find the configuration. It can contain credentials for every remote it defines. Prefer a dedicated configuration holding only the remote you intend to import.
3. Transfer the encrypted file privately to the phone. In RSAF use **Import configuration**, select the file and enter the password on the device. Import replaces the current remote configuration. Export a protected copy of your current configuration beforehand. Imports can be blocked when local writes need recovery.
4. Confirm the folder opens in the Android picker. Store the original encrypted file and its password separately. RSAF wraps its internal config encryption password using Android Keystore. A raw copy of another installation's app data will not transfer that key.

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
