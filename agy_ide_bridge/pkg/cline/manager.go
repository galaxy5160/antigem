// Package cline runs Cline CLI (https://cline.bot) in ACP mode (`cline --acp`) for the app.
//
// One `cline --acp` process serves every Cline chat (session). It speaks ACP (Agent Client Protocol, JSON-RPC 2.0
// over stdin/stdout) and never opens a port, so nothing but the bridge can talk to it:
//
//   - the app calls ACP methods through POST /api/cline/rpc (session/new, session/load, session/set_mode, ...);
//   - long turns run via POST /api/cline/prompt in the background and emit a bridge_prompt_result frame when done;
//   - every session/update notification and session/request_permission request goes into one sequence-numbered
//     buffer that the app follows over /api/cline/ws and replays with ?since= after a reconnect;
//   - permission requests wait in the bridge until the app answers them (POST /api/cline/requests/{key}/reply).
package cline

import (
	"bufio"
	"context"
	"debug/elf"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"syscall"
	"time"
)

const (
	// startTimeout: how long a cold `cline --acp` (Bun binary on a phone) may take to answer `initialize`.
	startTimeout      = 45 * time.Second
	maxBufferedEvents = 20000
	maxBufferedBytes  = 48 << 20
)

var clientVersion = "1.0.0"

// server->client requests the app answers; any other one is declined immediately so the agent never hangs.
var appHandledRequests = map[string]bool{
	"session/request_permission": true,
}

var bridgeOwnedMethods = map[string]bool{
	"initialize": true,
}

// oauthProviders are handled by Cline's own tryRestoreAuth / ACP authenticate flow without CLINE_API_KEY injection.
var oauthProviders = map[string]bool{
	"cline":        true,
	"cline-pass":   true,
	"openai-codex": true,
}

// RPCError is a JSON-RPC error answered by cline --acp.
type RPCError struct {
	Code    int             `json:"code"`
	Message string          `json:"message"`
	Data    json.RawMessage `json:"data,omitempty"`
}

func (e *RPCError) Error() string { return fmt.Sprintf("cline: %s (code %d)", e.Message, e.Code) }

type rpcResult struct {
	result json.RawMessage
	err    error
}

type wireMessage struct {
	JSONRPC string          `json:"jsonrpc,omitempty"`
	ID      json.RawMessage `json:"id,omitempty"`
	Method  string          `json:"method,omitempty"`
	Params  json.RawMessage `json:"params,omitempty"`
	Result  json.RawMessage `json:"result,omitempty"`
	Error   *RPCError       `json:"error,omitempty"`
}

// PendingRequest is a server->client permission request waiting for an answer from the app.
type PendingRequest struct {
	Key       string          `json:"key"`
	Method    string          `json:"method"`
	Params    json.RawMessage `json:"params"`
	SessionID string          `json:"session_id,omitempty"`
	Seq       int64           `json:"seq"`
	Received  time.Time       `json:"received"`
	rawID     json.RawMessage
	gen       int64
}

type event struct {
	seq   int64
	frame []byte
}

type process struct {
	gen     int64
	cmd     *exec.Cmd
	stdin   io.WriteCloser
	writeMu sync.Mutex
	exited  chan struct{}

	mu      sync.Mutex
	nextID  int64
	calls   map[int64]chan rpcResult
	started time.Time
}

// Manager owns the `cline --acp` process and serves /api/cline/.
type Manager struct {
	HomeDir      string
	WorkspaceDir string
	BinPath      string

	mu       sync.Mutex
	proc     *process
	gen      int64
	starting chan struct{}
	startErr error
	initInfo json.RawMessage
	logs     []string

	evMu       sync.Mutex
	events     []event
	evBytes    int
	nextSeq    int64
	subs       map[*subscriber]struct{}
	pending    map[string]*PendingRequest
	pendingIDs map[string]string
	reqCounter int64

	verMu      sync.Mutex
	verBin     string
	verModTime time.Time
	version    string

	jobMu sync.Mutex
	job   *installJob

	oauthMu           sync.Mutex
	oauth             *OAuthState
	oauthCancel       context.CancelFunc
	lastOAuthProvider string
}

// OAuthState tracks an active or completed `authenticate` OAuth login flow.
type OAuthState struct {
	Method    string `json:"method"`
	Running   bool   `json:"running"`
	URL       string `json:"url,omitempty"`
	UserCode  string `json:"user_code,omitempty"`
	Completed bool   `json:"completed"`
	Error     string `json:"error,omitempty"`
	Log       string `json:"log,omitempty"`
}

func NewManager(homeDir, workspaceDir, binPath string) *Manager {
	binPath = strings.TrimSpace(binPath)
	if binPath == "~" || strings.HasPrefix(binPath, "~/") {
		binPath = filepath.Join(homeDir, strings.TrimPrefix(binPath, "~"))
	}
	return &Manager{
		HomeDir:      homeDir,
		WorkspaceDir: workspaceDir,
		BinPath:      binPath,
		subs:         make(map[*subscriber]struct{}),
		pending:      make(map[string]*PendingRequest),
		pendingIDs:   make(map[string]string),
	}
}

