// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"github.com/rclone/rclone/fs"
	"github.com/rclone/rclone/fs/cache"
	"github.com/rclone/rclone/fs/config"
	"github.com/rclone/rclone/lib/diskusage"
	"github.com/rclone/rclone/lib/ranges"
	"github.com/rclone/rclone/vfs/vfscache"
	"github.com/rclone/rclone/vfs/vfscommon"
	"github.com/stretchr/testify/require"
)

func TestPrefetchWindowAcceptsNonnegativeValues(t *testing.T) {
	spec := getPerformanceSpec()
	for _, window := range []int{0, 1, 5, 17, 100000} {
		spec.PrefetchWindow = window
		require.True(t, spec.valid(), "window %d", window)
	}
	spec.PrefetchWindow = -1
	require.False(t, spec.valid())
}

type countedMediaFs struct {
	fs.Fs
	opens atomic.Int32
	lists atomic.Int32
}

type countedMediaObject struct {
	fs.Object
	parent *countedMediaFs
}

func (o countedMediaObject) Open(ctx context.Context, options ...fs.OpenOption) (io.ReadCloser, error) {
	o.parent.opens.Add(1)
	return o.Object.Open(ctx, options...)
}

func (f *countedMediaFs) List(ctx context.Context, dir string) (fs.DirEntries, error) {
	f.lists.Add(1)
	entries, err := f.Fs.List(ctx, dir)
	for i, e := range entries {
		if obj, ok := e.(fs.Object); ok {
			entries[i] = countedMediaObject{obj, f}
		}
	}
	return entries, err
}

func (f *countedMediaFs) NewObject(ctx context.Context, name string) (fs.Object, error) {
	obj, err := f.Fs.NewObject(ctx, name)
	if err != nil {
		return nil, err
	}
	return countedMediaObject{obj, f}, nil
}

func TestStockDriveCoverReopenReusesDirectoryAndMedia(t *testing.T) {
	storageTestConfig(t)
	const section, remote, cover = "Gallery", "Gallery:", "album/.thumb"
	dir := t.TempDir()
	require.NoError(t, os.Mkdir(filepath.Join(dir, "album"), 0700))
	source := filepath.Join(dir, cover)
	require.NoError(t, os.WriteFile(source, []byte("original"), 0600))
	backend, err := fs.NewFs(context.Background(), dir)
	require.NoError(t, err)
	f := &countedMediaFs{Fs: backend}
	cache.Put(remote, f)
	store := config.Data()
	store.SetValue(section, "type", "drive")
	store.SetValue(section, "rsaf:performance_disabled", "true")
	store.SetValue(section, "rsaf:prefetch_with_stock_writes", "true")
	store.SetValue(section, rsafVfsPrefix+"vfs_handle_caching", "0s")

	read := func() string {
		var fault RbError
		entry := RbDocStat(remote+cover, &fault)
		require.NotNil(t, entry, "%v", fault)
		h := RbDocOpen(remote+cover, os.O_RDONLY, 0, &fault)
		require.NotNil(t, h, "%v", fault)
		defer func() { require.True(t, h.Close(&fault), "%v", fault) }()
		buf := make([]byte, entry.Size)
		require.Equal(t, len(buf), h.ReadAt(buf, len(buf), 0, &fault))
		return string(buf)
	}
	require.Equal(t, "original", read())
	lists, opens := f.lists.Load(), f.opens.Load()
	require.Positive(t, lists)
	require.Positive(t, opens)
	// The stock mount's 5s directory lifetime used to discard metadata between visits.
	time.Sleep(5100 * time.Millisecond)
	require.Equal(t, "original", read())
	require.Equal(t, lists, f.lists.Load(), "relisted gallery for already cached cover")
	require.Equal(t, opens, f.opens.Load(), "redownloaded unchanged cover")

	require.NoError(t, os.WriteFile(source, []byte("replacement"), 0600))
	invalidateDocument(remote + cover)
	require.Equal(t, "replacement", read())
	require.Greater(t, f.lists.Load(), lists)
	require.Greater(t, f.opens.Load(), opens)

	// A remote can choose a shorter lifetime and rely on expiration instead of polling.
	store.SetValue(section, rsafVfsPrefix+"dir_cache_time", "50ms")
	store.SetValue(section, rsafVfsPrefix+"poll_interval", "0s")
	RbCacheClearRemote(remote, false)
	cache.Put(remote, f)
	v, err := getVfs(remote)
	require.NoError(t, err)
	require.Equal(t, fs.Duration(50*time.Millisecond), v.Opt.DirCacheTime)
	require.Zero(t, v.Opt.PollInterval)
	require.Equal(t, "replacement", read())
	require.NoError(t, os.Remove(source))
	require.Eventually(t, func() bool {
		var fault RbError
		return RbDocStat(remote+cover, &fault) == nil && fault.Code == int(syscall.ENOENT)
	}, time.Second, 20*time.Millisecond)
}

