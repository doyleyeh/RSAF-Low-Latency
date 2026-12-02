// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"os"
	"path/filepath"
	"syscall"

	"github.com/rclone/rclone/fs/config"
)

// RbRetireConfigCaches detaches active filesystems and retires old clean file data
// before a changed account or root is made visible to Android. Inactive caches
// may belong to wrapper remotes and cannot always be attributed by their name.
func RbRetireConfigCaches(errOut *RbError) bool {
	namespace.Lock()
	defer namespace.Unlock()
	if busyRemote("") {
		assignError(errOut, syscall.EBUSY, syscall.EBUSY)
		return false
	}
	clearInstances(false)
	vfsLock.Lock()
	defer vfsLock.Unlock()
	for _, tree := range []string{"vfs", "vfsMeta"} {
		if err := os.RemoveAll(filepath.Join(config.GetCacheDir(), tree)); err != nil {
			assignError(errOut, err, syscall.EIO)
			return false
		}
	}
	inactiveState.Store(nil)
	return true
}
