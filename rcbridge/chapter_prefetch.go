// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"os"
	"strings"
	"syscall"

	"github.com/rclone/rclone/vfs"
	"github.com/rclone/rclone/vfs/vfscache"
)

// Subtract storage in other VFS roots from the app-wide budget. The handle
// accounts for its own root under its per-remote limit. Include inactive roots
// using the same on-disk inventory as the cache cleaner.
func otherChapterCacheBytes(current *vfscache.Cache) int64 {
	if inactiveState.Load() == nil {
		safeSweep(false)
	}
	vfsLock.Lock()
	defer vfsLock.Unlock()
	roots := map[string]bool{canonicalRoot(current.DataRoot()): true}
	var used int64
	for _, v := range vfsInstances {
		c := v.DataCache()
		if c == nil {
			continue
		}
		root := canonicalRoot(c.DataRoot())
		if roots[root] {
			continue
		}
		roots[root] = true
		for _, e := range c.Entries() {
			used += e.Bytes
		}
	}
	if cold := inactiveState.Load(); cold != nil {
		for _, entry := range *cold {
			active := false
			for root := range roots {
				if entry.path == root || strings.HasPrefix(entry.path, root+string(os.PathSeparator)) {
					active = true
					break
				}
			}
			if !active {
				used += entry.bytes
			}
		}
	}
	return used
}

// PrefetchChapterChunk fills at most one missing VFS range for a speculative
// CBZ reader. Returning size means the remainder was already cached or is now
// complete. The caller rechecks foreground demand and the SAF grant between
// calls and closes its dedicated handle when it stops.
func (rbfile *RbFile) PrefetchChapterChunk(offset, size int64, errOut *RbError) int64 {
	fh, ok := rbfile.file.(*vfs.RWFileHandle)
	if !ok || !strings.HasSuffix(strings.ToLower(rbfile.doc), ".cbz") || !RbPerformanceCanPrefetch(rbfile.doc) {
		assignError(errOut, syscall.EPERM, syscall.EPERM)
		return -1
	}
	spec := getPerformanceSpec()
	next, err := fh.PrefetchMissingChunk(offset, size, spec.CacheMaxBytes, spec.MinFreeBytes, func() int64 {
		return otherChapterCacheBytes(fh.Node().VFS().DataCache())
	})
	if err != nil {
		assignError(errOut, err, syscall.EIO)
		return -1
	}
	return next
}
