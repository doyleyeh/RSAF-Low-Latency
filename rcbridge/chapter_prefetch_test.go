// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"bytes"
	"context"
	"io"
	"math"
	"os"
	"path/filepath"
	"sync"
	"syscall"
	"testing"

	_ "github.com/rclone/rclone/backend/local"
	"github.com/rclone/rclone/fs"
	"github.com/rclone/rclone/fs/config"
	"github.com/rclone/rclone/vfs"
	"github.com/rclone/rclone/vfs/vfscache"
	"github.com/rclone/rclone/vfs/vfscommon"
	"github.com/stretchr/testify/require"
)

type chapterRangeFS struct {
	fs.Fs
	mu       sync.Mutex
	ranges   []fs.RangeOption
	whenOpen func()
	idPrefix string
}

func (f *chapterRangeFS) List(ctx context.Context, dir string) (fs.DirEntries, error) {
	entries, err := f.Fs.List(ctx, dir)
	for i, entry := range entries {
		if o, ok := entry.(fs.Object); ok {
			entries[i] = &chapterRangeObject{o, f, f.idPrefix + o.Remote()}
		}
	}
	return entries, err
}

func (f *chapterRangeFS) NewObject(ctx context.Context, remote string) (fs.Object, error) {
	o, err := f.Fs.NewObject(ctx, remote)
	if err != nil {
		return nil, err
	}
	return &chapterRangeObject{o, f, f.idPrefix + o.Remote()}, nil
}

type chapterRangeObject struct {
	fs.Object
	trace *chapterRangeFS
	id    string
}

func (o *chapterRangeObject) ID() string { return o.id }

func (o *chapterRangeObject) Open(ctx context.Context, opts ...fs.OpenOption) (io.ReadCloser, error) {
	r := fs.RangeOption{End: -1}
	for _, opt := range opts {
		if p, ok := opt.(*fs.RangeOption); ok {
			r = *p
		}
	}
	o.trace.mu.Lock()
	o.trace.ranges = append(o.trace.ranges, r)
	hook := o.trace.whenOpen
	o.trace.whenOpen = nil
	o.trace.mu.Unlock()
	if hook != nil {
		hook()
	}
	return o.Object.Open(ctx, opts...)
}

