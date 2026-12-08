// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"github.com/rclone/rclone/lib/diskusage"
	"github.com/rclone/rclone/lib/ranges"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	rfs "github.com/rclone/rclone/fs"
	"github.com/rclone/rclone/fs/config"
	"github.com/rclone/rclone/fs/fspath"
	"github.com/rclone/rclone/lib/encoder"
	"github.com/rclone/rclone/vfs"
	"github.com/rclone/rclone/vfs/vfscache"
	"github.com/rclone/rclone/vfs/vfscache/writeback"
	"github.com/rclone/rclone/vfs/vfscommon"
)

type performanceSpec struct {
	CacheMaxBytes, CacheMaxAgeSeconds, MinFreeBytes, ReadAheadBytes, WriteBackSeconds int64
	Transfers                                                                         int
	CleanupSeconds, DirCacheSeconds, PollSeconds                                      int64
	PrefetchWindow                                                                    int
}

func (s performanceSpec) valid() bool {
	return s.CacheMaxBytes >= 256<<20 && s.CacheMaxBytes <= 20<<30 &&
		s.Transfers >= 1 && s.Transfers <= 32 && s.CleanupSeconds >= 1 &&
		s.CacheMaxAgeSeconds >= 1 && s.MinFreeBytes >= 0 && s.ReadAheadBytes >= 0 &&
		s.WriteBackSeconds >= 0 && s.DirCacheSeconds >= 0 && s.PollSeconds >= 0 &&
		s.PrefetchWindow >= 0
}

type driveMode int

const (
	stockDrive driveMode = iota
	managedDrive
	prefetchStockDrive
)

type mountedPerformance struct {
	spec performanceSpec
	mode driveMode
}

var (
	namespace     sync.RWMutex
	handlesMu     sync.Mutex
	handles       = map[string]int{}
	writeHandles  = map[string]int{}
	applied       = map[string]mountedPerformance{}
	specMu        sync.RWMutex
	performance   = performanceSpec{2 << 30, 72 * 3600, 512 << 20, 1 << 20, 5, 2, 60, 120, 60, 3}
	paused        atomic.Bool
	offline       atomic.Bool
	metered       atomic.Bool
	startSweep    sync.Once
	inactiveState atomic.Pointer[[]coldEntry]
)

func getPerformanceSpec() performanceSpec { specMu.RLock(); defer specMu.RUnlock(); return performance }
func recordOpen(doc string, delta int) {
	handlesMu.Lock()
	defer handlesMu.Unlock()
	handles[doc] += delta
	if handles[doc] <= 0 {
		delete(handles, doc)
	}
}
func recordWriteOpen(doc string, delta int) {
	handlesMu.Lock()
	defer handlesMu.Unlock()
	writeHandles[doc] += delta
	if writeHandles[doc] <= 0 {
		delete(writeHandles, doc)
	}
}
func hasHandleIn(table map[string]int, remote, path string) bool {
	handlesMu.Lock()
	defer handlesMu.Unlock()
	for doc := range table {
		r, p, err := fspath.SplitFs(doc)
		if err != nil {
			continue
		}
		if (remote == "" || r == remote) && (path == "" || p == path || strings.HasPrefix(p, path+"/")) {
			return true
		}
	}
	return false
}
func hasHandle(remote, path string) bool {
	return hasHandleIn(handles, remote, path)
}
func hasWriteHandle(remote, path string) bool {
	return hasHandleIn(writeHandles, remote, path)
}

const maxBackingDepth = 8

