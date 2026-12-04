<!-- SPDX-License-Identifier: MIT -->
# Architecture and data integrity

[繁體中文](ARCHITECTURE.zh-TW.md)

This page describes how the public build handles Drive files, reader requests and the on-device cache.

The Android DocumentsProvider owns the SAF tree and proxy file descriptors. Kotlin forwards metadata, offset-based reads/writes and file mutations to an in-process Go bridge. rclone supplies the filesystem backend, directory cache, Drive transport and sparse VFS content cache. Private app storage holds the cache and encrypted configuration. No companion server is required.

```mermaid
flowchart LR
    Reader[EhViewer or Mihon] -->|granted Drive folder| P[DocumentsProvider]
    P -->|range I/O| V[rclone VFS]
    V --> D[Private payload and range metadata]
    V -->|fetch missing ranges| G[Google Drive]
    V -->|managed write-back| G
    S[Performance controls and recovery job] --> V
```

## Reading

The provider handles size queries and offset-based reads through proxy descriptors. The VFS retains downloaded byte ranges in sparse files in RSAF's private storage. Its directory cache serves repeated filename lookups. Expiring a directory listing can trigger a fresh lookup while the file's downloaded bytes remain available.

**Numbered page images.** The optional image predictor recognizes three consecutive numbered pages when the first successful foreground read on each read-only descriptor starts at offset zero. In r24 it uses the directory listing returned to that caller. From r25 it can also resolve the next numbered siblings on demand under the same grant. A single worker reads ahead one image at a time up to the chosen window. Overlapping predictions reuse completed work. EhViewer also manages its own in-app image preload. [Image and cover settings](PROFILES.md)

**Mihon chapters (r28 onward).** A read-only CBZ opened by stock Mihon can start a separate background worker. In r29 its first successful read starts a five-second grace period. Further startup reads extend the deadline as needed to leave one second of quiet. Opening another chapter also makes existing background work yield. Android reports file access to RSAF, while decoding and drawing happen inside Mihon. When the deadlines pass and foreground I/O is idle, the worker fills missing ranges of at most 256 KiB in the same private VFS file. Each step rechecks the reader's grant and connection settings. The native cache verifies that the archive is still clean and has no active writer before committing the bytes. The worker stops scheduling work for a chapter when Mihon releases its last descriptor. [Chapter settings](PROFILES.md#preload-a-mihon-cbz-chapter) · [First-page validation](VALIDATION.md#mihon-chapter-startup)

If a second reader refreshes the Drive object during a range request, RSAF discards that response. A matching Drive ID and fingerprint on a clean cache entry allow a fresh request for the gap. A replacement object, active writer or pending modification stops the operation.

**EhViewer download covers (r26 onward).** A separate index can retain existing `.thumb` files from the chosen library in private storage. EhViewer can read a saved cover after ordinary clean VFS data is evicted or its directory listing expires. Other media apps do not see these files through Android's media library. [Cover refresh and removal](PROFILES.md#keep-ehviewer-download-covers-on-the-device)

## Local acknowledgment and cloud completion

Local writes, filesystem synchronization, queue admission and a verified Drive commit are separate events. EhViewer can reopen a page immediately after closing its write stream. Cleanup must preserve open, dirty and uncertain files. File data protected by the app is still subject to Android app-data deletion and uninstall.

When a reader closes a complete cached file and renames it, eligible writes move to the new local name in a journaled operation. SAF can list and reopen that name while media uploads are queued. Replay after a restart uses the original Drive ID for any create request that may have reached the server. A subsequent save of gallery metadata may supersede an earlier sealed generation. RSAF records enough information to recognize its own previous bytes after an upload response is lost. Explicit deletion can release a closed, never-submitted temporary page. Open writers, partial data and unresolved conflicts retain their protections.

Reader-folder replacement backups are optional and bound to the selected Android storage connection. Where a verified in-place update is unavailable, RSAF can stage a new file outside the reader tree and move the unchanged original to the connection's `.rsaf-recovery` folder. The Drive server must enforce the metadata precondition. RSAF checks the original file ID, captured revision, fingerprint and unique path, and verifies the saved bytes and final location. Existing links and file-specific permissions follow the original ID into recovery. A genuine competing edit or an unverified guard keeps the write protected.

When the Drive v3 response lacks a usable validator, RSAF can read the v2 file ETag over the same account connection. It first matches the v2 and v3 file ID, version, path metadata, timestamp and content fingerprint. A disposable file must demonstrate that a stale request fails and a current request succeeds for the specific metadata operation. RSAF sends each validator back to the API that supplied it. A previously staged reader write can resume only in its selected folder, using its recorded IDs and the unchanged original. If an earlier build recorded no staging revision and the verified stage has a higher version, RSAF can leave that stage untouched and journal a fresh ID for the completed local bytes. Retries reuse this ID, check the old backup and re-read the new canonical file before clearing the pending write.

For binary Drive objects, a stable object identity allows retry reconciliation if the server commits an upload and its response is lost. Verification by Drive ID checks the actual name and parent. A commit also requires the remote byte count and checksum to match the local payload. Existing binary objects use a conditional multipart media update only after a user-initiated test proves the same endpoint rejects a stale edit and the newer content survives. Until then, an ambiguous replacement is retained as a conflict copy. Large resumable replacements also use this protection. The proof is stored privately and checked against the Drive identity, configured root and endpoint. Re-run the test after changing any of them.

A partial export copies the local file at its logical length. Sparse holes read as zeroes and there is no exported range map. After the owner reconciles a verified conflict externally, retry finalizes the protected entry only if the object at the original path matches the sealed local bytes. [Conflict recovery procedure](TROUBLESHOOTING.md#reconcile-a-verified-conflict-copy) · [Validation](VALIDATION.md)

For a recognized interrupted writer, the recovery screen can discard a single local edit. Confirmation binds the selected path to the payload and journal that RSAF checked. To make the change survive a crash, the app saves a small record in private storage before removing the selected bytes. Restart cleanup checks the identity of any remaining journal and preserves any replacement file. Android 15 prohibits ordinary apps from hard-linking files, including files they own, so this record uses ordinary file operations. [Android app-domain policy](https://android.googlesource.com/platform/system/sepolicy/+/refs/heads/android15-release/private/app_neverallows.te#105) · [User recovery procedure](TROUBLESHOOTING.md#resolve-an-interrupted-local-write)

## Scheduling and storage pressure

Participating direct Drive remotes use the selected file I/O profile. The app-wide sweep applies the budget and free-space reserve across every active and inactive rclone VFS cache. Open, dirty and uncertain entries stay protected when the sweep removes eligible clean files. Background jobs can resume work when the network and Android execution policy permit it. Force-stop, revoked consent and exhausted Drive storage can delay progress until the user acts.

## Permissions and privacy

Android grants clients access to a selected tree. The rclone configuration is encrypted under a Keystore-wrapped password. A phone-authorized remote obtains Google access tokens via Android's account authenticator; a desktop-imported remote uses rclone's refresh mechanism. The configured root folder limits the namespace exposed through SAF. Google's read/write authorization for arbitrary pre-existing files has broader scope. Diagnostic exports include only fixed event categories, counts, build/API versions and available space. Supported devices also report cumulative received and sent bytes for the app UID since boot. Subtract two exports from the same boot to measure traffic over a trial.
