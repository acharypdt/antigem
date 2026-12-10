// Package kiro runs AWS Kiro CLI (https://kiro.dev/cli) for the app.
//
// One `kiro-cli acp` process serves every Kiro chat. Kiro CLI implements the Agent Client Protocol (ACP,
// https://agentclientprotocol.com): JSON-RPC 2.0 over stdin/stdout, like `codex app-server`. The bridge is its only
// client and stays connected for as long as the process lives:
//
//   - the app calls ACP methods through POST /api/kiro/rpc (the bridge forwards them and returns the result);
//   - every notification and server→client request (tool approvals) goes into one sequence-numbered buffer that the
//     app follows over the /api/kiro/ws WebSocket and replays with ?since= after a reconnect;
//   - approvals wait in the bridge until a client answers them (POST /api/kiro/requests/{key}/reply), so a phone that
//     was in the background still sees them.
//
// Kiro's binary is a Linux glibc/musl build, so on a phone it usually runs inside the proot-distro Ubuntu container
// (Container) rather than in AntiGem's own environment; the bridge then starts it with `proot-distro login`. A saved
// Kiro login is used when there is one; the app can also send an API key (KIRO_API_KEY), which the bridge passes to
// every run through a private wrapper script (never on the command line).
package kiro

import (
	"bufio"
	"context"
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
	// defaultContainer is where Kiro runs on a phone when the app chose nothing: its Linux build needs a glibc newer
	// than Android has, so it runs in the proot-distro Ubuntu container the Android tools and REA also use.
	defaultContainer = "ubuntu"

	// startTimeout: how long a cold `kiro-cli acp` may take to answer `initialize` on a phone (Node/Bun start-up plus
	// the login check).
	startTimeout = 60 * time.Second
	// buffer limits for the event replay (whichever is hit first drops the oldest events)
	maxBufferedEvents = 20000
	maxBufferedBytes  = 48 << 20
)

// clientVersion is reported to Kiro in `initialize`.
var clientVersion = "1.0.0"

// bridgeOwnedMethods are the ACP methods the bridge itself sends (the app may not).
var bridgeOwnedMethods = map[string]bool{
	"initialize": true,
}

// notificationMethods are ACP notifications the app sends through /rpc (no id, no answer).
var notificationMethods = map[string]bool{
	"session/cancel": true,
}

// appHandledRequests are the server→client requests the app answers; any other one is declined by the bridge right
// away, so nothing hangs. (The bridge advertises no fs/terminal capability: Kiro reads and writes files itself.)
var appHandledRequests = map[string]bool{
	"session/request_permission": true,
}

// RPCError is a JSON-RPC error answered by Kiro.
type RPCError struct {
	Code    int             `json:"code"`
	Message string          `json:"message"`
	Data    json.RawMessage `json:"data,omitempty"`
}

func (e *RPCError) Error() string { return fmt.Sprintf("kiro: %s (code %d)", e.Message, e.Code) }

type rpcResult struct {
	result json.RawMessage
	err    error
}

// wireMessage is any JSON-RPC message on Kiro's stdout.
type wireMessage struct {
	ID     json.RawMessage `json:"id,omitempty"`
	Method string          `json:"method,omitempty"`
	Params json.RawMessage `json:"params,omitempty"`
	Result json.RawMessage `json:"result,omitempty"`
	Error  *RPCError       `json:"error,omitempty"`
}

// PendingRequest is a server→client request (a tool approval) waiting for an answer.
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

// process is one running `kiro-cli acp`.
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

