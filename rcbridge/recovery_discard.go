// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path"
	"path/filepath"
	"strings"
	"sync"
	"syscall"

	rfs "github.com/rclone/rclone/fs"
	"github.com/rclone/rclone/lib/encoder"
	"github.com/rclone/rclone/vfs"
	"github.com/rclone/rclone/vfs/vfscache"
	"golang.org/x/sys/unix"
)

type interruptedSnapshot struct {
	journalReceipt string // Kept in Go; derived again when the user confirms.
	ID             string `json:"id"`
	Name           string `json:"name"`
	Location       string `json:"location"`
	Size           int64  `json:"size"`
	SHA256         string `json:"sha256"`
	Token          string `json:"token"`
	NeedsBackup    bool   `json:"needsBackup"`
}

var recoveryKey = sync.OnceValue(rand.Text)

func recoveryLocation(rel string) string {
	remote, name, _ := strings.Cut(encoder.OS.ToStandardPath(filepath.ToSlash(rel)), "/")
	return strings.TrimPrefix(remote, aliasCachePrefix) + ":/" + name
}

func (e *persistedEntry) interrupted() bool {
	return e != nil && e.data && e.meta && e.valid && e.info.InterruptedWriter()
}

// With --vfs-links, the cache keeps rclone's link suffix but the SAF node omits it.
func recoveryViewName(v *vfs.VFS, name string) string {
	if v.Opt.Links {
		if leaf, found := strings.CutSuffix(path.Base(name), rfs.LinkSuffix); found && leaf != "" && leaf != "." && leaf != ".." {
			return strings.TrimSuffix(name, rfs.LinkSuffix)
		}
	}
	return name
}

// The caller holds namespace and vfsLock. Never initialize a VFS or contact a remote here.
func withInterrupted(e *persistedEntry, discard bool, local func() error) error {
	var owner *vfscache.Cache
	var views []*vfs.VFS
	var name string
	data := comparablePath(filepath.Join(canonicalRoot(e.root), "vfs", e.rel))
	remote, path, _ := strings.Cut(encoder.OS.ToStandardPath(filepath.ToSlash(e.rel)), "/")
	remote = strings.TrimPrefix(remote, aliasCachePrefix)
	if path == "" || hasHandle(remote+":", path) {
		return syscall.EBUSY
	}
	for remote, v := range vfsInstances {
		cache := v.DataCache()
		if cache == nil {
			continue
		}
		rel, err := filepath.Rel(canonicalRoot(cache.DataRoot()), data)
		if err != nil || rel == "." || !filepath.IsLocal(rel) {
			continue
		}
		candidate := encoder.OS.ToStandardPath(filepath.ToSlash(rel))
		if hasHandle(remote, candidate) || hasHandle(remote, recoveryViewName(v, candidate)) || (owner != nil && owner != cache) {
			return syscall.EBUSY
		}
		owner, name = cache, candidate
		views = append(views, v)
	}
	var err error
	if owner == nil {
		err = local()
	} else {
		err = owner.WithInterrupted(name, discard, local)
	}
	if err != nil || !discard {
		return err
	}
	for _, v := range views {
		root, _ := v.Root()
		root.ForgetRecoveredFile(recoveryViewName(v, name))
	}
	if old := inactiveState.Load(); old != nil {
		next := make([]coldEntry, 0, len(*old))
		for _, entry := range *old {
			if entry.path != data {
				next = append(next, entry)
			}
		}
		inactiveState.Store(&next)
	}
	return nil
}

// The token binds both files' content, inode, size and Linux change time to this
// process and cache path. Even replacement with byte-identical content invalidates it.
func checkedFile(root *os.Root, path string, expected int64, dst io.Writer) ([]byte, string, error) {
	info, err := root.Lstat(path)
	if err != nil || !info.Mode().IsRegular() {
		return nil, "", syscall.ESTALE
	}
	file, err := root.Open(path)
	if err != nil {
		return nil, "", err
	}
	defer file.Close()
	live, err := file.Stat()
	if err != nil || !os.SameFile(info, live) {
		return nil, "", syscall.ESTALE
	}
	var before, after unix.Stat_t
	if err = unix.Fstat(int(file.Fd()), &before); err != nil {
		return nil, "", err
	}
	hash := sha256.New()
	out := io.Writer(hash)
	if dst != nil {
		out = io.MultiWriter(hash, dst)
	}
	n, err := io.Copy(out, file)
	if err != nil {
		return nil, "", err
	}
	if err = unix.Fstat(int(file.Fd()), &after); err != nil {
		return nil, "", err
	}
	current, err := root.Lstat(path)
	if err != nil || !os.SameFile(live, current) || n != before.Size || n != after.Size || (expected >= 0 && n != expected) || before.Ctim != after.Ctim {
		return nil, "", syscall.ESTALE
	}
	identity := fmt.Sprintf("%d/%d/%d/%d/%d", before.Dev, before.Ino, before.Size, before.Ctim.Sec, before.Ctim.Nsec)
	return hash.Sum(nil), identity, nil
}

