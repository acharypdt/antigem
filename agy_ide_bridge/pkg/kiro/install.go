package kiro

import (
	"bufio"
	"context"
	"fmt"
	"net/http"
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
	return map[string]interface{}{"kind": j.Kind, "running": j.Running, "exit_code": j.ExitCode, "log": j.Log.String(), "started": j.Started}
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

func (m *Manager) runJob(j *installJob) {
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Minute)
	defer cancel()
	var script string
	switch j.Kind {
	case "install":
		script = `set -e
export PATH="$HOME/.local/bin:/root/.local/bin:/usr/local/bin:$PATH"
if ! command -v curl >/dev/null 2>&1; then
  if command -v apt-get >/dev/null 2>&1; then
    apt-get update && apt-get install -y curl ca-certificates
  else
    echo "curl is not installed; install it and try again"
    exit 1
  fi
fi
curl -fsSL ` + installerURL + ` | bash`
	case "update":
		script = `set -e
export PATH="$HOME/.local/bin:/root/.local/bin:/usr/local/bin:$PATH"
if command -v kiro-cli >/dev/null 2>&1; then
  kiro-cli update
else
  if ! command -v curl >/dev/null 2>&1; then
    if command -v apt-get >/dev/null 2>&1; then
      apt-get update && apt-get install -y curl ca-certificates
    else
      echo "curl is not installed; install it and try again"
      exit 1
    fi
  fi
  curl -fsSL ` + installerURL + ` | bash
fi`
	case "login":
		script = `set -e
export PATH="$HOME/.local/bin:/root/.local/bin:/usr/local/bin:$PATH"
kiro-cli login`
	default:
		code := 1
		j.mu.Lock()
		j.Running, j.ExitCode = false, &code
		j.mu.Unlock()
		j.logf("unknown job %q", j.Kind)
		return
	}

	cmd, err := m.shellCommand(ctx, script)
	if err != nil {
		j.logf("%v", err)
		code := 1
		j.mu.Lock()
		j.Running, j.ExitCode = false, &code
		j.mu.Unlock()
		return
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		j.logf("%v", err)
		code := 1
		j.mu.Lock()
		j.Running, j.ExitCode = false, &code
		j.mu.Unlock()
		return
	}
	cmd.Stderr = cmd.Stdout
	if err := cmd.Start(); err != nil {
		j.logf("%v", err)
		code := 1
		j.mu.Lock()
		j.Running, j.ExitCode = false, &code
		j.mu.Unlock()
		return
	}
	m.addLog(fmt.Sprintf("kiro %s: started", j.Kind))
	sc := bufio.NewScanner(stdout)
	sc.Buffer(make([]byte, 64<<10), 1<<20)
	for sc.Scan() {
		line := sc.Text()
		j.logf("%s", line)
		m.addLog("["+j.Kind+"] " + line)
	}
	_ = cmd.Wait()
	code := 0
	if cmd.ProcessState != nil && !cmd.ProcessState.Success() {
		code = cmd.ProcessState.ExitCode()
	}
	j.mu.Lock()
	j.Running, j.ExitCode = false, &code
	j.mu.Unlock()
	j.logf("done (exit %d)", code)
	if j.Kind != "login" {
		// the new binary replaces the old one: start fresh next time and ask its version again
		m.Stop()
		m.verMu.Lock()
		m.verChecked = false
		m.verMu.Unlock()
	}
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
