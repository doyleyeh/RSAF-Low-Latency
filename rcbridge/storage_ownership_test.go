// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"context"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"

	"github.com/rclone/rclone/fs"
	"github.com/rclone/rclone/fs/cache"
	"github.com/rclone/rclone/fs/config"
	"github.com/rclone/rclone/fs/config/configfile"
	"github.com/rclone/rclone/fs/config/configmap"
	"github.com/rclone/rclone/vfs"
	"github.com/rclone/rclone/vfs/vfscommon"
	"github.com/stretchr/testify/require"
)

func storageTestConfig(t *testing.T) {
	t.Helper()
	recoverySandbox(t)
	oldPath, oldData := config.GetConfigPath(), config.Data()
	configfile.Install()
	require.NoError(t, config.SetConfigPath(filepath.Join(t.TempDir(), "rclone.conf")))
	t.Cleanup(func() {
		for remote, v := range vfsInstances {
			v.Shutdown()
			delete(vfsInstances, remote)
			delete(applied, remote)
		}
		cache.Clear()
		config.SetData(oldData)
		require.NoError(t, config.SetConfigPath(oldPath))
	})
}

func TestLegacyDriveCacheMigration(t *testing.T) {
	storageTestConfig(t)
	store := config.Data()
	for name, setting := range map[string]string{"Enabled": "true", "Disabled": "false"} {
		store.SetValue(name, "type", "drive")
		store.SetValue(name, rsafLegacyVfsCaching, setting)
	}
	store.SetValue("Converted", "type", "drive")
	store.SetValue("Converted", rsafVfsPrefix+"vfs_cache_mode", "writes")
	require.NoError(t, store.Save())
	var fault RbError
	require.True(t, RbConfigLoad(true, &fault), "%v", fault)
	for name, want := range map[string]vfscommon.CacheMode{"Enabled": vfscommon.CacheModeFull, "Disabled": vfscommon.CacheModeOff, "Converted": vfscommon.CacheModeWrites} {
		opts, err := getVfsOverrides(name + ":")
		require.NoError(t, err)
		parsed, err := getVfsOpts(opts)
		require.NoError(t, err)
		require.Equal(t, want, parsed.CacheMode)
		require.Equal(t, name == "Enabled", managesDrive(name+":"))
		if managesDrive(name + ":") {
			configureDriveOpts(&parsed, opts, getPerformanceSpec())
			require.NoError(t, validateDriveOpts(&parsed))
		}
	}
}

func TestAliasCleanerCannotRemovePendingDirectWrite(t *testing.T) {
	storageTestConfig(t)
	backend := t.TempDir()
	sub := filepath.Join(backend, "books")
	require.NoError(t, os.Mkdir(sub, 0700))
	require.NoError(t, os.WriteFile(filepath.Join(sub, "page"), []byte("old page"), 0600))
	ctx := context.Background()
	f, err := fs.NewFs(ctx, backend)
	require.NoError(t, err)
	opts := vfscommon.Opt
	opts.SafeWriteback, opts.InitiallyPaused = true, true
	opts.CacheMode, opts.CachePollInterval, opts.WriteBack = vfscommon.CacheModeFull, 0, fs.Duration(time.Hour)
	direct := vfs.New(ctx, f, &opts)
	vfsInstances["Direct:"] = direct
	require.NoError(t, direct.WriteFile("books/page", []byte("pending change"), 0600))
	payload := filepath.Join(direct.DataCache().DataRoot(), "books", "page")
	// Restart with the old direct journal still in place and open the alias first.
	direct.Shutdown()
	delete(vfsInstances, "Direct:")
	store := config.Data()
	store.SetValue("BookAlias", "type", "alias")
	store.SetValue("BookAlias", "remote", sub)
	store.SetValue("BookAlias", rsafVfsPrefix+"vfs_cache_mode", "full")
	store.SetValue("BookAlias", rsafVfsPrefix+"vfs_cache_max_age", "50ms")
	store.SetValue("BookAlias", rsafVfsPrefix+"vfs_cache_poll_interval", "10ms")
	alias, err := getVfs("BookAlias:")
	require.NoError(t, err)
	aliasFile := filepath.Join(alias.DataCache().DataRoot(), "page")
	require.NotEqual(t, canonicalRoot(payload), canonicalRoot(aliasFile))
	b, err := alias.ReadFile("page")
	require.NoError(t, err)
	require.Equal(t, "old page", string(b))
	require.Eventually(t, func() bool { _, err := os.Stat(aliasFile); return os.IsNotExist(err) }, 3*time.Second, 10*time.Millisecond)
	safeSweep(true)
	held, err := os.ReadFile(payload)
	require.NoError(t, err)
	require.Equal(t, "pending change", string(held))
	direct = vfs.New(ctx, f, &opts)
	vfsInstances["Direct:"] = direct
	safeSweep(true)
	require.True(t, direct.DataCache().Protected("books/page"))
	held, err = os.ReadFile(payload)
	require.NoError(t, err)
	require.Equal(t, "pending change", string(held))
}

// The source directory lookup in the real copy operation is held until the
// test releases it. Every other backend operation uses real local files.
type slowCopyBackend struct {
	dir     string
	started chan struct{}
	resume  chan struct{}
	once    sync.Once
}

var registerSlowCopy sync.Once
var slowCopy *slowCopyBackend

func TestCopyDoesNotBlockUnrelatedDirectory(t *testing.T) {
	storageTestConfig(t)
	registerSlowCopy.Do(func() {
		fs.Register(&fs.RegInfo{Name: "rsafcopytest", Description: "copy concurrency fixture",
			NewFs: func(ctx context.Context, name, root string, _ configmap.Mapper) (fs.Fs, error) {
				if root == "source" {
					slowCopy.once.Do(func() { close(slowCopy.started) })
					<-slowCopy.resume
				}
				return fs.NewFs(ctx, filepath.Join(slowCopy.dir, root))
			}})
	})
	fixture := &slowCopyBackend{dir: t.TempDir(), started: make(chan struct{}), resume: make(chan struct{})}
	slowCopy = fixture
	var resumeOnce sync.Once
	resume := func() { resumeOnce.Do(func() { close(fixture.resume) }) }
	defer resume()
	store := config.Data()
	store.SetValue("CopyFixture", "type", "rsafcopytest")
	for _, folder := range []string{"source", "other"} {
		require.NoError(t, os.Mkdir(filepath.Join(fixture.dir, folder), 0700))
		require.NoError(t, os.WriteFile(filepath.Join(fixture.dir, folder, "page"), []byte(folder), 0600))
	}
	var copyErr RbError
	done := make(chan bool, 1)
	go func() { done <- RbDocCopyOrMove("CopyFixture:source", "CopyFixture:copied", true, &copyErr) }()
	select {
	case <-fixture.started:
	case <-time.After(5 * time.Second):
		t.Fatal("copy did not start")
	}
	unrelated := make(chan *RbDirEntry, 1)
	go func() { unrelated <- RbDocStat("CopyFixture:other/page", nil) }()
	select {
	case e := <-unrelated:
		require.NotNil(t, e)
	case <-time.After(3 * time.Second):
		t.Fatal("unrelated directory blocked by copy")
	}
	resume()
	require.True(t, <-done, "%v", copyErr)
	b, err := os.ReadFile(filepath.Join(fixture.dir, "copied", "page"))
	require.NoError(t, err)
	require.Equal(t, "source", string(b))
}
