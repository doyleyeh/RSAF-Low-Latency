// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"archive/zip"
	"bytes"
	"context"
	"errors"
	"os"
	"path/filepath"
	"sync"
	"syscall"
	"testing"
	"time"

	"github.com/rclone/rclone/fs"
	"github.com/rclone/rclone/fs/cache"
	"github.com/rclone/rclone/fs/config"
	"github.com/rclone/rclone/fs/hash"
	"github.com/rclone/rclone/vfs/vfscache"
	"github.com/stretchr/testify/require"
)

func TestReaderMutationJournalProtectsColdCache(t *testing.T) {
	dir := recoverySandbox(t)
	journal := filepath.Join(dir, "rsaf-local-mutations", aliasCachePrefix+"Reader", "cache-root", "mutation.json")
	require.NoError(t, os.MkdirAll(filepath.Dir(journal), 0700))
	require.NoError(t, os.WriteFile(journal, []byte("unreadable intent"), 0600))
	require.True(t, busyRemote("Reader:"))
	require.False(t, busyRemote("Other:"))
	require.JSONEq(t, `["Reader"]`, RbPerformanceRecoveryRemotes())
	recoveryPair(t, dir, aliasCachePrefix+"Reader/page", "page", vfscache.Info{Size: 4, Fingerprint: "last verified"})
	safeSweep(true)
	require.FileExists(t, filepath.Join(dir, "vfs", aliasCachePrefix+"Reader", "page"))
	require.NoError(t, os.Remove(journal))
	require.False(t, RbPerformanceBusy())
	require.JSONEq(t, `[]`, RbPerformanceRecoveryRemotes())
}

// Hold the only upload slot for the entire reader transaction. The contents
// have to be visible through SAF before any of them can exist in the backend.
func TestReaderSeesRenamedPageBeforeUpload(t *testing.T) {
	const remote = "LocalReader"
	storageTestConfig(t)
	dir := t.TempDir()
	actual, err := fs.NewFs(context.Background(), dir)
	require.NoError(t, err)
	f := &competingUploadBackend{gatedUploadBackend: &gatedUploadBackend{
		Fs: actual, start: make(chan struct{}), resume: make(chan struct{}),
	}}
	release := sync.OnceFunc(func() { close(f.resume) })
	defer release()
	config.Data().SetValue(remote, "type", "drive")
	require.NoError(t, config.Data().Save())
	cache.Put(remote+":", f)
	oldPaused, oldOffline := paused.Swap(false), offline.Swap(false)
	t.Cleanup(func() {
		paused.Store(oldPaused)
		offline.Store(oldOffline)
		applyScheduling()
	})
	v, err := getVfs(remote + ":")
	require.NoError(t, err)
	vfscache.SetTransferLimit(1, false)
	var fault RbError
	write := func(name string, data []byte) {
		t.Helper()
		file := RbDocOpen(remote+":"+name, syscall.O_RDWR|syscall.O_CREAT|syscall.O_TRUNC, 0600, &fault)
		require.NotNil(t, file, "%v", fault)
		require.Equal(t, len(data), file.WriteAt(data, len(data), 0, &fault), "%v", fault)
		require.True(t, file.Close(&fault), "%v", fault)
	}
	read := func(name string, want []byte) {
		t.Helper()
		file := RbDocOpen(remote+":"+name, syscall.O_RDONLY, 0, &fault)
		require.NotNil(t, file, "%v", fault)
		buf := make([]byte, len(want)+1)
		n := file.ReadAt(buf, len(buf), 0, &fault)
		require.True(t, file.Close(&fault), "%v", fault)
		require.Equal(t, len(want), n)
		require.Equal(t, want, buf[:n])
	}
	write("gallery.bin", bytes.Repeat([]byte{'g'}, 64))
	v.DataCache().Nudge("gallery.bin")
	select {
	case <-f.start:
	case <-time.After(10 * time.Second):
		t.Fatal("control upload never acquired its slot")
	}
	page := []byte("completed page")
	write("001.tmp", page)
	renamed := make(chan bool, 1)
	go func() { renamed <- RbDocRename(remote+":001.tmp", remote+":001.png", &fault) }()
	select {
	case ok := <-renamed:
		require.True(t, ok, "%v", fault)
	case <-time.After(3 * time.Second):
		release()
		<-renamed
		t.Fatal("page rename waited for an unrelated upload")
	}
	read("001.png", page)
	require.Nil(t, RbDocStat(remote+":001.tmp", &fault))
	require.NoFileExists(t, filepath.Join(dir, "001.png"))
	entries := RbDocListDir(remote+":", &fault)
	require.NotNil(t, entries, "%v", fault)
	var names []string
	for i := 0; i < entries.Size(); i++ {
		names = append(names, entries.Get(i).Name)
	}
	require.Contains(t, names, "001.png")
	require.NotContains(t, names, "001.tmp")

	write(".ehviewer", []byte("previous gallery metadata"))
	latest := []byte("updated")
	write(".ehviewer", latest)
	read(".ehviewer", latest)
	release()
	for name, want := range map[string][]byte{"001.png": page, ".ehviewer": latest} {
		v.DataCache().Nudge(name)
		require.Eventually(t, func() bool {
			got, err := os.ReadFile(filepath.Join(dir, name))
			return err == nil && bytes.Equal(got, want) && !v.DataCache().Protected(name)
		}, 15*time.Second, 50*time.Millisecond, name)
	}
	require.NoFileExists(t, filepath.Join(dir, "001.tmp"))
}

