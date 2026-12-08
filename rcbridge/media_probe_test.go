// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"context"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"syscall"
	"testing"
	"time"

	"github.com/rclone/rclone/fs"
	"github.com/rclone/rclone/fs/cache"
	"github.com/rclone/rclone/fs/config"
	"github.com/stretchr/testify/require"
)

func deterministicProbePayload(size int) []byte {
	data := make([]byte, size)
	for i := range data {
		data[i] = byte((i*131 + i/251 + i/65521) & 0xff)
	}
	return data
}

func setupProbeRemote(t *testing.T, remote string, files map[string][]byte) string {
	t.Helper()
	storageTestConfig(t)
	dir := t.TempDir()
	for name, content := range files {
		fullPath := filepath.Join(dir, name)
		require.NoError(t, os.MkdirAll(filepath.Dir(fullPath), 0700))
		require.NoError(t, os.WriteFile(fullPath, content, 0600))
	}
	backend, err := fs.NewFs(context.Background(), dir)
	require.NoError(t, err)
	config.Data().SetValue(remote, "type", "local")
	cache.Put(remote+":", backend)
	return dir
}

func TestDirectReadBypassesVfsCacheAndEnforcesByteBudget(t *testing.T) {
	const fileSize = 1024 * 1024
	payload := deterministicProbePayload(fileSize)
	setupProbeRemote(t, "ProbeRemote", map[string][]byte{
		"clip.mp4": payload,
	})

	var fault RbError
	r := RbDocOpenDirectRead("ProbeRemote:clip.mp4", 600*1024, &fault)
	require.NotNil(t, r, "%+v", fault)
	defer r.Close()

	require.Equal(t, int64(fileSize), r.GetSize())
	require.Equal(t, int64(0), r.BytesRead())

	// Read head (0..64 KiB) -> fetches chunk 0 (256 KiB).
	head := make([]byte, 64*1024)
	n := r.ReadAt(head, len(head), 0, &fault)
	require.Equal(t, len(head), n, "%+v", fault)
	require.Equal(t, payload[:len(head)], head)
	require.Equal(t, int64(256*1024), r.BytesRead())

	// Read tail (last 64 KiB) -> fetches chunk 3 (256 KiB), total 512 KiB <= 600 KiB.
	tail := make([]byte, 64*1024)
	tailOffset := int64(fileSize - len(tail))
	n = r.ReadAt(tail, len(tail), tailOffset, &fault)
	require.Equal(t, len(tail), n, "%+v", fault)
	require.Equal(t, payload[tailOffset:], tail)
	require.Equal(t, int64(512*1024), r.BytesRead())

	// Reading at or past EOF returns 0 cleanly without error or extra reads.
	eofBuf := make([]byte, 4096)
	fault = RbError{}
	require.Equal(t, 0, r.ReadAt(eofBuf, len(eofBuf), int64(fileSize), &fault))
	require.Equal(t, 0, fault.Code)
	require.Equal(t, 0, r.ReadAt(eofBuf, len(eofBuf), int64(fileSize+128), &fault))
	require.Equal(t, 0, fault.Code)
	require.Equal(t, int64(512*1024), r.BytesRead())

	// Re-reading inside already-buffered head chunk hits in-memory window.
	midHead := make([]byte, 4096)
	n = r.ReadAt(midHead, len(midHead), 4096, &fault)
	require.Equal(t, len(midHead), n, "%+v", fault)
	require.Equal(t, payload[4096:8192], midHead)
	require.Equal(t, int64(512*1024), r.BytesRead())

	// Reading uncached middle chunk would require 512 KiB + 256 KiB = 768 KiB > 600 KiB budget.
	fault = RbError{}
	n = r.ReadAt(midHead, len(midHead), 512*1024, &fault)
	require.Equal(t, -1, n)
	require.Equal(t, int(syscall.EFBIG), fault.Code)
	require.Equal(t, int64(512*1024), r.BytesRead())

	// Shared VFS disk cache directory must never be created.
	_, err := os.Stat(filepath.Join(config.GetCacheDir(), "vfs"))
	require.True(t, os.IsNotExist(err), "expected VFS cache dir not to exist, got err=%v", err)

	// Close is idempotent; subsequent ReadAt returns EBADF.
	r.Close()
	r.Close()
	fault = RbError{}
	require.Equal(t, -1, r.ReadAt(midHead, len(midHead), 0, &fault))
	require.Equal(t, int(syscall.EBADF), fault.Code)
}

