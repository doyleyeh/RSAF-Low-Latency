// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"testing"

	rfs "github.com/rclone/rclone/fs"
	"github.com/rclone/rclone/fs/config"
	"github.com/rclone/rclone/vfs"
	"github.com/rclone/rclone/vfs/vfscache"
	"github.com/rclone/rclone/vfs/vfscommon"
	"github.com/stretchr/testify/require"
)

func recoverySandbox(t *testing.T) string {
	t.Helper()
	dir := t.TempDir()
	before, state, pause := config.GetCacheDir(), inactiveState.Load(), paused.Swap(true)
	require.NoError(t, config.SetCacheDir(dir))
	t.Cleanup(func() {
		require.NoError(t, config.SetCacheDir(before))
		inactiveState.Store(state)
		paused.Store(pause)
	})
	return dir
}

func recoveryPair(t *testing.T, dir, rel, bytes string, info vfscache.Info) string {
	t.Helper()
	raw, err := json.Marshal(info)
	require.NoError(t, err)
	for tree, b := range map[string][]byte{"vfs": []byte(bytes), "vfsMeta": raw} {
		p := filepath.Join(dir, tree, rel)
		require.NoError(t, os.MkdirAll(filepath.Dir(p), 0700))
		require.NoError(t, os.WriteFile(p, b, 0600))
	}
	key := sha256.Sum256([]byte(filepath.ToSlash(rel)))
	return hex.EncodeToString(key[:])
}

func recoverySnap(t *testing.T, id string) interruptedSnapshot {
	t.Helper()
	var fault RbError
	var result interruptedSnapshot
	raw := RbRecoverySnapshot(id, &fault)
	require.NotEmpty(t, raw, "errno %d", fault.Code)
	require.NoError(t, json.Unmarshal([]byte(raw), &result))
	return result
}

func TestDiscardOneColdInterruptedWriter(t *testing.T) {
	dir := recoverySandbox(t)
	info := vfscache.Info{Dirty: true, WriterOpen: true, Size: 4}
	a := recoveryPair(t, dir, "alpha/sub/page", "held", info)
	b := recoveryPair(t, dir, "beta/sub/page", "held", info)
	var list []recoveryEntry
	require.NoError(t, json.Unmarshal([]byte(RbRecoveryList()), &list))
	require.Len(t, list, 2)
	require.True(t, list[0].Discardable && list[1].Discardable)
	require.NotEqual(t, list[0].Location, list[1].Location)
	s := recoverySnap(t, a)
	hash := sha256.Sum256([]byte("held"))
	require.Equal(t, hex.EncodeToString(hash[:]), s.SHA256)
	require.Equal(t, "alpha:/sub/page", s.Location)
	var fault RbError
	require.False(t, RbRecoveryDiscard(b, s.Token, &fault))
	require.EqualValues(t, syscall.ESTALE, fault.Code)
	paused.Store(false)
	require.False(t, RbRecoveryDiscard(a, s.Token, &fault))
	require.EqualValues(t, syscall.EBUSY, fault.Code)
	paused.Store(true)
	recordOpen("alpha:sub/page", 1)
	require.False(t, RbRecoveryDiscard(a, s.Token, &fault))
	recordOpen("alpha:sub/page", -1)
	require.EqualValues(t, syscall.EBUSY, fault.Code)
	payload := filepath.Join(dir, "vfs", "alpha/sub/page")
	require.NoError(t, os.WriteFile(payload, []byte("edit"), 0600))
	require.False(t, RbRecoveryDiscard(a, s.Token, &fault))
	require.EqualValues(t, syscall.ESTALE, fault.Code)
	s = recoverySnap(t, a)
	meta := filepath.Join(dir, "vfsMeta", "alpha/sub/page")
	copy, err := os.ReadFile(meta)
	require.NoError(t, err)
	require.NoError(t, os.WriteFile(meta+".new", copy, 0600))
	require.NoError(t, os.Rename(meta+".new", meta))
	require.False(t, RbRecoveryDiscard(a, s.Token, &fault))
	require.EqualValues(t, syscall.ESTALE, fault.Code)
	s = recoverySnap(t, a)
	require.True(t, RbRecoveryDiscard(a, s.Token, &fault))
	require.NoFileExists(t, payload)
	require.NoFileExists(t, meta)
	require.FileExists(t, filepath.Join(dir, "vfsMeta/beta/sub/page"))
	remaining, err := os.ReadFile(filepath.Join(dir, "vfs/beta/sub/page"))
	require.NoError(t, err)
	require.Equal(t, "held", string(remaining))
	require.True(t, RbPerformanceBusy())
	require.True(t, RbRecoveryDiscard(b, recoverySnap(t, b).Token, &fault))
	require.False(t, RbPerformanceBusy())
}

