// SPDX-FileCopyrightText: 2023-2026 Andrew Gunnerson
// SPDX-License-Identifier: GPL-3.0-only

// This is a thin wrapper around rclone's RPC calls and VFS system.
//
// The RPC calls rely on librclone, which has a stable API, but the VFS parts
// directly call rclone's internal API. It'll likely require updates when
// upgrading rclone.
//
// Variable name semantics:
//   - "section": A configuration section name, i.e. remote without the colon.
//   - "remote": Name of a remote with the trailing colon. An empty string for
//     referencing local paths is not supported.
//   - "doc": rclone-style path in the form: <remote><path>. A doc also serves
//     as the ID for SAF documents. Trailing slashes are not valid.
package rcbridge

import (
	// This package's init() MUST run first
	_ "rcbridge/envhack"

	"context"
	"crypto/x509"
	"encoding/pem"
	"fmt"
	"io"
	ioFs "io/fs"
	"os"
	"sort"
	"strconv"
	"strings"
	goSync "sync"
	"syscall"
	"time"
	_ "unsafe"

	_ "golang.org/x/mobile/event/key"

	_ "github.com/rclone/rclone/backend/all"
	"github.com/rclone/rclone/fs"
	"github.com/rclone/rclone/fs/cache"
	"github.com/rclone/rclone/fs/config"
	"github.com/rclone/rclone/fs/config/configstruct"
	"github.com/rclone/rclone/fs/config/obscure"
	"github.com/rclone/rclone/fs/fspath"
	"github.com/rclone/rclone/fs/operations"
	"github.com/rclone/rclone/fs/sync"
	"github.com/rclone/rclone/lib/oauthutil"
	"github.com/rclone/rclone/librclone/librclone"
	"github.com/rclone/rclone/vfs"
	"github.com/rclone/rclone/vfs/vfscache"
	"github.com/rclone/rclone/vfs/vfscommon"
)

const (
	// The leading exclamation is outside rclone's configured-remote alphabet.
	aliasCachePrefix         = "!rsaf-alias-"
	stockPrefetchCachePrefix = "!rsaf-stock-prefetch-"
	rsafLegacyVfsCaching     = "rsaf:vfs_caching"
	rsafVfsPrefix            = "rsaf:vfs:"
)

func cacheRemoteName(name string) string {
	return strings.TrimPrefix(strings.TrimPrefix(name, stockPrefetchCachePrefix), aliasCachePrefix)
}

var (
	vfsLock          goSync.Mutex
	vfsInstances     = make(map[string]*vfs.VFS)
	vfsOptValidKeys  = make(map[string]bool)
	vfsOptStringKeys = make(map[string]bool)
	stdoutHijackLock goSync.Mutex
)

func init() {
	// Older Android versions do not set TMPDIR, causing bionic and the go
	// runtime to default to /data/local/tmp, which we can't write to. rclone
	// uses the system temp directory for creating spool files.
	//
	// https://android.googlesource.com/platform/frameworks/base/+/d5ccb038f69193fb63b5169d7adc5da19859c9d8%5E%21/
	if _, ok := os.LookupEnv("TMPDIR"); !ok {
		// This will never fail since we unconditionally set XDG_CACHE_HOME.
		cacheDir, _ := os.UserCacheDir()
		os.Setenv("TMPDIR", cacheDir)
	}

	items, err := configstruct.Items(&vfscommon.Opt)
	if err != nil {
		// Can't fail.
		panic(err)
	}

	for _, item := range items {
		if item.Name == "vfs_write_back" {
			// This is never configurable by the user and does not have a static
			// value due to the workaround described in getVfsOpts(). Don't
			// report the value nor allow it to be set.
			continue
		}

		vfsOptValidKeys[item.Name] = true

		switch item.Value.(type) {
		case string:
			vfsOptStringKeys[item.Name] = true
		}
	}
}

// Load as many certificates from the PEM data as possible and return the last
// error, if any.
func parsePemCerts(data []byte) (certs []*x509.Certificate, err error) {
	for len(data) > 0 {
		var block *pem.Block
		block, data = pem.Decode(data)
		if block == nil {
			break
		}
		if block.Type != "CERTIFICATE" || len(block.Headers) != 0 {
			continue
		}

		certBytes := block.Bytes
		cert, err := x509.ParseCertificate(certBytes)
		if err != nil {
			continue
		}

		certs = append(certs, cert)
	}

	return certs, err
}

// Generate a trust store pool that we can pass to rclone via the per-request
// hook we add in our rclone fork. This is necessary because golang currently
// does not support reading from the proper Android directories. We can't just
// set SSL_CERT_DIR either, even with envhack, because the user CA directory
// contains DER-encoded certificates and golang only supports loading PEM.
//
// Additionally, our implementation will not trust any system CA certificates
// that the user explicitly disabled from Android's settings.
//
// https://github.com/golang/go/issues/71258
func generateTrustStorePool() *x509.CertPool {
	systemDir := os.Getenv("ANDROID_ROOT")
	dataDir := os.Getenv("ANDROID_DATA")

	// This has never changed since 2011 when support for multi-user was added.
	androidUid := os.Getuid() / 100_000

	osDir := systemDir + "/etc/security/cacerts"
	apexDir := "/apex/com.android.conscrypt/cacerts"

	if contents, _ := os.ReadDir(apexDir); len(contents) > 0 {
		osDir = apexDir
	}

	addDirs := []string{
		osDir,
		fmt.Sprintf("%s/misc/user/%d/cacerts-added", dataDir, androidUid),
	}
	removeDirs := []string{
		fmt.Sprintf("%s/misc/user/%d/cacerts-removed", dataDir, androidUid),
	}

	// Map from the certificate hash to the certificate path.
	caFiles := make(map[string]string)

	// Add all available certificates.
	for _, dir := range addDirs {
		entries, err := os.ReadDir(dir)
		if err != nil {
			fs.Logf(nil, "Failed to read directory: %v: %v", dir, err)
			continue
		}

		for _, entry := range entries {
			if !entry.Type().IsRegular() {
				continue
			}

			name := entry.Name()

			_, ok := caFiles[name]
			if ok {
				continue
			}

			caFiles[name] = dir + "/" + name
		}
	}

	// And then remove all certificates disabled by the user.
	for _, dir := range removeDirs {
		entries, err := os.ReadDir(dir)
		if err != nil {
			fs.Logf(nil, "Failed to read directory: %v: %v", dir, err)
			continue
		}

		for _, entry := range entries {
			if !entry.Type().IsRegular() {
				continue
			}

			delete(caFiles, entry.Name())
		}
	}

	pool := x509.NewCertPool()

	for _, path := range caFiles {
		data, err := os.ReadFile(path)
		if err != nil {
			fs.Logf(nil, "Failed to read file: %v: %v", path, err)
			continue
		}

		certs, err := x509.ParseCertificates(data)
		if err != nil {
			certs, err = parsePemCerts(data)
		}
		if err != nil {
			fs.Logf(nil, "Failed to load certs: %v: %v", path, err)
			continue
		}

		for _, cert := range certs {
			pool.AddCert(cert)
		}

		fs.Logf(nil, "Loaded %d certificate(s) from: %v", len(certs), path)
	}

	return pool
}