func TestDirectReadEdgeCasesAndLRUEviction(t *testing.T) {
	const fileSize = 1536 * 1024 // 1.5 MiB (6 chunks of 256 KiB)
	payload := deterministicProbePayload(fileSize)
	setupProbeRemote(t, "ProbeEdge", map[string][]byte{
		"sub/movie.mp4": payload,
	})

	var fault RbError
	// maxBytes <= 0 is rejected with EINVAL.
	require.Nil(t, RbDocOpenDirectRead("ProbeEdge:sub/movie.mp4", 0, &fault))
	require.Equal(t, int(syscall.EINVAL), fault.Code)

	fault = RbError{}
	require.Nil(t, RbDocOpenDirectRead("ProbeEdge:sub/movie.mp4", -10, &fault))
	require.Equal(t, int(syscall.EINVAL), fault.Code)

	// Missing object returns ENOENT.
	fault = RbError{}
	require.Nil(t, RbDocOpenDirectRead("ProbeEdge:missing.mp4", 1024*1024, &fault))
	require.Equal(t, int(syscall.ENOENT), fault.Code)

	// Directory path returns EISDIR.
	fault = RbError{}
	require.Nil(t, RbDocOpenDirectRead("ProbeEdge:", 1024*1024, &fault))
	require.Equal(t, int(syscall.EISDIR), fault.Code)

	// Open with enough budget to test cross-chunk reads and 4-slot LRU eviction.
	fault = RbError{}
	r := RbDocOpenDirectRead("ProbeEdge:sub/movie.mp4", 4*1024*1024, &fault)
	require.NotNil(t, r, "%+v", fault)
	defer r.Close()

	buf := make([]byte, 512)
	// Negative offset / size return EINVAL.
	fault = RbError{}
	require.Equal(t, -1, r.ReadAt(buf, len(buf), -1, &fault))
	require.Equal(t, int(syscall.EINVAL), fault.Code)

	fault = RbError{}
	require.Equal(t, -1, r.ReadAt(buf, -1, 0, &fault))
	require.Equal(t, int(syscall.EINVAL), fault.Code)

	// Zero-size read returns 0 without network reads.
	fault = RbError{}
	require.Equal(t, 0, r.ReadAt(buf, 0, 0, &fault))
	require.Equal(t, int64(0), r.BytesRead())

	// Cross-chunk read spanning the 256 KiB boundary (fetches chunks 0 and 1).
	crossOffset := int64(256*1024 - 128)
	n := r.ReadAt(buf, len(buf)+9999, crossOffset, &fault) // also verifies size clamping to len(buf)
	require.Equal(t, len(buf), n, "%+v", fault)
	require.Equal(t, payload[crossOffset:crossOffset+int64(len(buf))], buf)
	require.Equal(t, int64(512*1024), r.BytesRead())

	// Populate chunks 2 and 3 (4 slots now full: chunks 0, 1, 2, 3).
	small := make([]byte, 64)
	require.Equal(t, 64, r.ReadAt(small, 64, 2*256*1024, &fault))
	require.Equal(t, payload[2*256*1024:2*256*1024+64], small)
	require.Equal(t, 64, r.ReadAt(small, 64, 3*256*1024, &fault))
	require.Equal(t, payload[3*256*1024:3*256*1024+64], small)
	require.Equal(t, int64(1024*1024), r.BytesRead())

	// Promote chunk 0 to MRU so chunk 1 becomes LRU.
	require.Equal(t, 64, r.ReadAt(small, 64, 128, &fault))
	require.Equal(t, payload[128:192], small)
	require.Equal(t, int64(1024*1024), r.BytesRead())

	// Read chunk 4 -> evicts chunk 1, keeps chunks 0, 2, 3, 4.
	require.Equal(t, 64, r.ReadAt(small, 64, 4*256*1024, &fault))
	require.Equal(t, payload[4*256*1024:4*256*1024+64], small)
	require.Equal(t, int64(5*256*1024), r.BytesRead())

	// Chunk 0 is still cached.
	require.Equal(t, 64, r.ReadAt(small, 64, 256, &fault))
	require.Equal(t, payload[256:320], small)
	require.Equal(t, int64(5*256*1024), r.BytesRead())

	// Chunk 1 was evicted and must be re-fetched.
	require.Equal(t, 64, r.ReadAt(small, 64, 256*1024+64, &fault))
	require.Equal(t, payload[256*1024+64:256*1024+128], small)
	require.Equal(t, int64(6*256*1024), r.BytesRead())
}