// resolveDriveBacking classifies a configured section as "direct" (drive),
// "crypt_drive" (crypt wrapping a drive within maxBackingDepth crypt/alias hops),
// or "" otherwise.
func resolveDriveBacking(sectionName string) string {
	if sectionName == "" || strings.HasPrefix(sectionName, ":") {
		return ""
	}
	cfg := config.Data()
	t, _ := cfg.GetValue(sectionName, "type")
	if t == "drive" {
		return "direct"
	}
	if t != "crypt" {
		return ""
	}
	visited := map[string]bool{sectionName: true}
	current := sectionName
	for depth := 0; depth < maxBackingDepth; depth++ {
		upstream, _ := cfg.GetValue(current, "remote")
		parsed, err := fspath.Parse(upstream)
		if err != nil || parsed.Name == "" || strings.HasPrefix(parsed.Name, ":") {
			return ""
		}
		if visited[parsed.Name] {
			return ""
		}
		visited[parsed.Name] = true
		upType, _ := cfg.GetValue(parsed.Name, "type")
		switch upType {
		case "drive":
			return "crypt_drive"
		case "crypt", "alias":
			current = parsed.Name
		default:
			return ""
		}
	}
	return ""
}

// RbRemoteDriveBacking returns "direct", "crypt_drive", or "" for the given
// section name ("Name") or remote path ("Name:").
func RbRemoteDriveBacking(remote string) string {
	namespace.RLock()
	defer namespace.RUnlock()
	if remote == "" {
		return ""
	}
	if !strings.ContainsRune(remote, ':') {
		remote += ":"
	}
	parsed, err := fspath.Parse(remote)
	if err != nil {
		return ""
	}
	return resolveDriveBacking(parsed.Name)
}

func driveModeFor(remote string) driveMode {
	section, err := fspath.Parse(remote)
	if err != nil {
		return stockDrive
	}
	backing := resolveDriveBacking(section.Name)
	if backing == "" {
		return stockDrive
	}
	if backing == "direct" {
		disabled, _ := config.Data().GetValue(section.Name, "rsaf:performance_disabled")
		if !strings.EqualFold(disabled, "true") {
			return managedDrive
		}
	}
	prefetch, _ := config.Data().GetValue(section.Name, "rsaf:prefetch_with_stock_writes")
	if strings.EqualFold(prefetch, "true") {
		return prefetchStockDrive
	}
	return stockDrive
}
func managesDrive(remote string) bool { return driveModeFor(remote) == managedDrive }

func configureReadCache(opt *vfscommon.Options, advanced vfsOverrides, s performanceSpec) {
	if _, over := advanced["vfs_cache_mode"]; !over {
		opt.CacheMode = vfscommon.CacheModeFull
	}
	if _, over := advanced["vfs_cache_max_age"]; !over {
		opt.CacheMaxAge = rfs.Duration(time.Duration(s.CacheMaxAgeSeconds) * time.Second)
	}
	if _, over := advanced["vfs_cache_min_free_space"]; !over {
		opt.CacheMinFreeSpace = rfs.SizeSuffix(s.MinFreeBytes)
	}
	if _, over := advanced["vfs_read_ahead"]; !over {
		opt.ReadAhead = rfs.SizeSuffix(s.ReadAheadBytes)
	}
	if _, over := advanced["vfs_cache_poll_interval"]; !over {
		opt.CachePollInterval = rfs.Duration(time.Duration(s.CleanupSeconds) * time.Second)
	}
	if _, set := advanced["vfs_cache_max_size"]; !set || opt.CacheMaxSize <= 0 || int64(opt.CacheMaxSize) > s.CacheMaxBytes {
		opt.CacheMaxSize = rfs.SizeSuffix(s.CacheMaxBytes)
	}
	if _, over := advanced["dir_cache_time"]; !over {
		opt.DirCacheTime = rfs.Duration(time.Duration(s.DirCacheSeconds) * time.Second)
	}
	if _, over := advanced["poll_interval"]; !over {
		opt.PollInterval = rfs.Duration(time.Duration(s.PollSeconds) * time.Second)
	}
}