// Initialize global aspects of the library.
func RbInit() {
	librclone.Initialize()
	namespace.Lock()
	vfsLock.Lock()
	if len(vfsInstances) == 0 {
		if err := finishDiscardClaims(config.GetCacheDir()); err != nil {
			fs.Logf(nil, "Interrupted local discard needs another recovery pass")
		}
	}
	for remote, v := range vfsInstances {
		if v.Opt.SafeWriteback && v.DataCache() != nil {
			loadReaderCleanups(remote, v)
		}
	}
	vfsLock.Unlock()
	namespace.Unlock()

	ci := fs.GetConfig(context.Background())

	// Don't allow interactive password prompts.
	ci.AskPassword = false

	// Use the same user agent header as rclone. Without this, the default user
	// agent is just "rclone/".
	ci.UserAgent = fmt.Sprintf("rclone/%s", fs.VersionTag)

	// Disable HTTP/2 to avoid low throughput due to golang's HTTP client.
	// https://github.com/rclone/rclone/issues/8379
	ci.DisableHTTP2 = true

	RbReloadCerts()
}

//go:linkname once crypto/x509.once
var once goSync.Once

//go:linkname systemRootsMu crypto/x509.systemRootsMu
var systemRootsMu goSync.RWMutex

//go:linkname systemRoots crypto/x509.systemRoots
var systemRoots *x509.CertPool

// Reload certificates from the system and user trust stores.
func RbReloadCerts() {
	once.Do(func() {
		fs.Logf(nil, "Skipped golang's initial CA trust store load")
	})

	systemRootsMu.RLock()
	defer systemRootsMu.RUnlock()

	systemRoots = generateTrustStorePool()
}

// Clean up library resources.
//
// Note that this is a best-effort operation and it is impossible to completely
// unload the golang runtime and other things associated with rclone.
func RbFinalize() {
	stopReaderCleanupWorkers()
	librclone.Finalize()
}

// Set the global logging verbosity for rclone.
func RbSetLogVerbosity(verbosity int) {
	ci := fs.GetConfig(context.Background())

	if verbosity >= 2 {
		ci.LogLevel = fs.LogLevelDebug
	} else if verbosity == 1 {
		ci.LogLevel = fs.LogLevelInfo
	} else {
		ci.LogLevel = fs.LogLevelNotice
	}

	fs.LogReload(ci)
}

type RbRpcResult struct {
	Output string
	Status int
}

// Perform an rclone RPC call.
//
// The input should be a serialized JSON object. The output string is also a
// serialized JSON object. The status code is an HTTP status code.
func RbRpcCall(method string, input string) *RbRpcResult {
	output, status := librclone.RPC(method, input)

	return &RbRpcResult{
		Output: output,
		Status: status,
	}
}

func RbVersion() string {
	// fs.VersionSuffix is a hardcoded value, so just ignore it
	return fs.VersionTag
}

type RbError struct {
	Msg  string
	Code int
}

// Update errOut with the specified error, translating to the nearest errno
// equivalent if possible. If the error can't be mapped to an errno value, the
// error code is set to the specified fallback.
func assignError(errOut *RbError, err error, fallback syscall.Errno) {
	if errOut != nil {
		errOut.Msg = err.Error()

		errno, ok := err.(syscall.Errno)
		if ok {
			errOut.Code = int(errno)
			return
		}

		switch err {
		case vfs.ENOTEMPTY:
			errOut.Code = int(syscall.ENOTEMPTY)
		case vfs.ESPIPE:
			errOut.Code = int(syscall.ESPIPE)
		case vfs.EBADF:
			errOut.Code = int(syscall.EBADF)
		case vfs.EROFS:
			errOut.Code = int(syscall.EROFS)
		case vfs.ENOSYS:
			errOut.Code = int(syscall.ENOSYS)
		case vfs.ELOOP:
			errOut.Code = int(syscall.ELOOP)
		case vfs.ENOENT:
			errOut.Code = int(syscall.ENOENT)
		case vfs.EEXIST:
			errOut.Code = int(syscall.EEXIST)
		case vfs.EPERM:
			errOut.Code = int(syscall.EPERM)
		case vfs.EINVAL:
			errOut.Code = int(syscall.EINVAL)
		case vfs.ECLOSED:
			errOut.Code = int(syscall.EBADF)
		case fs.ErrorDirExists:
			errOut.Code = int(syscall.EEXIST)
		case fs.ErrorDirNotFound:
			errOut.Code = int(syscall.ENOENT)
		case fs.ErrorObjectNotFound:
			errOut.Code = int(syscall.ENOENT)
		case fs.ErrorIsFile:
			errOut.Code = int(syscall.ENOTDIR)
		case fs.ErrorIsDir:
			errOut.Code = int(syscall.EISDIR)
		case fs.ErrorDirectoryNotEmpty:
			errOut.Code = int(syscall.ENOTEMPTY)
		case fs.ErrorPermissionDenied:
			errOut.Code = int(syscall.EACCES)
		case fs.ErrorNotImplemented:
			errOut.Code = int(syscall.ENOSYS)
		case fs.ErrorCommandNotFound:
			errOut.Code = int(syscall.ENOENT)
		case fs.ErrorFileNameTooLong:
			errOut.Code = int(syscall.ENAMETOOLONG)
		case config.ErrorConfigFileNotFound:
			errOut.Code = int(syscall.ENOENT)
		default:
			errOut.Code = int(fallback)
		}
	}
}

// Clear fs and vfs instances associated with the specified remote. The vfs
// instances, if any, will be shut down immediately.
func RbCacheClearRemote(remote string, deleteCacheDir bool) {
	namespace.Lock()
	defer namespace.Unlock()
	if busyRemote(remote) {
		return
	}
	vfsLock.Lock()
	defer vfsLock.Unlock()

	v, ok := vfsInstances[remote]
	if ok {
		fs.Logf(remote, "Removing from VFS cache")
		v.Shutdown()

		if deleteCacheDir {
			fs.Logf(remote, "Deleting VFS cache directory")
			clearLive(v)
		}

		delete(vfsInstances, remote)
		inactiveState.Store(nil)
	}

	parsed, err := fspath.Parse(remote)
	if err == nil {
		cache.ClearConfig(parsed.Name)
	}
}

// Clear cached fs and vfs instances. All vfs instances will be shut down
// immediately.
func RbCacheClearAll(deleteCacheDir bool) {
	namespace.Lock()
	defer namespace.Unlock()
	if busyRemote("") {
		return
	}
	clearInstances(deleteCacheDir)
}

