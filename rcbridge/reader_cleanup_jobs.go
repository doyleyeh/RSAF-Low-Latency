// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path"
	"path/filepath"
	"reflect"
	"strings"
	"sync"
	"syscall"
	"time"

	rfs "github.com/rclone/rclone/fs"
	"github.com/rclone/rclone/fs/config"
	"github.com/rclone/rclone/lib/encoder"
	"github.com/rclone/rclone/vfs"
	"github.com/rclone/rclone/vfs/vfscache"
)

type readerCleanupJob struct {
	receipt   *readerCleanupReceipt
	v         *vfs.VFS
	original  vfs.Node
	root, rel string
	timer     *time.Timer
	delay     time.Duration
	terminal  bool // The remote attempt finished. Only local receipt retirement can be retried.
}

var cleanupJobs = struct {
	sync.Mutex
	byPath map[documentPath]*readerCleanupJob
}{byPath: make(map[documentPath]*readerCleanupJob)}

func (j *readerCleanupReceipt) key() documentPath { return documentPath{j.Remote, j.Path} }

func cleanupJournalDir(v *vfs.VFS) string {
	remote := v.Fs().Name()
	if v.Opt.CacheNamespace != "" {
		remote, _, _ = strings.Cut(v.Opt.CacheNamespace, "/")
	}
	return filepath.Join("rsaf-local-mutations", encoder.OS.FromStandardName(remote), ".reader-cleanup")
}

func cleanupFilename(p string) string { return fmt.Sprintf("%x.json", sha256.Sum256([]byte(p))) }

func validCleanupFile(f readerCleanupFile) bool {
	digest, err := hex.DecodeString(f.Digest)
	return err == nil && len(digest) == 16 && f.Size >= 0 && f.Revision >= 0
}

func validCleanupReceipt(j *readerCleanupReceipt, remote string) bool {
	if j == nil || j.Remote != remote || !strings.HasSuffix(remote, ":") || j.DirID == "" || !validReaderFolder(j.Path) ||
		!strings.HasSuffix(j.Path, "_tmp") || j.Archive.Size <= 0 || !validCleanupFile(j.Archive) || len(j.Files) == 0 {
		return false
	}
	for name, f := range j.Files {
		if !fs.ValidPath(name) || name == "." || strings.Contains(name, "/") || !validCleanupFile(f) {
			return false
		}
	}
	return true
}