type retiringReaderBackend struct {
	*competingUploadBackend
	root            string
	started, finish chan struct{}
}

func (f *retiringReaderBackend) List(ctx context.Context, name string) (fs.DirEntries, error) {
	entries, err := f.Fs.List(ctx, name)
	for i, e := range entries {
		if d, ok := e.(fs.Directory); ok {
			entries[i] = fs.NewDirCopy(ctx, d).SetID("folder-" + d.Remote())
		}
	}
	return entries, err
}

func (f *retiringReaderBackend) RetireReaderDir(ctx context.Context, name, id string, want, ids map[string]string, revisions map[string]int64) error {
	entries, err := f.List(ctx, name)
	if err != nil {
		return err
	}
	if len(entries) != len(want) || id != "folder-"+name {
		return errors.New("changed working directory")
	}
	for _, e := range entries {
		o, ok := e.(fs.Object)
		if !ok {
			return errors.New("unexpected child directory")
		}
		sum, err := o.Hash(ctx, hash.MD5)
		if err != nil || sum != want[filepath.Base(e.Remote())] {
			return errors.New("changed working file")
		}
	}
	backups := filepath.Join(f.root, ".rsaf-recovery")
	if err := os.MkdirAll(backups, 0700); err != nil {
		return err
	}
	close(f.started)
	select {
	case <-f.finish:
	case <-ctx.Done():
		return ctx.Err()
	}
	return os.Rename(filepath.Join(f.root, name), filepath.Join(backups, id))
}

func fixtureReaderArchive(t *testing.T, name, data string) string {
	t.Helper()
	var b bytes.Buffer
	z := zip.NewWriter(&b)
	w, err := z.Create(name)
	require.NoError(t, err)
	_, err = w.Write([]byte(data))
	require.NoError(t, err)
	require.NoError(t, z.Close())
	return b.String()
}

