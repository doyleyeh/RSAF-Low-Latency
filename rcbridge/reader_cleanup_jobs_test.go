// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"context"
	"crypto/md5"
	"fmt"
	"os"
	"path"
	"path/filepath"
	"sync/atomic"
	"testing"

	rfs "github.com/rclone/rclone/fs"
	"github.com/rclone/rclone/fs/cache"
	"github.com/rclone/rclone/fs/config"
	"github.com/rclone/rclone/vfs"
	"github.com/rclone/rclone/vfs/vfscache"
	"github.com/stretchr/testify/require"
)

type cleanupDirectory struct {
	rfs.Directory
	id string
}

func (d cleanupDirectory) ID() string { return d.id }

type cleanupDirectoryFs struct {
	rfs.Fs
	id atomic.Value
}

func (f *cleanupDirectoryFs) List(ctx context.Context, p string) (rfs.DirEntries, error) {
	entries, err := f.Fs.List(ctx, p)
	for n, e := range entries {
		if d, ok := e.(rfs.Directory); ok && path.Base(d.Remote()) == "Chapter_tmp" {
			entries[n] = cleanupDirectory{d, f.id.Load().(string)}
		}
	}
	return entries, err
}

func forgetCleanupJobs(v *vfs.VFS) {
	namespace.Lock()
	defer namespace.Unlock()
	cleanupJobs.Lock()
	defer cleanupJobs.Unlock()
	for key, j := range cleanupJobs.byPath {
		if j.v == v {
			j.timer.Stop()
			delete(cleanupJobs.byPath, key)
		}
	}
}

func cleanupFixture(t *testing.T) (*cleanupDirectoryFs, *vfs.VFS, *readerCleanupReceipt, string) {
	t.Helper()
	storageTestConfig(t)
	before := paused.Swap(true)
	t.Cleanup(func() { paused.Store(before) })
	driveRoot := t.TempDir()
	const section = "ReaderCleanup"
	const dir = "Reader/Chapter_tmp"
	require.NoError(t, os.MkdirAll(filepath.Join(driveRoot, dir), 0700))
	require.NoError(t, os.WriteFile(filepath.Join(driveRoot, dir, "001.png"), []byte("page"), 0600))
	actual, err := rfs.NewFs(context.Background(), driveRoot)
	require.NoError(t, err)
	f := &cleanupDirectoryFs{Fs: actual}
	f.id.Store("original-directory")
	config.Data().SetValue(section, "type", "drive")
	require.NoError(t, config.Data().Save())
	cache.Put(section+":", f)
	v, err := getVfs(section + ":")
	require.NoError(t, err)
	t.Cleanup(func() { forgetCleanupJobs(v) })
	j := &readerCleanupReceipt{Remote: section + ":", Path: dir, DirID: "original-directory",
		Archive: readerCleanupFile{Size: 7, Digest: fmt.Sprintf("%x", md5.Sum([]byte("archive")))},
		Files:   map[string]readerCleanupFile{"001.png": {Size: 4, Digest: fmt.Sprintf("%x", md5.Sum([]byte("page")))}}}
	return f, v, j, driveRoot
}

func TestReaderCleanupRestoresHiddenNamesOnlyForCapturedFolder(t *testing.T) {
	f, v, j, _ := cleanupFixture(t)
	require.NoError(t, enqueueReaderCleanup(v, j))
	filename := filepath.Join(config.GetCacheDir(), cleanupJournalDir(v), cleanupFilename(j.Path))
	require.FileExists(t, filename)
	require.True(t, pendingLocalMutations(config.GetCacheDir())["ReaderCleanup"])
	require.True(t, hiddenByReaderCleanup(j.Remote, j.Path, v))
	require.True(t, hiddenByReaderCleanup(j.Remote, j.Path+"/.nomedia", v))
	require.False(t, hiddenByReaderCleanup(j.Remote, j.Path+"2", v))
	require.True(t, hasReaderCleanups(j.Remote, v))
	require.NoError(t, enqueueReaderCleanup(v, j))
	require.Equal(t, 1, readerCleanupCount())

	// Simulate a process restart. Only the durable receipt is carried across.
	stopReaderCleanupWorkers()
	require.Equal(t, 0, readerCleanupCount())
	require.FileExists(t, filename)
	namespace.Lock()
	vfsLock.Lock()
	v.Shutdown()
	delete(vfsInstances, j.Remote)
	vfsLock.Unlock()
	namespace.Unlock()
	next, err := getVfs(j.Remote)
	require.NoError(t, err)
	t.Cleanup(func() { forgetCleanupJobs(next) })
	vfsLock.Lock()
	loadReaderCleanups(j.Remote, next)
	vfsLock.Unlock()
	require.Equal(t, 1, readerCleanupCount())
	require.True(t, hiddenByReaderCleanup(j.Remote, j.Path+"/001.png", next))
	require.False(t, hiddenByReaderCleanup(j.Remote, j.Path, v))
	f.id.Store("another-directory")
	root, err := next.Root()
	require.NoError(t, err)
	root.ForgetAll()
	require.False(t, hiddenByReaderCleanup(j.Remote, j.Path, next), "same filename now points to another Drive ID")
}

func TestReaderCleanupStopsOnTerminalFailureAndKeepsWorkingPages(t *testing.T) {
	_, v, j, driveRoot := cleanupFixture(t)
	require.NoError(t, enqueueReaderCleanup(v, j))
	cleanupJobs.Lock()
	job := cleanupJobs.byPath[j.key()]
	job.timer.Stop()
	cleanupJobs.Unlock()
	// The captured archive was independently removed. The worker must stop.
	paused.Store(false)
	job.attempt()
	require.Equal(t, 0, readerCleanupCount())
	require.False(t, hiddenByReaderCleanup(j.Remote, j.Path, v))
	raw, err := os.ReadFile(filepath.Join(driveRoot, j.Path, "001.png"))
	require.NoError(t, err)
	require.Equal(t, "page", string(raw))
	require.NoFileExists(t, filepath.Join(job.root, job.rel))
	require.Contains(t, vfscache.RecentActivity().Failures, "cleanup-review")
	vfsLock.Lock()
	loadReaderCleanups(j.Remote, v)
	vfsLock.Unlock()
	require.Equal(t, 0, readerCleanupCount())
}

func TestReaderCleanupConflictingOrMalformedReceiptIsPreserved(t *testing.T) {
	_, v, j, _ := cleanupFixture(t)
	require.NoError(t, enqueueReaderCleanup(v, j))
	second := *j
	second.Archive.Digest = fmt.Sprintf("%x", md5.Sum([]byte("changed")))
	require.Error(t, enqueueReaderCleanup(v, &second))
	name := filepath.Join(config.GetCacheDir(), cleanupJournalDir(v), cleanupFilename(j.Path))
	forgetCleanupJobs(v)
	require.NoError(t, os.WriteFile(name, []byte("{"), 0600))
	vfsLock.Lock()
	loadReaderCleanups(j.Remote, v)
	vfsLock.Unlock()
	require.Equal(t, 0, readerCleanupCount())
	require.False(t, hiddenByReaderCleanup(j.Remote, j.Path, v))
	b, err := os.ReadFile(name)
	require.NoError(t, err)
	require.Equal(t, "{", string(b))
	require.True(t, pendingLocalMutations(config.GetCacheDir())["ReaderCleanup"])
}
