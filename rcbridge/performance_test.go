// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"syscall"
	"testing"
	"time"

	"github.com/rclone/rclone/fs/config"
	"github.com/rclone/rclone/lib/diskusage"
	"github.com/rclone/rclone/lib/ranges"
	"github.com/rclone/rclone/vfs/vfscache"
	"github.com/rclone/rclone/vfs/vfscommon"
)

func TestPendingLocalUploadBlocksRebindingAndCleanup(t *testing.T) {
	root := t.TempDir()
	old := config.GetCacheDir()
	if err := config.SetCacheDir(root); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = config.SetCacheDir(old) })
	for _, dir := range []string{"vfs", "vfsMeta"} {
		if err := os.MkdirAll(filepath.Join(root, dir, "legacy"), 0700); err != nil {
			t.Fatal(err)
		}
	}
	p := filepath.Join(root, "vfs", "legacy", "page")
	want := []byte("only copy")
	if err := os.WriteFile(p, want, 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "vfsMeta", "legacy", "page"), []byte("{\"Dirty\":true,\"Size\":9}"), 0600); err != nil {
		t.Fatal(err)
	}
	if !RbPerformanceBusy() {
		t.Fatal("pending inactive remote not protected")
	}
	var failure RbError
	if RbConfigLoad(true, &failure) || failure.Code != int(syscall.EBUSY) {
		t.Fatal("replacement not blocked")
	}
	if !RbPerformanceAction("clearSafe", &failure) {
		t.Fatal("safe clear failed")
	}
	got, err := os.ReadFile(p)
	if err != nil || string(got) != string(want) {
		t.Fatal("pending bytes changed")
	}
}
func TestManagedProfilesUseFullDiskCache(t *testing.T) {
	spec := getPerformanceSpec()
	for _, mode := range []string{"off", "minimal", "writes", "full"} {
		custom := vfsOverrides{"vfs_cache_mode": mode}
		opts, err := getVfsOpts(custom)
		if err != nil {
			t.Fatal(err)
		}
		configureDriveOpts(&opts, custom, spec)
		if err := validateDriveOpts(&opts); (mode == "full") != (err == nil) {
			t.Fatalf("unsafe cache mode accepted: %s", mode)
		}
	}
	opts, err := getVfsOpts(nil)
	if err != nil {
		t.Fatal(err)
	}
	configureDriveOpts(&opts, nil, spec)
	if opts.CacheMode != vfscommon.CacheModeFull || !opts.SafeWriteback {
		t.Fatal("default profile was not durable")
	}
}

func TestInactiveSweepStopsWhenReserveIsMet(t *testing.T) {
	root := t.TempDir()
	oldRoot := config.GetCacheDir()
	oldState := inactiveState.Load()
	if err := config.SetCacheDir(root); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = config.SetCacheDir(oldRoot); inactiveState.Store(oldState) })
	for _, folder := range []string{"vfs", "vfsMeta"} {
		if err := os.MkdirAll(filepath.Join(root, folder, "cold"), 0700); err != nil {
			t.Fatal(err)
		}
	}
	for i, name := range []string{"oldest", "newer"} {
		data := []byte("test")
		if err := os.WriteFile(filepath.Join(root, "vfs", "cold", name), data, 0600); err != nil {
			t.Fatal(err)
		}
		info := vfscache.Info{Size: int64(len(data)), Rs: ranges.Ranges{{Pos: 0, Size: int64(len(data))}},
			ATime: time.Unix(int64(i+1), 0), Fingerprint: "verified"}
		meta, err := json.Marshal(info)
		if err != nil {
			t.Fatal(err)
		}
		if err = os.WriteFile(filepath.Join(root, "vfsMeta", "cold", name), meta, 0600); err != nil {
			t.Fatal(err)
		}
	}

	// The oldest four-byte file alone fills an exact four-byte shortfall.
	reserve := getPerformanceSpec().MinFreeBytes
	if reserve < 4 {
		t.Fatal("test needs a nonzero reserve")
	}
	sweepWithDiskUsage(false, func(string) (diskusage.Info, error) { return diskusage.Info{Available: uint64(reserve - 4)}, nil })
	for _, tree := range []string{"vfs", "vfsMeta"} {
		if _, err := os.Stat(filepath.Join(root, tree, "cold", "oldest")); !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("oldest %s was not removed: %v", tree, err)
		}
		if _, err := os.Stat(filepath.Join(root, tree, "cold", "newer")); err != nil {
			t.Fatalf("newer %s should remain after reserve is met: %v", tree, err)
		}
	}
}