// Manager owns the Kiro ACP process and serves /api/kiro/.
type Manager struct {
	HomeDir      string
	WorkspaceDir string
	// BinPath is the --kiro-bin flag ("" = `kiro-cli` on PATH, or the container's own copy).
	BinPath string
	// Container is a proot-distro container to run Kiro in ("" = the bridge's own environment). On a phone Kiro's
	// Linux binary normally needs the Ubuntu container.
	Container string

	mu       sync.Mutex
	proc     *process
	gen      int64
	starting chan struct{} // closed when the current start attempt is over
	startErr error
	initInfo json.RawMessage
	logs     []string

	// event buffer + subscribers (evMu)
	evMu       sync.Mutex
	events     []event
	evBytes    int
	nextSeq    int64
	subs       map[*subscriber]struct{}
	pending    map[string]*PendingRequest // key → request
	pendingIDs map[string]string          // gen:rawID → key
	reqCounter int64

	verMu      sync.Mutex
	verAt      time.Time
	version    string
	installed  bool
	verChecked bool

	// The scratch `session/new` answer that carries Kiro's model list, kept for the life of the process (a restart
	// means new credentials or settings, so it is taken again).
	modelsMu  sync.Mutex
	modelsGen int64
	modelsRaw json.RawMessage
	// engine is "" for the CLI's default harness, or the --agent-engine value a failed default fell back to.
	engine string

	// Kiro leaves the `model` option out of the `session/new` answer and pushes it in a `config_option_update`
	// notification a moment later. The models endpoint waits for that one (cfgMu).
	cfgMu    sync.Mutex
	cfgBySID map[string]json.RawMessage
	cfgWait  map[string]chan struct{}

	// CA certificates for Kiro's runtime: checked once per bridge life (certsMu).
	certsMu sync.Mutex
	certsOK bool

	jobMu sync.Mutex
	job   *installJob
}

// NewManager builds the manager. [binPath] may be a path or a bare command name.
func NewManager(homeDir, workspaceDir, binPath string) *Manager {
	binPath = strings.TrimSpace(binPath)
	// the app passes paths like "~/.local/bin/kiro-cli" quoted, so the shell does not expand the tilde
	if binPath == "~" || strings.HasPrefix(binPath, "~/") {
		binPath = filepath.Join(homeDir, strings.TrimPrefix(binPath, "~"))
	}
	c := readConfig(homeDir)
	if binPath == "" {
		binPath = c.Bin
	}
	m := &Manager{
		HomeDir:      homeDir,
		WorkspaceDir: workspaceDir,
		BinPath:      binPath,
		Container:    c.Container,
		subs:         make(map[*subscriber]struct{}),
		pending:      make(map[string]*PendingRequest),
		pendingIDs:   make(map[string]string),
		cfgBySID:     make(map[string]json.RawMessage),
		cfgWait:      make(map[string]chan struct{}),
	}
	// In a phone's own environment Kiro's Linux build cannot start, so that is the default there; in the Ubuntu
	// chroot (or on a server) /etc/os-release exists and Kiro runs directly.
	if m.Container == "" && m.termuxNative() {
		m.Container = defaultContainer
	}
	return m
}

// --- environment -------------------------------------------------------------------------------

// termuxPrefix is Termux's $PREFIX (…/files/usr), or "" when not on Android.
func (m *Manager) termuxPrefix() string {
	if runtime.GOOS != "android" {
		return ""
	}
	if p := os.Getenv("PREFIX"); p != "" {
		return p
	}
	return filepath.Join(filepath.Dir(m.HomeDir), "usr")
}

// termuxNative reports a native Termux environment (not proot Ubuntu or the Ubuntu chroot, which have their own
// /etc/os-release).
func (m *Manager) termuxNative() bool {
	if m.termuxPrefix() == "" {
		return false
	}
	if _, err := os.Stat("/etc/os-release"); err == nil {
		return false
	}
	return true
}

func (m *Manager) workDir() string {
	if fi, err := os.Stat(m.WorkspaceDir); m.WorkspaceDir != "" && err == nil && fi.IsDir() {
		return m.WorkspaceDir
	}
	return m.HomeDir
}

// shellQuote quotes one argument for /bin/sh.
func shellQuote(s string) string {
	return "'" + strings.ReplaceAll(s, "'", "'\\''") + "'"
}

// prootDistro is the proot-distro command: PATH first, then Termux's own bin.
func (m *Manager) prootDistro() (string, error) {
	if p, err := exec.LookPath("proot-distro"); err == nil {
		return p, nil
	}
	if prefix := m.termuxPrefix(); prefix != "" {
		p := filepath.Join(prefix, "bin", "proot-distro")
		if fi, err := os.Stat(p); err == nil && !fi.IsDir() {
			return p, nil
		}
	}
	return "", errors.New("proot-distro is not installed: run `pkg install proot-distro && proot-distro install ubuntu` in the terminal")
}

func (m *Manager) envWithTmp() []string {
	env := os.Environ()
	hasTmp := false
	for _, e := range env {
		if strings.HasPrefix(e, "TMPDIR=") && len(e) > len("TMPDIR=") {
			hasTmp = true
		}
	}
	// Android has no /tmp
	if prefix := m.termuxPrefix(); !hasTmp && prefix != "" {
		env = append(env, "TMPDIR="+filepath.Join(prefix, "tmp"))
	}
	return env
}