func (m *Manager) configDir() string { return filepath.Join(m.HomeDir, ".cline") }
func (m *Manager) installDir() string { return filepath.Join(m.HomeDir, ".cline", "bin") }

func (m *Manager) termuxPrefix() string {
	if runtime.GOOS != "android" {
		return ""
	}
	if p := os.Getenv("PREFIX"); p != "" {
		return p
	}
	return filepath.Join(filepath.Dir(m.HomeDir), "usr")
}

func glibcInterp(bin string) bool {
	f, err := elf.Open(bin)
	if err != nil {
		return false
	}
	defer f.Close()
	for _, p := range f.Progs {
		if p.Type == elf.PT_INTERP {
			buf := make([]byte, p.Filesz)
			if _, err := p.ReadAt(buf, 0); err == nil {
				return strings.Contains(string(buf), "ld-linux")
			}
		}
	}
	return false
}

// isNodeWrapper reports whether path is the npm JS shim (which rejects android/arm64).
func isNodeWrapper(path string) bool {
	f, err := os.Open(path)
	if err != nil {
		return false
	}
	defer f.Close()
	buf := make([]byte, 64)
	n, _ := f.Read(buf)
	head := string(buf[:n])
	return strings.HasPrefix(head, "#!/usr/bin/env node") || strings.Contains(head, "proot-distro")
}

var errNotInstalled = errors.New("cline not found")

// ResolveBinary finds the real Cline CLI executable, preferring AntiGem's ~/.cline/bin/cline glibc binary.
func (m *Manager) ResolveBinary() (string, error) {
	candidates := []string{}
	if m.BinPath != "" {
		candidates = append(candidates, m.BinPath)
	}
	if env := os.Getenv("CLINE_BIN"); env != "" {
		candidates = append(candidates, env)
	}
	candidates = append(candidates,
		filepath.Join(m.HomeDir, ".cline", "bin", "cline"),
		filepath.Join(m.HomeDir, ".local", "bin", "cline"),
		filepath.Join(m.HomeDir, ".npm-global", "bin", "cline"),
		"/usr/local/bin/cline",
		"/usr/bin/cline",
	)
	if p, err := exec.LookPath("cline"); err == nil {
		candidates = append(candidates, p)
	}
	for _, c := range candidates {
		if c == "" {
			continue
		}
		if !strings.Contains(c, "/") {
			if p, err := exec.LookPath(c); err == nil {
				c = p
			} else {
				continue
			}
		}
		fi, err := os.Stat(c)
		if err != nil || fi.IsDir() || fi.Size() == 0 {
			continue
		}
		// If the user explicitly set BinPath / CLINE_BIN, accept it; otherwise skip broken Termux npm/proot shims.
		if c != m.BinPath && c != os.Getenv("CLINE_BIN") && runtime.GOOS == "android" && isNodeWrapper(c) {
			continue
		}
		return c, nil
	}
	return "", fmt.Errorf("%w (install it from Settings -> Cline, or pass --cline-bin)", errNotInstalled)
}

type providersFile struct {
	Version          int                       `json:"version"`
	LastUsedProvider string                    `json:"lastUsedProvider"`
	Providers        map[string]providerRecord `json:"providers"`
}

type providerRecord struct {
	Settings struct {
		Provider string `json:"provider"`
		APIKey   string `json:"apiKey"`
		Model    string `json:"model"`
		BaseURL  string `json:"baseUrl"`
	} `json:"settings"`
	UpdatedAt   string `json:"updatedAt"`
	TokenSource string `json:"tokenSource"`
}

// ProviderSummary is a safe view of ~/.cline/settings/providers.json returned by GET /api/cline/config.
type ProviderSummary struct {
	ID         string `json:"id"`
	Model      string `json:"model,omitempty"`
	BaseURL    string `json:"base_url,omitempty"`
	HasAPIKey  bool   `json:"has_api_key"`
	IsOAuth    bool   `json:"is_oauth"`
	UpdatedAt  string `json:"updated_at,omitempty"`
}

// ConfigSummary summarizes the local Cline provider setup without exposing raw API keys.
type ConfigSummary struct {
	Configured       bool              `json:"configured"`
	LastUsedProvider string            `json:"last_used_provider,omitempty"`
	Model            string            `json:"model,omitempty"`
	BaseURL          string            `json:"base_url,omitempty"`
	HasAPIKey        bool              `json:"has_api_key"`
	IsOAuth          bool              `json:"is_oauth"`
	Providers        []ProviderSummary `json:"providers"`
}

func (m *Manager) readProvidersFile() (*providersFile, error) {
	path := filepath.Join(m.configDir(), "settings", "providers.json")
	b, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var pf providersFile
	if err := json.Unmarshal(b, &pf); err != nil {
		return nil, err
	}
	return &pf, nil
}

