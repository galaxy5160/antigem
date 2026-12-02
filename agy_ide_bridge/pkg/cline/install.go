package cline

import (
	"archive/tar"
	"compress/gzip"
	"context"
	"crypto/sha512"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"time"
)

const latestNPMURL = "https://registry.npmjs.org/cline/latest"

type installJob struct {
	mu       sync.Mutex
	Kind     string
	Running  bool
	ExitCode *int
	Log      strings.Builder
	Started  time.Time
}

func (j *installJob) logf(format string, a ...interface{}) {
	j.mu.Lock()
	defer j.mu.Unlock()
	fmt.Fprintf(&j.Log, format+"\n", a...)
}

func (j *installJob) snapshot() map[string]interface{} {
	j.mu.Lock()
	defer j.mu.Unlock()
	return map[string]interface{}{
		"kind":      j.Kind,
		"running":   j.Running,
		"exit_code": j.ExitCode,
		"log":       j.Log.String(),
		"started":   j.Started,
	}
}

func installTarget() (string, error) {
	var arch string
	switch runtime.GOARCH {
	case "arm64":
		arch = "arm64"
	case "amd64":
		arch = "x64"
	default:
		return "", fmt.Errorf("Cline CLI has no build for %s", runtime.GOARCH)
	}
	switch runtime.GOOS {
	case "linux", "android":
		return "linux-" + arch, nil
	case "darwin":
		return "darwin-" + arch, nil
	default:
		return "", fmt.Errorf("installing Cline CLI from the app is not supported on %s", runtime.GOOS)
	}
}

func getJSON(ctx context.Context, u string, out interface{}) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
	if err != nil {
		return err
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("HTTP %d from %s", resp.StatusCode, u)
	}
	return json.NewDecoder(io.LimitReader(resp.Body, 8<<20)).Decode(out)
}

func (m *Manager) install(ctx context.Context, j *installJob, update bool) error {
	target, err := installTarget()
	if err != nil {
		return err
	}
	j.logf("Platform: %s", target)

	var latest struct {
		Version string `json:"version"`
	}
	if err := getJSON(ctx, latestNPMURL, &latest); err != nil {
		return fmt.Errorf("could not fetch latest Cline CLI version: %w", err)
	}
	if latest.Version == "" {
		return errors.New("npm registry returned an empty version")
	}
	j.logf("Latest version: %s", latest.Version)

	if update {
		if bin, err := m.ResolveBinary(); err == nil {
			if cur := strings.TrimPrefix(m.Version(bin), "v"); cur == latest.Version {
				j.logf("Cline CLI %s is already the latest version.", cur)
				return nil
			} else if cur != "" {
				j.logf("Installed: %s", cur)
			}
		}
	}

	pkgName := "@cline/cli-" + target
	var meta struct {
		Dist struct {
			Tarball   string `json:"tarball"`
			Integrity string `json:"integrity"`
		} `json:"dist"`
	}
	metaURL := "https://registry.npmjs.org/" + strings.Replace(url.PathEscape(pkgName), "%40", "@", 1) + "/" + latest.Version
	if err := getJSON(ctx, metaURL, &meta); err != nil {
		return fmt.Errorf("no Cline CLI %s build for %s: %w", latest.Version, target, err)
	}
	if meta.Dist.Tarball == "" {
		return errors.New("npm registry returned no tarball URL")
	}
	j.logf("Downloading %s", meta.Dist.Tarball)

	req, err := http.NewRequestWithContext(ctx, http.MethodGet, meta.Dist.Tarball, nil)
	if err != nil {
		return err
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("download: HTTP %d", resp.StatusCode)
	}
	if err := os.MkdirAll(m.installDir(), 0700); err != nil {
		return err
	}
	tgz, err := os.CreateTemp(m.installDir(), ".download-*.tgz")
	if err != nil {
		return err
	}
	defer os.Remove(tgz.Name())
	defer tgz.Close()

	h := sha512.New()
	var done int64
	total := resp.ContentLength
	buf := make([]byte, 256<<10)
	lastReport := time.Now()
	for {
		n, rerr := resp.Body.Read(buf)
		if n > 0 {
			if _, werr := tgz.Write(buf[:n]); werr != nil {
				return werr
			}
			h.Write(buf[:n])
			done += int64(n)
			if time.Since(lastReport) > 2*time.Second {
				lastReport = time.Now()
				if total > 0 {
					j.logf("  %d / %d MB", done>>20, total>>20)
				} else {
					j.logf("  %d MB", done>>20)
				}
			}
		}
		if rerr == io.EOF {
			break
		}
		if rerr != nil {
			return fmt.Errorf("download: %w", rerr)
		}
	}
	j.logf("Downloaded %d MB", done>>20)
	if want := meta.Dist.Integrity; strings.HasPrefix(want, "sha512-") {
		if got := "sha512-" + base64.StdEncoding.EncodeToString(h.Sum(nil)); got != want {
			return errors.New("the download does not match the registry checksum")
		}
		j.logf("Checksum OK")
	}

	if _, err := tgz.Seek(0, io.SeekStart); err != nil {
		return err
	}
	gz, err := gzip.NewReader(tgz)
	if err != nil {
		return err
	}
	defer gz.Close()

	tr := tar.NewReader(gz)
	dest := filepath.Join(m.installDir(), "cline")
	tmp := dest + ".new"
	found := false
	for {
		hdr, err := tr.Next()
		if err == io.EOF {
			break
		}
		if err != nil {
			return err
		}
		if hdr.Name != "package/bin/cline" {
			continue
		}
		f, err := os.OpenFile(tmp, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0755)
		if err != nil {
			return err
		}
		if _, err := io.Copy(f, tr); err != nil {
			f.Close()
			os.Remove(tmp)
			return err
		}
		f.Close()
		found = true
		break
	}
	if !found {
		return errors.New("the package has no cline binary")
	}
	if err := os.Rename(tmp, dest); err != nil {
		os.Remove(tmp)
		return err
	}
	m.verMu.Lock()
	m.version = ""
	m.verMu.Unlock()

	v := m.Version(dest)
	if v == "" {
		return fmt.Errorf("installed %s, but it does not start on this device", dest)
	}
	j.logf("Installed Cline CLI %s at %s", v, dest)
	if m.Running() {
		j.logf("Restarting Cline ACP server…")
		m.Stop()
	}
	return nil
}

func (m *Manager) handleInstall(w http.ResponseWriter, r *http.Request, action string) {
	m.jobMu.Lock()
	job := m.job
	m.jobMu.Unlock()
	if r.Method == http.MethodGet {
		var snap interface{}
		if job != nil {
			snap = job.snapshot()
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "job": snap})
		return
	}
	if action != "install" && action != "update" {
		writeJSON(w, http.StatusNotFound, map[string]interface{}{"success": false, "error": "unknown cli action"})
		return
	}
	if job != nil {
		job.mu.Lock()
		running := job.Running
		job.mu.Unlock()
		if running {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": "an install or update is already running"})
			return
		}
	}
	nj := &installJob{Kind: action, Running: true, Started: time.Now()}
	m.jobMu.Lock()
	m.job = nj
	m.jobMu.Unlock()
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), 20*time.Minute)
		defer cancel()
		code := 0
		if err := m.install(ctx, nj, action == "update"); err != nil {
			nj.logf("Error: %v", err)
			code = 1
		}
		nj.mu.Lock()
		nj.Running = false
		nj.ExitCode = &code
		nj.mu.Unlock()
	}()
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "job": nj.snapshot()})
}
