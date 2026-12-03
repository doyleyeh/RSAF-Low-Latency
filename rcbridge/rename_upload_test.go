// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"bytes"
	"context"
	"errors"
	"io"
	"os"
	"path/filepath"
	"sync"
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

type gatedUploadBackend struct {
	fs.Fs
	start     chan struct{}
	resume    chan struct{}
	ambiguous string
}

type identifiedFile struct{ fs.Object }

func (f identifiedFile) ID() string { return "reserved" }

func (f *gatedUploadBackend) Features() *fs.Features {
	features := *f.Fs.Features()
	move := features.Move
	features.Move = func(ctx context.Context, src fs.Object, name string) (fs.Object, error) {
		if known, ok := src.(identifiedFile); ok {
			src = known.Object
		}
		obj, err := move(ctx, src, name)
		if err != nil {
			return nil, err
		}
		return identifiedFile{obj}, nil
	}
	return &features
}

func (f *gatedUploadBackend) SafeReserveID(context.Context) (string, error) { return "reserved", nil }
func (f *gatedUploadBackend) SafeByID(ctx context.Context, _, name string) (fs.Object, error) {
	return f.Fs.NewObject(ctx, name)
}
func (f *gatedUploadBackend) SafeCreate(ctx context.Context, _, name string, src fs.Object) (fs.Object, error) {
	in, err := src.Open(ctx)
	if err != nil {
		return nil, err
	}
	defer in.Close()
	header := make([]byte, 1)
	if _, err = io.ReadFull(in, header); err != nil {
		return nil, err
	}
	close(f.start)
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	case <-f.resume:
	}
	obj, err := f.Fs.Put(ctx, io.MultiReader(bytes.NewReader(header), in), object.NewStaticObjectInfo(name, src.ModTime(ctx), src.Size(), true, nil, f.Fs))
	if err != nil {
		return nil, err
	}
	return identifiedFile{obj}, nil
}
func (f *gatedUploadBackend) SafeReplace(context.Context, string, string, fs.Object, string) (fs.Object, bool, error) {
	return nil, false, errors.New("unexpected replacement")
}
func (f *gatedUploadBackend) SafeCheckName(_ context.Context, _, name string) error {
	if name == f.ambiguous {
		return errors.New("duplicate Drive name")
	}
	return nil
}
func (f *gatedUploadBackend) SafeOwnsEmpty(context.Context, string, string, string) (bool, error) {
	return false, nil
}
func (f *gatedUploadBackend) SafePromote(context.Context, string, string, string, string, string, fs.Object) (fs.Object, bool, error) {
	return nil, false, errors.New("unexpected promotion")
}

func TestRenameDuringSlowUpload(t *testing.T) {
	storageTestConfig(t)
	backend := t.TempDir()
	actual, err := fs.NewFs(context.Background(), backend)
	require.NoError(t, err)
	f := &gatedUploadBackend{Fs: actual, start: make(chan struct{}), resume: make(chan struct{})}
	var released sync.Once
	release := func() { released.Do(func() { close(f.resume) }) }
	defer release()
	config.Data().SetValue("SlowDrive", "type", "drive")
	require.NoError(t, config.Data().Save())
	cache.Put("SlowDrive:", f)
	wasPaused := paused.Swap(false)
	defer paused.Store(wasPaused)
	wasOffline := offline.Swap(false)
	defer offline.Store(wasOffline)
	vfscache.SetTransferLimit(1, false)
	var fault RbError
	file := RbDocOpen("SlowDrive:chapter.tmp", syscall.O_RDWR|syscall.O_CREAT, 0600, &fault)
	require.NotNil(t, file, "%v", fault)
	b := []byte("chapter contents")
	require.Equal(t, len(b), file.WriteAt(b, len(b), 0, &fault))
	require.False(t, RbDocRename("SlowDrive:chapter.tmp", "SlowDrive:chapter.cbz", &fault))
	require.EqualValues(t, syscall.EBUSY, fault.Code, "an open writer requires action by its owner")
	require.True(t, file.Close(&fault), "%v", fault)
	v, err := getVfs("SlowDrive:")
	require.NoError(t, err)
	v.DataCache().Nudge("chapter.tmp")
	// This backend cannot retarget an already submitted create. A paused or
	// offline caller must still get EBUSY for that operation.
	select {
	case <-f.start:
	case <-time.After(10 * time.Second):
		t.Fatal("write-back did not begin")
	}
	require.True(t, RbPerformanceAction("pause", &fault))
	require.False(t, RbDocRename("SlowDrive:chapter.tmp", "SlowDrive:chapter.cbz", &fault))
	require.EqualValues(t, syscall.EBUSY, fault.Code, "a paused upload cannot progress")
	RbPerformanceNetwork(false, false)
	require.True(t, RbPerformanceAction("resume", &fault))
	require.False(t, RbDocRename("SlowDrive:chapter.tmp", "SlowDrive:chapter.cbz", &fault))
	require.EqualValues(t, syscall.EBUSY, fault.Code, "an offline upload cannot progress")
	RbPerformanceNetwork(true, false)

	done := make(chan bool, 1)
	go func() { done <- RbDocRename("SlowDrive:chapter.tmp", "SlowDrive:chapter.cbz", &fault) }()
	read, jobs := v.DataCache().UploadProgress("chapter.tmp")
	require.EqualValues(t, 1, read)
	require.Equal(t, 1, jobs)
	// Hold the active transfer beyond the old three-second SAF deadline.
	select {
	case <-done:
		t.Fatalf("active upload stopped the rename: %v", fault)
	case <-time.After(3500 * time.Millisecond):
	}
	// A different device can create the proposed target while the upload runs.
	// A stale VFS directory listing must not authorize replacing it.
	require.NoError(t, os.WriteFile(filepath.Join(backend, "chapter.cbz"), []byte("different"), 0600))
	release()
	select {
	case result := <-done:
		require.False(t, result)
		require.EqualValues(t, syscall.EEXIST, fault.Code)
	case <-time.After(10 * time.Second):
		t.Fatal("rename did not finish after upload")
	}
	other, err := os.ReadFile(filepath.Join(backend, "chapter.cbz"))
	require.NoError(t, err)
	require.Equal(t, "different", string(other))
	// The picker retries a name with a counter after EEXIST.
	require.True(t, RbDocRename("SlowDrive:chapter.tmp", "SlowDrive:chapter(1).cbz", &fault), "%v", fault)
	out, err := os.Open(filepath.Join(backend, "chapter(1).cbz"))
	require.NoError(t, err)
	defer out.Close()
	saved, err := io.ReadAll(out)
	require.NoError(t, err)
	require.Equal(t, b, saved)
	// Drive can accept our move and a different device's create concurrently.
	// Surface the ambiguous result without rolling back or deleting either file.
	f.ambiguous = "duplicate.cbz"
	require.False(t, RbDocRename("SlowDrive:chapter(1).cbz", "SlowDrive:duplicate.cbz", &fault))
	require.EqualValues(t, syscall.EIO, fault.Code)
	saved, err = os.ReadFile(filepath.Join(backend, "duplicate.cbz"))
	require.NoError(t, err)
	require.Equal(t, b, saved)
}