func TestRefuseOtherRecoveryClasses(t *testing.T) {
	dir := recoverySandbox(t)
	for _, test := range []struct {
		name string
		info vfscache.Info
	}{
		{"sealed", vfscache.Info{Dirty: true, Size: 4}},
		{"clean", vfscache.Info{WriterOpen: true, Size: 4}},
		{"reserved", vfscache.Info{Dirty: true, WriterOpen: true, Size: 4, CommitID: "reserved"}},
		{"conflict", vfscache.Info{Dirty: true, WriterOpen: true, Size: 4, Issue: "conflict-copy"}},
	} {
		id := recoveryPair(t, dir, "remote/"+test.name, "held", test.info)
		var fault RbError
		require.Empty(t, RbRecoverySnapshot(id, &fault))
		require.False(t, RbRecoveryDiscard(id, "", &fault))
		require.FileExists(t, filepath.Join(dir, "vfs", "remote", test.name))
	}
}

func TestTornWriteRequiresVerifiedExport(t *testing.T) {
	checkTornWriteRequiresVerifiedExport(t, vfscache.Info{})
}

func TestTornFirstFillRequiresVerifiedExport(t *testing.T) {
	var info vfscache.Info
	require.NoError(t, json.Unmarshal([]byte(`{"PendingEmpty":{"ID":"reserved-empty-id","ModTime":"2024-06-03T05:06:07Z"}}`), &info))
	require.NotNil(t, info.PendingEmpty)
	checkTornWriteRequiresVerifiedExport(t, info)
}

func checkTornWriteRequiresVerifiedExport(t *testing.T, info vfscache.Info) {
	t.Helper()
	dir := recoverySandbox(t)
	info.Dirty, info.Editing, info.WriterOpen, info.Size = true, true, true, 4
	id := recoveryPair(t, dir, "reader/page", "extended", info)
	s := recoverySnap(t, id)
	require.True(t, s.NeedsBackup)
	var fault RbError
	require.False(t, RbRecoveryDiscard(id, s.Token, &fault))
	require.False(t, RbRecoveryDiscardWithBackup(id, s.Token, "different", &fault))
	require.True(t, RbPerformanceBusy())

	r, w, err := os.Pipe()
	require.NoError(t, err)
	defer r.Close()
	fd, err := syscall.Dup(int(w.Fd()))
	require.NoError(t, err)
	require.NoError(t, w.Close())
	require.True(t, RbRecoveryExport(id, fd, &fault), "export error %d", fault.Code)
	backup, err := io.ReadAll(r)
	require.NoError(t, err)
	require.Equal(t, []byte("extended"), backup)
	digest := sha256.Sum256(backup)
	require.True(t, RbRecoveryDiscardWithBackup(id, s.Token, hex.EncodeToString(digest[:]), &fault))
	require.False(t, RbPerformanceBusy())
}

func TestRecoveryOnlySchedulesSealedUploads(t *testing.T) {
	dir := recoverySandbox(t)
	recoveryPair(t, dir, "manual/page", "held", vfscache.Info{Dirty: true, WriterOpen: true, Size: 4})
	recoveryPair(t, dir, "torn/page", "extended", vfscache.Info{Dirty: true, Size: 4})
	recoveryPair(t, dir, "retry/page", "held", vfscache.Info{Dirty: true, Size: 4})
	recoveryPair(t, dir, "conflict/page", "held", vfscache.Info{Dirty: true, Size: 4, Issue: "conflict-copy"})
	recoveryPair(t, dir, "duplicate/page", "held", vfscache.Info{Dirty: true, Size: 4, Issue: "duplicate-name"})
	recoveryPair(t, dir, "preserved/page", "held", vfscache.Info{Dirty: true, Size: 4, Issue: "preserved-source"})
	recoveryPair(t, dir, "changed/page", "held", vfscache.Info{Dirty: true, Size: 4, Issue: "source-changed"})
	require.JSONEq(t, `["retry"]`, RbPerformanceRecoveryRemotes())
	require.JSONEq(t, `["changed","conflict","duplicate","preserved","retry"]`, RbPerformanceManualRetryRemotes())
}

