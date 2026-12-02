// SPDX-License-Identifier: GPL-3.0-only

package rcbridge

import (
	"errors"
	"github.com/rclone/rclone/backend/drive"
	"github.com/rclone/rclone/fs/config"
	"syscall"
)

func init() { drive.AndroidAccountClient = newAndroidAccountClient }

func RbSetAndroidAccountTokens(source RbAndroidAccountTokens) {
	androidTokens.Lock()
	defer androidTokens.Unlock()
	androidTokens.source = source
}

func RbCreateAndroidDrive(remote, account, folder string, errOut *RbError) bool {
	if !RbConfigCheckName(remote, errOut) {
		return false
	}
	store := config.Data()
	if store.HasSection(remote) || account == "" {
		assignError(errOut, errors.New("remote already exists or account is missing"), syscall.EINVAL)
		return false
	}
	store.SetValue(remote, "type", "drive")
	store.SetValue(remote, "scope", "drive")
	store.SetValue(remote, "rsaf_android_account", account)
	if folder != "" {
		store.SetValue(remote, "root_folder_id", folder)
	}
	if !RbConfigSave(errOut) {
		store.DeleteSection(remote)
		return false
	}
	return true
}
