<!-- SPDX-License-Identifier: MIT -->
# Maintaining the fork

[繁體中文](UPSTREAM_CHANGES.zh-TW.md)

Patch 026 implements native range prefetch for Mihon. When updating rclone, exercise interrupted range reads, cache object refresh and active writers.

The starting point is RSAF v4.18 and rclone v1.76.0. Keep the upstream Git history and the pinned Go submodule. The Android namespace stays compatible with upstream source; the installed app and DocumentsProvider have their own identities.

| Change | Why it exists | Regression to run when updating |
|---|---|---|
| Application identity, universal output and signing | Coexist with upstream and support ARM64 and emulator installs | Check merged authorities and signing certificates, install both packages and update a signed fork without losing the tree grant |
| Native dependency patches and Go bridge | Acknowledged writes, safe metadata persistence, verified Drive commits and recovery criteria | Reapply patches to the exact pinned module; run upstream and custom cache, write-back and Drive tests |
| Performance controls, storage accounting and recovery scheduling | Full VFS cache for Drive, bounded uploads and useful diagnostics within Android execution limits | Exercise low space, open descriptors, pending data, pause, network change, restart, and reboot |
| Reader prefetch and offline covers (through r30) | Keep Mihon chapter ranges, EhViewer numbered pages and saved gallery covers available locally | With stock Mihon, record the first visible page and first background range request, then reopen a warmed page with Drive media blocked. With EhViewer, exercise a custom window over five pages and reopen saved covers after clearing the VFS cache. [Reader test results](VALIDATION.md#mihon-chapter-startup) |
| Phone authorization and redacted diagnostics | Support setup entirely on-device and produce shareable diagnostic summaries | Verify a new Android OAuth client plus renewed authorization after expiry; seed synthetic secrets and verify that exports omit them |
| SAF benchmark, build scripts and guides | Repeatable external-client measurements and a verifiable APK/source pairing | Build the probe, verify a generated workload, run CI from a clean clone and check all documentation links |

## Native changes

`tools/prepare-rclone.go` downloads the module pinned in `rcbridge/go.mod`, verifies its module and go.mod hashes against `go.sum`, applies `rcbridge/patches/*.patch` in filename order, and prepares the ignored directory `rcbridge/rclone-safety`. Gradle tracks the patch inputs. The Go module cache remains intact.

| Patch | Files and behavior to review during a rebase |
|---|---|
| `001-vfs-safety.patch` | VFS descriptors, cached ranges and dirty sidecars, protected eviction, upload admission, retry and recovery tests |
| `002-drive-safe-commit.patch` | Preallocated object IDs, reconciliation by hash, conditional binary updates and the synthetic media race test |
| `003-interrupted-writer.patch` | Review live cache handles, recovery eligibility and path visibility after discarding an interrupted local write. |
| `010-drive-oauth.patch` | A client factory for Android account-backed Drive remotes. Desktop token configurations keep rclone’s OAuth client. |
| `026-prefetch-clean-chapter-ranges.patch` | If a second reader refreshes the Drive object during a range request, RSAF discards that response. A matching Drive ID and fingerprint on a clean cache entry allow a fresh request for the gap. A replacement object, active writer or pending modification stops the operation. |

For source versions that include whole-chapter prefetch (r28 onward), also check the maximum speculative range size with normal foreground read-ahead enabled, cache capacity across open files and exclusion of dirty archives or active writers. In r29 check that opening a new chapter gives its foreground reads priority. [Mihon validation](VALIDATION.md#mihon-chapter-startup)

Run the native checks after `:app:prepareRclone` from the repository root.

```sh
(cd rcbridge && go test androidtransport.go androidaccount_test.go)
(cd rcbridge/rclone-safety && go test -timeout 10m ./vfs/vfscache ./vfs/vfscache/writeback ./backend/drive)
```

## Update procedure

1. Start with a clean working tree and retain the last known-good signed release. Run `git remote -v`; add `upstream` pointing to `https://github.com/chenxiaolong/RSAF.git` if missing. Your own GitHub repository normally uses `origin`.
2. Run `git fetch upstream --tags`, review the upstream changelog, and create an update branch. Inspect changes to the Android SDK levels, Gradle wrapper checksum, Go submodule, rclone version and VFS behavior. Merge the selected release tag on that branch.
3. Refresh submodules. Reapply each native patch against its original subsystem. A failed hunk is a reason to inspect the new implementation. Remove a patch when upstream implements and tests its guarantee.
4. Build the unmodified new baseline separately. Repeat the benchmarks and failure tests, including old cache metadata and stuck uploads from the previous fork version. Preserve application ID, provider authority and signing key.
5. Update the baseline report, test evidence and known limitations. Tag and package the verified commit. Protect the previous working release and avoid downgrading over a nonempty pending queue.

Routine maintenance is tied to upstream releases and Android/Drive changes. A dependency refresh that touches cache recovery, Android authorization or Drive upload preconditions warrants device testing even if the build passes. The runtime needs no hosted infrastructure.