// Called while namespace is write-locked, after verifying that no local write is at risk.
func clearInstances(deleteCacheDir bool) {
	inactiveState.Store(nil)
	vfsLock.Lock()
	defer vfsLock.Unlock()

	for k, vfs := range vfsInstances {
		fs.Logf(k, "Removing from VFS cache")
		vfs.Shutdown()

		if deleteCacheDir {
			fs.Logf(k, "Deleting VFS cache directory")
			clearLive(vfs)
		}

		delete(vfsInstances, k)
	}

	cache.Clear()
}

// The number of seconds to wait before all VFS instances with caching enabled
// have begun one cleanup cycle if all of their timers were to start now.
func RbCacheCleanupMaxWaitSeconds() int64 {
	vfsLock.Lock()
	defer vfsLock.Unlock()

	maxWait := fs.Duration(0)

	for _, vfs := range vfsInstances {
		if vfs.Opt.CacheMode != vfscommon.CacheModeOff {
			maxWait = min(fs.Duration(35*time.Second), max(maxWait, vfs.Opt.CacheMaxAge+vfs.Opt.CachePollInterval))
		}
	}

	return int64(maxWait / fs.Duration(time.Second))
}

func RbConfigCheckName(name string, errOut *RbError) bool {
	err := fspath.CheckConfigName(name)
	if err != nil {
		assignError(errOut, err, syscall.EINVAL)
		return false
	}

	return true
}

func RbConfigCopySection(oldName string, newName string) {
	for _, key := range config.Data().GetKeyList(oldName) {
		value, found := config.Data().GetValue(oldName, key)
		if found {
			config.Data().SetValue(newName, key, value)
		}
	}
}

func RbConfigSetPath(path string, errOut *RbError) bool {
	err := config.SetConfigPath(path)
	if err != nil {
		assignError(errOut, err, syscall.EIO)
		return false
	}

	return true
}

func RbConfigSetPassword(password string, errOut *RbError) bool {
	err := config.SetConfigPassword(password)
	if err != nil {
		assignError(errOut, err, syscall.EIO)
		return false
	}

	return true
}

func RbConfigClearPassword() {
	config.ClearConfigPassword()
}

func RbConfigLoad(deleteCacheDir bool, errOut *RbError) bool {
	namespace.Lock()
	defer namespace.Unlock()
	vfsLock.Lock()
	initialized := len(vfsInstances) > 0
	vfsLock.Unlock()
	if (deleteCacheDir || initialized) && busyRemote("") {
		assignError(errOut, syscall.EBUSY, syscall.EBUSY)
		return false
	}
	// We explicitly call this instead of config.LoadedData() so that errors can
	// be reported
	err := config.Data().Load()
	if err != nil {
		assignError(errOut, err, syscall.EIO)
		return false
	}

	// Migrate the legacy VFS caching option to the new custom VFS options map.
	for _, section := range config.Data().GetSectionList() {
		value, found := config.Data().GetValue(section, rsafLegacyVfsCaching)
		if found {
			isCaching, err := strconv.ParseBool(value)
			if err != nil {
				assignError(errOut, err, syscall.EINVAL)
				return false
			}

			var vfsCacheMode vfscommon.CacheMode
			if isCaching {
				vfsCacheMode = vfscommon.CacheModeWrites
				if managesDrive(section + ":") {
					vfsCacheMode = vfscommon.CacheModeFull
				}
			} else {
				vfsCacheMode = vfscommon.CacheModeOff
				if managesDrive(section + ":") {
					config.Data().SetValue(section, "rsaf:performance_disabled", "true")
				}
			}

			config.Data().SetValue(section, rsafVfsPrefix+"vfs_cache_mode", vfsCacheMode.String())
			config.Data().DeleteKey(section, rsafLegacyVfsCaching)
		}
		// Older releases already converted the legacy switch to an explicit
		// non-full cache mode. Preserve that choice as an unmanaged Drive.
		if _, selected := config.Data().GetValue(section, "rsaf:performance_disabled"); !selected && managesDrive(section+":") {
			mode, _ := config.Data().GetValue(section, rsafVfsPrefix+"vfs_cache_mode")
			switch strings.ToLower(mode) {
			case "off", "minimal", "writes":
				config.Data().SetValue(section, "rsaf:performance_disabled", "true")
			}
		}
	}

	clearInstances(deleteCacheDir)

	return true
}

func RbConfigSave(errOut *RbError) bool {
	// We explicitly call this instead of config.SaveConfig() so that errors can
	// be reported
	err := config.Data().Save()
	if err != nil {
		assignError(errOut, err, syscall.EIO)
		return false
	}

	return true
}

type RbPasswordRevealResult struct {
	PlainText string
}

func RbPasswordReveal(obscured string, errOut *RbError) *RbPasswordRevealResult {
	plainText, err := obscure.Reveal(obscured)
	if err != nil {
		assignError(errOut, err, syscall.EINVAL)
		return nil
	}

	return &RbPasswordRevealResult{
		PlainText: plainText,
	}
}

// Create an fs instance or get it from the cache if it exists. The path can
// point to the root of the remote or a subdirectory. If it points to a file,
// then the fs for the parent directory is returned along with the
// fs.ErrorIsFile error.
func getFs(remote string) (fs.Fs, error) {
	return cache.Get(context.Background(), remote)
}

// Create an fs that points to the specified document if it is a directory (or
// does not exist). If the document is a file, then return an fs that points to
// the parent directory, along with the filename of the file. This behavior is
// the same as cmd.NewFsFile(), except errors are returned instead of making the
// process exit.
//
// If `treatAsFile` is true, then the document is assumed to be a file.
//
// Note that this intentionally does not cache the fs instance because unless it
// points to a root, file operations may invalidate it (eg. a directory is
// deleted and a file is created in its place).
func getFsForDoc(doc string, treatAsFile bool) (fs.Fs, string, error) {
	parent, name, err := fspath.Split(doc)
	if err != nil {
		return nil, "", err
	}

	remote := doc
	if treatAsFile {
		if name == "" {
			return nil, "", fs.ErrorIsDir
		} else if parent == "" {
			parent = "."
		}
		remote = parent
	}

	f, err := fs.NewFs(context.Background(), remote)
	if !treatAsFile && err == fs.ErrorIsFile {
		return f, name, nil
	} else if err != nil {
		return nil, "", err
	}

	if treatAsFile {
		return f, name, nil
	} else {
		return f, "", nil
	}
}

type vfsOverrides map[string]string

func (c vfsOverrides) Get(key string) (value string, ok bool) {
	value, ok = c[key]
	return value, ok
}

func getVfsOverrides(remote string) (vfsOverrides, error) {
	overrides := vfsOverrides{}

	parsed, err := fspath.Parse(remote)
	if err != nil {
		return nil, err
	}

	for _, key := range config.Data().GetKeyList(parsed.Name) {
		vfsKey, matches := strings.CutPrefix(key, rsafVfsPrefix)
		if !matches {
			continue
		}

		vfsValue, found := config.Data().GetValue(parsed.Name, key)
		if !found {
			continue
		}

		overrides[vfsKey] = vfsValue
	}

	return overrides, nil
}