type probeLockCheckFS struct {
	fs.Fs
	onOpen func()
}

func (f *probeLockCheckFS) NewObject(ctx context.Context, name string) (fs.Object, error) {
	o, err := f.Fs.NewObject(ctx, name)
	if err != nil {
		return nil, err
	}
	return &probeLockCheckObject{Object: o, onOpen: f.onOpen}, nil
}

type probeLockCheckObject struct {
	fs.Object
	onOpen func()
}

func (o *probeLockCheckObject) Open(ctx context.Context, opts ...fs.OpenOption) (io.ReadCloser, error) {
	if o.onOpen != nil {
		o.onOpen()
	}
	return o.Object.Open(ctx, opts...)
}

func TestDirectReadShortTailAndUnlockedIO(t *testing.T) {
	const fileSize = 300 * 1024 // 256 KiB + 44 KiB short tail chunk
	payload := deterministicProbePayload(fileSize)
	storageTestConfig(t)
	dir := t.TempDir()
	require.NoError(t, os.WriteFile(filepath.Join(dir, "short.jpg"), payload, 0600))
	localFs, err := fs.NewFs(context.Background(), dir)
	require.NoError(t, err)

	lockAcquiredDuringOpen := false
	wrapped := &probeLockCheckFS{
		Fs: localFs,
		onOpen: func() {
			if namespace.TryLock() {
				lockAcquiredDuringOpen = true
				namespace.Unlock()
			}
		},
	}
	config.Data().SetValue("ProbeUnlocked", "type", "local")
	cache.Put("ProbeUnlocked:", wrapped)

	var fault RbError
	r := RbDocOpenDirectRead("ProbeUnlocked:short.jpg", 300*1024, &fault)
	require.NotNil(t, r, "%+v", fault)
	defer r.Close()

	// Requesting past EOF from inside the short tail chunk clamps cleanly to remaining bytes.
	tailStart := int64(256 * 1024)
	buf := make([]byte, 64*1024)
	n := r.ReadAt(buf, len(buf), tailStart+1024, &fault)
	wantLen := fileSize - int(tailStart+1024)
	require.Equal(t, wantLen, n, "%+v", fault)
	require.Equal(t, payload[tailStart+1024:], buf[:n])
	require.Equal(t, int64(44*1024), r.BytesRead())
	require.True(t, lockAcquiredDuringOpen, "namespace.RLock must not be held during ReadAt network I/O")
}

type probeCancelFS struct {
	fs.Fs
	open func(ctx context.Context, obj fs.Object, opts ...fs.OpenOption) (io.ReadCloser, error)
}

func (f *probeCancelFS) NewObject(ctx context.Context, name string) (fs.Object, error) {
	o, err := f.Fs.NewObject(ctx, name)
	if err != nil {
		return nil, err
	}
	return &probeCancelObject{Object: o, open: f.open}, nil
}

type probeCancelObject struct {
	fs.Object
	open func(ctx context.Context, obj fs.Object, opts ...fs.OpenOption) (io.ReadCloser, error)
}

func (o *probeCancelObject) Open(ctx context.Context, opts ...fs.OpenOption) (io.ReadCloser, error) {
	return o.open(ctx, o.Object, opts...)
}

type blockingReadCloser struct {
	ctx     context.Context
	entered chan struct{}
}

func (b *blockingReadCloser) Read(_ []byte) (int, error) {
	select {
	case <-b.entered:
	default:
		close(b.entered)
	}
	<-b.ctx.Done()
	return 0, b.ctx.Err()
}

func (b *blockingReadCloser) Close() error {
	return nil
}

