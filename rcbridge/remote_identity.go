// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"syscall"

	"github.com/rclone/rclone/fs"
	"github.com/rclone/rclone/fs/config"
	"github.com/rclone/rclone/fs/fspath"
	"github.com/rclone/rclone/lib/encoder"
)

// RbConfigDependencies finds named upstreams using the same path and list parsers
// as the wrapping backends. The caller supplies only routing options.
func RbConfigDependencies(routesJSON string) (string, error) {
	var routes map[string]map[string]string
	if err := json.Unmarshal([]byte(routesJSON), &routes); err != nil {
		return "", err
	}
	dependencies := make(map[string][]string, len(routes))
	for name, route := range routes {
		found := make(map[string]bool)
		var visit func(string, map[string]string)
		visit = func(kind string, options map[string]string) {
			var paths fs.SpaceSepList
			switch kind {
			case "alias", "archive", "cache", "chunker", "compress", "crypt", "hasher":
				paths = append(paths, options["remote"])
			case "combine", "union":
				value := options["upstreams"]
				if value == "" && kind == "union" {
					value = options["remotes"] // Older union configurations.
				}
				if err := paths.Set(value); err != nil {
					return // rclone also rejects this upstream list.
				}
			default:
				return
			}
			for _, path := range paths {
				if kind == "combine" {
					_, path, _ = strings.Cut(path, "=")
				}
				parsed, err := fspath.Parse(path)
				if err != nil || parsed.Name == "" {
					continue
				}
				backend, inline := strings.CutPrefix(parsed.Name, ":")
				if !inline {
					upstream, exists := routes[parsed.Name]
					if !exists {
						continue
					}
					found[parsed.Name] = true
					backend = upstream["type"]
				}
				if len(parsed.Config) > 0 {
					visit(backend, parsed.Config)
				}
			}
		}
		visit(route["type"], route)
		names := make([]string, 0, len(found))
		for upstream := range found {
			names = append(names, upstream)
		}
		slices.Sort(names)
		dependencies[name] = names
	}
	data, err := json.Marshal(dependencies)
	return string(data), err
}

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