func getVfsOpts(overrides vfsOverrides) (vfscommon.Options, error) {
	opts := vfscommon.Opt

	// Significantly shorten the time that directory entries are cached so that
	// file listings are more likely to reflect reality after external file
	// operations made outside of rclone or local operations that touch the
	// backend directly, like copying/moving. There's no public nor internal API
	// for just invalidating the directory cache. The RC API has vfs/refresh but
	// that forces an unnecessary reread of directories.
	opts.DirCacheTime = fs.Duration(5 * time.Second)

	// Required for O_RDWR.
	opts.CacheMode = vfscommon.CacheModeWrites

	// Clean up cached files as soon as possible. The VFS cache monitor service
	// will stop as soon as all files are closed and Android will SIGSTOP the
	// process soon after that. The default poll interval generally causes files
	// to not be cleaned up until the next time the user actively interacts with
	// RSAF. If RSAF gets restarted in the meantime, the cleanup won't even run
	// until the next time the VFS is created for this specific remote.
	opts.CacheMaxAge = fs.Duration(15 * time.Second)
	opts.CachePollInterval = fs.Duration(20 * time.Second)

	// Adjust read buffering to be more appropriate for a mobile app.
	opts.ChunkSize = 2 * fs.Mebi
	opts.ChunkSizeLimit = 8 * fs.Mebi

	// Override our defaults with the custom options the user has configured.
	err := configstruct.Set(overrides, &opts)
	if err != nil {
		return opts, err
	}

	// configstruct silently ignores empty values, but we want to ensure the
	// user knows that the value is aware that the option is doing nothing.
	for key, value := range overrides {
		if !vfsOptValidKeys[key] {
			return opts, fmt.Errorf("invalid VFS option: %q", key)
		} else if len(value) == 0 && !vfsOptStringKeys[key] {
			return opts, fmt.Errorf("cannot have an empty value: %q", key)
		}
	}

	// This is initially asynchronous so that vfs.New() -> vfs.Item.reload()
	// does not block if there are dirty items in the VFS cache. This is the
	// one option that cannot be overridden. getVfs() will reset this back to
	// 0 after the VFS is initialized.
	opts.WriteBack = fs.Duration(1 * time.Millisecond)

	return opts, nil
}

type RbVfsOpt struct {
	Key   string
	Value string
}

type RbVfsOptList struct {
	items []RbVfsOpt
}

func (list *RbVfsOptList) Add(item *RbVfsOpt) {
	list.items = append(list.items, *item)
}

func (list *RbVfsOptList) Get(index int) *RbVfsOpt {
	return &list.items[index]
}

func (list *RbVfsOptList) Size() int {
	return len(list.items)
}

func RbVfsGetOpts(overrides *RbVfsOptList, errOut *RbError) *RbVfsOptList {
	overridesMap := vfsOverrides{}

	for _, override := range overrides.items {
		overridesMap[override.Key] = override.Value
	}

	opts, err := getVfsOpts(overridesMap)
	if err != nil {
		assignError(errOut, err, syscall.EINVAL)
		return nil
	}

	items, err := configstruct.Items(&opts)
	result := []RbVfsOpt{}

	for _, item := range items {
		if !vfsOptValidKeys[item.Name] {
			continue
		}

		value, err := configstruct.InterfaceToString(item.Value)
		if err != nil {
			assignError(errOut, err, syscall.EINVAL)
			return nil
		}

		result = append(result, RbVfsOpt{
			Key:   item.Name,
			Value: value,
		})
	}

	return &RbVfsOptList{
		items: result,
	}
}

// Create a vfs instance for the given remote. The path can point to the root
// of the remote or a subdirectory. The vfs is configured to allow caching
// writes to disk in order to allow opening files for both reading and writing
// at the same time.
func getVfs(remote string) (*vfs.VFS, error) {
	f, err := getFs(remote)
	if err != nil {
		return nil, err
	}

	vfsLock.Lock()
	defer vfsLock.Unlock()

	v, ok := vfsInstances[remote]
	spec := getPerformanceSpec()
	mode := driveModeFor(remote)
	managed := mode == managedDrive
	expected := mountedPerformance{spec: spec, mode: mode}
	if ok && applied[remote] != expected && !instanceBusy(remote, v) {
		v.Shutdown()
		delete(vfsInstances, remote)
		ok = false
	}
	if !ok {
		fs.Logf(remote, "Creating new VFS instance")

		overrides, err := getVfsOverrides(remote)
		if err != nil {
			return nil, err
		}

		opts, err := getVfsOpts(overrides)
		if err != nil {
			fs.Logf(remote, "Failed to apply VFS options overrides: %+v", overrides)
			return nil, err
		}

		ctx := context.Background()
		// An alias resolves to its target Fs. rclone's default cache path then
		// overlaps the direct remote, so its independent cleaner can erase a
		// pending edit. Keep old direct caches at their existing recovery path.
		section, err := fspath.Parse(remote)
		if err != nil {
			return nil, err
		}
		kind, _ := config.Data().GetValue(section.Name, "type")
		if kind == "alias" || section.Name != f.Name() {
			opts.CacheNamespace = aliasCachePrefix + section.Name
		}
		if mode == prefetchStockDrive {
			// An unguarded stock writer must never reload the managed cache's journals.
			opts.CacheNamespace = stockPrefetchCachePrefix + section.Name
			if _, custom := overrides["vfs_cache_mode"]; !custom || opts.CacheMode == vfscommon.CacheModeFull {
				configureReadCache(&opts, overrides, spec)
			}
		}
		if managed {
			configureDriveOpts(&opts, overrides, spec)
			opts.ReaderBackupFolders = readerBackupFolders[remote]
			if err := validateDriveOpts(&opts); err != nil {
				return nil, err
			}
			var ci *fs.ConfigInfo
			ctx, ci = fs.AddConfig(ctx)
			ci.Transfers = spec.Transfers
		}
		v = vfs.New(ctx, f, &opts)
		if (managed || (mode == prefetchStockDrive && opts.CacheMode == vfscommon.CacheModeFull)) && v.DataCache() == nil {
			v.Shutdown()
			return nil, fmt.Errorf("failed to initialize persistent Drive cache")
		}
		applied[remote] = expected
		vfsInstances[remote] = v
		if managed {
			loadReaderCleanups(remote, v)
		}

		// Make Close() synchronous again because we rely on this for the in-use
		// file tracker in RcloneProvider and also for upload error reporting.
		if !managed {
			v.Opt.WriteBack = 0
		}
	}

	return v, nil
}