// runnerPath is the private wrapper script that starts Kiro with the saved API key.
func (m *Manager) runnerPath() string { return filepath.Join(m.HomeDir, ".antigem", "kiro-run.sh") }

// writeRunner (re)writes the wrapper: PATH (so the container finds ~/.local/bin), the API key from the config file, the
// chat's working directory, then the binary.
func (m *Manager) writeRunner() error {
	bin := strings.TrimSpace(m.BinPath)
	if bin == "" {
		bin = "kiro-cli"
	}
	var b strings.Builder
	b.WriteString("#!/bin/sh\n")
	b.WriteString("# Written by the AntiGem bridge on every Kiro start; changes are overwritten.\n")
	b.WriteString("export PATH=\"$HOME/.local/bin:/root/.local/bin:/usr/local/bin:/usr/bin:/bin:/usr/local/sbin:/usr/sbin:/sbin:$PATH\"\n")
	// Kiro's runtime reads /etc/ssl/certs; the bridge keeps a bundle in the (bind-mounted) home for environments
	// where that directory is empty or missing.
	if bundle, err := m.writeCABundle(); err == nil {
		b.WriteString("if [ -s " + shellQuote(bundle) + " ]; then export SSL_CERT_FILE=" + shellQuote(bundle) + "; fi\n")
	}
	if api := readConfig(m.HomeDir).APIKey; api != "" {
		b.WriteString("export KIRO_API_KEY=" + shellQuote(api) + "\n")
	}
	b.WriteString("cd " + shellQuote(m.workDir()) + " || exit 1\n")
	b.WriteString("exec " + shellQuote(bin) + " \"$@\"\n")
	path := m.runnerPath()
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return err
	}
	return os.WriteFile(path, []byte(b.String()), 0o700)
}

// execCommand builds a command that runs the Kiro wrapper, inside the container when one is set.
func (m *Manager) execCommand(ctx context.Context, args ...string) (*exec.Cmd, error) {
	if err := m.writeRunner(); err != nil {
		return nil, err
	}
	var cmd *exec.Cmd
	if m.Container != "" {
		pd, err := m.prootDistro()
		if err != nil {
			return nil, err
		}
		cmdArgs := []string{"login", m.Container, "--bind", m.HomeDir + ":" + m.HomeDir, "--",
			"/bin/sh", m.runnerPath()}
		cmd = exec.CommandContext(ctx, pd, append(cmdArgs, args...)...)
	} else {
		cmd = exec.CommandContext(ctx, "/bin/sh", append([]string{m.runnerPath()}, args...)...)
	}
	cmd.Dir = m.workDir()
	cmd.Env = m.envWithTmp()
	return cmd, nil
}

// shellCommand runs a shell line where Kiro lives (for install and diagnostics), container aware.
func (m *Manager) shellCommand(ctx context.Context, script string) (*exec.Cmd, error) {
	if m.Container == "" {
		return m.hostShellCommand(ctx, script), nil
	}
	pd, err := m.prootDistro()
	if err != nil {
		return nil, err
	}
	cmd := exec.CommandContext(ctx, pd, "login", m.Container, "--bind", m.HomeDir+":"+m.HomeDir, "--",
		"/bin/sh", "-lc", script)
	cmd.Dir = m.workDir()
	cmd.Env = m.envWithTmp()
	return cmd, nil
}

// hostShellCommand runs a shell line in the bridge's own environment: installing proot-distro and the container
// itself happens there, never inside the container.
func (m *Manager) hostShellCommand(ctx context.Context, script string) *exec.Cmd {
	cmd := exec.CommandContext(ctx, "/bin/sh", "-lc", script)
	cmd.Dir = m.workDir()
	cmd.Env = m.envWithTmp()
	return cmd
}

// Installed reports whether the Kiro CLI can be started here, and its version (cached for a minute).
func (m *Manager) Installed() (bool, string) {
	m.verMu.Lock()
	cached, at := m.verChecked, m.verAt
	m.verMu.Unlock()
	if cached && time.Since(at) < time.Minute {
		m.verMu.Lock()
		defer m.verMu.Unlock()
		return m.installed, m.version
	}
	ctx, cancel := context.WithTimeout(context.Background(), 25*time.Second)
	defer cancel()
	installed, version := false, ""
	if cmd, err := m.execCommand(ctx, "--version"); err == nil {
		if out, err := cmd.Output(); err == nil {
			installed = true
			version = strings.TrimSpace(strings.SplitN(strings.TrimSpace(string(out)), "\n", 2)[0])
		}
	}
	m.verMu.Lock()
	m.installed, m.version, m.verAt, m.verChecked = installed, version, time.Now(), true
	m.verMu.Unlock()
	return installed, version
}