func TestReaderCleansChapterWithUploadAlreadyInFlight(t *testing.T) {
	storageTestConfig(t)
	const remote = "ReaderActive:"
	dir := t.TempDir()
	actual, err := fs.NewFs(context.Background(), dir)
	require.NoError(t, err)
	f := &retiringReaderBackend{root: dir, started: make(chan struct{}), finish: make(chan struct{}), competingUploadBackend: &competingUploadBackend{gatedUploadBackend: &gatedUploadBackend{
		Fs: actual, start: make(chan struct{}), resume: make(chan struct{}),
	}}}
	release := sync.OnceFunc(func() { close(f.resume) })
	defer release()
	finish := sync.OnceFunc(func() { close(f.finish) })
	defer finish()
	config.Data().SetValue("ReaderActive", "type", "drive")
	require.NoError(t, config.Data().Save())
	cache.Put(remote, f)
	paused.Store(false)
	wasOffline := offline.Swap(false)
	t.Cleanup(func() { offline.Store(wasOffline); applyScheduling() })
	v, err := getVfs(remote)
	require.NoError(t, err)
	v.DataCache().SetReaderBackupFolders(`["chapter_tmp"]`)
	vfscache.SetTransferLimit(1, false)
	var fault RbError
	require.True(t, RbDocMkdir(remote+"chapter_tmp", 0700, &fault))
	write := func(name, data string) {
		t.Helper()
		h := RbDocOpen(remote+name, syscall.O_CREAT|syscall.O_WRONLY, 0600, &fault)
		require.NotNil(t, h)
		require.Equal(t, len(data), h.WriteAt([]byte(data), len(data), 0, &fault))
		require.True(t, h.Close(&fault))
	}
	const page = "test image large enough to hold the transfer"
	archive := fixtureReaderArchive(t, "001.png", page)
	write("chapter_tmp/001.png", page)
	v.DataCache().Nudge("chapter_tmp/001.png")
	select {
	case <-f.start:
	case <-time.After(10 * time.Second):
		t.Fatal("page upload never started")
	}
	write("chapter.cbz", archive)
	done := make(chan bool, 1)
	go func() { var err RbError; done <- RbDocRemove(remote+"chapter_tmp", true, &err) }()
	h := RbDocOpen(remote+"chapter.cbz", syscall.O_RDONLY, 0, &fault)
	require.NotNil(t, h)
	buf := make([]byte, len(archive))
	require.Equal(t, len(buf), h.ReadAt(buf, len(buf), 0, &fault))
	require.Equal(t, archive, string(buf))
	require.True(t, h.Close(&fault))
	require.NoFileExists(t, filepath.Join(dir, "chapter.cbz"))
	select {
	case ok := <-done:
		require.True(t, ok, "delete was abandoned while its own child was uploading")
	case <-time.After(3 * time.Second):
		t.Fatal("delete blocked on the cloud upload")
	}
	require.DirExists(t, filepath.Join(dir, "chapter_tmp"))
	require.Nil(t, RbDocStat(remote+"chapter_tmp", &fault))
	require.Nil(t, RbDocOpen(remote+"chapter_tmp/.nomedia", syscall.O_CREAT|syscall.O_WRONLY, 0600, &fault))
	entries := RbDocListDir(remote, &fault)
	require.NotNil(t, entries)
	for i := 0; i < entries.Size(); i++ {
		require.NotEqual(t, "chapter_tmp", entries.Get(i).Name)
	}
	release()
	v.DataCache().Nudge("chapter.cbz")
	select {
	case <-f.started:
	case <-time.After(15 * time.Second):
		t.Fatal("guarded retirement never started")
	}
	readDuringCleanup := make(chan bool, 1)
	go func() {
		var fault RbError
		listed := RbDocListDir(remote, &fault)
		h := RbDocOpen(remote+"chapter.cbz", syscall.O_RDONLY, 0, &fault)
		if h == nil {
			readDuringCleanup <- false
			return
		}
		b := make([]byte, len(archive))
		n := h.ReadAt(b, len(b), 0, &fault)
		readDuringCleanup <- h.Close(&fault) && listed != nil && n == len(b) && string(b) == archive
	}()
	select {
	case ok := <-readDuringCleanup:
		require.True(t, ok)
	case <-time.After(2 * time.Second):
		t.Fatal("cloud retirement blocked the archive reader")
	}
	finish()
	require.Eventually(t, func() bool {
		_, err := os.Stat(filepath.Join(dir, "chapter_tmp"))
		return os.IsNotExist(err) && !hasReaderCleanups(remote, v)
	}, 15*time.Second, 100*time.Millisecond)
	backup, err := os.ReadFile(filepath.Join(dir, ".rsaf-recovery", "folder-chapter_tmp", "001.png"))
	require.NoError(t, err)
	require.Equal(t, "test image large enough to hold the transfer", string(backup))
}