// Create a vfs instance for the given document or get it from the cache if it
// already exists. The vfs is created from the root of the document's remote.
// Returns the vfs and the document's path within the remote.
func getVfsForDoc(doc string) (*vfs.VFS, string, error) {
	remote, path, err := fspath.SplitFs(doc)
	if err != nil {
		return nil, "", err
	}

	v, err := getVfs(remote)
	if err != nil {
		return nil, "", err
	}
	if hiddenByReaderCleanup(remote, path, v) {
		return nil, "", vfs.ENOENT
	}

	return v, path, nil
}

type RbRemoteFeaturesResult struct {
	Copy  bool
	Move  bool
	About bool
}

// Return supported features about the specified remote.
func RbRemoteFeatures(remote string, errOut *RbError) *RbRemoteFeaturesResult {
	namespace.RLock()
	defer namespace.RUnlock()
	f, err := getFs(remote)
	if err != nil {
		assignError(errOut, err, syscall.EINVAL)
		return nil
	}

	features := f.Features()

	result := RbRemoteFeaturesResult{
		Copy:  features.Copy != nil,
		Move:  features.Move != nil,
		About: features.About != nil,
	}

	return &result
}

type RbRemoteSplitResult struct {
	Remote string
	Path   string
}

func RbRemoteSplit(doc string, errOut *RbError) *RbRemoteSplitResult {
	remote, path, err := fspath.SplitFs(doc)
	if err != nil {
		assignError(errOut, err, syscall.EINVAL)
		return nil
	}

	return &RbRemoteSplitResult{
		Remote: remote,
		Path:   path,
	}
}

type RbPathSplitResult struct {
	ParentDoc string
	LeafName  string
}

// Split a document into the parent directory and leaf elements.
func RbPathSplit(doc string, errOut *RbError) *RbPathSplitResult {
	parentDoc, leafName, err := fspath.Split(doc)
	if err != nil {
		assignError(errOut, err, syscall.EINVAL)
		return nil
	}

	// Trim the trailing slash to ensure that it remains a valid document ID
	// (matches what listing the grandparent's contents would return)
	parentDoc = strings.TrimRight(parentDoc, "/")

	return &RbPathSplitResult{
		ParentDoc: parentDoc,
		LeafName:  leafName,
	}
}

// Join a parent directory document with a leaf filename.
func RbPathJoin(parentDoc string, leafName string) string {
	return fspath.JoinRootPath(parentDoc, leafName)
}

// Initialize the VFS for the specified document.
func RbDocVfsInit(doc string, errOut *RbError) bool {
	namespace.RLock()
	defer namespace.RUnlock()
	_, _, err := getVfsForDoc(doc)
	if err != nil {
		assignError(errOut, err, syscall.EINVAL)
		return false
	}

	return true
}

// Like vfs.ReadDir(), except it fails with ENOTDIR if the path does not point
// to a directory.
func readDir(vfs *vfs.VFS, path string) ([]os.FileInfo, error) {
	f, err := vfs.Open(path)
	if err != nil {
		return nil, err
	} else if !f.Node().IsDir() {
		return nil, syscall.ENOTDIR
	}

	fis, err := f.Readdir(-1)
	closeErr := f.Close()

	if err != nil {
		return nil, err
	} else if closeErr != nil {
		return nil, closeErr
	}

	sort.Slice(fis, func(i, j int) bool { return fis[i].Name() < fis[j].Name() })
	return fis, nil
}

type RbDirEntry struct {
	Doc     string
	Name    string
	Size    int64
	Mode    int
	ModTime int64
}

type RbDirEntryList struct {
	items []RbDirEntry
}

func (list *RbDirEntryList) Get(index int) *RbDirEntry {
	return &list.items[index]
}

func (list *RbDirEntryList) Size() int {
	return len(list.items)
}

func fileModeToStatMode(mode os.FileMode) (result int) {
	switch mode & os.ModeType {
	case os.ModeDir:
		result = syscall.S_IFDIR
	case os.ModeSymlink:
		result = syscall.S_IFLNK
	case os.ModeNamedPipe:
		result = syscall.S_IFIFO
	case os.ModeSocket:
		result = syscall.S_IFSOCK
	case os.ModeDevice:
		result = syscall.S_IFBLK
	case os.ModeCharDevice:
		result = syscall.S_IFCHR
	default:
		result = syscall.S_IFREG
	}

	result |= int(mode & os.ModePerm)

	return result
}

func newDirEntry(fi os.FileInfo, doc string, docIsParent bool) RbDirEntry {
	entryDoc := doc
	if docIsParent {
		entryDoc = fspath.JoinRootPath(doc, fi.Name())
	}

	return RbDirEntry{
		Doc:     entryDoc,
		Name:    fi.Name(),
		Size:    fi.Size(),
		Mode:    fileModeToStatMode(fi.Mode()),
		ModTime: fi.ModTime().UnixMilli(),
	}
}

// List the contents of a directory. The entries are sorted lexicographically by
// name.
func RbDocListDir(doc string, errOut *RbError) *RbDirEntryList {
	namespace.RLock()
	defer namespace.RUnlock()
	release, err := reserveDocuments(false, doc)
	if err != nil {
		assignError(errOut, err, syscall.EINVAL)
		return nil
	}
	defer release()
	v, path, err := getVfsForDoc(doc)
	if err != nil {
		assignError(errOut, err, syscall.EINVAL)
		return nil
	}

	fis, err := readDir(v, path)
	if err != nil {
		assignError(errOut, err, syscall.EIO)
		return nil
	}

	entries := []RbDirEntry{}

	for _, fi := range fis {
		entry := newDirEntry(fi, doc, true)
		remote, child, _ := fspath.SplitFs(entry.Doc)
		if fi.IsDir() && hiddenByReaderCleanup(remote, child, v) {
			continue
		}
		// Reader apps count directory children to decide when a chapter is complete.
		// Drive can mark its own parked, empty first-write reservation in listing metadata.
		if file, ok := fi.(*vfs.File); ok && entry.Size == 0 {
			if r, ok := file.DirEntry().(interface{ IsParkedReservation(string) bool }); ok && r.IsParkedReservation(entry.Name) {
				continue
			}
		}
		entries = append(entries, entry)
	}

	return &RbDirEntryList{items: entries}
}

// Stat a single document without following symlinks.
func RbDocStat(doc string, errOut *RbError) *RbDirEntry {
	namespace.RLock()
	defer namespace.RUnlock()
	release, err := reserveDocuments(false, doc)
	if err != nil {
		assignError(errOut, err, syscall.EINVAL)
		return nil
	}
	defer release()
	v, path, err := getVfsForDoc(doc)
	if err != nil {
		assignError(errOut, err, syscall.EINVAL)
		return nil
	}

	fi, err := v.Stat(path)
	if err != nil {
		assignError(errOut, err, syscall.EIO)
		return nil
	}

	entry := newDirEntry(fi, doc, false)
	return &entry
}