func TestInterruptedDiscardRestart(t *testing.T) {
	for _, phase := range []string{"both", "torn-with-data", "payload-removed", "journal-replaced", "journal-edited", "new-payload", "invalid-receipt"} {
		t.Run(phase, func(t *testing.T) {
			dir := recoverySandbox(t)
			rel := "remote/page"
			id := recoveryPair(t, dir, rel, "held", vfscache.Info{Dirty: true, WriterOpen: true, Size: 4})
			data, meta, claim := filepath.Join(dir, "vfs", rel), filepath.Join(dir, "vfsMeta", rel), filepath.Join(dir, claimTree, rel)
			require.NoError(t, os.MkdirAll(filepath.Dir(claim), 0700))
			root, err := os.OpenRoot(dir)
			require.NoError(t, err)
			defer root.Close()
			snap, err := currentSnapshot(root, id, recoveryPayloads()[id])
			require.NoError(t, err)
			record := snap.journalReceipt
			if phase == "torn-with-data" || phase == "invalid-receipt" {
				record = record[:8]
			}
			require.NoError(t, writeReceipt(root, filepath.Join(claimTree, rel), record))
			mark, err := os.Lstat(claim)
			require.NoError(t, err)
			original, err := os.Lstat(meta)
			require.NoError(t, err)
			require.False(t, os.SameFile(mark, original))
			survived := phase == "both" || phase == "torn-with-data"
			if !survived {
				require.NoError(t, os.Remove(data))
			}
			switch phase {
			case "journal-replaced":
				// Keep even a byte-identical replacement at the same path.
				b, err := os.ReadFile(meta)
				require.NoError(t, err)
				require.NoError(t, os.WriteFile(meta+".next", b, 0600))
				require.NoError(t, os.Rename(meta+".next", meta))
			case "journal-edited":
				require.NoError(t, os.WriteFile(meta, []byte("changed in place"), 0600))
			case "new-payload":
				require.NoError(t, os.WriteFile(data, []byte("new file"), 0600))
				survived = true
			}
			require.NoError(t, finishDiscardClaims(dir))
			require.NoError(t, finishDiscardClaims(dir))
			require.NoFileExists(t, claim)
			if survived {
				require.FileExists(t, data)
			} else {
				require.NoFileExists(t, data)
			}
			if phase == "payload-removed" {
				require.NoFileExists(t, meta)
			} else {
				require.FileExists(t, meta)
			}
		})
	}
}

func TestInvalidDiscardClaimDoesNotBlockOtherEntries(t *testing.T) {
	dir := recoverySandbox(t)
	rel := "example/z-valid"
	recoveryPair(t, dir, rel, "held", vfscache.Info{Dirty: true, WriterOpen: true, Size: 4})
	meta, claim := filepath.Join(dir, "vfsMeta", rel), filepath.Join(dir, claimTree, rel)
	require.NoError(t, os.MkdirAll(filepath.Dir(claim), 0700))
	require.NoError(t, os.Link(meta, claim))
	require.NoError(t, os.Remove(filepath.Join(dir, "vfs", rel)))
	bad := filepath.Join(dir, claimTree, "example/a-invalid")
	require.NoError(t, os.Symlink(meta, bad))
	require.ErrorIs(t, finishDiscardClaims(dir), syscall.EINVAL)
	require.NoFileExists(t, meta)
	require.NoFileExists(t, claim)
	mark, err := os.Lstat(bad)
	require.NoError(t, err)
	require.NotZero(t, mark.Mode()&os.ModeSymlink)
}

func TestDiscardReusesFormerDirectoryName(t *testing.T) {
	dir := recoverySandbox(t)
	info := vfscache.Info{Dirty: true, Editing: true, Size: 1}
	id := recoveryPair(t, dir, "example/folder/child", "x", info)
	var fault RbError
	require.True(t, RbRecoveryDiscard(id, recoverySnap(t, id).Token, &fault))
	for _, tree := range []string{"vfs", "vfsMeta"} {
		require.NoError(t, os.Remove(filepath.Join(dir, tree, "example/folder")))
	}
	// Simulate a crash that retained the old empty claim directory hierarchy.
	require.NoError(t, os.MkdirAll(filepath.Join(dir, claimTree, "example/folder/old/empty"), 0700))
	id = recoveryPair(t, dir, "example/folder", "y", info)
	require.True(t, RbRecoveryDiscard(id, recoverySnap(t, id).Token, &fault))
	require.False(t, RbPerformanceBusy())
}