func currentSnapshot(root *os.Root, id string, e *persistedEntry) (interruptedSnapshot, error) {
	s := interruptedSnapshot{ID: id, Name: filepath.Base(e.rel), Location: recoveryLocation(e.rel), Size: e.bytes}
	payload, dataID, err := checkedFile(root, filepath.Join("vfs", e.rel), e.bytes, nil)
	if err != nil {
		return s, err
	}
	var raw strings.Builder
	meta, metaID, err := checkedFile(root, filepath.Join("vfsMeta", e.rel), -1, &raw)
	if err != nil {
		return s, err
	}
	var decoded struct {
		*vfscache.Info
		Dirty *bool
		Size  *int64
	}
	decoded.Info = &vfscache.Info{}
	if json.Unmarshal([]byte(raw.String()), &decoded) != nil || decoded.Dirty == nil || decoded.Size == nil {
		return s, syscall.ESTALE
	}
	decoded.Info.Dirty, decoded.Info.Size = *decoded.Dirty, *decoded.Size
	if !decoded.InterruptedWriter() || *decoded.Size != e.info.Size {
		return s, syscall.ESTALE
	}
	s.NeedsBackup = *decoded.Size != e.bytes
	s.SHA256 = hex.EncodeToString(payload)
	s.journalReceipt = journalReceipt(e.rel, metaID, meta)
	mac := hmac.New(sha256.New, []byte(recoveryKey()))
	fmt.Fprintf(mac, "%s|%s|%x|%s|%x", id, dataID, payload, metaID, meta)
	s.Token = hex.EncodeToString(mac.Sum(nil))
	return s, nil
}

func selectedInterrupted(id string, discard bool, action func(*os.Root, *persistedEntry) error) error {
	namespace.Lock()
	defer namespace.Unlock()
	vfsLock.Lock()
	defer vfsLock.Unlock()
	if !paused.Load() {
		return syscall.EBUSY
	}
	e := recoveryPayloads()[id]
	if e == nil {
		return syscall.ENOENT
	}
	if !e.interrupted() {
		return syscall.EPERM
	}
	var committedErr error
	err := withInterrupted(e, discard, func() error {
		root, err := os.OpenRoot(e.root)
		if err != nil {
			return err
		}
		defer root.Close()
		err = action(root, e)
		if discard && errors.Is(err, syscall.EINPROGRESS) {
			// The payload unlink already committed. Retire the old item and its virtual node.
			committedErr = err
			return nil
		}
		return err
	})
	if err != nil {
		return err
	}
	return committedErr
}

func RbRecoverySnapshot(id string, errOut *RbError) string {
	var snapshot interruptedSnapshot
	err := selectedInterrupted(id, false, func(root *os.Root, e *persistedEntry) error {
		var err error
		snapshot, err = currentSnapshot(root, id, e)
		return err
	})
	if err != nil {
		discardError(errOut, err)
		return ""
	}
	raw, _ := json.Marshal(snapshot)
	return string(raw)
}

func RbRecoveryDiscard(id, token string, errOut *RbError) bool {
	return RbRecoveryDiscardWithBackup(id, token, "", errOut)
}

// For a torn size change, Android reads the independent export and supplies its SHA-256.
func RbRecoveryDiscardWithBackup(id, token, backupSHA256 string, errOut *RbError) bool {
	err := selectedInterrupted(id, true, func(root *os.Root, e *persistedEntry) error {
		s, err := currentSnapshot(root, id, e)
		if err != nil {
			return err
		}
		if !hmac.Equal([]byte(token), []byte(s.Token)) {
			return syscall.ESTALE
		}
		if s.NeedsBackup && backupSHA256 != s.SHA256 {
			return syscall.EPERM
		}
		return discardLocal(root, e.rel, s.journalReceipt, syncDirectory)
	})
	if err != nil {
		discardError(errOut, err)
		return false
	}
	return true
}

func discardError(out *RbError, err error) {
	// A PathError contains the private recovery location. Only expose an errno.
	var errno syscall.Errno
	if !errors.As(err, &errno) {
		errno = syscall.EIO
	}
	assignError(out, errno, errno)
}

const claimTree = "rsaf-local-discard"

func syncDirectory(root *os.Root, path string) error {
	dir, err := root.Open(path)
	if err != nil {
		return err
	}
	defer dir.Close()
	return dir.Sync()
}

type syncDirFn func(*os.Root, string) error

const receiptPrefix = "RSAF-discard-v1:"

// Bind the private receipt to this path and the confirmed journal's device, inode,
// size, change time and bytes. Android's app sandbox permits regular files and fsync.
func journalReceipt(rel, identity string, digest []byte) string {
	h := sha256.New()
	fmt.Fprintf(h, "%s\x00%s\x00%x", filepath.ToSlash(rel), identity, digest)
	return receiptPrefix + hex.EncodeToString(h.Sum(nil))
}