// Create a directory with the specified permissions.
func RbDocMkdir(doc string, perms int, errOut *RbError) bool {
	namespace.RLock()
	defer namespace.RUnlock()
	release, err := reserveDocuments(true, doc)
	if err != nil {
		assignError(errOut, err, syscall.EINVAL)
		return false
	}
	defer release()
	v, path, err := getVfsForDoc(doc)
	if err != nil {
		assignError(errOut, err, syscall.EINVAL)
		return false
	}

	// rclone does not ever return EEXIST, so we'll have to simulate it
	// ourselves, sadly with TOCTOU.
	fi, err := v.Stat(path)
	if err != nil {
		if err != vfs.ENOENT {
			assignError(errOut, err, syscall.EIO)
			return false
		}
	} else if fi.Mode().IsRegular() {
		assignError(errOut, fs.ErrorIsFile, syscall.ENOTDIR)
		return false
	} else {
		assignError(errOut, vfs.EEXIST, syscall.EEXIST)
		return false
	}

	err = v.Mkdir(path, ioFs.FileMode(perms&int(ioFs.ModePerm)))
	if err != nil {
		assignError(errOut, err, syscall.EIO)
		return false
	}

	return true
}

// Rename a document. On failure, the error code may be a generic EIO, even if
// it could potentially be described by more meaningful codes. This is due to
// heavy use of custom (string) errors. Aside from EEXIST, errors cannot be
// relied on for making decisions (eg. for TOCTOU avoidance).
func RbDocRename(sourceDoc string, targetDoc string, errOut *RbError) bool {
	// Release filesystem reservations between attempts. A slow upload may
	// continue while it is advancing; stalled jobs must release the SAF call.
	var timer renameWaitTimer
	var original renameSource
	defer original.wait.Close()
	for {
		progress, err := tryRename(sourceDoc, targetDoc, &original)
		if err == nil {
			return true
		}
		if progress.Jobs == 0 {
			assignError(errOut, err, syscall.EIO)
			return false
		}
		if timer.expired(time.Now(), progress) {
			assignError(errOut, syscall.EBUSY, syscall.EBUSY)
			return false
		}
		time.Sleep(200 * time.Millisecond)
	}
}

type uploadProgress = vfscache.RenameProgress

type renameSource struct {
	wait vfscache.RenameWait
	vfs  *vfs.VFS
	node vfs.Node
}

func tryRename(sourceDoc, targetDoc string, original *renameSource) (progress uploadProgress, err error) {
	namespace.RLock()
	defer namespace.RUnlock()
	release, err := reserveDocuments(true, sourceDoc, targetDoc)
	if err != nil {
		return progress, err
	}
	defer release()
	sourceVfs, sourcePath, err := getVfsForDoc(sourceDoc)
	if err != nil {
		return progress, err
	}
	targetVfs, targetPath, err := getVfsForDoc(targetDoc)
	if err != nil {
		return progress, err
	}
	if sourceVfs != targetVfs {
		return progress, syscall.EINVAL
	}
	if original.vfs != nil && original.vfs != sourceVfs {
		return progress, syscall.ESTALE
	}
	// A closed, journaled file can change its local name while its upload
	// remains queued. Keep both paths reserved until the new name is visible.
	if c := sourceVfs.DataCache(); sourceVfs.Opt.SafeWriteback && c != nil && original.node == nil && c.Protected(sourcePath) {
		remote, _, _ := fspath.SplitFs(sourceDoc)
		if !hasHandle(remote, sourcePath) {
			if err := availableRenameTarget(targetVfs, targetDoc, targetPath); err != nil {
				return progress, err
			}
			if handled, err := sourceVfs.TryRenamePending(sourcePath, targetPath); handled || err != nil {
				return progress, err
			}
		}
	}
	if err := checkMutation(sourceDoc); err != nil {
		c := sourceVfs.DataCache()
		if err != syscall.EBUSY || offline.Load() || paused.Load() || c == nil {
			return progress, err
		}
		progress = original.wait.Progress(c, sourcePath)
		if progress.Jobs != 0 && original.node == nil {
			node, statErr := sourceVfs.Stat(sourcePath)
			if statErr != nil {
				return uploadProgress{}, statErr
			}
			original.vfs, original.node = sourceVfs, node
		}
		// A commit can finish between the busy check and queue snapshot.
		if progress.Jobs != 0 || checkMutation(sourceDoc) != nil {
			return progress, err
		}
	}
	// Another provider call or a configuration reload may have won the race
	// after write-back finished. Only rename the originally requested node.
	node, err := sourceVfs.Stat(sourcePath)
	if err != nil {
		return progress, err
	}
	if original.node != nil && node != original.node {
		return progress, syscall.ESTALE
	}
	if err := availableRenameTarget(targetVfs, targetDoc, targetPath); err != nil {
		return progress, err
	}
	var verify func(context.Context, string, string) error
	var sourceID string
	if sourceVfs.Opt.SafeWriteback {
		if checker, ok := sourceVfs.Fs().(interface {
			SafeCheckName(context.Context, string, string) error
		}); ok && !node.IsDir() {
			if id, ok := node.DirEntry().(fs.IDer); ok && id.ID() != "" {
				verify, sourceID = checker.SafeCheckName, id.ID()
				if err := verify(context.Background(), sourceID, sourcePath); err != nil {
					invalidateDocument(sourceDoc)
					return progress, err
				}
			}
		}
	}
	if err := sourceVfs.Rename(sourcePath, targetPath); err != nil {
		return progress, err
	}
	// Drive allows equal names. If a second device creates the target after
	// our availability check, keep both objects and report the ambiguous result.
	if verify != nil {
		if err := verify(context.Background(), sourceID, targetPath); err != nil {
			invalidateDocument(sourceDoc)
			invalidateDocument(targetDoc)
			return progress, err
		}
	}
	return progress, nil
}

func availableRenameTarget(v *vfs.VFS, doc, name string) error {
	// SAF retries with a numbered filename if the destination already exists.
	if _, err := v.Stat(name); err == nil {
		return syscall.EEXIST
	} else if err != vfs.ENOENT {
		return err
	}
	return checkMutation(doc)
}