func (m *Manager) readSecretsOAuthProvider() string {
	path := filepath.Join(m.configDir(), "data", "secrets.json")
	b, err := os.ReadFile(path)
	if err != nil {
		return ""
	}
	var raw map[string]interface{}
	if err := json.Unmarshal(b, &raw); err != nil {
		return ""
	}
	nonEmpty := func(v interface{}) bool {
		switch t := v.(type) {
		case string:
			return strings.TrimSpace(t) != "" && strings.TrimSpace(t) != "null"
		case map[string]interface{}:
			return len(t) > 0
		default:
			return v != nil
		}
	}
	for k, v := range raw {
		if !nonEmpty(v) {
			continue
		}
		lk := strings.ToLower(k)
		switch {
		case strings.Contains(lk, "codex"):
			return "openai-codex"
		case strings.Contains(lk, "clinepass") || strings.Contains(lk, "cline-pass"):
			return "cline-pass"
		case strings.Contains(lk, "clineaccount") || lk == "cline:clineaccountid" || lk == "clineapikey":
			return "cline"
		}
	}
	return ""
}

// ConfigSummary reads ~/.cline/settings/providers.json safely (plus OAuth credentials in secrets.json).
func (m *Manager) ConfigSummary() ConfigSummary {
	out := ConfigSummary{Providers: []ProviderSummary{}}
	if pf, err := m.readProvidersFile(); err == nil && pf != nil {
		out.LastUsedProvider = pf.LastUsedProvider
		out.Providers = make([]ProviderSummary, 0, len(pf.Providers))
		for id, rec := range pf.Providers {
			hasKey := strings.TrimSpace(rec.Settings.APIKey) != ""
			isOAuth := oauthProviders[id] || rec.TokenSource == "oauth"
			ps := ProviderSummary{
				ID:        id,
				Model:     rec.Settings.Model,
				BaseURL:   rec.Settings.BaseURL,
				HasAPIKey: hasKey,
				IsOAuth:   isOAuth,
				UpdatedAt: rec.UpdatedAt,
			}
			out.Providers = append(out.Providers, ps)
			if id == pf.LastUsedProvider {
				out.Model = rec.Settings.Model
				out.BaseURL = rec.Settings.BaseURL
				out.HasAPIKey = hasKey
				out.IsOAuth = isOAuth
				out.Configured = hasKey || isOAuth
			}
		}
	}
	if !out.Configured {
		for _, p := range out.Providers {
			if p.HasAPIKey || p.IsOAuth {
				out.Configured = true
				if out.LastUsedProvider == "" {
					out.LastUsedProvider = p.ID
					out.Model = p.Model
					out.BaseURL = p.BaseURL
					out.HasAPIKey = p.HasAPIKey
					out.IsOAuth = p.IsOAuth
				}
				break
			}
		}
	}
	if !out.Configured {
		m.oauthMu.Lock()
		memOAuth := m.lastOAuthProvider
		m.oauthMu.Unlock()
		oauthProv := memOAuth
		if oauthProv == "" {
			oauthProv = m.readSecretsOAuthProvider()
		}
		if oauthProv != "" {
			out.Configured = true
			out.IsOAuth = true
			if out.LastUsedProvider == "" {
				out.LastUsedProvider = oauthProv
			}
		}
	}
	return out
}

// byokEnv returns CLINE_PROVIDER / CLINE_API_KEY / CLINE_MODEL overrides when a BYOK provider is active,
// because `cline --acp` only auto-restores OAuth credentials (`cline`, `cline-pass`, `openai-codex`) on its own.
func (m *Manager) byokEnv() []string {
	pf, err := m.readProvidersFile()
	if err != nil || pf == nil || pf.LastUsedProvider == "" {
		return nil
	}
	if oauthProviders[pf.LastUsedProvider] {
		return nil
	}
	rec, ok := pf.Providers[pf.LastUsedProvider]
	if !ok || strings.TrimSpace(rec.Settings.APIKey) == "" {
		return nil
	}
	env := []string{
		"CLINE_PROVIDER=" + pf.LastUsedProvider,
		"CLINE_API_KEY=" + rec.Settings.APIKey,
	}
	if rec.Settings.Model != "" {
		env = append(env, "CLINE_MODEL="+rec.Settings.Model)
	}
	return env
}