func TestLiveInterruptedDiscard(t *testing.T) {
	for _, failureAt := range []string{"none", "links", "resized", "vfs", "vfsMeta", "claim"} {
		t.Run(failureAt, func(t *testing.T) {
			dir := recoverySandbox(t)
			ctx := context.Background()
			f, err := rfs.NewFs(ctx, ":memory:discard-"+failureAt)
			require.NoError(t, err)
			opts := vfscommon.Opt
			opts.CacheMode = vfscommon.CacheModeFull
			opts.Links = failureAt == "links"
			cacheName := "page"
			if opts.Links {
				cacheName += rfs.LinkSuffix
			}
			opts.SafeWriteback, opts.InitiallyPaused = true, true
			opts.CachePollInterval = 0
			v := vfs.New(ctx, f, &opts)
			cachePrefix, err := filepath.Rel(filepath.Join(dir, "vfs"), v.DataCache().DataRoot())
			require.NoError(t, err)
			v.Shutdown()
			rel := filepath.Join(cachePrefix, cacheName)
			info := vfscache.Info{Dirty: true, WriterOpen: true, Size: 6}
			if failureAt == "resized" {
				info.Size = 4
			}
			id := recoveryPair(t, dir, rel, "writer", info)
			v = vfs.New(ctx, f, &opts)
			key := "fixture:"
			vfsInstances[key] = v
			t.Cleanup(func() { delete(vfsInstances, key); v.Shutdown() })
			c := v.DataCache()
			require.True(t, c.Protected(cacheName))
			root, err := v.Root()
			require.NoError(t, err)
			root.AddVirtual(cacheName, 6, false)
			require.NotEmpty(t, recoverySnap(t, id).Token)
			unpin := c.Pin(cacheName)
			var fault RbError
			require.Empty(t, RbRecoverySnapshot(id, &fault))
			unpin()
			if opts.Links {
				recordOpen(key+"page", 1)
				require.Empty(t, RbRecoverySnapshot(id, &fault))
				recordOpen(key+"page", -1)
				require.EqualValues(t, syscall.EBUSY, fault.Code)
			}
			if failureAt == "resized" {
				s := recoverySnap(t, id)
				require.True(t, s.NeedsBackup)
				require.False(t, RbRecoveryDiscard(id, s.Token, &fault))
				digest := sha256.Sum256([]byte("writer"))
				require.True(t, RbRecoveryDiscardWithBackup(id, s.Token, hex.EncodeToString(digest[:]), &fault))
			} else if failureAt == "none" || opts.Links {
				require.True(t, RbRecoveryDiscard(id, recoverySnap(t, id).Token, &fault), "errno %d", fault.Code)
			} else {
				injected := false
				err = selectedInterrupted(id, true, func(local *os.Root, e *persistedEntry) error {
					s, err := currentSnapshot(local, id, e)
					if err != nil {
						return err
					}
					return discardLocal(local, e.rel, s.journalReceipt, func(r *os.Root, p string) error {
						afterUnlink := false
						if _, stat := r.Lstat(filepath.Join("vfs", rel)); errors.Is(stat, os.ErrNotExist) {
							afterUnlink = true
						}
						target := strings.Split(filepath.ToSlash(p), "/")[0]
						if target == claimTree {
							target = "claim"
						}
						if afterUnlink && target == failureAt && !injected {
							injected = true
							return syscall.EIO
						}
						return syncDirectory(r, p)
					})
				})
				require.True(t, injected)
				require.ErrorIs(t, err, syscall.EINPROGRESS)
			}
			require.False(t, c.Protected(cacheName))
			_, err = v.Stat("page")
			require.ErrorIs(t, err, os.ErrNotExist)
			require.Empty(t, c.Queue()["queue"])
			require.NoError(t, finishDiscardClaims(dir))
			require.False(t, RbPerformanceBusy())
			_, err = f.NewObject(ctx, cacheName)
			require.ErrorIs(t, err, rfs.ErrorObjectNotFound)
		})
	}
}