func TestSpeculativeChapterFillsCleanHolesWithinStorageLimits(t *testing.T) {
	root := t.TempDir()
	cacheDir := config.GetCacheDir()
	require.NoError(t, config.SetCacheDir(t.TempDir()))
	t.Cleanup(func() { require.NoError(t, config.SetCacheDir(cacheDir)) })
	payload := bytes.Repeat([]byte("chapter-content"), 100000)
	size := int64(len(payload))
	require.NoError(t, os.WriteFile(filepath.Join(root, "chapter.cbz"), payload, 0600))
	require.NoError(t, os.WriteFile(filepath.Join(root, "other.cbz"), payload, 0600))
	f, err := fs.NewFs(context.Background(), root)
	require.NoError(t, err)
	opt := vfscommon.Opt
	opt.CacheMode, opt.HandleCaching, opt.CachePollInterval = vfscommon.CacheModeFull, 0, 0
	opt.ReadAhead = 64 << 20
	trace := &chapterRangeFS{Fs: f}
	v := vfs.New(context.Background(), trace, &opt)
	t.Cleanup(v.Shutdown)
	open := func(flags int) *vfs.RWFileHandle {
		h, err := v.OpenFile("chapter.cbz", flags, 0)
		require.NoError(t, err)
		return h.(*vfs.RWFileHandle)
	}
	h := open(os.O_RDONLY)
	t.Cleanup(func() { require.NoError(t, h.Close()) })
	_, err = h.PrefetchMissingChunk(0, size, size, 0, nil)
	require.Error(t, err, "ordinary reader must not be used as a prefetch handle")
	h.SetSpeculative()
	_, err = h.PrefetchMissingChunk(0, size-1, size, 0, nil)
	require.Error(t, err)
	_, err = h.PrefetchMissingChunk(0, size, size-1, 0, nil)
	require.Error(t, err, "chapter exceeds its cache budget")
	_, err = h.PrefetchMissingChunk(0, size, size, math.MaxInt64, nil)
	require.Error(t, err, "insufficient free storage for remaining uncached bytes")
	item := v.DataCache().Item("chapter.cbz")
	require.Zero(t, item.CachedRanges(0, size).Size())
	// The cached head of another open chapter consumes the same quota.
	other, err := v.OpenFile("other.cbz", os.O_RDONLY, 0)
	require.NoError(t, err)
	t.Cleanup(func() { require.NoError(t, other.Close()) })
	otherHandle := other.(*vfs.RWFileHandle)
	otherHandle.SetSpeculative()
	otherBytes, err := otherHandle.PrefetchMissingChunk(0, size, size, 0, nil)
	require.NoError(t, err)
	require.Equal(t, int64(256<<10), otherBytes)
	_, err = h.PrefetchMissingChunk(0, size, size+otherBytes-1, 0, nil)
	require.Error(t, err, "the archive cannot fit alongside another active chapter")
	require.Zero(t, item.CachedRanges(0, size).Size())
	limit := size + otherBytes

	// Seed the head, a middle range, and the tail (as Mihon's ZIP reader might).
	for _, r := range [][2]int{{0, 64}, {96, 128}, {len(payload) - 32, len(payload)}} {
		_, _, err := item.WriteAtNoOverwrite(payload[r[0]:r[1]], int64(r[0]))
		require.NoError(t, err)
	}
	beforeHits, beforeReads := vfscache.ForegroundReadTotals()
	_, err = h.PrefetchMissingChunk(0, size, limit, 0, func() int64 { return 1 })
	require.Error(t, err, "storage held by another remote counts against the global limit")
	scans := 0
	otherCacheBytes := func() int64 {
		scans++
		return 0
	}
	cursor, err := h.PrefetchMissingChunk(0, size, limit, 0, otherCacheBytes)
	require.NoError(t, err)
	require.Equal(t, int64(96), cursor, "skip the head and request only the first hole")
	trace.mu.Lock()
	firstGets := append([]fs.RangeOption(nil), trace.ranges...)
	trace.mu.Unlock()
	require.Equal(t, []fs.RangeOption{{Start: 0, End: otherBytes - 1}, {Start: 64, End: 95}}, firstGets,
		"even with 64 MiB foreground ReadAhead the backend receives exactly one closed range per step")
	for cursor < size {
		next, err := h.PrefetchMissingChunk(cursor, size, limit, 0, otherCacheBytes)
		require.NoError(t, err)
		require.Greater(t, next, cursor)
		cursor = next
	}
	require.Equal(t, size, item.CachedRanges(0, size).Size())
	require.Equal(t, 1, scans, "self-prefetch should not rescan the cache inventory for every chunk")
	require.False(t, item.IsDirty())
	hits, reads := vfscache.ForegroundReadTotals()
	require.Equal(t, beforeHits, hits)
	require.Equal(t, beforeReads, reads)
	cursor, err = h.PrefetchMissingChunk(0, size, size, math.MaxInt64, nil)
	require.NoError(t, err, "fully cached chapters allocate no storage")
	require.Equal(t, size, cursor)
	got := make([]byte, len(payload))
	_, err = h.ReadAt(got, 0)
	require.NoError(t, err)
	require.Equal(t, payload, got)

	w := open(os.O_RDWR)
	_, err = h.PrefetchMissingChunk(0, size, size, 0, nil)
	require.Error(t, err, "an active writer owns this chapter")
	w.SetSpeculative()
	_, err = w.PrefetchMissingChunk(0, size, size, 0, nil)
	require.Error(t, err, "writable handles must never run prefetch")
	require.NoError(t, w.Close())

	otherItem := v.DataCache().Item("other.cbz")
	// A directory listing can refresh a Drive object without changing its ID.
	// Have a second frontend reader use that fresh wrapper during a range GET.
	v.Opt.DirCacheTime = 0
	refreshOther := func() {
		r, err := v.OpenFile("other.cbz", os.O_RDONLY, 0)
		require.NoError(t, err)
		_, err = r.Seek(0, io.SeekEnd)
		require.NoError(t, err)
		require.NoError(t, r.Close())
	}
	trace.whenOpen = refreshOther
	rejected, err := otherHandle.PrefetchMissingChunk(otherBytes, size, 2*size, 0, nil)
	require.ErrorIs(t, err, syscall.EAGAIN, "retry a refreshed wrapper for the same clean Drive object")
	require.Equal(t, int64(-1), rejected)
	require.Zero(t, otherItem.CachedRanges(otherBytes, size-otherBytes).Size())

	marker := []byte("foreground data")
	trace.whenOpen = func() {
		_, _, err := otherItem.WriteAtNoOverwrite(marker, otherBytes+5)
		require.NoError(t, err)
	}
	next, err := otherHandle.PrefetchMissingChunk(otherBytes, size, 2*size, 0, nil)
	require.NoError(t, err)
	cacheFile, err := os.Open(filepath.Join(v.DataCache().DataRoot(), "other.cbz"))
	require.NoError(t, err)
	got = make([]byte, len(marker))
	_, err = cacheFile.ReadAt(got, otherBytes+5)
	require.NoError(t, err)
	require.NoError(t, cacheFile.Close())
	require.Equal(t, marker, got, "preserve foreground bytes cached while the GET was in flight")

	trace.idPrefix = "replacement-"
	trace.whenOpen = refreshOther
	_, err = otherHandle.PrefetchMissingChunk(next, size, 2*size, 0, nil)
	require.ErrorIs(t, err, syscall.EBUSY, "a different Drive ID must stop even when the fingerprint matches")
	require.Zero(t, otherItem.CachedRanges(next, size-next).Size())

	trace.whenOpen = func() {
		writer, err := v.OpenFile("other.cbz", os.O_RDWR, 0)
		require.NoError(t, err)
		t.Cleanup(func() { require.NoError(t, writer.Close()) })
		_, err = writer.WriteAt(marker, 0)
		require.NoError(t, err)
	}
	_, err = otherHandle.PrefetchMissingChunk(next, size, 2*size, 0, nil)
	require.ErrorIs(t, err, syscall.EBUSY, "reject the result if a foreground writer modified the archive in flight")
	require.Zero(t, otherItem.CachedRanges(next, size-next).Size())

}
