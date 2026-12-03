// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"encoding/json"
	"os"
	"path/filepath"
	"syscall"
	"testing"

	"github.com/rclone/rclone/vfs/vfscache"
	"github.com/stretchr/testify/require"
)

func TestRoutingUsesOnlyRealWrapperUpstreams(t *testing.T) {
	routes := map[string]map[string]string{
		"Drive": {"type": "drive"}, "GoogleDrive": {"type": "drive"}, "My Drive": {"type": "drive"},
		"alias":       {"type": "alias", "remote": "GoogleDrive:books/Drive:titles"},
		"local":       {"type": "alias", "remote": "/local/GoogleDrive:books"},
		"combined":    {"type": "combine", "upstreams": `"first shelf=My Drive:books" other=alias,remote='Drive:':more`},
		"inline":      {"type": "alias", "remote": ":crypt,remote='GoogleDrive:books':files"},
		"legacyUnion": {"type": "union", "remotes": `"My Drive:one" GoogleDrive:two`},
		"unrelated":   {"type": "drive", "description": "Drive: books", "remote": "Drive:"},
	}
	in, err := json.Marshal(routes)
	require.NoError(t, err)
	result, err := RbConfigDependencies(string(in))
	require.NoError(t, err)
	var dependencies map[string][]string
	require.NoError(t, json.Unmarshal([]byte(result), &dependencies))
	require.Equal(t, []string{"GoogleDrive"}, dependencies["alias"])
	require.Empty(t, dependencies["local"])
	require.Equal(t, []string{"Drive", "My Drive", "alias"}, dependencies["combined"])
	require.Equal(t, []string{"GoogleDrive"}, dependencies["inline"])
	require.Equal(t, []string{"GoogleDrive", "My Drive"}, dependencies["legacyUnion"])
	require.Empty(t, dependencies["unrelated"])
}

func TestDestinationChangeRetiresColdBytesAndPreservesPendingBytes(t *testing.T) {
	root := recoverySandbox(t)
	const rel = "cold/previous"
	payload := filepath.Join(root, "vfs", rel)
	meta := filepath.Join(root, "vfsMeta", rel)
	recoveryPair(t, root, "reader/chapter", "kept", vfscache.Info{Size: 4, Fingerprint: "verified"})
	recoveryPair(t, root, aliasCachePrefix+"wrapper/marker", "old", vfscache.Info{Size: 3, Fingerprint: "verified"})
	recoveryPair(t, root, stockPrefetchCachePrefix+"cold/page", "old", vfscache.Info{Size: 3, Fingerprint: "verified"})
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
	require.NoFileExists(t, filepath.Join(root, "vfs", stockPrefetchCachePrefix+"cold", "page"))
	content, err = os.ReadFile(filepath.Join(root, "vfs", "reader", "chapter"))
	require.NoError(t, err)
	require.Equal(t, "kept", string(content))
}