func TestDirectReadCloseCancelsInFlightOpenAndRead(t *testing.T) {
	const fileSize = 512 * 1024
	payload := deterministicProbePayload(fileSize)

	t.Run("cancels blocked Open", func(t *testing.T) {
		storageTestConfig(t)
		dir := t.TempDir()
		require.NoError(t, os.WriteFile(filepath.Join(dir, "video.mp4"), payload, 0600))
		localFs, err := fs.NewFs(context.Background(), dir)
		require.NoError(t, err)

		entered := make(chan struct{})
		wrapped := &probeCancelFS{
			Fs: localFs,
			open: func(ctx context.Context, _ fs.Object, _ ...fs.OpenOption) (io.ReadCloser, error) {
				close(entered)
				<-ctx.Done()
				return nil, ctx.Err()
			},
		}
		config.Data().SetValue("ProbeCancelOpen", "type", "local")
		cache.Put("ProbeCancelOpen:", wrapped)

		var openErr RbError
		r := RbDocOpenDirectRead("ProbeCancelOpen:video.mp4", 1024*1024, &openErr)
		require.NotNil(t, r, "%+v", openErr)

		type readResult struct {
			n     int
			fault RbError
		}
		done := make(chan readResult, 1)
		go func() {
			var fault RbError
			buf := make([]byte, 4096)
			n := r.ReadAt(buf, len(buf), 0, &fault)
			done <- readResult{n: n, fault: fault}
		}()

		select {
		case <-entered:
		case <-time.After(2 * time.Second):
			t.Fatal("timed out waiting for obj.Open to start")
		}

		closeDone := make(chan struct{})
		go func() {
			r.Close()
			close(closeDone)
		}()

		select {
		case res := <-done:
			require.Equal(t, -1, res.n)
			require.Equal(t, int(syscall.ECANCELED), res.fault.Code)
		case <-time.After(2 * time.Second):
			t.Fatal("ReadAt hung instead of cancelling when Close was called during Open")
		}

		select {
		case <-closeDone:
		case <-time.After(2 * time.Second):
			t.Fatal("Close hung waiting for cancelled Open")
		}

		var afterErr RbError
		require.Equal(t, -1, r.ReadAt(make([]byte, 16), 16, 0, &afterErr))
		require.Equal(t, int(syscall.EBADF), afterErr.Code)
	})

	t.Run("cancels blocked Read", func(t *testing.T) {
		storageTestConfig(t)
		dir := t.TempDir()
		require.NoError(t, os.WriteFile(filepath.Join(dir, "video.mp4"), payload, 0600))
		localFs, err := fs.NewFs(context.Background(), dir)
		require.NoError(t, err)

		entered := make(chan struct{})
		wrapped := &probeCancelFS{
			Fs: localFs,
			open: func(ctx context.Context, _ fs.Object, _ ...fs.OpenOption) (io.ReadCloser, error) {
				return &blockingReadCloser{ctx: ctx, entered: entered}, nil
			},
		}
		config.Data().SetValue("ProbeCancelRead", "type", "local")
		cache.Put("ProbeCancelRead:", wrapped)

		var openErr RbError
		r := RbDocOpenDirectRead("ProbeCancelRead:video.mp4", 1024*1024, &openErr)
		require.NotNil(t, r, "%+v", openErr)

		type readResult struct {
			n     int
			fault RbError
		}
		done := make(chan readResult, 1)
		go func() {
			var fault RbError
			buf := make([]byte, 4096)
			n := r.ReadAt(buf, len(buf), 0, &fault)
			done <- readResult{n: n, fault: fault}
		}()

		select {
		case <-entered:
		case <-time.After(2 * time.Second):
			t.Fatal("timed out waiting for rc.Read to start")
		}

		closeDone := make(chan struct{})
		go func() {
			r.Close()
			close(closeDone)
		}()

		select {
		case res := <-done:
			require.Equal(t, -1, res.n)
			require.Equal(t, int(syscall.ECANCELED), res.fault.Code)
		case <-time.After(2 * time.Second):
			t.Fatal("ReadAt hung instead of cancelling when Close was called during Read")
		}

		select {
		case <-closeDone:
		case <-time.After(2 * time.Second):
			t.Fatal("Close hung waiting for cancelled Read")
		}

		var afterErr RbError
		require.Equal(t, -1, r.ReadAt(make([]byte, 16), 16, 0, &afterErr))
		require.Equal(t, int(syscall.EBADF), afterErr.Code)
	})
}

