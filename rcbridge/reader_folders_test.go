// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"testing"

	"github.com/rclone/rclone/fs/config"
	"github.com/stretchr/testify/require"
)

func TestReaderBackupPolicyIsScopedToManagedSubfolders(t *testing.T) {
	storageTestConfig(t)
	config.Data().SetValue("Books", "type", "drive")
	config.Data().SetValue("Other", "type", "local")
	var fault RbError
	t.Cleanup(func() { RbSetReaderBackupFolders("{}", &fault) })
	require.True(t, RbSetReaderBackupFolders(`{"Books":["Mihon","Library/EhViewer"]}`, &fault), "%v", fault)
	want := readerBackupFolders["Books:"]
	require.JSONEq(t, `["Mihon","Library/EhViewer"]`, want)
	for _, invalid := range []string{
		`{"Other":["Mihon"]}`, `{"Books":[""]}`, `{"Books":["."]}`,
		`{"Books":["A/../B"]}`, `{"Books":["/outside"]}`, `{"Books":[".rsaf-recovery/nested"]}`,
	} {
		require.False(t, RbSetReaderBackupFolders(invalid, &fault), invalid)
		require.Equal(t, want, readerBackupFolders["Books:"])
	}
	require.True(t, RbSetReaderBackupFolders("{}", &fault))
	require.Empty(t, readerBackupFolders)
}