func TestStockDrivePrefetchReusesMediaAndOverwritesNormally(t *testing.T) {
	storageTestConfig(t)
	paused.Store(false)
	const section, remote, page = "Reader", "Reader:", "002.webp"
	backendDir := t.TempDir()
	source := filepath.Join(backendDir, page)
	require.NoError(t, os.WriteFile(source, []byte("page data"), 0600))
	actual, err := fs.NewFs(context.Background(), backendDir)
	require.NoError(t, err)
	f := &countedMediaFs{Fs: actual}
	cache.Put(remote, f)
	store := config.Data()
	store.SetValue(section, "type", "drive")
	store.SetValue(section, rsafVfsPrefix+"vfs_handle_caching", "0s")
	store.SetValue(section, "rsaf:performance_disabled", "true")
	store.SetValue(section, "rsaf:prefetch_with_stock_writes", "true")
	// A dirty item in the previous managed cache must never be replayed by a stock writer.
	recoveryPair(t, config.GetCacheDir(), section+"/uncommitted", "protected", vfscache.Info{Size: 9, Dirty: true, Issue: "conflict-copy"})
	v, err := getVfs(remote)
	require.NoError(t, err)
	require.Equal(t, vfscommon.CacheModeFull, v.Opt.CacheMode)
	require.False(t, v.Opt.SafeWriteback)
	require.Zero(t, v.Opt.WriteBack)
	require.Empty(t, v.Opt.ReaderBackupFolders)
	require.True(t, RbPerformanceCanPrefetch(remote+page))
	var fault RbError
	read := func(speculative bool) {
		h := RbDocOpen(remote+page, os.O_RDONLY, 0, &fault)
		require.NotNil(t, h, "%v", fault)
		if speculative {
			h.MarkSpeculative()
		}
		buf := make([]byte, 9)
		require.Equal(t, len(buf), h.ReadAt(buf, len(buf), 0, &fault))
		require.Equal(t, "page data", string(buf))
		require.True(t, h.Close(&fault))
	}
	read(true)
	opens := f.opens.Load()
	require.Positive(t, opens)
	read(false)
	require.Equal(t, opens, f.opens.Load(), "foreground read downloaded previously prefetched media")
	h := RbDocOpen(remote+page, os.O_WRONLY|os.O_TRUNC, 0, &fault)
	require.NotNil(t, h, "%v", fault)
	data := []byte("updated media")
	require.Equal(t, len(data), h.WriteAt(data, len(data), 0, &fault))
	require.True(t, h.Close(&fault), "%v", fault)
	stored, err := os.ReadFile(source)
	require.NoError(t, err)
	require.Equal(t, data, stored)
	files, err := os.ReadDir(backendDir)
	require.NoError(t, err)
	require.Len(t, files, 1)
	require.FileExists(t, filepath.Join(config.GetCacheDir(), "vfs", section, "uncommitted"))
	require.True(t, busyRemote(remote))
}