// Delete a document (optionally recursively).
func RbDocRemove(doc string, recurse bool, errOut *RbError) bool {
	namespace.RLock()
	defer namespace.RUnlock()
	release, err := reserveDocuments(true, doc)
	if err != nil {
		assignError(errOut, err, syscall.EINVAL)
		return false
	}
	defer release()
	v, path, err := getVfsForDoc(doc)
	if err != nil {
		assignError(errOut, err, syscall.EINVAL)
		return false
	}

	node, err := v.Stat(path)
	if err != nil {
		assignError(errOut, err, syscall.EIO)
		return false
	}

	if c := v.DataCache(); c != nil && v.Opt.SafeWriteback && recurse && node.IsDir() && strings.HasSuffix(path, "_tmp") && c.CanDeferReplace(path+"/.nomedia") {
		_, archiveErr := v.Stat(archiveForWorkingDir(path))
		if archiveErr != vfs.ENOENT {
			remote, _, _ := fspath.SplitFs(doc)
			if archiveErr != nil {
				assignError(errOut, archiveErr, syscall.EIO)
				return false
			}
			if hasHandle(remote, path) {
				assignError(errOut, syscall.EBUSY, syscall.EBUSY)
				return false
			}
			job, err := captureReaderCleanup(remote, v, node)
			if err == nil {
				err = enqueueReaderCleanup(v, job)
			}
			if err != nil {
				assignError(errOut, err, syscall.EBUSY)
			}
			return err == nil
		}
	}
	if c := v.DataCache(); v.Opt.SafeWriteback && c != nil && c.Protected(path) {
		remote, _, _ := fspath.SplitFs(doc)
		if hasHandle(remote, path) {
			assignError(errOut, syscall.EBUSY, syscall.EBUSY)
			return false
		}
		err := removeWithPending(v, node, recurse)
		if err != nil {
			assignError(errOut, err, syscall.EIO)
		}
		return err == nil
	}
	if err := checkMutation(doc); err != nil {
		assignError(errOut, err, syscall.EBUSY)
		return false
	}
	operation := node.Remove
	if recurse {
		operation = node.RemoveAll
	}

	err = operation()
	if err != nil {
		assignError(errOut, err, syscall.EIO)
	}
	return err == nil
}

// Mihon removes its temporary chapter tree after sealing a CBZ. Honor that
// request for closed pages that have never reached Drive. Check the whole
// tree before deleting anything, then recheck each file under its cache lock.
func removeWithPending(v *vfs.VFS, node vfs.Node, recurse bool) error {
	c := v.DataCache()
	if !node.IsDir() {
		if removed, err := v.TryRemovePending(node.Path()); removed || err != nil {
			return err
		}
		return syscall.EBUSY
	}
	if !recurse || node.Path() == "" {
		return syscall.EBUSY
	}
	// An unselected Drive folder keeps the pre-existing busy behavior. A
	// recursive Drive trash can also trash a child added after the listing.
	if _, drive := v.Fs().(readerDirRetireBackend); drive {
		return syscall.EBUSY
	}
	if c.PendingRenameSourceUnder(node.Path()) {
		return syscall.EBUSY
	}
	prefix := node.Path() + "/"
	for _, e := range c.Entries() {
		if !strings.HasPrefix(e.Name, prefix) {
			continue
		}
		if e.Busy || e.Issue != "" || (e.Dirty && !c.CanRemovePending(e.Name)) {
			return syscall.EBUSY
		}
	}
	return removeClosedTree(v, node)
}

func removeClosedTree(v *vfs.VFS, node vfs.Node) error {
	if !node.IsDir() {
		if v.DataCache().Protected(node.Path()) {
			if removed, err := v.TryRemovePending(node.Path()); removed || err != nil {
				return err
			}
			return syscall.EBUSY
		}
		return node.Remove()
	}
	children, err := node.(*vfs.Dir).ReadDirAll()
	if err != nil {
		return err
	}
	for _, child := range children {
		if err := removeClosedTree(v, child); err != nil {
			return err
		}
	}
	return node.Remove()
}

// Copy or move a document. If the target exists, its type (directory or not)
// much match the type of the source. If the documents are directories, then the
// contents are copied/moved. In other words, the source directory's name is not
// added as a path element in the target. If a target file already exists, it
// will be overwritten.
//
// This uses server-side copying/moving if it's supported by the remote backend.
// Otherwise, it falls back to downloading and reuploading the data.
func RbDocCopyOrMove(sourceDoc string, targetDoc string, copy bool, errOut *RbError) bool {
	namespace.RLock()
	defer namespace.RUnlock()
	release, err := reserveDocuments(true, sourceDoc, targetDoc)
	if err != nil {
		assignError(errOut, err, syscall.EINVAL)
		return false
	}
	defer release()
	if err := checkMutation(sourceDoc, targetDoc); err != nil {
		assignError(errOut, err, syscall.EBUSY)
		return false
	}
	// If a document exists and is a file, then fs points to its parent
	// directory and the filename is the document's filename. Otherwise, the fs
	// points to the document directly and the filename is empty. This means we
	// can't distinguish between a document being a directory or not existing.
	// We'll just follow the behavior of rclone's copyto/moveto in assuming that
	// the source document exists and use filename == "" to decide which code
	// path to take.
	sourceFs, sourceFile, err := getFsForDoc(sourceDoc, false)
	if err != nil {
		assignError(errOut, err, syscall.EINVAL)
		return false
	}

	// If the source is a file, we want avoid rclone's behavior described above
	// and make targetFs point to the parent and targetFile to the filename.
	targetFs, targetFile, err := getFsForDoc(targetDoc, sourceFile != "")
	if err != nil {
		assignError(errOut, err, syscall.EINVAL)
		return false
	}

	var opErr error
	ctx := context.Background()

	if sourceFile == "" {
		if targetFile != "" {
			// We need to explicitly check if the target is a file since CopyDir
			// and MoveDir are only aware of sourceFs, which is the parent
			// directory in this scenario.
			opErr = fs.ErrorIsFile
		} else if copy {
			opErr = sync.CopyDir(ctx, targetFs, sourceFs, true)
		} else {
			opErr = sync.MoveDir(ctx, targetFs, sourceFs, true, true)

			// Even though deleteEmptySrcDirs is set to true, MoveDir() fails to
			// delete the leftover empty source directory when performing a move
			// where the target directory already exists.
			if opErr == nil {
				sourceFs.Rmdir(ctx, "")
			}
		}
	} else {
		sourceObj, err := sourceFs.NewObject(ctx, sourceFile)
		if err != nil {
			assignError(errOut, err, syscall.EIO)
			return false
		}

		targetObj, err := targetFs.NewObject(ctx, targetFile)
		if err == fs.ErrorObjectNotFound {
			targetObj = nil
		} else if err != nil {
			assignError(errOut, err, syscall.EIO)
			return false
		}

		operation := operations.Move
		if copy {
			operation = operations.Copy
		}

		_, opErr = operation(ctx, targetFs, targetObj, targetFile, sourceObj)
	}

	if opErr != nil {
		assignError(errOut, opErr, syscall.EIO)
		return false
	}

	invalidateDocument(sourceDoc)
	invalidateDocument(targetDoc)
	return true
}

type RbFile struct {
	doc             string
	releasePin      func()
	closed          goSync.Once
	file            vfs.Handle
	writable        bool
	nonCachingWrite bool
	flushed         bool
}

