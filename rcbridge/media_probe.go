// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"context"
	"errors"
	"io"
	"strings"
	"sync"
	"syscall"

	"github.com/rclone/rclone/fs"
	"github.com/rclone/rclone/fs/fspath"
)

const (
	directReadChunkSize = int64(256 * 1024)
	directReadSlots     = 4
)

type directReadChunk struct {
	start int64
	data  []byte
}

// RbDirectReader streams read-only byte ranges directly from an rclone
// fs.Object using a bounded 4-slot in-memory LRU buffer and a strict byte
// budget, bypassing the shared VFS disk cache.
type RbDirectReader struct {
	mu        sync.Mutex
	ctx       context.Context
	cancel    context.CancelFunc
	obj       fs.Object
	size      int64
	modTime   int64
	maxBytes  int64
	bytesRead int64
	chunks    []directReadChunk
	closed    bool
}

// RbDocOpenDirectRead opens a VFS-bypassing read-only range reader for doc
// capped at maxBytes total bytes fetched from the backend.
func RbDocOpenDirectRead(doc string, maxBytes int64, errOut *RbError) *RbDirectReader {
	if maxBytes <= 0 {
		assignError(errOut, syscall.EINVAL, syscall.EINVAL)
		return nil
	}

	obj, fallback, err := lookupDirectObject(doc)
	if err != nil {
		assignError(errOut, err, fallback)
		return nil
	}

	size := obj.Size()
	if size < 0 {
		assignError(errOut, errors.New("unknown object size"), syscall.EIO)
		return nil
	}
	modTime := obj.ModTime(context.Background()).UnixMilli()

	ctx, cancel := context.WithCancel(context.Background())
	return &RbDirectReader{
		ctx:      ctx,
		cancel:   cancel,
		obj:      obj,
		size:     size,
		modTime:  modTime,
		maxBytes: maxBytes,
	}
}

func lookupDirectObject(doc string) (fs.Object, syscall.Errno, error) {
	namespace.RLock()
	defer namespace.RUnlock()

	release, err := reserveDocuments(false, doc)
	if err != nil {
		return nil, syscall.EINVAL, err
	}
	defer release()

	remote, name, err := fspath.SplitFs(doc)
	if err != nil {
		return nil, syscall.EINVAL, err
	}
	if name == "" || strings.HasSuffix(name, "/") {
		return nil, syscall.EISDIR, fs.ErrorIsDir
	}
	if hasPendingDirectReadConflict(remote, name) {
		return nil, syscall.EBUSY, syscall.EBUSY
	}

	f, err := getFs(remote)
	if err != nil {
		return nil, syscall.EINVAL, err
	}

	obj, err := f.NewObject(context.Background(), name)
	if err != nil {
		return nil, syscall.EIO, err
	}
	return obj, 0, nil
}

func hasPendingDirectReadConflict(remote, name string) bool {
	if hasWriteHandle(remote, name) {
		return true
	}
	vfsLock.Lock()
	v := vfsInstances[remote]
	vfsLock.Unlock()
	if v != nil {
		if c := v.DataCache(); c != nil && c.HasPendingWrite(name) {
			return true
		}
	}
	return false
}

// GetSize returns the object size in bytes.
func (r *RbDirectReader) GetSize() int64 {
	if r == nil {
		return -1
	}
	return r.size
}

// GetModTime returns the object's modification time in Unix milliseconds,
// matching RbDirEntry.ModTime.
func (r *RbDirectReader) GetModTime() int64 {
	if r == nil {
		return 0
	}
	return r.modTime
}

// BytesRead returns the total number of bytes fetched from the remote object.
func (r *RbDirectReader) BytesRead() int64 {
	if r == nil {
		return 0
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.bytesRead
}

// ReadAt reads up to size bytes starting at offset into data.
func (r *RbDirectReader) ReadAt(data []byte, size int, offset int64, errOut *RbError) int {
	if r == nil {
		assignError(errOut, syscall.EBADF, syscall.EBADF)
		return -1
	}
	r.mu.Lock()
	defer r.mu.Unlock()

	if r.closed {
		assignError(errOut, syscall.EBADF, syscall.EBADF)
		return -1
	}
	if r.ctx != nil && r.ctx.Err() != nil {
		assignError(errOut, syscall.ECANCELED, syscall.ECANCELED)
		return -1
	}
	if offset < 0 || size < 0 {
		assignError(errOut, syscall.EINVAL, syscall.EINVAL)
		return -1
	}
	if offset >= r.size || size == 0 || len(data) == 0 {
		return 0
	}

	want := min(int64(size), r.size-offset, int64(len(data)))
	if want <= 0 {
		return 0
	}

	copied := 0
	for int64(copied) < want {
		pos := offset + int64(copied)
		chunkStart := (pos / directReadChunkSize) * directReadChunkSize
		chunk, err := r.getChunkLocked(chunkStart)
		if err != nil {
			assignError(errOut, err, syscall.EIO)
			return -1
		}
		inChunk := int(pos - chunkStart)
		n := copy(data[copied:int(want)], chunk[inChunk:])
		if n == 0 {
			assignError(errOut, io.ErrUnexpectedEOF, syscall.EIO)
			return -1
		}
		copied += n
	}

	return copied
}

func (r *RbDirectReader) getChunkLocked(chunkStart int64) ([]byte, error) {
	ctx := r.ctx
	if ctx == nil {
		ctx = context.Background()
	}
	if ctx.Err() != nil {
		return nil, syscall.ECANCELED
	}
	for i, c := range r.chunks {
		if c.start == chunkStart {
			if i > 0 {
				copy(r.chunks[1:i+1], r.chunks[:i])
				r.chunks[0] = c
			}
			return c.data, nil
		}
	}

	chunkEnd := min(chunkStart+directReadChunkSize, r.size) - 1
	chunkLen := chunkEnd - chunkStart + 1
	if r.bytesRead+chunkLen > r.maxBytes {
		return nil, syscall.EFBIG
	}

	rc, err := r.obj.Open(ctx, &fs.RangeOption{
		Start: chunkStart,
		End:   chunkEnd,
	})
	if err != nil {
		if errors.Is(err, context.Canceled) || ctx.Err() != nil {
			return nil, syscall.ECANCELED
		}
		return nil, err
	}

	buf := make([]byte, chunkLen)
	n, readErr := io.ReadFull(rc, buf)
	closeErr := rc.Close()
	r.bytesRead += int64(n)
	if readErr != nil {
		if errors.Is(readErr, context.Canceled) || ctx.Err() != nil {
			return nil, syscall.ECANCELED
		}
		return nil, readErr
	}
	if closeErr != nil {
		if errors.Is(closeErr, context.Canceled) || ctx.Err() != nil {
			return nil, syscall.ECANCELED
		}
		return nil, closeErr
	}
	if ctx.Err() != nil {
		return nil, syscall.ECANCELED
	}

	if len(r.chunks) >= directReadSlots {
		r.chunks = r.chunks[:directReadSlots-1]
	}
	r.chunks = append(r.chunks, directReadChunk{})
	copy(r.chunks[1:], r.chunks[:len(r.chunks)-1])
	r.chunks[0] = directReadChunk{
		start: chunkStart,
		data:  buf,
	}
	return buf, nil
}

// Close cancels any in-flight range read, marks the reader closed, and
// releases its in-memory chunk buffer.
func (r *RbDirectReader) Close() {
	if r == nil {
		return
	}
	if r.cancel != nil {
		r.cancel()
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	r.closed = true
	r.chunks = nil
}