func TestStockDrivePrefetchRespectsOptionsAndActiveHandles(t *testing.T) {
	storageTestConfig(t)
	paused.Store(false)
	const section, remote = "Reader", "Reader:"
	dir := t.TempDir()
	require.NoError(t, os.WriteFile(filepath.Join(dir, "page"), []byte("abc"), 0600))
	f, err := fs.NewFs(context.Background(), dir)
	require.NoError(t, err)
	cache.Put(remote, f)
	store := config.Data()
	store.SetValue(section, "type", "drive")
	store.SetValue(section, rsafVfsPrefix+"vfs_handle_caching", "0s")
	store.SetValue(section, "rsaf:performance_disabled", "true")
	store.SetValue(section, rsafVfsPrefix+"vfs_cache_mode", "full")
	before, err := getVfs(remote)
	require.NoError(t, err)
	require.False(t, RbPerformanceCanPrefetch(remote+"page"), "plain stock full cache is not an opt-in")
	var fault RbError
	h := RbDocOpen(remote+"page", os.O_RDONLY, 0, &fault)
	require.NotNil(t, h)
	store.SetValue(section, "rsaf:prefetch_with_stock_writes", "true")
	for _, kind := range []string{"alias", "crypt", "local"} {
		store.SetValue("Other", "type", kind)
		store.SetValue("Other", "rsaf:performance_disabled", "true")
		store.SetValue("Other", "rsaf:prefetch_with_stock_writes", "true")
		require.Equal(t, stockDrive, driveModeFor("Other:"))
	}
	during, err := getVfs(remote)
	require.NoError(t, err)
	require.Same(t, before, during)
	require.False(t, RbPerformanceCanPrefetch(remote+"page"))
	require.True(t, h.Close(&fault))
	after, err := getVfs(remote)
	require.NoError(t, err)
	require.NotSame(t, before, after)
	require.True(t, RbPerformanceCanPrefetch(remote+"page"))
	for _, guard := range []*atomic.Bool{&paused, &offline, &metered} {
		old := guard.Swap(true)
		require.False(t, RbPerformanceCanPrefetch(remote+"page"))
		guard.Store(old)
	}
	store.SetValue(section, rsafVfsPrefix+"vfs_cache_mode", "writes")
	RbCacheClearRemote(remote, false)
	cache.Put(remote, f)
	limited, err := getVfs(remote)
	require.NoError(t, err)
	require.Equal(t, vfscommon.CacheModeWrites, limited.Opt.CacheMode)
	require.False(t, limited.Opt.SafeWriteback)
	require.False(t, RbPerformanceCanPrefetch(remote+"page"))
}

func TestRetiredReadCacheCannotOverwriteNewWriterJournal(t *testing.T) {
	storageTestConfig(t)
	const section, remote = "GraceDrive", "GraceDrive:"
	dir := t.TempDir()
	require.NoError(t, os.WriteFile(filepath.Join(dir, "page"), []byte("original"), 0600))
	backend, err := fs.NewFs(context.Background(), dir)
	require.NoError(t, err)
	cache.Put(remote, backend)
	config.Data().SetValue(section, "type", "drive")
	config.Data().SetValue(section, rsafVfsPrefix+"vfs_handle_caching", "1s")
	var fault RbError
	old, err := getVfs(remote)
	require.NoError(t, err)
	reader := RbDocOpen(remote+"page", os.O_RDONLY, 0, &fault)
	require.NotNil(t, reader)
	buf := make([]byte, 8)
	require.Equal(t, len(buf), reader.ReadAt(buf, len(buf), 0, &fault))
	require.True(t, reader.Close(&fault))
	require.False(t, instanceBusy(remote, old), "a clean read grace is not a pending edit")

	specMu.Lock()
	previous := performance
	performance.ReadAheadBytes++
	specMu.Unlock()
	t.Cleanup(func() { specMu.Lock(); performance = previous; specMu.Unlock() })
	next, err := getVfs(remote)
	require.NoError(t, err)
	require.NotSame(t, old, next)
	require.Equal(t, old.DataCache().DataRoot(), next.DataCache().DataRoot())
	writer := RbDocOpen(remote+"page", os.O_RDWR|os.O_TRUNC, 0, &fault)
	require.NotNil(t, writer)
	defer writer.Close(&fault)
	data := []byte("new acknowledged generation")
	require.Equal(t, len(data), writer.WriteAt(data, len(data), 0, &fault))
	require.True(t, writer.Flush(&fault))
	requireWriterJournalSurvivesReadGrace(t, next.DataCache(), "page", len(data), true)
}

