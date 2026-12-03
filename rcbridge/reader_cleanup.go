// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"archive/zip"
	"context"
	"crypto/md5"
	"encoding/hex"
	"errors"
	"io"
	"os"
	"path"
	"strings"
	"syscall"

	"github.com/rclone/rclone/fs"
	"github.com/rclone/rclone/fs/hash"
	"github.com/rclone/rclone/vfs"
)

// A completed archive can be read while the Drive client verifies and retires
// its former working directory. Every deferred operation names the exact folder
// and records the bytes that the reader saw when it requested deletion.
type readerCleanupFile struct {
	Size       int64
	Digest, ID string
	Revision   int64
}
type readerCleanupReceipt struct {
	Remote, Path, DirID string
	Archive             readerCleanupFile
	Files               map[string]readerCleanupFile
}
type readerDirRetireBackend interface {
	RetireReaderDir(context.Context, string, string, map[string]string, map[string]string, map[string]int64) error
}

func readerIdentity(entry fs.DirEntry) (id string, revision int64) {
	if stable, ok := entry.(fs.IDer); ok {
		id = stable.ID()
	}
	if version, ok := entry.(interface{ ReaderBaseVersion() int64 }); ok {
		revision = version.ReaderBaseVersion()
	}
	return id, revision
}

func readerDigest(r io.Reader, size int64) (string, error) {
	sum := md5.New()
	n, err := io.Copy(sum, r)
	if err != nil {
		return "", err
	}
	if n != size {
		return "", io.ErrUnexpectedEOF
	}
	return hex.EncodeToString(sum.Sum(nil)), nil
}

func snapshotCleanupFile(v *vfs.VFS, node vfs.Node) (readerCleanupFile, error) {
	f := readerCleanupFile{Size: node.Size()}
	if obj, ok := node.DirEntry().(fs.Object); ok && !v.DataCache().Protected(node.Path()) {
		f.ID, f.Revision = readerIdentity(obj)
		sum, err := obj.Hash(context.Background(), hash.MD5)
		if err != nil {
			return f, err
		}
		if sum != "" {
			f.Digest = sum
			return f, nil
		}
	}
	h, err := node.Open(os.O_RDONLY)
	if err != nil {
		return f, err
	}
	f.Digest, err = readerDigest(h, f.Size)
	closeErr := h.Close()
	if err == nil {
		err = closeErr
	}
	return f, err
}

func readerDirID(v *vfs.VFS, dir *vfs.Dir) string {
	if known, ok := dir.DirEntry().(fs.Directory); ok && known.ID() != "" {
		return known.ID()
	}
	parent := path.Dir(dir.Path())
	if parent == "." {
		parent = ""
	}
	entries, err := v.Fs().List(context.Background(), parent)
	if err != nil {
		return ""
	}
	var id string
	for _, entry := range entries {
		if entry.Remote() != dir.Path() {
			continue
		}
		d, ok := entry.(fs.Directory)
		if !ok || d.ID() == "" || id != "" {
			return ""
		}
		id = d.ID()
	}
	return id
}

func archiveForWorkingDir(name string) string { return strings.TrimSuffix(name, "_tmp") + ".cbz" }

func captureReaderCleanup(remote string, v *vfs.VFS, node vfs.Node) (*readerCleanupReceipt, error) {
	dir, ok := node.(*vfs.Dir)
	if !ok || !strings.HasSuffix(dir.Path(), "_tmp") {
		return nil, syscall.EBUSY
	}
	c := v.DataCache()
	if _, ok := v.Fs().(readerDirRetireBackend); !ok || !c.CanDeferReplace(dir.Path()+"/.nomedia") {
		return nil, syscall.EBUSY
	}
	for _, e := range c.Entries() {
		if strings.HasPrefix(e.Name, dir.Path()+"/") && e.Issue != "" {
			return nil, syscall.EBUSY
		}
	}
	id := readerDirID(v, dir)
	if id == "" {
		return nil, syscall.EBUSY
	}
	archive, err := v.Stat(archiveForWorkingDir(dir.Path()))
	if err != nil || !archive.Mode().IsRegular() || archive.Size() == 0 {
		return nil, syscall.EBUSY
	}
	j := &readerCleanupReceipt{Remote: remote, Path: dir.Path(), DirID: id, Files: make(map[string]readerCleanupFile)}
	j.Archive, err = snapshotCleanupFile(v, archive)
	if err != nil {
		return nil, err
	}
	children, err := dir.ReadDirAll()
	if err != nil {
		return nil, err
	}
	if len(children) == 0 {
		return nil, syscall.EBUSY
	}
	for _, child := range children {
		if !child.Mode().IsRegular() || strings.HasSuffix(child.Name(), ".tmp") {
			return nil, syscall.EBUSY
		}
		f, err := snapshotCleanupFile(v, child)
		if err != nil {
			return nil, err
		}
		j.Files[child.Name()] = f
	}
	return j, nil
}