// Open a file in the VFS at the given path. This works like POSIX open().
func RbDocOpen(doc string, flags int, mode int, errOut *RbError) *RbFile {
	namespace.RLock()
	defer namespace.RUnlock()
	release, err := reserveDocuments(false, doc)
	if err != nil {
		assignError(errOut, err, syscall.EINVAL)
		return nil
	}
	defer release()
	v, path, err := getVfsForDoc(doc)
	if err != nil {
		assignError(errOut, err, syscall.EINVAL)
		return nil
	}

	writable := flags&(os.O_WRONLY|os.O_RDWR|os.O_CREATE|os.O_TRUNC|os.O_APPEND) != 0
	nonCachingWrite := false

	if v.Opt.CacheMode < vfscommon.CacheModeWrites {
		if flags&(os.O_WRONLY|os.O_RDWR) != 0 {
			fs.Logf(nil, "Forcing O_TRUNC for writable file due to streaming")
			flags |= os.O_TRUNC

			// See Close() for details.
			nonCachingWrite = true
		}

		// rclone only properly returns EEXIST when newRWFileHandle() is called,
		// but that only happens via openRW() when caching is enabled, not with
		// openWrite().
		if flags&os.O_CREATE != 0 && flags&os.O_EXCL != 0 {
			fi, err := v.Stat(path)
			if err != nil {
				if err != vfs.ENOENT {
					assignError(errOut, err, syscall.EIO)
					return nil
				}
			} else if fi.Mode().IsDir() {
				assignError(errOut, fs.ErrorIsDir, syscall.EISDIR)
				return nil
			} else {
				assignError(errOut, vfs.EEXIST, syscall.EEXIST)
				return nil
			}
		}
	}

	var releasePin func()
	if c := v.DataCache(); v.Opt.SafeWriteback && c != nil {
		releasePin = c.Pin(path)
	}
	handle, err := v.OpenFile(path, flags, ioFs.FileMode(mode&int(ioFs.ModePerm)))
	if err != nil {
		if releasePin != nil {
			releasePin()
		}
		assignError(errOut, err, syscall.EIO)
		return nil
	}

	if releasePin == nil {
		if _, cached := handle.(*vfs.RWFileHandle); cached {
			if c := v.DataCache(); c != nil {
				releasePin = c.Pin(path)
			}
		}
	}
	recordOpen(doc, 1)
	if writable {
		recordWriteOpen(doc, 1)
	}
	return &RbFile{
		doc:             doc,
		releasePin:      releasePin,
		file:            handle,
		writable:        writable,
		nonCachingWrite: nonCachingWrite,
		flushed:         false,
	}
}

// Close the file handle. This works like POSIX close().
//
// Even if an error is returned, the file handle should be considered closed.
func (rbfile *RbFile) Close(errOut *RbError) bool {
	defer rbfile.closed.Do(func() {
		if rbfile.releasePin != nil {
			rbfile.releasePin()
		}
		if rbfile.writable {
			recordWriteOpen(rbfile.doc, -1)
		}
		recordOpen(rbfile.doc, -1)
	})
	err := rbfile.file.Close()
	// WriteFileHandle's Flush() method calls the internal close() method, which
	// can only be done once.
	if err != nil && !(err == vfs.ECLOSED && rbfile.nonCachingWrite && rbfile.flushed) {
		assignError(errOut, err, syscall.EIO)
		return false
	}

	return true
}

// Mark a predictor-owned descriptor before its first read.
func (rbfile *RbFile) MarkSpeculative() {
	if h, ok := rbfile.file.(*vfs.RWFileHandle); ok {
		h.SetSpeculative()
	}
}

// Read from the file handle at the specified offset. This works like Linux's
// pread().
//
// On success, the number of bytes read is returned. When EOF is reached, the
// number of bytes read may be less than the size requested. If an error occurs,
// then -1 is returned.
func (rbfile *RbFile) ReadAt(data []byte, size int, offset int64, errOut *RbError) int {
	n, err := rbfile.file.ReadAt(data[:size], offset)
	if err != nil && err != io.EOF {
		assignError(errOut, err, syscall.EIO)
		return -1
	}

	return n
}

// Write to the file handle at the specified offset. This works like Linux's
// pwrite().
//
// On success, the number of bytes written is returned. If the disk is full and
// EOF is reached, the number of bytes written may be less than the size
// requested. If an error occurs, then -1 is returned.
func (rbfile *RbFile) WriteAt(data []byte, size int, offset int64, errOut *RbError) int {
	n, err := rbfile.file.WriteAt(data[:size], offset)
	if err != nil && err != io.EOF {
		assignError(errOut, err, syscall.EIO)
		return -1
	}

	return n
}

// Flush the file handle. This works like POSIX fsync(), including the fact that
// the backend may totally ignore it.
func (rbfile *RbFile) Flush(errOut *RbError) bool {
	var err error
	if !rbfile.nonCachingWrite {
		err = rbfile.file.Sync()
	}
	if err == nil {
		err = rbfile.file.Flush()
	}
	if err != nil {
		assignError(errOut, err, syscall.EIO)
		return false
	}

	rbfile.flushed = true

	return true
}

// Stat the file and get the file size. Returns -1 if an error occurs.
func (rbfile *RbFile) GetSize(errOut *RbError) int64 {
	fi, err := rbfile.file.Stat()
	if err != nil {
		assignError(errOut, err, syscall.EIO)
		return -1
	}

	return fi.Size()
}

// The internal API for `rclone authorize` is not suitable for library usage.
// None of the underlying functions are available outside of the oauthutil
// package and the higher level functions print to stdout and can only be killed
// by sending a bad request to it. But since that's what we have to work with,
// we'll deal with it.
//
// There are two pieces of information we need: the local server URL and the
// oauth refresh token once authorized. The former can only be obtained via
// logcat since oauthutil.configSetup() uses fs.Logf(). The latter gets printed
// to stdout, which normally shows up in logcat due to gomobile, but some OS's
// like HarmonyOS only show messages with error priority. We work around this by
// temporarily sending stdout to stderr.
func RbAuthorize(argsNullSep string, errOut *RbError) bool {
	stdoutHijackLock.Lock()
	defer stdoutHijackLock.Unlock()

	var args = strings.Split(argsNullSep, "\x00")

	origStdout, err := syscall.Dup(int(os.Stdout.Fd()))
	if err != nil {
		assignError(errOut, err, syscall.EIO)
		return false
	}
	defer syscall.Close(origStdout)

	if err = syscall.Dup3(int(os.Stderr.Fd()), int(os.Stdout.Fd()), 0); err != nil {
		assignError(errOut, err, syscall.EIO)
		return false
	}

	if err = config.Authorize(context.Background(), args, true, ""); err != nil {
		assignError(errOut, err, syscall.EIO)
		return false
	}

	if err = syscall.Dup3(int(origStdout), int(os.Stdout.Fd()), 0); err != nil {
		assignError(errOut, err, syscall.EIO)
		return false
	}

	return true
}

func RbAuthorizeUrl() string {
	return oauthutil.RedirectLocalhostURL
}

// Log a message from the golang side. This is needed for the authorization flow
// due to log buffering. If the cancel message is logged from the Java side, it
// might appear in logcat before go's log buffers are flushed.
func RbLog(message string) {
	// This is intentionally logging at the error level because HarmonyOS
	// devices seem to only preserve error logs.
	fs.LogLevelPrint(fs.LogLevelError, nil, message)
}