func configureDriveOpts(opt *vfscommon.Options, advanced vfsOverrides, s performanceSpec) {
	configureReadCache(opt, advanced, s)
	opt.WriteBack = rfs.Duration(time.Duration(s.WriteBackSeconds) * time.Second)
	// Keep dirty recovery asynchronous, including when immediate dispatch was requested.
	if opt.WriteBack == 0 {
		opt.WriteBack = rfs.Duration(time.Millisecond)
	}
	opt.SafeWriteback = true
	opt.FastFingerprint = false
	opt.InitiallyPaused = paused.Load() || offline.Load()
}
func validateDriveOpts(opt *vfscommon.Options) error {
	if opt.CacheMode != vfscommon.CacheModeFull {
		return errors.New("Drive profiles require full VFS caching; change the per-remote setting or opt out")
	}
	return nil
}
func RbPerformanceConfigure(optionsJSON string, errOut *RbError) bool {
	namespace.Lock()
	defer namespace.Unlock()
	input := struct {
		performanceSpec
		Paused bool
	}{getPerformanceSpec(), paused.Load()}
	if err := json.Unmarshal([]byte(optionsJSON), &input); err != nil {
		assignError(errOut, err, syscall.EINVAL)
		return false
	}
	s := input.performanceSpec
	if !s.valid() {
		assignError(errOut, errors.New("invalid performance settings"), syscall.EINVAL)
		return false
	}
	specMu.Lock()
	performance = s
	specMu.Unlock()
	paused.Store(input.Paused)
	applyScheduling()
	startSweep.Do(func() {
		go func() {
			for {
				safeSweep(false)
				time.Sleep(time.Duration(getPerformanceSpec().CleanupSeconds) * time.Second)
			}
		}()
	})
	return true
}
func RbPerformanceNetwork(online bool, isMetered bool) {
	offline.Store(!online)
	metered.Store(isMetered)
	applyScheduling()
}
func applyScheduling() {
	blocked := paused.Load() || offline.Load()
	t := getPerformanceSpec().Transfers
	if metered.Load() {
		t = 1
	}
	vfscache.SetTransferLimit(t, blocked)
	vfsLock.Lock()
	defer vfsLock.Unlock()
	for _, v := range vfsInstances {
		if v.Opt.SafeWriteback && v.DataCache() != nil {
			v.DataCache().PauseBackground(blocked)
			if !blocked {
				v.DataCache().RetryRecovery()
			}
		}
	}
}
func RbPerformanceCanPrefetch(doc string) bool {
	if paused.Load() || offline.Load() || metered.Load() || getPerformanceSpec().PrefetchWindow == 0 {
		return false
	}
	r, _, err := fspath.SplitFs(doc)
	if err != nil {
		return false
	}
	vfsLock.Lock()
	defer vfsLock.Unlock()
	v := vfsInstances[r]
	mode := driveModeFor(r)
	return mode != stockDrive && applied[r].mode == mode && v != nil &&
		v.Opt.CacheMode == vfscommon.CacheModeFull && v.DataCache() != nil
}
func instanceBusy(remote string, v *vfs.VFS) bool {
	if hasHandle(remote, "") || hasReaderCleanups(remote, v) {
		return true
	}
	c := v.DataCache()
	return c != nil && c.Protected("")
}
func busyRemote(remote string) bool {
	if hasHandle(remote, "") {
		return true
	}
	vfsLock.Lock()
	defer vfsLock.Unlock()
	for r, v := range vfsInstances {
		if (remote == "" || r == remote) && instanceBusy(r, v) {
			return true
		}
	}
	mutations := pendingLocalMutations(config.GetCacheDir())
	if (remote == "" && len(mutations) > 0) || mutations[""] || mutations[strings.TrimSuffix(remote, ":")] {
		return true
	}
	for _, entry := range diskEntries(config.GetCacheDir()) {
		if (remote == "" || entry.remote == "" || entry.remote+":" == remote) && entry.protected {
			return true
		}
	}
	return false
}
func RbPerformanceBusy() bool { namespace.RLock(); defer namespace.RUnlock(); return busyRemote("") }