func TestDirectReadRejectsPendingWritebackAndReportsModTime(t *testing.T) {
	const remote = "ProbeDirtyDrive"
	storageTestConfig(t)
	dir := t.TempDir()
	require.NoError(t, os.WriteFile(filepath.Join(dir, "photo.jpg"), []byte("old"), 0600))
	actual, err := fs.NewFs(context.Background(), dir)
	require.NoError(t, err)
	backend := &competingUploadBackend{gatedUploadBackend: &gatedUploadBackend{
		Fs: actual, start: make(chan struct{}), resume: make(chan struct{}),
	}}
	close(backend.resume)

	config.Data().SetValue(remote, "type", "drive")
	require.NoError(t, config.Data().Save())
	cache.Put(remote+":", backend)

	oldPaused, oldOffline := paused.Swap(true), offline.Swap(false)
	t.Cleanup(func() {
		paused.Store(oldPaused)
		offline.Store(oldOffline)
		applyScheduling()
	})
	applyScheduling()

	// Clean listing and direct read must agree on size and modification time.
	var fault RbError
	listedBefore := RbDocListDir(remote+":", &fault)
	require.NotNil(t, listedBefore, "%+v", fault)
	require.Equal(t, 1, listedBefore.Size())
	beforeEntry := listedBefore.Get(0)
	require.Equal(t, int64(3), beforeEntry.Size)

	cleanReader := RbDocOpenDirectRead(remote+":photo.jpg", 1024, &fault)
	require.NotNil(t, cleanReader, "%+v", fault)
	require.Equal(t, beforeEntry.Size, cleanReader.GetSize())
	require.Equal(t, beforeEntry.ModTime, cleanReader.GetModTime())
	cleanReader.Close()

	// Opening a clean file read-only in a viewer must NOT block direct thumbnail reads.
	ro := RbDocOpen(remote+":photo.jpg", syscall.O_RDONLY, 0, &fault)
	require.NotNil(t, ro, "%+v", fault)
	readWhileViewing := RbDocOpenDirectRead(remote+":photo.jpg", 1024, &fault)
	require.NotNil(t, readWhileViewing, "read-only open must not trigger EBUSY: %+v", fault)
	require.Equal(t, beforeEntry.Size, readWhileViewing.GetSize())
	readWhileViewing.Close()
	require.True(t, ro.Close(&fault), "%+v", fault)

	// Overwrite existing file while background uploads are paused: VFS listing now shows
	// 9 bytes while the backend still holds the old 3-byte object.
	fh := RbDocOpen(remote+":photo.jpg", syscall.O_RDWR|syscall.O_TRUNC, 0600, &fault)
	require.NotNil(t, fh, "%+v", fault)
	// Even before Close(), an open writer handle must trigger EBUSY.
	fault = RbError{}
	require.Nil(t, RbDocOpenDirectRead(remote+":photo.jpg", 1024, &fault))
	require.Equal(t, int(syscall.EBUSY), fault.Code)

	updated := []byte("new-photo")
	require.Equal(t, len(updated), fh.WriteAt(updated, len(updated), 0, &fault), "%+v", fault)
	require.True(t, fh.Close(&fault), "%+v", fault)

	listedDirty := RbDocListDir(remote+":", &fault)
	require.NotNil(t, listedDirty, "%+v", fault)
	require.Equal(t, 1, listedDirty.Size())
	require.Equal(t, int64(len(updated)), listedDirty.Get(0).Size)

	// Direct read must refuse with EBUSY rather than returning the stale 3-byte backend object.
	fault = RbError{}
	require.Nil(t, RbDocOpenDirectRead(remote+":photo.jpg", 1024, &fault))
	require.Equal(t, int(syscall.EBUSY), fault.Code)

	// Also create a fresh file while paused, verify EBUSY while pending, then resume uploads
	// and verify direct read succeeds with matching size and ModTime once committed.
	freshPayload := []byte("fresh-image-data")
	fh2 := RbDocOpen(remote+":fresh.jpg", syscall.O_RDWR|syscall.O_CREAT|syscall.O_TRUNC, 0600, &fault)
	require.NotNil(t, fh2, "%+v", fault)
	require.Equal(t, len(freshPayload), fh2.WriteAt(freshPayload, len(freshPayload), 0, &fault), "%+v", fault)
	require.True(t, fh2.Close(&fault), "%+v", fault)

	fault = RbError{}
	require.Nil(t, RbDocOpenDirectRead(remote+":fresh.jpg", 1024, &fault))
	require.Equal(t, int(syscall.EBUSY), fault.Code)

	paused.Store(false)
	applyScheduling()
	v, err := getVfs(remote + ":")
	require.NoError(t, err)
	v.DataCache().Nudge("fresh.jpg")
	require.Eventually(t, func() bool {
		return !v.DataCache().Protected("fresh.jpg")
	}, 10*time.Second, 25*time.Millisecond)

	fault = RbError{}
	freshEntry := RbDocStat(remote+":fresh.jpg", &fault)
	require.NotNil(t, freshEntry, "%+v", fault)
	require.Equal(t, int64(len(freshPayload)), freshEntry.Size)

	afterReader := RbDocOpenDirectRead(remote+":fresh.jpg", 1024, &fault)
	require.NotNil(t, afterReader, "%+v", fault)
	defer afterReader.Close()
	require.Equal(t, freshEntry.Size, afterReader.GetSize())
	require.Equal(t, freshEntry.ModTime, afterReader.GetModTime())
	buf := make([]byte, len(freshPayload))
	require.Equal(t, len(freshPayload), afterReader.ReadAt(buf, len(buf), 0, &fault), "%+v", fault)
	require.Equal(t, freshPayload, buf)
}