func writeReceipt(root *os.Root, claim, receipt string) error {
	file, err := root.OpenFile(claim, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if err != nil {
		return err
	}
	_, err = io.WriteString(file, receipt)
	if err == nil {
		err = file.Sync()
	}
	closeErr := file.Close()
	if err != nil {
		return err
	}
	return closeErr
}

// A torn/unpublished receipt can only precede the payload unlink. If the payload
// survives, finishClaim cancels the claim and leaves the original pair untouched.
func discardLocal(root *os.Root, rel, receipt string, syncDir syncDirFn) error {
	data, claim := filepath.Join("vfs", rel), filepath.Join(claimTree, rel)
	if err := finishClaim(root, rel, syncDir); err != nil {
		return err
	}
	if err := root.MkdirAll(filepath.Dir(claim), 0700); err != nil {
		return err
	}
	if err := writeReceipt(root, claim, receipt); err != nil {
		return err
	}
	for dir := filepath.Dir(claim); ; dir = filepath.Dir(dir) {
		if err := syncDir(root, dir); err != nil {
			return err
		}
		if dir == "." {
			break
		}
	}
	if err := root.Remove(data); err != nil {
		return err
	}
	if err := finishClaim(root, rel, syncDir); err != nil {
		return syscall.EINPROGRESS
	}
	return nil
}

func matchesReceipt(root *os.Root, rel, claim, meta string) (bool, error) {
	receipt, err := root.Open(claim)
	if err != nil {
		return false, err
	}
	defer receipt.Close()
	const length = len(receiptPrefix) + sha256.Size*2
	raw, err := io.ReadAll(io.LimitReader(receipt, int64(length)+1))
	if err != nil {
		return false, err
	}
	if len(raw) != length || !strings.HasPrefix(string(raw), receiptPrefix) {
		return false, nil
	}
	digest, identity, err := checkedFile(root, meta, -1, nil)
	if err != nil {
		return false, err
	}
	return string(raw) == journalReceipt(rel, identity, digest), nil
}

func finishClaim(root *os.Root, rel string, syncDir syncDirFn) error {
	claim := filepath.Join(claimTree, rel)
	mark, err := root.Lstat(claim)
	if errors.Is(err, fs.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	if mark.IsDir() {
		// A previous remote directory can later be replaced with a file of the same name.
		// Only empty transaction directories may be retired here.
		return removeEmptyClaimDir(root, claim)
	}
	if !mark.Mode().IsRegular() {
		return syscall.EINVAL
	}
	data, meta := filepath.Join("vfs", rel), filepath.Join("vfsMeta", rel)
	_, err = root.Lstat(data)
	switch {
	case errors.Is(err, fs.ErrNotExist):
		// Ensure the payload unlink is durable before its journal can disappear.
		if err = syncDir(root, filepath.Dir(data)); err != nil && !errors.Is(err, fs.ErrNotExist) {
			return err
		}
		journal, err := root.Lstat(meta)
		if err != nil && !errors.Is(err, fs.ErrNotExist) {
			return err
		}
		if err == nil && journal.Mode().IsRegular() {
			// Older host/debug builds used the original journal inode as the claim.
			matches := os.SameFile(journal, mark)
			if !matches {
				matches, err = matchesReceipt(root, rel, claim, meta)
				if err != nil {
					return err
				}
			}
			if matches {
				if err = root.Remove(meta); err != nil {
					return err
				}
			}
		}
		// A previous pass may have unlinked the sidecar before its directory sync completed.
		if err = syncDir(root, filepath.Dir(meta)); err != nil && !errors.Is(err, fs.ErrNotExist) {
			return err
		}
	case err != nil:
		return err
	}
	// A surviving or newly created payload always wins. No restart path removes data.
	if err = root.Remove(claim); err != nil {
		return err
	}
	if err = syncDir(root, filepath.Dir(claim)); err != nil {
		return err
	}
	for dir := filepath.Dir(claim); dir != claimTree; dir = filepath.Dir(dir) {
		if root.Remove(dir) != nil {
			break
		}
	}
	return nil
}

func removeEmptyClaimDir(root *os.Root, dir string) error {
	entries, err := fs.ReadDir(root.FS(), filepath.ToSlash(dir))
	if err != nil {
		return err
	}
	for _, entry := range entries {
		if !entry.IsDir() {
			return syscall.EBUSY
		}
		if err := removeEmptyClaimDir(root, filepath.Join(dir, entry.Name())); err != nil {
			return err
		}
	}
	return root.Remove(dir)
}

func finishDiscardClaims(dir string) error {
	root, err := os.OpenRoot(dir)
	if errors.Is(err, fs.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	defer root.Close()
	var firstErr error
	// A damaged record must not prevent later, independent discards from finishing.
	remember := func(err error) {
		if firstErr == nil {
			firstErr = err
		}
	}
	walkErr := fs.WalkDir(root.FS(), claimTree, func(path string, d fs.DirEntry, err error) error {
		if err != nil {
			if path != claimTree || !errors.Is(err, fs.ErrNotExist) {
				remember(err)
			}
			return nil
		}
		if d.IsDir() {
			return nil
		}
		rel, ok := strings.CutPrefix(path, claimTree+"/")
		if !ok || !d.Type().IsRegular() {
			remember(syscall.EINVAL)
		} else {
			remember(finishClaim(root, filepath.FromSlash(rel), syncDirectory))
		}
		return nil
	})
	return errors.Join(walkErr, firstErr)
}