func (m *Manager) Binary() string {
	if m.Container != "" {
		// nothing custom: the container's own copy, found on its PATH
		if b := strings.TrimSpace(m.BinPath); b != "" {
			return b
		}
		return "kiro-cli"
	}
	if m.BinPath != "" {
		return m.BinPath
	}
	if p, err := exec.LookPath("kiro-cli"); err == nil {
		return p
	}
	return filepath.Join(m.HomeDir, ".local", "bin", "kiro-cli")
}

// --- process lifecycle -------------------------------------------------------------------------

func (m *Manager) addLog(line string) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.logs = append(m.logs, line)
	if len(m.logs) > 200 {
		m.logs = m.logs[len(m.logs)-200:]
	}
}

func (m *Manager) recentLogs(n int) []string {
	m.mu.Lock()
	defer m.mu.Unlock()
	if len(m.logs) <= n {
		return append([]string(nil), m.logs...)
	}
	return append([]string(nil), m.logs[len(m.logs)-n:]...)
}

func (p *process) alive() bool {
	select {
	case <-p.exited:
		return false
	default:
		return true
	}
}

// Ensure starts `kiro-cli acp` when it is not running and waits until it is initialized.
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
	// Kiro (Bun) needs /etc/ssl/certs before it can talk to its service; a fresh container has none.
	m.repairCerts()
	ctx, cancel := context.WithTimeout(context.Background(), startTimeout)
	defer cancel()
	cmd, err := m.execCommand(ctx, m.acpArgs()...)
	if err != nil {
		return nil, err
	}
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
		return nil, fmt.Errorf("starting kiro-cli: %w", err)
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
		// Wait closes the pipes, so it may only run once everything on stdout has been read
		<-readerDone
		_ = cmd.Wait()
		close(p.exited)
		m.onExit(p)
	}()

	info, err := m.call(ctx, p, "initialize", map[string]interface{}{
		"protocolVersion": 1,
		"clientCapabilities": map[string]interface{}{
			"fs":       map[string]interface{}{"readTextFile": false, "writeTextFile": false},
			"terminal": false,
		},
		"clientInfo": map[string]interface{}{"name": "antigem", "title": "AntiGem", "version": clientVersion},
	})
	if err != nil {
		m.stopProcess(p)
		if logs := m.recentLogs(6); len(logs) > 0 {
			return nil, fmt.Errorf("kiro-cli acp did not start: %v (%s)", err, strings.Join(logs, " | "))
		}
		return nil, fmt.Errorf("kiro-cli acp did not start: %w", err)
	}
	m.mu.Lock()
	m.initInfo = info
	m.mu.Unlock()
	return p, nil
}