func TestRemovedPrefetchedPageCannotOverwriteReplacementJournal(t *testing.T) {
	storageTestConfig(t)
	paused.Store(false)
	const section, remote, page = "RemovedPage", "RemovedPage:", "002.webp"
	dir := t.TempDir()
	source := filepath.Join(dir, page)
	original := []byte("original")
	require.NoError(t, os.WriteFile(source, original, 0600))
	backend, err := fs.NewFs(context.Background(), dir)
	require.NoError(t, err)
	cache.Put(remote, backend)
	store := config.Data()
	store.SetValue(section, "type", "drive")
	store.SetValue(section, "rsaf:performance_disabled", "true")
	store.SetValue(section, "rsaf:prefetch_with_stock_writes", "true")
	store.SetValue(section, rsafVfsPrefix+"vfs_handle_caching", "1s")
	v, err := getVfs(remote)
	require.NoError(t, err)
	require.True(t, RbPerformanceCanPrefetch(remote+page))
	require.False(t, v.Opt.SafeWriteback)
	var fault RbError
	reader := RbDocOpen(remote+page, os.O_RDONLY, 0, &fault)
	require.NotNil(t, reader)
	reader.MarkSpeculative()
	read := make([]byte, len(original))
	require.Equal(t, len(read), reader.ReadAt(read, len(read), 0, &fault))
	require.Equal(t, original, read)
	require.True(t, reader.Close(&fault))
	require.True(t, RbDocRemove(remote+page, false, &fault))
	data := []byte("new acknowledged generation")
	func() {
		writer := RbDocOpen(remote+page, os.O_CREATE|os.O_RDWR|os.O_TRUNC, 0600, &fault)
		require.NotNil(t, writer)
		defer func() { require.True(t, writer.Close(&fault)) }()
		require.Equal(t, len(data), writer.WriteAt(data, len(data), 0, &fault))
		require.True(t, writer.Flush(&fault))
		requireWriterJournalSurvivesReadGrace(t, v.DataCache(), page, len(data), false)
	}()
	stored, err := os.ReadFile(source)
	require.NoError(t, err)
	require.Equal(t, data, stored)
}

func requireWriterJournalSurvivesReadGrace(t *testing.T, c *vfscache.Cache, page string, size int, writerOpen bool) {
	t.Helper()
	rel, err := filepath.Rel(filepath.Join(config.GetCacheDir(), "vfs"), c.DataRoot())
	require.NoError(t, err)
	assertJournal := func() {
		t.Helper()
		raw, err := os.ReadFile(filepath.Join(config.GetCacheDir(), "vfsMeta", rel, page))
		require.NoError(t, err)
		var journal vfscache.Info
		require.NoError(t, json.Unmarshal(raw, &journal))
		require.True(t, journal.Dirty)
		require.Equal(t, writerOpen, journal.WriterOpen)
		require.EqualValues(t, size, journal.Size)
	}
	assertJournal()
	time.Sleep(1100 * time.Millisecond)
	assertJournal()
}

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