func checkMutation(docs ...string) error {
	for _, doc := range docs {
		v, p, err := getVfsForDoc(doc)
		if err != nil {
			return err
		}
		r, _, _ := fspath.SplitFs(doc)
		c := v.DataCache()
		if hasHandle(r, p) || (c != nil && c.Protected(p)) {
			if c != nil && !paused.Load() && !offline.Load() {
				c.Nudge(p)
			}
			return syscall.EBUSY
		}
	}
	return nil
}
func invalidateDocument(doc string) {
	v, p, err := getVfsForDoc(doc)
	if err != nil {
		return
	}
	if root, err := v.Root(); err == nil {
		root.ForgetPath(p, rfs.EntryObject)
		root.ForgetPath(p, rfs.EntryDirectory)
	}
}
func clearLive(v *vfs.VFS) {
	if c := v.DataCache(); c != nil {
		for _, e := range c.Entries() {
			c.EvictClean(e.Name)
		}
	}
}

type persistedEntry struct {
	remote, rel, root string
	info              vfscache.Info
	data, meta        bool
	valid             bool
	protected         bool
	cleanEmpty        bool
	bytes             int64
}

// A zero-byte cache read may close without recording a fingerprint. Recognize
// only the plain rclone cache metadata: unknown fields may describe a pending
// operation from a newer version and must retain their original protection.
func (e *persistedEntry) isCleanEmpty(raw []byte) bool {
	if !e.data || e.bytes != 0 || e.protected || e.info.Size != 0 || e.info.Dirty || e.info.Fingerprint != "" || len(e.info.Rs) != 0 {
		return false
	}
	var fields map[string]json.RawMessage
	if json.Unmarshal(raw, &fields) != nil || len(fields["Rs"]) == 0 || string(fields["Fingerprint"]) != `""` {
		return false
	}
	for key := range fields {
		switch key {
		case "Dirty", "Size", "Rs", "Fingerprint", "ATime", "ModTime":
		default:
			return false
		}
	}
	return true
}