// The data, receipt and parent directory names must survive a process or device
// restart before SAF confirms the delete. An unpublished temporary file lives
// outside the active receipt tree and can never be loaded as a cleanup job.
func persistCleanupReceipt(root *os.Root, rel string, receipt *readerCleanupReceipt) error {
	raw, err := root.ReadFile(rel)
	if err == nil {
		var prior readerCleanupReceipt
		if json.Unmarshal(raw, &prior) != nil || !reflect.DeepEqual(&prior, receipt) {
			return syscall.EBUSY
		}
	} else if errors.Is(err, os.ErrNotExist) {
		if err = root.MkdirAll(filepath.Dir(rel), 0700); err != nil {
			return err
		}
		const tmpDir = "rsaf-metadata-tmp"
		if err = root.MkdirAll(tmpDir, 0700); err != nil {
			return err
		}
		tmp := filepath.Join(tmpDir, "cleanup-"+rand.Text())
		f, err := root.OpenFile(tmp, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
		if err != nil {
			return err
		}
		defer root.Remove(tmp)
		err = json.NewEncoder(f).Encode(receipt)
		if err == nil {
			err = f.Sync()
		}
		closeErr := f.Close()
		if err != nil {
			return err
		}
		if closeErr != nil {
			return closeErr
		}
		if err = root.Rename(tmp, rel); err != nil {
			return err
		}
	} else {
		return err
	}
	for dir := filepath.Dir(rel); ; dir = filepath.Dir(dir) {
		if err = syncDirectory(root, dir); err != nil {
			return err
		}
		if dir == "." {
			return nil
		}
	}
}

func (j *readerCleanupJob) scheduleLocked() {
	j.timer = time.AfterFunc(j.delay, j.attempt)
	j.delay = min(j.delay*2, 5*time.Second)
}

func registerCleanup(j *readerCleanupJob) {
	cleanupJobs.Lock()
	defer cleanupJobs.Unlock()
	key := j.receipt.key()
	if prior := cleanupJobs.byPath[key]; prior != nil {
		if prior.v == j.v {
			return
		}
		prior.timer.Stop()
	}
	cleanupJobs.byPath[key] = j
	j.delay = 200 * time.Millisecond
	j.scheduleLocked()
}

func enqueueReaderCleanup(v *vfs.VFS, j *readerCleanupReceipt) error {
	if j == nil || !validCleanupReceipt(j, j.Remote) {
		return syscall.EINVAL
	}
	node, err := v.Stat(j.Path)
	if err != nil {
		return err
	}
	if !node.IsDir() {
		return syscall.ESTALE
	}
	if id, _ := readerIdentity(node.DirEntry()); id != "" && id != j.DirID {
		return syscall.ESTALE
	}
	job := &readerCleanupJob{v: v, original: node, receipt: j, root: config.GetCacheDir(), rel: filepath.Join(cleanupJournalDir(v), cleanupFilename(j.Path))}
	root, err := os.OpenRoot(job.root)
	if err != nil {
		return err
	}
	defer root.Close()
	if err = persistCleanupReceipt(root, job.rel, j); err != nil {
		return err
	}
	registerCleanup(job)
	return nil
}

// Called once for a new managed VFS, with vfsLock held. Loading reads the
// application-private cache only. The worker contacts Drive after startup.
func loadReaderCleanups(remote string, v *vfs.VFS) {
	base := config.GetCacheDir()
	root, err := os.OpenRoot(base)
	if err != nil {
		rfs.Errorf(remote, "opening working-folder receipts: %v", err)
		return
	}
	defer root.Close()
	dir := cleanupJournalDir(v)
	files, err := fs.ReadDir(root.FS(), filepath.ToSlash(dir))
	if errors.Is(err, os.ErrNotExist) {
		return
	}
	if err != nil {
		rfs.Errorf(remote, "reading working-folder receipts: %v", err)
		return
	}
	for _, entry := range files {
		rel := filepath.Join(dir, entry.Name())
		if !entry.Type().IsRegular() {
			rfs.Errorf(remote, "unexpected entry in working-folder receipts")
			continue
		}
		raw, err := root.ReadFile(rel)
		var j readerCleanupReceipt
		if err != nil || json.Unmarshal(raw, &j) != nil || !validCleanupReceipt(&j, remote) || entry.Name() != cleanupFilename(j.Path) {
			rfs.Errorf(remote, "unrecognized working-folder receipt retained for review")
			continue
		}
		registerCleanup(&readerCleanupJob{receipt: &j, v: v, root: base, rel: rel})
	}
}

func hiddenByReaderCleanup(remote, name string, v *vfs.VFS) bool {
	cleanupJobs.Lock()
	var job *readerCleanupJob
	for p := strings.TrimPrefix(path.Clean("/"+name), "/"); p != "" && p != "."; p = path.Dir(p) {
		if j := cleanupJobs.byPath[documentPath{remote, p}]; j != nil && j.v == v && !j.terminal {
			job = j
			break
		}
	}
	cleanupJobs.Unlock()
	if job == nil {
		return false
	}
	node, err := v.Stat(job.receipt.Path)
	dir, ok := node.(*vfs.Dir)
	if err != nil || !ok {
		return false
	}
	id, _ := readerIdentity(dir.DirEntry())
	if id != "" {
		return id == job.receipt.DirID
	}
	if job.original != nil && job.original == node {
		return true
	}
	return readerDirID(v, dir) == job.receipt.DirID
}

func hasReaderCleanups(remote string, v *vfs.VFS) bool {
	cleanupJobs.Lock()
	defer cleanupJobs.Unlock()
	for key, j := range cleanupJobs.byPath {
		if key.backend == remote && j.v == v {
			return true
		}
	}
	return false
}
func readerCleanupCount() int {
	cleanupJobs.Lock()
	defer cleanupJobs.Unlock()
	return len(cleanupJobs.byPath)
}

// Let an in-flight, reserved operation finish before shutting down the bridge.
// Queued jobs have no goroutine to join; on the next mount their receipts reload.
func stopReaderCleanupWorkers() {
	namespace.Lock()
	defer namespace.Unlock()
	cleanupJobs.Lock()
	defer cleanupJobs.Unlock()
	for key, j := range cleanupJobs.byPath {
		j.timer.Stop()
		delete(cleanupJobs.byPath, key)
	}
}

func (j *readerCleanupJob) current() bool {
	cleanupJobs.Lock()
	defer cleanupJobs.Unlock()
	return cleanupJobs.byPath[j.receipt.key()] == j
}

func (j *readerCleanupJob) finishOrRetry(forget bool) {
	cleanupJobs.Lock()
	defer cleanupJobs.Unlock()
	key := j.receipt.key()
	if cleanupJobs.byPath[key] != j {
		return
	}
	if forget {
		delete(cleanupJobs.byPath, key)
	} else {
		j.scheduleLocked()
	}
}

func (j *readerCleanupJob) retireReceipt() error {
	root, err := os.OpenRoot(j.root)
	if err != nil {
		return err
	}
	defer root.Close()
	if err = root.Remove(j.rel); err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	return syncDirectory(root, filepath.Dir(j.rel))
}

func (j *readerCleanupJob) attempt() {
	namespace.RLock()
	defer namespace.RUnlock()
	if !j.current() {
		return
	}
	vfsLock.Lock()
	active := vfsInstances[j.receipt.Remote] == j.v
	vfsLock.Unlock()
	if !active {
		// Another instance will load the durable receipt when it mounts.
		j.finishOrRetry(true)
		return
	}
	if !j.terminal && (paused.Load() || offline.Load()) {
		j.finishOrRetry(false)
		return
	}
	remote, p := j.receipt.Remote, j.receipt.Path
	// The working tree is already detached from SAF. Let readers list its
	// parent and open the archive while excluding competing namespace writes.
	release, err := reserveDocuments(false, remote+p, remote+archiveForWorkingDir(p))
	if err != nil {
		j.finishOrRetry(false)
		return
	}
	defer release()
	if !j.current() {
		return
	}
	if !j.terminal {
		if paused.Load() || offline.Load() {
			j.finishOrRetry(false)
			return
		}
		done, err := j.receipt.run(j.v)
		if !done && err == nil {
			j.finishOrRetry(false)
			return
		}
		cleanupJobs.Lock()
		j.terminal = true
		cleanupJobs.Unlock()
		if err != nil {
			rfs.Errorf(remote+p, "working-folder cleanup stopped; contents retained: %v", err)
			vfscache.RecordActivity("cleanup-review")
		}
	}
	err = j.retireReceipt()
	if err != nil {
		rfs.Errorf(remote+p, "retiring working-folder receipt: %v", err)
	}
	j.finishOrRetry(err == nil)
}