func TestColdEmptyCleanCacheEntryDoesNotBlockModeChange(t *testing.T) {
	root := recoverySandbox(t)
	const rel = "Reader/033.tmp"
	recoveryPair(t, root, rel, "", vfscache.Info{Size: 0})
	recoveryPair(t, root, "Reader/032.webp", "keep", vfscache.Info{Size: 4, Fingerprint: "verified", Rs: ranges.Ranges{{Pos: 0, Size: 4}}})
	require.False(t, RbPerformanceBusy(), "an empty verified-clean journal has no write to protect")
	require.JSONEq(t, "[]", RbRecoveryList())
	sweepWithDiskUsage(false, func(string) (diskusage.Info, error) { return diskusage.Info{Available: 1 << 40}, nil })
	require.NoFileExists(t, filepath.Join(root, "vfs", rel))
	require.NoFileExists(t, filepath.Join(root, "vfsMeta", rel))
	require.FileExists(t, filepath.Join(root, "vfs", "Reader", "032.webp"))
	require.False(t, busyRemote("Reader:"))
}

func TestOtherEmptyCacheEntriesStayProtected(t *testing.T) {
	root := recoverySandbox(t)
	for _, tc := range []struct {
		name string
		info vfscache.Info
		data string
	}{
		{"dirty", vfscache.Info{Dirty: true}, ""},
		{"old-commit", vfscache.Info{CommitID: "reserved"}, ""},
		{"source", vfscache.Info{RenameFrom: "elsewhere"}, ""},
		{"size-mismatch", vfscache.Info{Size: 1}, ""},
		{"nonempty", vfscache.Info{Size: 1}, "x"},
	} {
		recoveryPair(t, root, "Reader/"+tc.name, tc.data, tc.info)
	}
	require.NoError(t, os.WriteFile(filepath.Join(root, "vfs", "Reader", "orphan"), nil, 0600))
	recoveryPair(t, root, "Reader/unknown", "", vfscache.Info{})
	require.NoError(t, os.WriteFile(filepath.Join(root, "vfsMeta", "Reader", "unknown"),
		[]byte(`{"Size":0,"Dirty":false,"Rs":null,"Fingerprint":"","FutureIntent":"retained"}`), 0600))
	require.True(t, RbPerformanceBusy())
	require.Len(t, recoveryPayloads(), 7)
	var fault RbError
	require.True(t, RbPerformanceAction("clearSafe", &fault))
	for _, name := range []string{"dirty", "old-commit", "source", "size-mismatch", "nonempty", "orphan", "unknown"} {
		require.FileExists(t, filepath.Join(root, "vfs", "Reader", name))
	}
}