func TestReaderCleanupKeepsCloudEditWithSameSizeAndTimestamp(t *testing.T) {
	storageTestConfig(t)
	const root = "CleanupEdit:"
	backend := t.TempDir()
	dir := filepath.Join(backend, "chapter_tmp")
	require.NoError(t, os.Mkdir(dir, 0700))
	page := filepath.Join(dir, "002.png")
	require.NoError(t, os.WriteFile(page, []byte("first"), 0600))
	require.NoError(t, os.WriteFile(filepath.Join(backend, "chapter.cbz"), []byte(fixtureReaderArchive(t, "002.png", "first")), 0600))
	actual, err := fs.NewFs(context.Background(), backend)
	require.NoError(t, err)
	config.Data().SetValue("CleanupEdit", "type", "drive")
	cache.Put(root, &gatedUploadBackend{Fs: actual})
	v, err := getVfs(root)
	require.NoError(t, err)
	archive, err := v.Stat("chapter.cbz")
	require.NoError(t, err)
	child, err := v.Stat("chapter_tmp/002.png")
	require.NoError(t, err)
	initial, err := snapshotCleanupFile(v, child)
	require.NoError(t, err)
	finished, err := snapshotCleanupFile(v, archive)
	require.NoError(t, err)
	c := readerCleanupReceipt{Remote: root, Path: "chapter_tmp", DirID: "original", Archive: finished, Files: map[string]readerCleanupFile{"002.png": initial}}
	require.NoError(t, c.verifyCloud(v, map[string]string{}, map[string]int64{}))
	before, err := os.Stat(page)
	require.NoError(t, err)
	require.NoError(t, os.WriteFile(page, []byte("other"), 0600))
	require.NoError(t, os.Chtimes(page, before.ModTime(), before.ModTime()))
	done, err := c.run(v)
	require.False(t, done)
	require.ErrorIs(t, err, syscall.ESTALE)
	remaining, err := os.ReadFile(page)
	require.NoError(t, err)
	require.Equal(t, "other", string(remaining))
}

func TestReaderRemovesTemporaryPagesAfterSealingArchive(t *testing.T) {
	storageTestConfig(t)
	const root = "ReaderCleanup:"
	backend := t.TempDir()
	actual, err := fs.NewFs(context.Background(), backend)
	require.NoError(t, err)
	config.Data().SetValue("ReaderCleanup", "type", "drive")
	require.NoError(t, config.Data().Save())
	cache.Put(root, &gatedUploadBackend{Fs: actual})
	// recoverySandbox pauses transfers. The pages and the archive can only
	// exist locally throughout this test.
	var fault RbError
	require.True(t, RbDocMkdir(root+"chapter_tmp", 0700, &fault), "%v", fault)
	write := func(name string, data []byte) {
		file := RbDocOpen(root+name, syscall.O_CREAT|syscall.O_WRONLY, 0600, &fault)
		require.NotNil(t, file, "%v", fault)
		require.Equal(t, len(data), file.WriteAt(data, len(data), 0, &fault))
		require.True(t, file.Close(&fault), "%v", fault)
	}
	write("chapter_tmp/001.png", []byte("image"))
	archive := []byte("sealed archive")
	write("chapter.cbz", archive)
	open := RbDocOpen(root+"chapter_tmp/002.png", syscall.O_CREAT|syscall.O_WRONLY, 0600, &fault)
	require.NotNil(t, open, "%v", fault)
	require.False(t, RbDocRemove(root+"chapter_tmp", true, &fault))
	require.EqualValues(t, syscall.EBUSY, fault.Code)
	require.NotNil(t, RbDocStat(root+"chapter_tmp/001.png", &fault))
	require.True(t, open.Close(&fault), "%v", fault)
	require.True(t, RbDocRemove(root+"chapter_tmp", true, &fault), "%v", fault)
	require.Nil(t, RbDocStat(root+"chapter_tmp", &fault))
	v, err := getVfs(root)
	require.NoError(t, err)
	data, err := os.ReadFile(filepath.Join(v.DataCache().DataRoot(), "chapter.cbz"))
	require.NoError(t, err)
	require.Equal(t, archive, data)
	require.True(t, v.DataCache().Protected("chapter.cbz"))
	require.False(t, v.DataCache().Protected("chapter_tmp"))
}