// onExit fails the calls in flight and drops what belonged to the dead process (its pending requests can no longer be
// answered).
func (m *Manager) onExit(p *process) {
	p.mu.Lock()
	calls := p.calls
	p.calls = map[int64]chan rpcResult{}
	p.mu.Unlock()
	for _, ch := range calls {
		ch <- rpcResult{err: errors.New("kiro-cli exited")}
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

	// the sessions of the dead process are gone with it, and so are the options it pushed for them
	m.cfgMu.Lock()
	m.cfgBySID = make(map[string]json.RawMessage)
	for sid, ch := range m.cfgWait {
		delete(m.cfgWait, sid)
		close(ch)
	}
	m.cfgMu.Unlock()

	errText := ""
	if code := p.cmd.ProcessState; code != nil && !code.Success() {
		state := code.String()
		logs := m.recentLogs(4)
		// one clean log line: the state box shows the ring itself, so never fold old lines into a new one
		m.addLog("kiro-cli exited: " + state)
		errText = state
		if len(logs) > 0 {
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

// Stop ends kiro-cli and everything it started. Running turns end with it.
func (m *Manager) Stop() {
	m.mu.Lock()
	p := m.proc
	m.mu.Unlock()
	m.stopProcess(p)
}

// StopAll is called when the bridge shuts down.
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
		return errors.New("kiro-cli is not running")
	}
	_, err = p.stdin.Write(append(b, '\n'))
	return err
}

// call sends one request to p and waits for its answer.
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

// Call makes one ACP request (or sends a notification), starting kiro-cli if needed.
func (m *Manager) Call(ctx context.Context, method string, params json.RawMessage) (json.RawMessage, error) {
	if method == "" {
		return nil, errors.New("method is required")
	}
	if bridgeOwnedMethods[method] {
		return nil, fmt.Errorf("%s is handled by the bridge", method)
	}
	p, err := m.Ensure(ctx)
	if err != nil {
		return nil, err
	}
	var prm interface{}
	if len(params) > 0 && string(params) != "null" {
		prm = params
	}
	if notificationMethods[method] {
		msg := map[string]interface{}{"jsonrpc": "2.0", "method": method}
		if prm != nil {
			msg["params"] = prm
		}
		if err := m.write(p, msg); err != nil {
			return nil, err
		}
		return json.RawMessage("null"), nil
	}
	return m.call(ctx, p, method, prm)
}

// acpArgs is how `kiro-cli acp` starts: the CLI's default harness, or the fallback engine a failed default picked.
func (m *Manager) acpArgs() []string {
	if engine := m.currentEngine(); engine != "" {
		return []string{"acp", "--agent-engine=" + engine}
	}
	return []string{"acp"}
}

func (m *Manager) currentEngine() string {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.engine
}

func (m *Manager) setEngine(engine string) {
	m.mu.Lock()
	m.engine = engine
	m.mu.Unlock()
}

// processGone reports whether err means the ACP process died (a restart, a crash, or a harness that cannot run here).
func processGone(err error) bool {
	if err == nil {
		return false
	}
	s := err.Error()
	return strings.Contains(s, "exited") || strings.Contains(s, "not running")
}

// Models returns a scratch `session/new` answer. Kiro only lists its models (V3: `configOptions`, older: `models`)
// inside a session, so the app asks for one before any chat starts. The answer is cached per process: a restart picks
// up new credentials or settings, and every other change needs a restart too.
func (m *Manager) Models(ctx context.Context) (json.RawMessage, error) {
	m.modelsMu.Lock()
	defer m.modelsMu.Unlock()
	if j := m.currentJob(); j != nil {
		j.mu.Lock()
		running, kind := j.Running, j.Kind
		j.mu.Unlock()
		if running {
			return nil, fmt.Errorf("Kiro is still %s; wait for it to finish, then refresh", kind)
		}
	}
	res, err := m.modelsOnce(ctx)
	if err != nil && isCertError(err) && m.repairCerts() != "" {
		// A container rebuilt without ca-certificates cannot verify TLS: repair it and try once more.
		m.Stop()
		res, err = m.modelsOnce(ctx)
	}
	if err != nil && processGone(err) {
		// Install / update / login stops the old process as it finishes: one fresh try is enough.
		m.Stop()
		res, err = m.modelsOnce(ctx)
	}
	if err != nil && processGone(err) && m.currentEngine() == "" {
		// The default harness died here (some phone/proot setups): the older harness cannot list models, but chat can
		// still run until Kiro fixes the newer one for this environment.
		m.Stop()
		m.setEngine("v2")
		res, err = m.modelsOnce(ctx)
		if err != nil {
			m.setEngine("")
		}
	}
	return res, err
}

func (m *Manager) modelsOnce(ctx context.Context) (json.RawMessage, error) {
	p, err := m.Ensure(ctx)
	if err != nil {
		return nil, err
	}
	m.mu.Lock()
	gen := m.gen
	m.mu.Unlock()
	if len(m.modelsRaw) > 0 && m.modelsGen == gen {
		return m.modelsRaw, nil
	}
	params, err := json.Marshal(map[string]interface{}{
		"cwd":        m.workDir(),
		"mcpServers": []interface{}{},
	})
	if err != nil {
		return nil, err
	}
	res, err := m.call(ctx, p, "session/new", json.RawMessage(params))
	if err != nil {
		return nil, err
	}
	res = m.awaitConfigOptions(ctx, sessionIDOf(res), res, configUpdateWait)
	// only a complete answer is worth keeping: the next refresh asks again for a session whose options never arrived
	if hasModelOption(res) {
		m.modelsRaw = append(json.RawMessage(nil), res...)
		m.modelsGen = gen
	}
	return res, nil
}

// hasModelOption reports whether an answer carries Kiro's `model` select.
func hasModelOption(res json.RawMessage) bool {
	var o struct {
		ConfigOptions []map[string]json.RawMessage `json:"configOptions"`
	}
	if json.Unmarshal(res, &o) != nil {
		return false
	}
	for _, c := range o.ConfigOptions {
		for _, k := range []string{"category", "id", "configId"} {
			var v string
			if json.Unmarshal(c[k], &v) == nil && v == "model" {
				return true
			}
		}
	}
	return false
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
		m.onNotification(msg, line)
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

// sessionIDOf reads the sessionId of an ACP params object.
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
		_ = m.write(p, map[string]interface{}{"jsonrpc": "2.0", "id": msg.ID,
			"error": map[string]interface{}{"code": -32601, "message": "not supported by AntiGem: " + msg.Method}})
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

func (m *Manager) onNotification(msg wireMessage, line []byte) {
	m.noteConfigUpdate(msg)
	m.evMu.Lock()
	defer m.evMu.Unlock()
	m.appendLocked(line, "")
}

// configUpdateWait is how long /models waits for Kiro to push the model option after `session/new`.
const configUpdateWait = 5 * time.Second

// noteConfigUpdate remembers the latest complete option list per session, so a `session/new` answer can be completed
// with the `model` option Kiro advertises just after it.
func (m *Manager) noteConfigUpdate(msg wireMessage) {
	if msg.Method != "session/update" {
		return
	}
	var p struct {
		SessionID string `json:"sessionId"`
		Update    struct {
			SessionUpdate string          `json:"sessionUpdate"`
			ConfigOptions json.RawMessage `json:"configOptions"`
		} `json:"update"`
	}
	if json.Unmarshal(msg.Params, &p) != nil || p.Update.SessionUpdate != "config_option_update" ||
		p.SessionID == "" || len(p.Update.ConfigOptions) == 0 || string(p.Update.ConfigOptions) == "null" {
		return
	}
	m.cfgMu.Lock()
	m.cfgBySID[p.SessionID] = append(json.RawMessage(nil), p.Update.ConfigOptions...)
	ch := m.cfgWait[p.SessionID]
	delete(m.cfgWait, p.SessionID)
	m.cfgMu.Unlock()
	if ch != nil {
		close(ch)
	}
}

// configOptionsFor returns the pushed option list for a session, or nil when Kiro has not sent one.
func (m *Manager) configOptionsFor(sid string) json.RawMessage {
	m.cfgMu.Lock()
	defer m.cfgMu.Unlock()
	return m.cfgBySID[sid]
}

// awaitConfigOptions completes a `session/new` answer with the options Kiro advertises right after it. Kiro leaves
// the `model` select out of the answer and sends it as a `config_option_update` a few milliseconds later.
func (m *Manager) awaitConfigOptions(ctx context.Context, sid string, res json.RawMessage, wait time.Duration) json.RawMessage {
	if sid == "" || len(res) == 0 {
		return res
	}
	opts := m.configOptionsFor(sid)
	if opts == nil {
		ch := make(chan struct{})
		m.cfgMu.Lock()
		if existing := m.cfgBySID[sid]; existing != nil {
			opts = existing
		} else {
			m.cfgWait[sid] = ch
		}
		m.cfgMu.Unlock()
		if opts == nil {
			timer := time.NewTimer(wait)
			select {
			case <-ch:
			case <-timer.C:
			case <-ctx.Done():
			}
			timer.Stop()
			m.cfgMu.Lock()
			if m.cfgWait[sid] == ch {
				delete(m.cfgWait, sid)
			}
			m.cfgMu.Unlock()
			opts = m.configOptionsFor(sid)
		}
	}
	if opts == nil {
		return res
	}
	var out map[string]json.RawMessage
	if json.Unmarshal(res, &out) != nil {
		return res
	}
	out["configOptions"] = opts
	merged, err := json.Marshal(out)
	if err != nil {
		return res
	}
	return merged
}

// ReplyRequest answers a pending server→client request (exactly one of result / rpcErr).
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
		return errors.New("kiro-cli restarted; the request is gone")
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

// PendingRequests lists the server→client requests still waiting for an answer, oldest first.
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

func (m *Manager) running() bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.proc != nil && m.proc.alive() && m.starting == nil
}

func truncate(s string, n int) string {
	if len(s) <= n {
		return s
	}
	return s[:n] + "…"
}