func TestCryptOnDriveUsesStockPrefetchModeNotManagedDrive(t *testing.T) {
	storageTestConfig(t)
	store := config.Data()
	store.SetValue("RawDrive", "type", "drive")
	store.SetValue("DriveAlias", "type", "alias")
	store.SetValue("DriveAlias", "remote", "RawDrive:Vault")
	store.SetValue("VaultCrypt", "type", "crypt")
	store.SetValue("VaultCrypt", "remote", "DriveAlias:Media")
	store.SetValue("DirectCrypt", "type", "crypt")
	store.SetValue("DirectCrypt", "remote", "RawDrive:Direct")
	store.SetValue("LocalDir", "type", "local")
	store.SetValue("LocalCrypt", "type", "crypt")
	store.SetValue("LocalCrypt", "remote", "LocalDir:/tmp")
	store.SetValue("InlineCrypt", "type", "crypt")
	store.SetValue("InlineCrypt", "remote", ":drive:Media")
	store.SetValue("CycleA", "type", "crypt")
	store.SetValue("CycleA", "remote", "CycleB:")
	store.SetValue("CycleB", "type", "crypt")
	store.SetValue("CycleB", "remote", "CycleA:")

	// 9-hop chain: TooDeepCrypt -> Hop1 -> ... -> Hop8 -> RawDrive (depth > 8).
	prev := "TooDeepCrypt"
	for i := 1; i <= 8; i++ {
		next := fmt.Sprintf("Hop%d", i)
		store.SetValue(prev, "type", "crypt")
		store.SetValue(prev, "remote", next+":")
		prev = next
	}
	store.SetValue(prev, "type", "crypt")
	store.SetValue(prev, "remote", "RawDrive:")

	// 8-hop chain: MaxDepthCrypt -> MaxHop1 -> ... -> MaxHop7 -> RawDrive (depth == 8).
	prev = "MaxDepthCrypt"
	for i := 1; i <= 7; i++ {
		next := fmt.Sprintf("MaxHop%d", i)
		store.SetValue(prev, "type", "crypt")
		store.SetValue(prev, "remote", next+":")
		prev = next
	}
	store.SetValue(prev, "type", "crypt")
	store.SetValue(prev, "remote", "RawDrive:")

	require.Equal(t, "direct", RbRemoteDriveBacking("RawDrive:"))
	require.Equal(t, "direct", RbRemoteDriveBacking("RawDrive"))
	require.Equal(t, "crypt_drive", RbRemoteDriveBacking("DirectCrypt:"))
	require.Equal(t, "crypt_drive", RbRemoteDriveBacking("DirectCrypt"))
	require.Equal(t, "crypt_drive", RbRemoteDriveBacking("VaultCrypt:"))
	require.Equal(t, "crypt_drive", RbRemoteDriveBacking("MaxDepthCrypt:"))
	require.Equal(t, "", RbRemoteDriveBacking("LocalCrypt:"))
	require.Equal(t, "", RbRemoteDriveBacking("DriveAlias:"))
	require.Equal(t, "", RbRemoteDriveBacking("InlineCrypt:"))
	require.Equal(t, "", RbRemoteDriveBacking("CycleA:"))
	require.Equal(t, "", RbRemoteDriveBacking("TooDeepCrypt:"))
	require.Equal(t, "", RbRemoteDriveBacking(""))
	require.Equal(t, "", RbRemoteDriveBacking("Missing:"))

	require.Equal(t, stockDrive, driveModeFor("VaultCrypt:"))
	require.False(t, managesDrive("VaultCrypt:"))

	store.SetValue("VaultCrypt", "rsaf:performance_disabled", "false")
	require.Equal(t, stockDrive, driveModeFor("VaultCrypt:"))
	require.False(t, managesDrive("VaultCrypt:"))

	store.SetValue("VaultCrypt", "rsaf:prefetch_with_stock_writes", "true")
	require.Equal(t, prefetchStockDrive, driveModeFor("VaultCrypt:"))
	require.False(t, managesDrive("VaultCrypt:"))

	store.SetValue("LocalCrypt", "rsaf:prefetch_with_stock_writes", "true")
	require.Equal(t, stockDrive, driveModeFor("LocalCrypt:"))
}

func TestCryptOnDriveStockPrefetchEnablesFullReadCacheAndPrefetch(t *testing.T) {
	storageTestConfig(t)
	paused.Store(false)
	const section, remote, page = "VaultCrypt", "VaultCrypt:", "001.jpg"
	backendDir := t.TempDir()
	require.NoError(t, os.WriteFile(filepath.Join(backendDir, page), []byte("image"), 0600))
	backend, err := fs.NewFs(context.Background(), backendDir)
	require.NoError(t, err)
	cache.Put(remote, backend)

	store := config.Data()
	store.SetValue("RawDrive", "type", "drive")
	store.SetValue(section, "type", "crypt")
	store.SetValue(section, "remote", "RawDrive:Vault")
	store.SetValue(section, "rsaf:prefetch_with_stock_writes", "true")

	v, err := getVfs(remote)
	require.NoError(t, err)
	require.Equal(t, vfscommon.CacheModeFull, v.Opt.CacheMode)
	require.False(t, v.Opt.SafeWriteback)
	require.Zero(t, v.Opt.WriteBack)
	require.Equal(t, stockPrefetchCachePrefix+section, v.Opt.CacheNamespace)
	require.True(t, RbPerformanceCanPrefetch(remote+page))
}
