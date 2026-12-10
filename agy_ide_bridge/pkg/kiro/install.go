package kiro

import (
	"bufio"
	"context"
	"fmt"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"time"
)

// Installing Kiro from the app:
//   - in the Ubuntu container (or the chroot, or a server): Kiro's own installer script
//     (https://cli.kiro.dev/install) puts the CLI and its runtime in ~/.local/bin/kiro-cli and ~/.kiro; when it is
//     already there, `kiro-cli update` updates it in place;
//   - in AntiGem's own environment (Termux) the same script is tried, but Kiro's Linux build may not run there (no
//     glibc); the status page then says to use the Ubuntu container or a server.
//
// "Login" runs `kiro-cli login`, whose output (a browser link or a device code) is shown in the job log; a saved login
// then works for every chat. An API key set in the app (KIRO_API_KEY) is used instead when there is one.

const installerURL = "https://cli.kiro.dev/install"

// installJob is the one install / update / login that can run at a time; the app polls it.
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
	url, code := loginHints(j.Log.String())
	return map[string]interface{}{"kind": j.Kind, "running": j.Running, "exit_code": j.ExitCode, "log": j.Log.String(), "started": j.Started, "login_url": url, "login_code": code}
}

// startJob starts one install / update / login; a second one while it runs is refused.
func (m *Manager) startJob(kind string) *installJob {
	m.jobMu.Lock()
	defer m.jobMu.Unlock()
	if m.job != nil {
		m.job.mu.Lock()
		running := m.job.Running
		m.job.mu.Unlock()
		if running {
			return nil
		}
	}
	j := &installJob{Kind: kind, Running: true, Started: time.Now()}
	m.job = j
	go m.runJob(j)
	return j
}

func (m *Manager) currentJob() *installJob {
	m.jobMu.Lock()
	defer m.jobMu.Unlock()
	return m.job
}

// linuxTools makes the tools Kiro's installer needs available where the job runs. A fresh Ubuntu container has
// neither curl nor unzip (the phone's copies are not the distribution's), and the installer stops with "Missing
// required dependencies: unzip".
const linuxTools = `set -e
export PATH="$HOME/.local/bin:/root/.local/bin:/usr/local/bin:$PATH"
if command -v apt-get >/dev/null 2>&1; then
  missing=""
  if [ -f /etc/os-release ] && [ -x /usr/bin/apt-get ]; then
    # the Ubuntu container or chroot: install the distribution's own curl/unzip, not the phone's binaries
    [ -x /usr/bin/curl ] || missing="$missing curl"
    [ -x /usr/bin/unzip ] || missing="$missing unzip"
    [ -s /etc/ssl/certs/ca-certificates.crt ] || missing="$missing ca-certificates"
  else
    command -v curl >/dev/null 2>&1 || missing="$missing curl"
    command -v unzip >/dev/null 2>&1 || missing="$missing unzip"
    [ -s "$PREFIX/etc/tls/cert.pem" ] || missing="$missing ca-certificates"
  fi
  if [ -n "$missing" ]; then
    echo "installing:$missing"
    apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y $missing
  fi
fi`

func (m *Manager) runJob(j *installJob) {
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Minute)
	defer cancel()
	var script string
	switch j.Kind {
	case "install":
		script = linuxTools + `
curl -fsSL ` + installerURL + ` | bash`
	case "update":
		script = linuxTools + `
if command -v kiro-cli >/dev/null 2>&1; then
  kiro-cli update
else
  curl -fsSL ` + installerURL + ` | bash
fi`
	case "login":
		script = `set -e
export PATH="$HOME/.local/bin:/root/.local/bin:/usr/local/bin:$PATH"
kiro-cli login --use-device-flow`
	default:
		code := 1
		j.mu.Lock()
		j.Running, j.ExitCode = false, &code
		j.mu.Unlock()
		j.logf("unknown job %q", j.Kind)
		return
	}

	m.addLog(fmt.Sprintf("kiro %s: started", j.Kind))
	code := 1
	if err := m.ensureContainer(ctx, j); err != nil {
		// no container, no Kiro: say why instead of failing with "command not found" inside it
		j.logf("%v", err)
	} else {
		// Kiro's installer and login use HTTPS: a container without ca-certificates cannot even download it
		j.logf("%s", m.repairCerts())
		code = m.runScript(ctx, j, script)
	}
	j.logf("done (exit %d)", code)
	// install/update replaced the binary and login changed who it is: the next chat starts a fresh process.
	// Stop before saying "done": the app refreshes its model list the moment it sees the job finished, and a
	// process stopped after that request started would answer "kiro-cli exited".
	m.Stop()
	if j.Kind != "login" {
		m.verMu.Lock()
		m.verChecked = false
		m.verMu.Unlock()
	}
	j.mu.Lock()
	j.Running, j.ExitCode = false, &code
	j.mu.Unlock()
}

var (
	ansiEscape = regexp.MustCompile("\x1b\\[[0-9;?]*[ -/]*[@-~]")
	loginURL   = regexp.MustCompile(`https?://[^\s"'<>]+`)
	loginCode  = regexp.MustCompile(`(?i)code:\s*([A-Z0-9]{4}-[A-Z0-9]{4})`)
)

