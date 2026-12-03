// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"encoding/json"
	"errors"
	"io/fs"
	"strings"
	"syscall"

	"github.com/rclone/rclone/fs/fspath"
)

// The app resolves its saved Android document grants to the currently bound
// Drive identities before each publication. Nothing in an imported rclone
// configuration can opt a newly selected account into reader backups.
var readerBackupFolders = map[string]string{} // guarded by namespace

func validReaderFolder(name string) bool {
	return fs.ValidPath(name) && name != "." && name != ".rsaf-recovery" && !strings.HasPrefix(name, ".rsaf-recovery/")
}

func RbIsReaderBackupFolder(doc string) bool {
	namespace.RLock()
	defer namespace.RUnlock()
	remote, folder, err := fspath.SplitFs(doc)
	return err == nil && validReaderFolder(folder) && managesDrive(remote)
}

func RbSetReaderBackupFolders(settingsJSON string, errOut *RbError) bool {
	namespace.Lock()
	defer namespace.Unlock()
	var selected map[string][]string
	if err := json.Unmarshal([]byte(settingsJSON), &selected); err != nil {
		assignError(errOut, err, syscall.EINVAL)
		return false
	}
	next := make(map[string]string, len(selected))
	for section, paths := range selected {
		remote := section + ":"
		if section == "" || strings.ContainsAny(section, ":/") || !managesDrive(remote) {
			assignError(errOut, errors.New("choose a managed Drive connection"), syscall.EINVAL)
			return false
		}
		for _, name := range paths {
			if !validReaderFolder(name) {
				assignError(errOut, errors.New("choose a reader subfolder outside the recovery folder"), syscall.EINVAL)
				return false
			}
		}
		encoded, _ := json.Marshal(paths)
		next[remote] = string(encoded)
	}
	vfsLock.Lock()
	defer vfsLock.Unlock()
	for remote, v := range vfsInstances {
		if v.Opt.SafeWriteback && v.DataCache() != nil {
			v.DataCache().SetReaderBackupFolders(next[remote])
		}
	}
	readerBackupFolders = next
	return true
}