// command builds exec.Cmd for bin, using AntiGem's bundled glibc loader on Android when bin is a glibc ELF.
func (m *Manager) command(ctx context.Context, bin string, args ...string) (*exec.Cmd, error) {
	prefix := m.termuxPrefix()
	var cmd *exec.Cmd
	shim := ""
	if prefix != "" && glibcInterp(bin) {
		lib := filepath.Join(prefix, "glibc", "lib")
		loader := filepath.Join(lib, "ld-linux-aarch64.so.1")
		if runtime.GOARCH == "amd64" {
			loader = filepath.Join(lib, "ld-linux-x86-64.so.2")
			shim = filepath.Join(lib, "libantigem_sigsys.so")
			if _, err := os.Stat(shim); err != nil {
				return nil, fmt.Errorf("cline needs the app's x86_64 glibc shim, which is missing (%s): reopen the app to restore it", shim)
			}
		}
		if _, err := os.Stat(loader); err != nil {
			return nil, fmt.Errorf("cline needs glibc, but the app's glibc runtime is missing (%s): reopen the app to restore it", loader)
		}
		cmd = exec.CommandContext(ctx, loader, append([]string{"--library-path", lib, bin}, args...)...)
	} else {
		cmd = exec.CommandContext(ctx, bin, args...)
	}
	env := make([]string, 0, len(os.Environ())+8)
	if shim != "" {
		env = append(env, "LD_AUDIT="+shim)
	}
	hasTmp := false
	for _, e := range os.Environ() {
		if prefix != "" && strings.HasPrefix(e, "LD_PRELOAD=") || shim != "" && strings.HasPrefix(e, "LD_AUDIT=") {
			continue
		}
		if strings.HasPrefix(e, "TMPDIR=") && len(e) > len("TMPDIR=") {
			hasTmp = true
		}
		env = append(env, e)
	}
	if !hasTmp && prefix != "" {
		env = append(env, "TMPDIR="+filepath.Join(prefix, "tmp"))
	}
	cmd.Env = env
	return cmd, nil
}

