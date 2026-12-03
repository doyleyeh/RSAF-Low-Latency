// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"bytes"
	"context"
	"io"
	"os"
	"path/filepath"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"github.com/rclone/rclone/fs"
	"github.com/rclone/rclone/fs/cache"
	"github.com/rclone/rclone/fs/config"
	"github.com/rclone/rclone/fs/object"
	"github.com/rclone/rclone/vfs/vfscache"
	"github.com/stretchr/testify/require"
)

type competingUploadBackend struct {
	*gatedUploadBackend
	rejected atomic.Int32
}

func (f *competingUploadBackend) NewObject(ctx context.Context, name string) (fs.Object, error) {
	o, err := f.Fs.NewObject(ctx, name)
	if err != nil {
		return nil, err
	}
	return identifiedFile{o}, nil
}

func (f *competingUploadBackend) SafeCreate(ctx context.Context, _, name string, src fs.Object) (fs.Object, error) {
	if name == "failed.tmp" {
		f.rejected.Add(1)
		return nil, os.ErrPermission
	}
	in, err := src.Open(ctx)
	if err != nil {
		return nil, err
	}
	defer in.Close()
	var prefix bytes.Buffer
	if name == "gallery.bin" || name == "chapter_tmp/001.png" {
		close(f.start)
		tick := time.NewTicker(time.Second)
		defer tick.Stop()
	holdSlot:
		for {
			select {
			case <-ctx.Done():
				return nil, ctx.Err()
			case <-f.resume:
				break holdSlot
			case <-tick.C:
				if _, err := io.CopyN(&prefix, in, 1); err != nil {
					return nil, err
				}
			}
		}
	}
	obj, err := f.Fs.Put(ctx, io.MultiReader(&prefix, in), object.NewStaticObjectInfo(name, src.ModTime(ctx), src.Size(), true, nil, f.Fs))
	if err != nil {
		return nil, err
	}
	return identifiedFile{obj}, nil
}

func TestRenameWaitsForIndependentUpload(t *testing.T) {
	const remote = "CompetingDrive"
	dir := t.TempDir()
	// An already-published temporary page uses the guarded remote path on
	// this backend, which has no durable remote retarget operation.
	page := []byte("reader page")
	require.NoError(t, os.WriteFile(filepath.Join(dir, "001.tmp"), page, 0600))
	t.Cleanup(applyScheduling)
	storageTestConfig(t)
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
	paused.Store(false)
	oldOffline := offline.Swap(false)
	t.Cleanup(func() { offline.Store(oldOffline) })
	v, err := getVfs(remote + ":")
	require.NoError(t, err)
	vfscache.SetTransferLimit(1, false)
	var fault RbError
	write := func(name string, data []byte) {
		t.Helper()
		file := RbDocOpen(remote+":"+name, syscall.O_RDWR|syscall.O_CREAT, 0600, &fault)
		require.NotNil(t, file, "%v", fault)
		require.Equal(t, len(data), file.WriteAt(data, len(data), 0, &fault))
		require.True(t, file.Close(&fault), "%v", fault)
	}
	held := bytes.Repeat([]byte("background upload "), 10)
	write("gallery.bin", held)
	v.DataCache().Nudge("gallery.bin")
	select {
	case <-f.start:
	case <-time.After(10 * time.Second):
		t.Fatal("background upload did not acquire the only transfer slot")
	}
	write("001.tmp", page)
	// Keep consuming the background payload past the production 30-second
	// idle timeout while the page has yet to send its first byte.
	timer := time.AfterFunc(34*time.Second, release)
	defer timer.Stop()
	started := time.Now()
	ok := RbDocRename(remote+":001.tmp", remote+":001.png", &fault)
	t.Logf("rename returned %t with errno %d after %s", ok, fault.Code, time.Since(started))
	require.True(t, ok, "%v", fault)
	require.Greater(t, time.Since(started), 30*time.Second)
	for name, want := range map[string][]byte{"001.png": page, "gallery.bin": held} {
		got, err := os.ReadFile(filepath.Join(dir, name))
		require.NoError(t, err)
		require.Equal(t, want, got)
	}
	require.NoFileExists(t, filepath.Join(dir, "001.tmp"))

	// An actual write error must leave the source recoverable and the final
	// name unclaimed even though the transfer slot is available again.
	write("failed.tmp", page)
	v.DataCache().Nudge("failed.tmp")
	require.Eventually(t, func() bool {
		for _, entry := range v.DataCache().Entries() {
			if entry.Name == "failed.tmp" && entry.Issue != "" {
				return true
			}
		}
		return false
	}, 5*time.Second, 25*time.Millisecond)
	require.False(t, RbDocRename(remote+":failed.tmp", remote+":002.png", &fault))
	require.EqualValues(t, syscall.EBUSY, fault.Code)
	require.Positive(t, f.rejected.Load())
	require.NoFileExists(t, filepath.Join(dir, "002.png"))
	got, err := os.ReadFile(filepath.Join(v.DataCache().DataRoot(), "failed.tmp"))
	require.NoError(t, err)
	require.Equal(t, page, got)
}