func BenchmarkHasPendingDirectReadConflict10k(b *testing.B) {
	const remote = "BenchConflict10k"
	dir := b.TempDir()
	cacheDir := filepath.Join(dir, "cache")
	require.NoError(b, os.MkdirAll(cacheDir, 0700))
	oldCache := config.GetCacheDir()
	require.NoError(b, config.SetCacheDir(cacheDir))
	b.Cleanup(func() {
		RbCacheClearAll(true)
		_ = config.SetCacheDir(oldCache)
	})

	dataDir := filepath.Join(dir, "remote")
	require.NoError(b, os.MkdirAll(dataDir, 0700))
	require.NoError(b, os.WriteFile(filepath.Join(dataDir, "target.jpg"), []byte("jpeg"), 0600))
	backend, err := fs.NewFs(context.Background(), dataDir)
	require.NoError(b, err)
	config.Data().SetValue(remote, "type", "drive")
	cache.Put(remote+":", backend)

	v, err := getVfs(remote + ":")
	require.NoError(b, err)
	dc := v.DataCache()
	require.NotNil(b, dc)

	// Populate exactly 10,000 clean VFS cache entries in the cache map.
	for i := 0; i < 10_000; i++ {
		_ = dc.Item(fmt.Sprintf("item/%05d.jpg", i))
	}
	_ = dc.Item("target.jpg")

	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		if hasPendingDirectReadConflict(remote+":", "target.jpg") {
			b.Fatal("unexpected pending write conflict for clean item")
		}
	}
}

func TestDirectReadConflictLookupAvoidsFullInventoryScan(t *testing.T) {
	const remote = "ConflictO1Remote"
	storageTestConfig(t)
	dir := t.TempDir()
	require.NoError(t, os.WriteFile(filepath.Join(dir, "clean.jpg"), []byte("jpeg"), 0600))
	backend, err := fs.NewFs(context.Background(), dir)
	require.NoError(t, err)
	config.Data().SetValue(remote, "type", "drive")
	cache.Put(remote+":", backend)

	v, err := getVfs(remote + ":")
	require.NoError(t, err)
	dc := v.DataCache()
	require.NotNil(t, dc)

	for i := 0; i < 10_000; i++ {
		_ = dc.Item(fmt.Sprintf("item/%05d.jpg", i))
	}
	_ = dc.Item("clean.jpg")

	allocs := testing.AllocsPerRun(100, func() {
		if hasPendingDirectReadConflict(remote+":", "clean.jpg") {
			t.Fatal("clean item must not report conflict")
		}
	})
	require.LessOrEqual(t, allocs, 1.0, "expected O(1) conflict lookup without copying 10k cache inventory, got %.1f allocs/op", allocs)
}