// Check archive entries in the worker, including each decompressed page. An
// unrelated replacement archive or a page absent from the CBZ cancels retirement.
func (j *readerCleanupReceipt) verifyArchive(v *vfs.VFS) error {
	node, err := v.Stat(archiveForWorkingDir(j.Path))
	if err != nil {
		return err
	}
	current, err := snapshotCleanupFile(v, node)
	if err != nil {
		return err
	}
	if current.Size != j.Archive.Size || current.Digest != j.Archive.Digest {
		return syscall.ESTALE
	}
	h, err := node.Open(os.O_RDONLY)
	if err != nil {
		return err
	}
	defer h.Close()
	z, err := zip.NewReader(h, node.Size())
	if err != nil {
		return syscall.ESTALE
	}
	seen := map[string]bool{}
	for _, entry := range z.File {
		want, ok := j.Files[entry.Name]
		if !ok || seen[entry.Name] || entry.UncompressedSize64 != uint64(want.Size) {
			return syscall.ESTALE
		}
		r, err := entry.Open()
		if err != nil {
			return err
		}
		sum, err := readerDigest(r, want.Size)
		closeErr := r.Close()
		if err != nil || closeErr != nil || sum != want.Digest {
			return syscall.ESTALE
		}
		seen[entry.Name] = true
	}
	for name, want := range j.Files {
		if !seen[name] && !(name == ".nomedia" && want.Size == 0) {
			return syscall.ESTALE
		}
	}
	return nil
}

func (j *readerCleanupReceipt) verifyCloud(v *vfs.VFS, ids map[string]string, revisions map[string]int64) error {
	items, err := v.Fs().List(context.Background(), j.Path)
	if err != nil {
		return err
	}
	if len(items) != len(j.Files) {
		return syscall.ESTALE
	}
	seen := map[string]bool{}
	for _, entry := range items {
		name := path.Base(entry.Remote())
		want, known := j.Files[name]
		obj, ok := entry.(fs.Object)
		if !ok || !known || seen[name] || obj.Size() != want.Size {
			return syscall.ESTALE
		}
		seen[name] = true
		id, revision := readerIdentity(obj)
		if id != "" {
			ids[name] = id
		}
		if revision > 0 {
			revisions[name] = revision
		}
		sum, err := obj.Hash(context.Background(), hash.MD5)
		if err != nil {
			return err
		}
		if !strings.EqualFold(sum, want.Digest) || (want.ID != "" && want.ID != id) || (want.Revision != 0 && want.Revision != revision) {
			return syscall.ESTALE
		}
	}
	return nil
}

func (j *readerCleanupReceipt) verifyUploadedArchive(v *vfs.VFS) error {
	name := archiveForWorkingDir(j.Path)
	parent := path.Dir(name)
	if parent == "." {
		parent = ""
	}
	entries, err := v.Fs().List(context.Background(), parent)
	if err != nil {
		return err
	}
	seen := false
	for _, entry := range entries {
		if entry.Remote() != name {
			continue
		}
		obj, ok := entry.(fs.Object)
		if !ok || seen || obj.Size() != j.Archive.Size {
			return syscall.ESTALE
		}
		seen = true
		id, rev := readerIdentity(obj)
		if (j.Archive.ID != "" && j.Archive.ID != id) || (j.Archive.Revision > 0 && j.Archive.Revision != rev) {
			return syscall.ESTALE
		}
		sum, err := obj.Hash(context.Background(), hash.MD5)
		if err != nil {
			return err
		}
		if sum != j.Archive.Digest {
			return syscall.ESTALE
		}
	}
	if !seen {
		return syscall.ESTALE
	}
	return nil
}

func cleanupResult(err error) (bool, error) {
	if err == nil {
		return true, nil
	}
	var safety interface{ SafetyIssue() string }
	if errors.As(err, &safety) || errors.Is(err, syscall.ESTALE) || errors.Is(err, syscall.EOPNOTSUPP) ||
		errors.Is(err, vfs.ENOENT) || errors.Is(err, fs.ErrorObjectNotFound) || errors.Is(err, os.ErrPermission) {
		return false, err
	}
	// Keep the receipt for a later attempt after an unavailable network or a
	// lost response. The backend checks the original folder ID on every replay.
	return false, nil
}

func (j *readerCleanupReceipt) run(v *vfs.VFS) (bool, error) {
	c := v.DataCache()
	if c == nil {
		return false, syscall.ESTALE
	}
	archive := archiveForWorkingDir(j.Path)
	if c.Protected(j.Path) || c.PendingRenameSourceUnder(j.Path) || c.Protected(archive) {
		for _, e := range c.Entries() {
			if (strings.HasPrefix(e.Name, j.Path+"/") || e.Name == archive) && (manualReaderIssue(e.Issue) || e.Issue == "recovery-required") {
				return false, syscall.ESTALE
			}
		}
		return false, nil
	}
	if err := j.verifyArchive(v); err != nil {
		return cleanupResult(err)
	}
	if err := j.verifyUploadedArchive(v); err != nil {
		return cleanupResult(err)
	}
	ids := map[string]string{}
	revisions := map[string]int64{}
	if err := j.verifyCloud(v, ids, revisions); errors.Is(err, fs.ErrorDirNotFound) {
		// The backend can identify a previously parked folder after a lost
		// reply by its exact original ID and its persisted child inventory.
		ids, revisions = nil, nil
	} else if err != nil {
		return cleanupResult(err)
	}
	backend, ok := v.Fs().(readerDirRetireBackend)
	if !ok {
		return false, syscall.EOPNOTSUPP
	}
	expected := make(map[string]string, len(j.Files))
	for name, f := range j.Files {
		expected[name] = f.Digest
	}
	if err := backend.RetireReaderDir(context.Background(), j.Path, j.DirID, expected, ids, revisions); err != nil {
		return cleanupResult(err)
	}
	if root, err := v.Root(); err == nil {
		root.ForgetPath(j.Path, fs.EntryDirectory)
	}
	return true, nil
}
