// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"path"
	"slices"
	"strings"
	"sync"

	"github.com/rclone/rclone/fs/fspath"
)

// A copy or move may perform many network requests. Keep its source and
// target stable without blocking SAF operations on unrelated directories.
type documentPath struct{ backend, path string }
type documentOperation struct {
	writes bool
	paths  []documentPath
}

var documentOps = struct {
	sync.Mutex
	queue   []*documentOperation
	changed *sync.Cond
}{}

func init() { documentOps.changed = sync.NewCond(&documentOps.Mutex) }

func (a documentPath) contains(b documentPath) bool {
	return a.backend == b.backend && (a.path == b.path || a.path == "/" || strings.HasPrefix(b.path, a.path+"/"))
}

func (op *documentOperation) conflicts(other *documentOperation) bool {
	if !op.writes && !other.writes {
		return false
	}
	for _, a := range op.paths {
		for _, b := range other.paths {
			if a.contains(b) || b.contains(a) {
				return true
			}
		}
	}
	return false
}

// Call with namespace.RLock held so configuration replacement cannot change
// what a path means. Resolve aliases before ordering conflicting operations.
func reserveDocuments(writes bool, docs ...string) (func(), error) {
	op := &documentOperation{writes: writes}
	for _, doc := range docs {
		remote, name, err := fspath.SplitFs(doc)
		if err != nil {
			return nil, err
		}
		f, err := getFs(remote)
		if err != nil {
			return nil, err
		}
		op.paths = append(op.paths, documentPath{f.Name(), path.Join("/", f.Root(), name)})
	}
	documentOps.Lock()
	documentOps.queue = append(documentOps.queue, op)
	for {
		index := slices.Index(documentOps.queue, op)
		if !slices.ContainsFunc(documentOps.queue[:index], op.conflicts) {
			break
		}
		documentOps.changed.Wait()
	}
	documentOps.Unlock()
	return func() {
		documentOps.Lock()
		i := slices.Index(documentOps.queue, op)
		documentOps.queue = slices.Delete(documentOps.queue, i, i+1)
		documentOps.changed.Broadcast()
		documentOps.Unlock()
	}, nil
}