// Version runs `cline --version` (cached until binary modtime changes).
func (m *Manager) Version(bin string) string {
	fi, err := os.Stat(bin)
	if err != nil {
		return ""
	}
	m.verMu.Lock()
	defer m.verMu.Unlock()
	if m.verBin == bin && m.verModTime.Equal(fi.ModTime()) && m.version != "" {
		return m.version
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	cmd, err := m.command(ctx, bin, "--version")
	if err != nil {
		return ""
	}
	out, err := cmd.Output()
	if err != nil {
		return ""
	}
	v := strings.TrimSpace(strings.TrimPrefix(strings.TrimSpace(string(out)), "cline"))
	m.verBin, m.verModTime, m.version = bin, fi.ModTime(), strings.TrimSpace(v)
	return m.version
}

func (p *process) alive() bool {
	select {
	case <-p.exited:
		return false
	default:
		return true
	}
}

func (m *Manager) liveProc() *process {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.proc != nil && m.proc.alive() && m.starting == nil {
		return m.proc
	}
	return nil
}

// Running reports whether `cline --acp` is up and initialized.
func (m *Manager) Running() bool { return m.liveProc() != nil }

func (m *Manager) addLog(line string) {
	m.mu.Lock()
	m.logs = append(m.logs, line)
	if len(m.logs) > 200 {
		m.logs = m.logs[len(m.logs)-200:]
	}
	m.mu.Unlock()
	m.observeAuthLine(line)
}

func (m *Manager) recentLogs(n int) []string {
	m.mu.Lock()
	defer m.mu.Unlock()
	if len(m.logs) <= n {
		return append([]string(nil), m.logs...)
	}
	return append([]string(nil), m.logs[len(m.logs)-n:]...)
}

// Ensure starts `cline --acp` if not running and waits until `initialize` completes.
func (m *Manager) Ensure(ctx context.Context) (*process, error) {
	for {
		m.mu.Lock()
		if m.starting != nil {
			wait := m.starting
			m.mu.Unlock()
			select {
			case <-wait:
			case <-ctx.Done():
				return nil, ctx.Err()
			}
			m.mu.Lock()
			err, p := m.startErr, m.proc
			m.mu.Unlock()
			if p != nil && p.alive() {
				return p, nil
			}
			if err != nil {
				return nil, err
			}
			continue
		}
		if m.proc != nil && m.proc.alive() {
			p := m.proc
			m.mu.Unlock()
			return p, nil
		}
		done := make(chan struct{})
		m.starting = done
		m.mu.Unlock()

		p, err := m.start()

		m.mu.Lock()
		m.startErr = err
		m.starting = nil
		m.mu.Unlock()
		close(done)
		if err != nil {
			return nil, err
		}
		m.broadcastState("spawned", "")
		return p, nil
	}
}

func (m *Manager) start() (*process, error) {
	bin, err := m.ResolveBinary()
	if err != nil {
		return nil, err
	}
	cmd, err := m.command(context.Background(), bin, "--acp", "--config", m.configDir())
	if err != nil {
		return nil, err
	}
	if byok := m.byokEnv(); len(byok) > 0 {
		cmd.Env = append(cmd.Env, byok...)
	}
	dir := m.WorkspaceDir
	if fi, err := os.Stat(dir); dir == "" || err != nil || !fi.IsDir() {
		dir = m.HomeDir
	}
	cmd.Dir = dir
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	stdin, err := cmd.StdinPipe()
	if err != nil {
		return nil, err
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		return nil, err
	}
	stderr, err := cmd.StderrPipe()
	if err != nil {
		return nil, err
	}
	if err := cmd.Start(); err != nil {
		return nil, fmt.Errorf("starting cline: %w", err)
	}

	m.mu.Lock()
	m.gen++
	p := &process{gen: m.gen, cmd: cmd, stdin: stdin, exited: make(chan struct{}), calls: make(map[int64]chan rpcResult), started: time.Now()}
	m.proc = p
	m.mu.Unlock()

	go func() {
		sc := bufio.NewScanner(stderr)
		sc.Buffer(make([]byte, 64<<10), 1<<20)
		for sc.Scan() {
			m.addLog(sc.Text())
		}
	}()
	readerDone := make(chan struct{})
	go func() {
		defer close(readerDone)
		m.readLoop(p, stdout)
	}()
	go func() {
		<-readerDone
		_ = cmd.Wait()
		close(p.exited)
		m.onExit(p)
	}()

	ctx, cancel := context.WithTimeout(context.Background(), startTimeout)
	defer cancel()
	info, err := m.call(ctx, p, "initialize", map[string]interface{}{
		"protocolVersion":    1,
		"clientCapabilities": map[string]interface{}{},
		"clientInfo":         map[string]interface{}{"name": "antigem", "version": clientVersion},
	})
	if err != nil {
		m.stopProcess(p)
		if logs := m.recentLogs(6); len(logs) > 0 {
			return nil, fmt.Errorf("cline --acp did not start: %v (%s)", err, strings.Join(logs, " | "))
		}
		return nil, fmt.Errorf("cline --acp did not start: %w", err)
	}
	m.mu.Lock()
	m.initInfo = info
	m.mu.Unlock()
	return p, nil
}

func (m *Manager) onExit(p *process) {
	p.mu.Lock()
	calls := p.calls
	p.calls = map[int64]chan rpcResult{}
	p.mu.Unlock()
	for _, ch := range calls {
		ch <- rpcResult{err: errors.New("cline --acp exited")}
	}
	m.evMu.Lock()
	for k, r := range m.pending {
		if r.gen == p.gen {
			delete(m.pending, k)
		}
	}
	for k := range m.pendingIDs {
		if strings.HasPrefix(k, fmt.Sprintf("%d:", p.gen)) {
			delete(m.pendingIDs, k)
		}
	}
	m.evMu.Unlock()

	errText := ""
	if code := p.cmd.ProcessState; code != nil && !code.Success() {
		errText = code.String()
		if logs := m.recentLogs(4); len(logs) > 0 {
			errText += ": " + strings.Join(logs, " | ")
		}
	}
	m.broadcastState("exited", errText)
}

func (m *Manager) stopProcess(p *process) {
	if p == nil || p.cmd.Process == nil {
		return
	}
	_ = p.stdin.Close()
	select {
	case <-p.exited:
		return
	case <-time.After(1500 * time.Millisecond):
	}
	pgid := p.cmd.Process.Pid
	_ = syscall.Kill(-pgid, syscall.SIGTERM)
	select {
	case <-p.exited:
	case <-time.After(3 * time.Second):
		_ = syscall.Kill(-pgid, syscall.SIGKILL)
		<-p.exited
	}
}

func (m *Manager) Stop() {
	m.mu.Lock()
	p := m.proc
	m.mu.Unlock()
	m.stopProcess(p)
}

func (m *Manager) StopAll() { m.Stop() }

// --- JSON-RPC ----------------------------------------------------------------------------------

func (m *Manager) write(p *process, v interface{}) error {
	b, err := json.Marshal(v)
	if err != nil {
		return err
	}
	p.writeMu.Lock()
	defer p.writeMu.Unlock()
	if !p.alive() {
		return errors.New("cline --acp is not running")
	}
	_, err = p.stdin.Write(append(b, '\n'))
	return err
}

func (m *Manager) call(ctx context.Context, p *process, method string, params interface{}) (json.RawMessage, error) {
	ch := make(chan rpcResult, 1)
	p.mu.Lock()
	p.nextID++
	id := p.nextID
	p.calls[id] = ch
	p.mu.Unlock()
	defer func() {
		p.mu.Lock()
		delete(p.calls, id)
		p.mu.Unlock()
	}()
	msg := map[string]interface{}{"jsonrpc": "2.0", "id": id, "method": method}
	if params != nil {
		msg["params"] = params
	}
	if err := m.write(p, msg); err != nil {
		return nil, err
	}
	select {
	case r := <-ch:
		return r.result, r.err
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}

// Call executes one ACP JSON-RPC request on the live `cline --acp` process.
func (m *Manager) Call(ctx context.Context, method string, params json.RawMessage) (json.RawMessage, error) {
	p, err := m.Ensure(ctx)
	if err != nil {
		return nil, err
	}
	var prm interface{}
	if len(params) > 0 && string(params) != "null" {
		prm = params
	}
	return m.call(ctx, p, method, prm)
}

// Notify sends a JSON-RPC notification (no id, e.g. session/cancel).
func (m *Manager) Notify(ctx context.Context, method string, params json.RawMessage) error {
	p, err := m.Ensure(ctx)
	if err != nil {
		return err
	}
	msg := map[string]interface{}{"jsonrpc": "2.0", "method": method}
	if len(params) > 0 && string(params) != "null" {
		msg["params"] = params
	}
	return m.write(p, msg)
}

// StartPrompt fires `session/prompt` in a background goroutine so long turns never block HTTP,
// and emits a `bridge_prompt_result` event on /api/cline/ws when the turn completes or errors.
func (m *Manager) StartPrompt(sessionID string, params json.RawMessage) error {
	ctx, cancel := context.WithTimeout(context.Background(), startTimeout)
	p, err := m.Ensure(ctx)
	cancel()
	if err != nil {
		return err
	}
	go func() {
		turnCtx, turnCancel := context.WithTimeout(context.Background(), 60*time.Minute)
		defer turnCancel()
		var prm interface{}
		if len(params) > 0 && string(params) != "null" {
			prm = params
		}
		res, err := m.call(turnCtx, p, "session/prompt", prm)
		payload := map[string]interface{}{
			"type":       "bridge_prompt_result",
			"session_id": sessionID,
		}
		if err != nil {
			payload["error"] = err.Error()
		} else {
			payload["result"] = res
		}
		b, _ := json.Marshal(payload)
		m.evMu.Lock()
		m.appendFrameLocked(b)
		m.evMu.Unlock()
	}()
	return nil
}

func (m *Manager) readLoop(p *process, r io.Reader) {
	rd := bufio.NewReaderSize(r, 1<<20)
	for {
		line, err := rd.ReadBytes('\n')
		if len(line) > 0 {
			m.handleLine(p, line)
		}
		if err != nil {
			return
		}
	}
}

func (m *Manager) handleLine(p *process, line []byte) {
	line = []byte(strings.TrimSpace(string(line)))
	if len(line) == 0 {
		return
	}
	var msg wireMessage
	if err := json.Unmarshal(line, &msg); err != nil {
		m.addLog("non-JSON output: " + truncate(string(line), 300))
		return
	}
	hasID := len(msg.ID) > 0 && string(msg.ID) != "null"
	switch {
	case msg.Method != "" && hasID:
		m.onServerRequest(p, msg, line)
	case msg.Method != "":
		m.onNotification(line)
	case hasID:
		var id int64
		if json.Unmarshal(msg.ID, &id) != nil {
			return
		}
		p.mu.Lock()
		ch := p.calls[id]
		p.mu.Unlock()
		if ch == nil {
			return
		}
		if msg.Error != nil {
			ch <- rpcResult{err: msg.Error}
		} else {
			ch <- rpcResult{result: msg.Result}
		}
	}
}

func sessionIDOf(params json.RawMessage) string {
	var head struct {
		SessionID string `json:"sessionId"`
	}
	if json.Unmarshal(params, &head) != nil {
		return ""
	}
	return head.SessionID
}

func (m *Manager) onServerRequest(p *process, msg wireMessage, line []byte) {
	if !appHandledRequests[msg.Method] {
		_ = m.write(p, map[string]interface{}{
			"jsonrpc": "2.0",
			"id":      msg.ID,
			"error":   map[string]interface{}{"code": -32601, "message": "not supported by AntiGem: " + msg.Method},
		})
		return
	}
	sid := sessionIDOf(msg.Params)
	m.evMu.Lock()
	m.reqCounter++
	key := fmt.Sprintf("r%d", m.reqCounter)
	req := &PendingRequest{Key: key, Method: msg.Method, Params: msg.Params, SessionID: sid, Received: time.Now(), rawID: msg.ID, gen: p.gen}
	m.pending[key] = req
	m.pendingIDs[fmt.Sprintf("%d:%s", p.gen, string(msg.ID))] = key
	req.Seq = m.appendLocked(line, key)
	m.evMu.Unlock()
}

func (m *Manager) onNotification(line []byte) {
	m.evMu.Lock()
	defer m.evMu.Unlock()
	m.appendLocked(line, "")
}

// ReplyRequest answers a pending permission request from Cline.
func (m *Manager) ReplyRequest(key string, result json.RawMessage, rpcErr *RPCError) error {
	m.evMu.Lock()
	req, ok := m.pending[key]
	if ok {
		delete(m.pending, key)
		delete(m.pendingIDs, fmt.Sprintf("%d:%s", req.gen, string(req.rawID)))
	}
	m.evMu.Unlock()
	if !ok {
		return errors.New("this request was already answered or has expired")
	}
	m.mu.Lock()
	p := m.proc
	m.mu.Unlock()
	if p == nil || p.gen != req.gen || !p.alive() {
		return errors.New("cline --acp restarted; the request is gone")
	}
	msg := map[string]interface{}{"jsonrpc": "2.0", "id": req.rawID}
	if rpcErr != nil {
		msg["error"] = rpcErr
	} else {
		if len(result) == 0 {
			result = json.RawMessage("{}")
		}
		msg["result"] = result
	}
	return m.write(p, msg)
}

func (m *Manager) PendingRequests() []*PendingRequest {
	m.evMu.Lock()
	defer m.evMu.Unlock()
	return m.pendingLocked()
}

func (m *Manager) pendingLocked() []*PendingRequest {
	out := make([]*PendingRequest, 0, len(m.pending))
	for _, r := range m.pending {
		out = append(out, r)
	}
	for i := 1; i < len(out); i++ {
		for j := i; j > 0 && out[j].Seq < out[j-1].Seq; j-- {
			out[j], out[j-1] = out[j-1], out[j]
		}
	}
	return out
}

// --- CLI helpers (history, auth) ---------------------------------------------------------------

func (m *Manager) runCLI(ctx context.Context, args ...string) ([]byte, error) {
	bin, err := m.ResolveBinary()
	if err != nil {
		return nil, err
	}
	full := append(append([]string{}, args...), "--config", m.configDir())
	cmd, err := m.command(ctx, bin, full...)
	if err != nil {
		return nil, err
	}
	out, err := cmd.CombinedOutput()
	if err != nil {
		msg := strings.TrimSpace(string(out))
		if msg != "" {
			return out, fmt.Errorf("%w: %s", err, truncate(msg, 300))
		}
		return out, err
	}
	return out, nil
}

// ListSessions runs `cline history --json --limit 50` and returns its raw JSON array.
func (m *Manager) ListSessions(ctx context.Context) (json.RawMessage, error) {
	out, err := m.runCLI(ctx, "history", "--json", "--limit", "50")
	if err != nil {
		return nil, err
	}
	trimmed := strings.TrimSpace(string(out))
	// Find JSON array in case logs precede it.
	if idx := strings.IndexByte(trimmed, '['); idx >= 0 {
		trimmed = trimmed[idx:]
	}
	if !json.Valid([]byte(trimmed)) {
		return json.RawMessage("[]"), nil
	}
	return json.RawMessage(trimmed), nil
}

// DeleteSession deletes a saved session via `cline history delete --session-id <id>`.
func (m *Manager) DeleteSession(ctx context.Context, sessionID string) error {
	if strings.TrimSpace(sessionID) == "" {
		return errors.New("session_id is required")
	}
	_, err := m.runCLI(ctx, "history", "delete", "--session-id", sessionID)
	return err
}

// RenameSession renames a saved session via `cline history update --session-id <id> --title <title>`.
func (m *Manager) RenameSession(ctx context.Context, sessionID, title string) error {
	if strings.TrimSpace(sessionID) == "" {
		return errors.New("session_id is required")
	}
	_, err := m.runCLI(ctx, "history", "update", "--session-id", sessionID, "--title", title)
	return err
}

// ConfigureAuth saves provider/API key/model/baseUrl via `cline auth` and restarts `cline --acp` so it picks them up.
func (m *Manager) ConfigureAuth(ctx context.Context, provider, apiKey, modelID, baseURL string) error {
	provider = strings.TrimSpace(provider)
	if provider == "" {
		return errors.New("provider is required")
	}
	args := []string{"auth", "--provider", provider}
	if strings.TrimSpace(apiKey) != "" {
		args = append(args, "--apikey", strings.TrimSpace(apiKey))
	}
	if strings.TrimSpace(modelID) != "" {
		args = append(args, "--modelid", strings.TrimSpace(modelID))
	}
	if strings.TrimSpace(baseURL) != "" {
		args = append(args, "--baseurl", strings.TrimSpace(baseURL))
	}
	if _, err := m.runCLI(ctx, args...); err != nil {
		return err
	}
	m.oauthMu.Lock()
	m.lastOAuthProvider = ""
	m.oauthMu.Unlock()
	if m.Running() {
		m.Stop()
	}
	return nil
}

func extractOAuthURL(line string) string {
	for _, tok := range strings.Fields(line) {
		if strings.HasPrefix(tok, "https://") || strings.HasPrefix(tok, "http://") {
			return strings.TrimRight(tok, ".,;:)\"'")
		}
	}
	return ""
}

func extractUserCode(line, foundURL string) string {
	const marker = "Enter this code in your browser:"
	if idx := strings.Index(line, marker); idx >= 0 {
		rest := strings.TrimSpace(line[idx+len(marker):])
		if fields := strings.Fields(rest); len(fields) > 0 {
			return strings.TrimRight(fields[0], ".,;:)\"'")
		}
	}
	if foundURL != "" {
		if idx := strings.Index(foundURL, "user_code="); idx >= 0 {
			rest := foundURL[idx+len("user_code="):]
			if amp := strings.IndexByte(rest, '&'); amp >= 0 {
				rest = rest[:amp]
			}
			return strings.TrimSpace(rest)
		}
	}
	return ""
}

func (m *Manager) observeAuthLine(line string) {
	m.oauthMu.Lock()
	cur := m.oauth
	if cur == nil || !cur.Running {
		m.oauthMu.Unlock()
		return
	}
	changed := false
	if u := extractOAuthURL(line); u != "" && cur.URL != u {
		cur.URL = u
		changed = true
	}
	if code := extractUserCode(line, cur.URL); code != "" && cur.UserCode != code {
		cur.UserCode = code
		changed = true
	}
	if strings.Contains(line, "[acp/auth]") || strings.Contains(line, "auth") || strings.Contains(line, "http") {
		if len(cur.Log) < 4096 {
			if cur.Log != "" {
				cur.Log += "\n"
			}
			cur.Log += strings.TrimSpace(line)
			changed = true
		}
	}
	snap := *cur
	m.oauthMu.Unlock()
	if changed {
		m.broadcastOAuth(snap)
	}
}

// OAuthStatus returns the latest OAuth login attempt snapshot, if any.
func (m *Manager) OAuthStatus() *OAuthState {
	m.oauthMu.Lock()
	defer m.oauthMu.Unlock()
	if m.oauth == nil {
		return nil
	}
	cp := *m.oauth
	return &cp
}

// StartOAuth begins an ACP `authenticate` OAuth flow (`cline`, `cline-pass`, or `openai-codex`).
func (m *Manager) StartOAuth(ctx context.Context, method string) (*OAuthState, error) {
	method = strings.TrimSpace(method)
	if method == "" {
		method = "cline"
	}
	if !oauthProviders[method] {
		return nil, fmt.Errorf("unsupported OAuth method: %s", method)
	}
	m.CancelOAuth()

	p, err := m.Ensure(ctx)
	if err != nil {
		return nil, err
	}

	loginCtx, cancel := context.WithTimeout(context.Background(), 5*time.Minute)
	m.oauthMu.Lock()
	m.oauthCancel = cancel
	m.oauth = &OAuthState{Method: method, Running: true}
	initSnap := *m.oauth
	m.oauthMu.Unlock()
	m.broadcastOAuth(initSnap)

	go func() {
		defer cancel()
		_, callErr := m.call(loginCtx, p, "authenticate", map[string]interface{}{"methodId": method})
		m.oauthMu.Lock()
		cur := m.oauth
		if cur == nil || !cur.Running {
			m.oauthMu.Unlock()
			return
		}
		cur.Running = false
		if callErr != nil {
			if errors.Is(callErr, context.Canceled) {
				cur.Error = "Login cancelled"
			} else {
				cur.Error = callErr.Error()
			}
		} else {
			cur.Completed = true
			cur.Error = ""
			m.lastOAuthProvider = method
		}
		snap := *cur
		m.oauthMu.Unlock()
		m.broadcastOAuth(snap)
	}()

	// Wait briefly for `cline --acp` to print the device code / browser URL so the first HTTP response is ready.
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		snap := m.OAuthStatus()
		if snap == nil || !snap.Running || snap.URL != "" {
			return snap, nil
		}
		select {
		case <-ctx.Done():
			return m.OAuthStatus(), nil
		case <-time.After(100 * time.Millisecond):
		}
	}
	return m.OAuthStatus(), nil
}

// CancelOAuth aborts any active OAuth flow and stops the ACP process so local callback listeners close.
func (m *Manager) CancelOAuth() {
	m.oauthMu.Lock()
	cancel := m.oauthCancel
	m.oauthCancel = nil
	var snap *OAuthState
	if m.oauth != nil && m.oauth.Running {
		m.oauth.Running = false
		m.oauth.Error = "Login cancelled"
		cp := *m.oauth
		snap = &cp
	}
	m.oauthMu.Unlock()
	if cancel != nil {
		cancel()
	}
	if snap != nil {
		m.broadcastOAuth(*snap)
		m.Stop()
	}
}

// LogoutOAuth clears stored Cline OAuth state and restarts `cline --acp`.
func (m *Manager) LogoutOAuth() {
	m.CancelOAuth()
	m.oauthMu.Lock()
	m.lastOAuthProvider = ""
	m.oauth = nil
	m.oauthMu.Unlock()

	secretsPath := filepath.Join(m.configDir(), "data", "secrets.json")
	if b, err := os.ReadFile(secretsPath); err == nil {
		var raw map[string]interface{}
		if json.Unmarshal(b, &raw) == nil {
			changed := false
			for k := range raw {
				lk := strings.ToLower(k)
				if strings.Contains(lk, "clineaccount") || lk == "cline:clineaccountid" || lk == "clineapikey" || strings.Contains(lk, "clinepass") || strings.Contains(lk, "codex") {
					delete(raw, k)
					changed = true
				}
			}
			if changed {
				if out, merr := json.MarshalIndent(raw, "", "  "); merr == nil {
					_ = os.WriteFile(secretsPath, out, 0600)
				}
			}
		}
	}
	if pf, err := m.readProvidersFile(); err == nil && pf != nil {
		changed := false
		for id := range oauthProviders {
			if _, ok := pf.Providers[id]; ok {
				delete(pf.Providers, id)
				changed = true
			}
		}
		if oauthProviders[pf.LastUsedProvider] {
			pf.LastUsedProvider = ""
			changed = true
		}
		if changed {
			if out, merr := json.MarshalIndent(pf, "", "  "); merr == nil {
				_ = os.WriteFile(filepath.Join(m.configDir(), "settings", "providers.json"), out, 0600)
			}
		}
	}
	m.Stop()
}

func truncate(s string, n int) string {
	if len(s) <= n {
		return s
	}
	return s[:n] + "…"
}