// loginHints pulls the device-flow link and code out of the job log, so the app can offer the link on a phone where
// the log box is small. An empty string means the log has not printed it (yet).
func loginHints(log string) (url, code string) {
	if m := loginURL.FindString(log); m != "" {
		url = strings.TrimRight(m, ").,;]}")
	}
	if m := loginCode.FindStringSubmatch(log); len(m) == 2 {
		code = m[1]
	}
	return url, code
}

// ensureContainer installs proot-distro and the container Kiro runs in when they are missing. It runs in the
// bridge's own environment (a container cannot install itself) and logs every step, so the Install button on a phone
// sets everything up. On a server, or when the container is already there, it does nothing.
func (m *Manager) ensureContainer(ctx context.Context, j *installJob) error {
	if m.Container == "" || !m.termuxNative() || m.containerInstalled() {
		return nil
	}
	if _, err := m.prootDistro(); err != nil {
		j.logf("proot-distro is not installed here: installing it")
		script := `set -e
export DEBIAN_FRONTEND=noninteractive
apt-get update -q
apt-get install -y -q -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold proot-distro`
		if code := m.runHostScript(ctx, j, script); code != 0 {
			return fmt.Errorf("installing proot-distro failed (exit %d)", code)
		}
	}
	pd, err := m.prootDistro()
	if err != nil {
		return err
	}
	if !m.containerInstalled() {
		j.logf("the %s container is not installed: installing it (the first time it downloads Ubuntu, this takes a few minutes)", m.Container)
		if code := m.runHostScript(ctx, j, shellQuote(pd)+" install "+shellQuote(m.Container)); code != 0 {
			return fmt.Errorf("installing the %s container failed (exit %d)", m.Container, code)
		}
	}
	if !m.containerInstalled() {
		return fmt.Errorf("the %s container is still missing", m.Container)
	}
	return nil
}

// containerInstalled reports whether proot-distro has this container: the current layout first, then the older one
// the Android tools check.
func (m *Manager) containerInstalled() bool {
	name := strings.TrimSpace(m.Container)
	prefix := m.termuxPrefix()
	if name == "" || prefix == "" {
		return true
	}
	for _, root := range []string{
		filepath.Join(prefix, "var/lib/proot-distro/installed-rootfs", name),
		filepath.Join(prefix, "var/lib/proot-distro/containers", name, "rootfs"),
	} {
		if fi, err := os.Stat(filepath.Join(root, "usr", "bin")); err == nil && fi.IsDir() {
			return true
		}
	}
	return false
}

// runScript runs [script] where Kiro lives (the container when one is set) and streams its output into the job log.
func (m *Manager) runScript(ctx context.Context, j *installJob, script string) int {
	cmd, err := m.shellCommand(ctx, script)
	return m.streamScript(j, cmd, err)
}

// runHostScript is [runScript] in the bridge's own environment.
func (m *Manager) runHostScript(ctx context.Context, j *installJob, script string) int {
	return m.streamScript(j, m.hostShellCommand(ctx, script), nil)
}

// streamScript copies the command's output into the job log and returns its exit status.
func (m *Manager) streamScript(j *installJob, cmd *exec.Cmd, err error) int {
	if err != nil {
		j.logf("%v", err)
		return 1
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		j.logf("%v", err)
		return 1
	}
	cmd.Stderr = cmd.Stdout
	if err := cmd.Start(); err != nil {
		j.logf("%v", err)
		return 1
	}
	sc := bufio.NewScanner(stdout)
	sc.Buffer(make([]byte, 64<<10), 1<<20)
	for sc.Scan() {
		// Progress spinners rewrite one line with \r and colour it with escapes: keep the final state of the line,
		// without the escape codes, so the job box shows readable text.
		line := sc.Text()
		if i := strings.LastIndexByte(line, '\r'); i >= 0 {
			line = line[i+1:]
		}
		line = strings.TrimSpace(ansiEscape.ReplaceAllString(line, ""))
		if line == "" {
			continue
		}
		j.logf("%s", line)
		m.addLog("["+j.Kind+"] " + line)
	}
	_ = cmd.Wait()
	if cmd.ProcessState != nil && !cmd.ProcessState.Success() {
		return cmd.ProcessState.ExitCode()
	}
	return 0
}

// handleInstall serves GET /cli/job and POST /cli/{install|update|login}.
func (m *Manager) handleInstall(w http.ResponseWriter, r *http.Request, action string) {
	if r.Method == http.MethodGet && action == "job" {
		j := m.currentJob()
		if j == nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "job": nil})
			return
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "job": j.snapshot()})
		return
	}
	if r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]interface{}{"success": false, "error": "POST only"})
		return
	}
	if action != "install" && action != "update" && action != "login" {
		writeJSON(w, http.StatusNotFound, map[string]interface{}{"success": false, "error": "unknown kiro job"})
		return
	}
	if j := m.currentJob(); j != nil {
		j.mu.Lock()
		running := j.Running
		j.mu.Unlock()
		if running {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": "another Kiro job is still running", "job": j.snapshot()})
			return
		}
	}
	j := m.startJob(action)
	if j == nil {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": "another Kiro job is still running"})
		return
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "job": j.snapshot()})
}
