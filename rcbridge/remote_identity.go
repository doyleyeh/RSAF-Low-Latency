// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"syscall"

	"github.com/rclone/rclone/fs/config"
	"github.com/rclone/rclone/lib/encoder"
)

// RbRetireConfigCaches detaches active filesystems and retires old clean file data
// before a changed account or root is made visible to Android. Kotlin includes
// changed wrapper remotes in this set. Unrelated offline pages remain cached.
func RbRetireConfigCaches(namesJSON string, errOut *RbError) bool {
	var names []string
	if err := json.Unmarshal([]byte(namesJSON), &names); err != nil {
		assignError(errOut, err, syscall.EINVAL)
		return false
	}
	retired := make(map[string]bool, len(names))
	for _, name := range names {
		retired[name] = true
	}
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
		base := filepath.Join(config.GetCacheDir(), tree)
		entries, err := os.ReadDir(base)
		if errors.Is(err, os.ErrNotExist) {
			continue
		}
		if err != nil {
			assignError(errOut, err, syscall.EIO)
			return false
		}
		for _, entry := range entries {
			remote := strings.TrimPrefix(encoder.OS.ToStandardName(entry.Name()), aliasCachePrefix)
			if retired[remote] {
				// Use the enumerated on-disk name, never an input string, as a path component.
				if err := os.RemoveAll(filepath.Join(base, entry.Name())); err != nil {
					assignError(errOut, err, syscall.EIO)
					return false
				}
			}
		}
	}
	inactiveState.Store(nil)
	return true
}
