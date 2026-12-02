// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"os"
	"path/filepath"
	"syscall"
	"testing"

	"github.com/rclone/rclone/vfs/vfscache"
	"github.com/stretchr/testify/require"
)

func TestDestinationChangeRetiresColdBytesAndPreservesPendingBytes(t *testing.T) {
	root := recoverySandbox(t)
	const rel = "cold/previous"
	payload := filepath.Join(root, "vfs", rel)
	meta := filepath.Join(root, "vfsMeta", rel)
	recoveryPair(t, root, "reader/chapter", "kept", vfscache.Info{Size: 4, Fingerprint: "verified"})
	recoveryPair(t, root, aliasCachePrefix+"wrapper/marker", "old", vfscache.Info{Size: 3, Fingerprint: "verified"})
	recoveryPair(t, root, rel, "old", vfscache.Info{Dirty: true, Size: 3})
	var fault RbError
	const affected = `["cold","wrapper"]`
	require.False(t, RbRetireConfigCaches(affected, &fault))
	require.EqualValues(t, syscall.EBUSY, fault.Code)
	content, err := os.ReadFile(payload)
	require.NoError(t, err)
	require.Equal(t, "old", string(content))
	recoveryPair(t, root, rel, "old", vfscache.Info{Size: 3, Fingerprint: "verified"})
	require.True(t, RbRetireConfigCaches(affected, &fault))
	require.NoFileExists(t, payload)
	require.NoFileExists(t, meta)
	require.NoFileExists(t, filepath.Join(root, "vfs", aliasCachePrefix+"wrapper", "marker"))
	content, err = os.ReadFile(filepath.Join(root, "vfs", "reader", "chapter"))
	require.NoError(t, err)
	require.Equal(t, "kept", string(content))
}