// Compare live cache roots regardless of the Android data-directory symlink or Windows UNC form.
func comparablePath(p string) string {
	p = filepath.Clean(p)
	if runtime.GOOS == "windows" {
		p = strings.ToLower(p)
		if strings.HasPrefix(p, `\\?\unc\`) {
			return `\\` + p[8:]
		}
		p = strings.TrimPrefix(p, `\\?\`)
	}
	return p
}
func canonicalRoot(p string) string {
	if resolved, err := filepath.EvalSymlinks(p); err == nil {
		p = resolved
	}
	return comparablePath(p)
}

// A journal can outlive both files during a deletion, or temporarily split the
// data and metadata across names during a rename. Reopen that remote for replay
// before allowing config changes or eviction of an inactive cache.
func pendingLocalMutations(root string) map[string]bool {
	pending := make(map[string]bool)
	base := filepath.Join(root, "rsaf-local-mutations")
	_ = filepath.WalkDir(base, func(p string, entry fs.DirEntry, err error) error {
		if errors.Is(err, os.ErrNotExist) || (err == nil && entry.IsDir()) {
			return nil
		}
		remote := ""
		if rel, relErr := filepath.Rel(base, p); relErr == nil && rel != "." {
			part, _, _ := strings.Cut(filepath.ToSlash(rel), "/")
			remote = cacheRemoteName(encoder.OS.ToStandardName(part))
		}
		pending[remote] = true
		return nil
	})
	return pending
}

func diskEntries(root string, skip ...map[string]bool) map[string]*persistedEntry {
	result := map[string]*persistedEntry{}
	canonical := canonicalRoot(root)
	for _, tree := range []string{"vfs", "vfsMeta"} {
		base := filepath.Join(root, tree)
		_ = filepath.WalkDir(base, func(p string, d fs.DirEntry, walkErr error) error {
			if p == base {
				if walkErr != nil && !errors.Is(walkErr, os.ErrNotExist) {
					result["scan-error-"+tree] = &persistedEntry{protected: true}
				}
				return nil
			}
			if d != nil && d.IsDir() && walkErr == nil {
				if len(skip) > 0 {
					rel, err := filepath.Rel(base, p)
					if err == nil && skip[0][comparablePath(filepath.Join(canonical, "vfs", rel))] {
						return filepath.SkipDir
					}
				}

				return nil
			}
			rel, err := filepath.Rel(base, p)
			if err != nil {
				return nil
			}
			key := filepath.ToSlash(rel)
			r, _, _ := strings.Cut(key, "/")
			entry := result[key]
			if entry == nil {
				entry = &persistedEntry{remote: cacheRemoteName(encoder.OS.ToStandardName(r)), rel: rel, root: root}
				result[key] = entry
			}
			if walkErr != nil || d == nil || !d.Type().IsRegular() {
				entry.protected = true
				return nil
			}
			if tree == "vfs" {
				entry.data = true
				if st, err := d.Info(); err == nil {
					entry.bytes = st.Size()
				} else {
					entry.protected = true
				}
				return nil
			}
			entry.meta = true
			raw, err := os.ReadFile(p)
			if err != nil {
				entry.protected = true
				return nil
			}
			var present struct {
				Dirty *bool
				Size  *int64
			}
			if json.Unmarshal(raw, &entry.info) != nil || json.Unmarshal(raw, &present) != nil || present.Dirty == nil || present.Size == nil || *present.Size < 0 {
				entry.protected = true
			} else {
				entry.valid = true
				entry.cleanEmpty = entry.isCleanEmpty(raw)
			}
			return nil
		})
	}
	for _, e := range result {
		e.protected = e.protected || !e.meta || !e.info.ValidRanges() || e.info.Dirty || e.info.Editing || e.info.WriterOpen || e.info.Issue != "" || (e.data && e.info.Fingerprint == "" && !e.cleanEmpty)
		if e.meta && !e.protected {
			e.bytes = e.info.Rs.Size()
		}
	}
	return result
}

type recoveryEntry struct {
	ID          string `json:"id"`
	Name        string `json:"name"`
	Size        int64  `json:"size"`
	Complete    bool   `json:"complete"`
	Location    string `json:"location"`
	Discardable bool   `json:"discardable"`
}

func recoveryPayloads() map[string]*persistedEntry {
	entries := map[string]*persistedEntry{}
	for _, e := range diskEntries(config.GetCacheDir()) {
		if !e.protected || !e.data {
			continue
		}
		digest := sha256.Sum256([]byte(filepath.ToSlash(e.rel)))
		entries[hex.EncodeToString(digest[:])] = e
	}
	return entries
}
func RbRecoveryList() string {
	namespace.RLock()
	defer namespace.RUnlock()
	vfsLock.Lock()
	defer vfsLock.Unlock()
	out := []recoveryEntry{}
	for id, e := range recoveryPayloads() {
		st, err := os.Stat(filepath.Join(e.root, "vfs", e.rel))
		if err != nil || !st.Mode().IsRegular() {
			continue
		}
		complete := e.valid && e.info.ValidRanges() && e.info.Dirty && !e.info.WriterOpen && !e.info.Editing && e.info.Size == st.Size() &&
			(e.info.Size == 0 || e.info.Rs.Present(ranges.Range{Pos: 0, Size: e.info.Size}))
		canDiscard := e.interrupted() && withInterrupted(e, false, func() error { return nil }) == nil
		out = append(out, recoveryEntry{ID: id, Name: filepath.Base(e.rel), Location: recoveryLocation(e.rel), Size: st.Size(), Complete: complete, Discardable: canDiscard})
	}
	sort.Slice(out, func(i, j int) bool { return out[i].ID < out[j].ID })
	bytes, _ := json.Marshal(out)
	return string(bytes)
}

// Takes ownership of a caller-opened destination fd. The UI excludes this provider as destination.
func RbRecoveryExport(id string, destFd int, errOut *RbError) (success bool) {
	out := os.NewFile(uintptr(destFd), "recovery-export")
	if out == nil {
		assignError(errOut, syscall.EBADF, syscall.EBADF)
		return false
	}
	defer func() {
		if err := out.Close(); err != nil && success {
			assignError(errOut, err, syscall.EIO)
			success = false
		}
	}()
	namespace.Lock()
	defer namespace.Unlock()
	// Hold the VFS lifecycle lock too, so a recovery scan cannot instantiate a writer during export.
	vfsLock.Lock()
	defer vfsLock.Unlock()
	if !paused.Load() || hasHandle("", "") {
		assignError(errOut, syscall.EBUSY, syscall.EBUSY)
		return false
	}
	for _, v := range vfsInstances {
		if c := v.DataCache(); c != nil {
			for _, e := range c.Entries() {
				if e.Busy {
					assignError(errOut, syscall.EBUSY, syscall.EBUSY)
					return false
				}
			}
			q, _ := c.Queue()["queue"].([]writeback.QueueInfo)
			for _, i := range q {
				if i.Uploading {
					assignError(errOut, syscall.EBUSY, syscall.EBUSY)
					return false
				}
			}
		}
	}
	e := recoveryPayloads()[id]
	if e == nil {
		assignError(errOut, syscall.ENOENT, syscall.ENOENT)
		return false
	}
	p := filepath.Join(e.root, "vfs", e.rel)
	f, err := os.Open(p)
	if err != nil {
		assignError(errOut, err, syscall.EIO)
		return false
	}
	defer f.Close()
	before, err := f.Stat()
	if err != nil || !before.Mode().IsRegular() {
		assignError(errOut, errors.New("source is unavailable"), syscall.EIO)
		return false
	}
	n, err := io.Copy(out, f)
	if err == nil && n != before.Size() {
		err = io.ErrUnexpectedEOF
	}
	if err == nil {
		after, e := f.Stat()
		if e != nil || before.Size() != after.Size() || !before.ModTime().Equal(after.ModTime()) {
			err = errors.New("source changed during export")
		}
	}
	if err == nil {
		var dst os.FileInfo
		dst, err = out.Stat()
		if err == nil && dst.Mode().IsRegular() {
			err = out.Sync()
		}
	}
	if err != nil {
		assignError(errOut, err, syscall.EIO)
		return false
	}
	return true
}

func RbPerformanceRecoveryRemotes() string {
	return recoveryRemotes(false)
}

// An explicit retry can reconcile a conflict after the user restores the canonical file.
func RbPerformanceManualRetryRemotes() string {
	return recoveryRemotes(true)
}

func manualReaderIssue(issue string) bool {
	switch issue {
	case "conflict-copy", "duplicate-name", "remote-location-changed", "preserved-source", "source-changed", "metadata-guard-unavailable":
		return true
	}
	return false
}

func recoveryRemotes(includeConflicts bool) string {
	seen := pendingLocalMutations(config.GetCacheDir())
	delete(seen, "")
	for _, e := range diskEntries(config.GetCacheDir()) {
		if e.valid && e.data && e.info.Dirty && !e.info.Editing && !e.info.WriterOpen &&
			e.info.ValidRanges() && e.info.Size == e.bytes && e.remote != "" &&
			(includeConflicts || !manualReaderIssue(e.info.Issue)) {
			seen[e.remote] = true
		}
	}
	out := make([]string, 0, len(seen))
	for remote := range seen {
		out = append(out, remote)
	}
	sort.Strings(out)
	buf, _ := json.Marshal(out)
	return string(buf)
}

type coldEntry struct {
	path        string
	bytes, size int64
	pending     bool
	issue       string
}

func safeSweep(clear bool) {
	sweepWithDiskUsage(clear, diskusage.New)
}

func sweepWithDiskUsage(clear bool, usage func(string) (diskusage.Info, error)) {
	vfsLock.Lock()
	defer vfsLock.Unlock()
	type candidate struct {
		cache  *vfscache.Cache
		name   string
		disk   *persistedEntry
		access time.Time
	}
	candidates := []candidate{}
	canonical := canonicalRoot(config.GetCacheDir())
	roots := map[string]bool{}
	var total int64
	var inactive []*persistedEntry
	for _, v := range vfsInstances {
		c := v.DataCache()
		if c == nil {
			continue
		}
		root := canonicalRoot(c.DataRoot())
		if roots[root] {
			continue
		}
		roots[root] = true
		for _, e := range c.Entries() {
			total += e.Bytes
			if !e.Busy && !e.Dirty && e.Issue == "" {
				candidates = append(candidates, candidate{c, e.Name, nil, e.Access})
			}
		}
	}
	// Exclude every active VFS root from direct filesystem cleanup, including overlapping aliases.
	mutations := pendingLocalMutations(config.GetCacheDir())
	for _, e := range diskEntries(config.GetCacheDir(), roots) {
		data := comparablePath(filepath.Join(canonical, "vfs", e.rel))
		active := false
		for root := range roots {
			if data == root || strings.HasPrefix(data, root+string(os.PathSeparator)) {
				active = true
				break
			}
		}
		if active {
			continue
		}
		total += e.bytes
		inactive = append(inactive, e)
		if !e.protected && !mutations[""] && !mutations[e.remote] && e.data && e.meta && (e.info.Fingerprint != "" || e.cleanEmpty) {
			candidates = append(candidates, candidate{disk: e, access: e.info.ATime})
		}
	}
	sort.Slice(candidates, func(i, j int) bool { return candidates[i].access.Before(candidates[j].access) })
	spec := getPerformanceSpec()
	limit := spec.CacheMaxBytes
	var needed int64
	if du, err := usage(config.GetCacheDir()); err == nil && du.Available < uint64(spec.MinFreeBytes) {
		needed = spec.MinFreeBytes - int64(du.Available)
	}
	for _, e := range candidates {
		if !clear && total <= limit && needed <= 0 && (e.disk == nil || !e.disk.cleanEmpty) {
			continue
		}
		if e.cache != nil {
			freed := e.cache.EvictClean(e.name)
			total -= freed
			needed -= freed
			continue
		}
		d := e.disk
		if err := os.Remove(filepath.Join(d.root, "vfs", d.rel)); err == nil {
			_ = os.Remove(filepath.Join(d.root, "vfsMeta", d.rel))
			total -= d.bytes
			needed -= d.bytes
			d.data = false
			d.bytes = 0
		}
	}
	state := make([]coldEntry, 0, len(inactive))
	for _, e := range inactive {
		if !e.data && !e.protected {
			continue
		}
		issue := e.info.Issue
		if e.protected && (!e.valid || !e.data || !e.info.ValidRanges() || e.info.Editing || e.info.WriterOpen) {
			issue = "recovery-required"
		}
		state = append(state, coldEntry{comparablePath(filepath.Join(canonical, "vfs", e.rel)), e.bytes, e.info.Size, e.protected, issue})
	}
	inactiveState.Store(&state)
}

func RbPerformanceAction(action string, errOut *RbError) bool {
	switch action {
	case "pause", "resume":
		namespace.Lock()
		defer namespace.Unlock()
		paused.Store(action == "pause")
		applyScheduling()
	case "clearSafe":
		safeSweep(true)
	case "retry":
		vfsLock.Lock()
		for _, v := range vfsInstances {
			if c := v.DataCache(); c != nil {
				c.RetryPending()
			}
		}
		vfsLock.Unlock()
	default:
		assignError(errOut, errors.New("unknown performance action"), syscall.EINVAL)
		return false
	}
	return true
}

func RbPerformanceStatus() string {
	if inactiveState.Load() == nil {
		safeSweep(false)
	}
	out := struct {
		CacheBytes, PendingBytes                   int64
		PendingCount, Uploading, Completed, Failed int
		Failures                                   []string
		Paused                                     bool
	}{
		Failures: []string{}, Paused: paused.Load(), PendingCount: readerCleanupCount()}
	vfsLock.Lock()
	roots := map[string]bool{}
	for _, v := range vfsInstances {
		c := v.DataCache()
		if c == nil {
			continue
		}
		root := canonicalRoot(c.DataRoot())
		if roots[root] {
			continue
		}
		roots[root] = true
		// Durable success totals below include only verified Drive commits.
		for _, e := range c.Entries() {
			out.CacheBytes += e.Bytes
			if e.Dirty || e.Issue != "" {
				out.PendingCount++
				out.PendingBytes += e.Size
			}
			if e.Issue != "" {
				out.Failed++
				if len(out.Failures) < 8 {
					out.Failures = append(out.Failures, e.Issue)
				}
			}
		}
		q, _ := c.Queue()["queue"].([]writeback.QueueInfo)
		for _, i := range q {
			if i.Uploading {
				out.Uploading++
			}
		}
	}
	if state := inactiveState.Load(); state != nil {
		for _, entry := range *state {
			live := false
			for root := range roots {
				if entry.path == root || strings.HasPrefix(entry.path, root+string(os.PathSeparator)) {
					live = true
					break
				}
			}
			if live {
				continue
			}
			out.CacheBytes += entry.bytes
			if entry.pending {
				out.PendingCount++
				out.PendingBytes += entry.size
			}
			if entry.issue != "" {
				out.Failed++
				if len(out.Failures) < 8 {
					out.Failures = append(out.Failures, entry.issue)
				}
			}
		}
	}
	vfsLock.Unlock()
	activity := vfscache.RecentActivity()
	out.Completed = activity.Completed
	seen := map[string]bool{}
	for _, s := range out.Failures {
		seen[s] = true
	}
	for _, s := range activity.Failures {
		if len(out.Failures) >= 12 {
			break
		}
		if !seen[s] {
			out.Failures = append(out.Failures, s)
			seen[s] = true
		}
	}
	d := map[string]any{"cacheBytes": out.CacheBytes, "pendingBytes": out.PendingBytes, "pendingCount": out.PendingCount, "uploading": out.Uploading, "completed": out.Completed, "failed": out.Failed, "failures": out.Failures, "paused": out.Paused}
	hits, total := vfscache.ForegroundReadTotals()
	d["foregroundCachedBytes"] = hits
	d["foregroundReadBytes"] = total
	b, _ := json.Marshal(d)
	return string(b)
}

// Authorize conditional replacement for this account only after a real, stale binary update
// in a caller-selected synthetic directory was rejected and its unchanged bytes verified.
func RbVerifyConditionalWrites(folderDoc string, errOut *RbError) bool {
	namespace.RLock()
	defer namespace.RUnlock()
	remote, folder, err := fspath.SplitFs(folderDoc)
	if err == nil && !managesDrive(remote) {
		err = errors.New("choose a managed Drive folder")
	}
	if err == nil {
		var f rfs.Fs
		f, err = getFs(remote)
		if err == nil {
			probe, ok := f.(interface {
				SafeVerifyMediaRace(context.Context, string) error
			})
			if !ok {
				err = errors.New("conditional media calibration unavailable")
			} else {
				ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
				defer cancel()
				err = probe.SafeVerifyMediaRace(ctx, folder)
			}
		}
	}
	if err != nil {
		assignError(errOut, err, syscall.EIO)
		return false
	}
	return true
}
