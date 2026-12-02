// SPDX-License-Identifier: MIT

// Builds a private, checksum-verified rclone module copy without modifying the shared Go cache.
// Usage: go run tools/prepare-rclone.go <checkout-root> <path-to-go>
package main

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strings"
	"syscall"
)

func prepare(root, goExe string) error {
	bridge := filepath.Join(root, "rcbridge")
	module := "github.com/rclone/rclone"
	modFile, err := os.ReadFile(filepath.Join(bridge, "go.mod"))
	if err != nil {
		return err
	}
	var version string
	for _, line := range strings.Split(string(modFile), "\n") {
		fields := strings.Fields(line)
		if len(fields) == 2 && fields[0] == module {
			version = fields[1]
			break
		}
	}
	if version == "" {
		return errors.New("missing pinned rclone version")
	}
	sumFile, err := os.ReadFile(filepath.Join(bridge, "go.sum"))
	if err != nil {
		return err
	}
	cmd := exec.Command(goExe, "mod", "download", "-json", module+"@"+version)
	cmd.Dir = root
	cmd.Env = append(os.Environ(), "GOWORK=off", "GO111MODULE=on")
	out, err := cmd.Output()
	if err != nil {
		return fmt.Errorf("downloading pinned rclone module: %w: %s", err, out)
	}
	var downloaded struct{ Dir, Sum, GoModSum string }
	if err = json.Unmarshal(out, &downloaded); err != nil {
		return err
	}
	expected := make(map[string]string)
	for _, line := range strings.Split(string(sumFile), "\n") {
		f := strings.Fields(line)
		if len(f) == 3 && f[0] == module {
			expected[f[1]] = f[2]
		}
	}
	if downloaded.Dir == "" || downloaded.Sum == "" || downloaded.GoModSum == "" || expected[version] != downloaded.Sum || expected[version+"/go.mod"] != downloaded.GoModSum {
		return errors.New("rclone download does not match go.sum")
	}
	patches, err := filepath.Glob(filepath.Join(bridge, "patches", "*.patch"))
	if err != nil || len(patches) == 0 {
		return errors.New("missing rclone safety patches")
	}
	sort.Strings(patches)
	digest := sha256.New()
	fmt.Fprintln(digest, downloaded.Sum)
	for _, p := range patches {
		b, err := os.ReadFile(p)
		if err != nil {
			return err
		}
		digest.Write(b)
	}
	stamp := hex.EncodeToString(digest.Sum(nil))
	target := filepath.Join(bridge, "rclone-safety")
	stampFile := ".rsaf-patched-module"
	if b, err := os.ReadFile(filepath.Join(target, stampFile)); err == nil && string(b) == stamp {
		return nil
	}
	staging, err := os.MkdirTemp(bridge, ".prepare-rclone-")
	if err != nil {
		return err
	}
	defer os.RemoveAll(staging)
	err = filepath.WalkDir(downloaded.Dir, func(name string, entry fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		rel, err := filepath.Rel(downloaded.Dir, name)
		if err != nil {
			return err
		}
		to := filepath.Join(staging, rel)
		if entry.IsDir() {
			return os.MkdirAll(to, 0755)
		}
		if !entry.Type().IsRegular() {
			return fmt.Errorf("unsupported module entry: %s", rel)
		}
		in, err := os.Open(name)
		if err != nil {
			return err
		}
		defer in.Close()
		out, err := os.Create(to)
		if err != nil {
			return err
		}
		_, err = io.Copy(out, in)
		closeErr := out.Close()
		if err != nil {
			return err
		}
		return closeErr
	})
	if err != nil {
		return err
	}
	for _, p := range patches {
		cmd := exec.Command("git", "-c", "core.autocrlf=false", "apply", "--whitespace=nowarn", p)
		cmd.Dir = staging
		cmd.Env = append(os.Environ(), "GIT_CEILING_DIRECTORIES="+bridge)
		if out, err := cmd.CombinedOutput(); err != nil {
			return fmt.Errorf("applying %s: %w: %s", filepath.Base(p), err, out)
		}
	}
	if err = os.WriteFile(filepath.Join(staging, stampFile), []byte(stamp), 0600); err != nil {
		return err
	}
	if info, err := os.Lstat(target); err == nil {
		if !info.IsDir() {
			return fmt.Errorf("expected a directory at %s", target)
		}
		if _, err = os.Stat(filepath.Join(target, stampFile)); errors.Is(err, fs.ErrNotExist) {
			// Gradle creates declared output directories before running the task.
			// A directory-only removal also preserves a file concurrently placed here.
			if err := syscall.Rmdir(target); err != nil {
				return fmt.Errorf("refusing to replace unmarked directory: %w", err)
			}
			return os.Rename(staging, target)
		} else if err != nil {
			return err
		}
		old := filepath.Join(staging, "previous-module")
		if err = os.Rename(target, old); err != nil {
			return err
		}
		if err = os.Rename(staging, target); err != nil {
			_ = os.Rename(old, target)
			return err
		}
		return os.RemoveAll(filepath.Join(target, "previous-module"))
	} else if !errors.Is(err, fs.ErrNotExist) {
		return err
	}
	return os.Rename(staging, target)
}
func main() {
	if len(os.Args) != 3 {
		fmt.Fprintln(os.Stderr, "usage: prepare-rclone <checkout-root> <go>")
		os.Exit(2)
	}
	root, err := filepath.Abs(os.Args[1])
	if err == nil {
		err = prepare(root, os.Args[2])
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}
