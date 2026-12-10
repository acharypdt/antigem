package kiro

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"time"
)

// ServeHTTP routes /api/kiro/.
//
//	GET  /api/kiro/status                  installed? version, where it runs, `kiro-cli acp` running, recent log lines
//	POST /api/kiro/start                   start `kiro-cli acp` (no-op when running)
//	POST /api/kiro/restart                 restart it (running turns end)
//	POST /api/kiro/rpc {"method","params","timeout_ms"?}   one ACP method → {"success","result"|"error"}
//	POST /api/kiro/models                  a scratch session/new, whose result carries Kiro's models
//	GET  /api/kiro/requests                server→client requests waiting for an answer (tool approvals)
//	POST /api/kiro/requests/{key}/reply {"result"} | {"error":{"code","message"}}
//	GET  /api/kiro/ws?since=N              WebSocket: every notification and request, sequence-numbered
//	GET  /api/kiro/auth                    API key saved? how Kiro signs in
//	POST /api/kiro/auth/key {"api_key","container","bin"}   save the API key (and where Kiro runs) and restart it
//	POST /api/kiro/auth/clear              forget the API key
//	GET  /api/kiro/cli/job; POST /api/kiro/cli/{install|update|login}   install, update or sign in
func (m *Manager) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	path := strings.TrimPrefix(r.URL.Path, "/api/kiro")
	switch {
	case path == "/ws":
		m.serveWS(w, r)
	case path == "/rpc" && r.Method == http.MethodPost:
		m.handleRPC(w, r)
	case path == "/models" && r.Method == http.MethodPost:
		m.handleModels(w, r)
	case path == "/requests" && r.Method == http.MethodGet:
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "requests": m.PendingRequests()})
	case strings.HasPrefix(path, "/requests/") && strings.HasSuffix(path, "/reply") && r.Method == http.MethodPost:
		m.handleReply(w, r, strings.TrimSuffix(strings.TrimPrefix(path, "/requests/"), "/reply"))
	case path == "/status" && r.Method == http.MethodGet:
		m.handleStatus(w, r)
	case path == "/auth" && r.Method == http.MethodGet:
		m.handleAuth(w, r)
	case path == "/auth/key" && r.Method == http.MethodPost:
		m.handleAuthKey(w, r)
	case path == "/auth/clear" && r.Method == http.MethodPost:
		if err := m.ClearAPIKey(); err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		m.Stop()
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true})
	case path == "/start" && r.Method == http.MethodPost:
		if _, err := m.Ensure(r.Context()); err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true})
	case path == "/restart" && r.Method == http.MethodPost:
		m.Stop()
		if _, err := m.Ensure(r.Context()); err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true})
	case path == "/cli/job" || strings.HasPrefix(path, "/cli/"):
		m.handleInstall(w, r, strings.TrimPrefix(path, "/cli/"))
	default:
		writeJSON(w, http.StatusNotFound, map[string]interface{}{"success": false, "error": "unknown kiro endpoint"})
	}
}

func (m *Manager) handleStatus(w http.ResponseWriter, r *http.Request) {
	installed, version := m.Installed()
	resp := map[string]interface{}{
		"success":       true,
		"installed":     installed,
		"version":       version,
		"binary":        m.Binary(),
		"container":     m.Container,
		"api_key_set":   m.APIKeySet(),
		"termux_native": m.termuxNative(),
		"certificates":  m.certsState(),
		"logs":          m.recentLogs(20),
	}
	m.mu.Lock()
	proc, starting := m.proc, m.starting != nil
	m.mu.Unlock()
	resp["running"] = proc != nil && proc.alive() && !starting
	resp["starting"] = starting
	if proc != nil && proc.alive() {
		resp["uptime_seconds"] = int64(time.Since(proc.started).Seconds())
	}
	if !installed {
		if m.Container == "" && m.termuxNative() {
			resp["error"] = "kiro-cli is not installed (or its Linux build does not run in AntiGem's own environment). Choose the Ubuntu container or a server, then install it."
		} else {
			resp["error"] = "kiro-cli is not installed here. Install it from this page."
		}
	}
	writeJSON(w, http.StatusOK, resp)
}

func (m *Manager) handleRPC(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Method    string          `json:"method"`
		Params    json.RawMessage `json:"params"`
		TimeoutMs int             `json:"timeout_ms"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 64<<20)).Decode(&body); err != nil || body.Method == "" {
		writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "expected {\"method\", \"params\"}"})
		return
	}
	if bridgeOwnedMethods[body.Method] {
		writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": body.Method + " is handled by the bridge"})
		return
	}
	timeout := 2 * time.Minute
	if body.TimeoutMs > 0 {
		timeout = time.Duration(body.TimeoutMs) * time.Millisecond
		if timeout > 10*time.Minute {
			timeout = 10 * time.Minute
		}
	}
	ctx, cancel := context.WithTimeout(r.Context(), timeout)
	defer cancel()
	res, err := m.Call(ctx, body.Method, body.Params)
	if err != nil {
		resp := map[string]interface{}{"success": false, "error": err.Error()}
		var rpcErr *RPCError
		if errors.As(err, &rpcErr) {
			resp["error"] = rpcErr.Message
			resp["code"] = rpcErr.Code
			if len(rpcErr.Data) > 0 {
				resp["data"] = rpcErr.Data
			}
		} else {
			// the server could not be reached at all (not installed, did not start, exited)
			resp["kiro_unavailable"] = true
		}
		writeJSON(w, http.StatusOK, resp)
		return
	}
	if len(res) == 0 {
		res = json.RawMessage("null")
	}
	// The event buffer's next sequence number when the result was taken. Everything Kiro sent before it (e.g. the
	// history a session/load replays) has a lower seq, so the app can tell the replay from the new turn's updates.
	m.evMu.Lock()
	seq := m.nextSeq
	m.evMu.Unlock()
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "result": res, "seq": seq})
}

func (m *Manager) handleModels(w http.ResponseWriter, r *http.Request) {
	ctx, cancel := context.WithTimeout(r.Context(), 2*time.Minute)
	defer cancel()
	res, err := m.Models(ctx)
	if err != nil {
		msg := err.Error()
		var rpcErr *RPCError
		if errors.As(err, &rpcErr) {
			msg = rpcErr.Message
		}
		lower := strings.ToLower(msg)
		if strings.Contains(lower, "/etc/ssl/certs") || strings.Contains(lower, "openssl certificates") {
			msg = "Kiro could not verify HTTPS in its container (no CA certificates). Open Kiro → Account and run Install or Update once, then refresh."
		} else if strings.Contains(lower, "authentication required") || strings.Contains(lower, "not logged in") ||
			strings.Contains(lower, "not signed in") {
			msg = "Kiro is not signed in. Open Settings → Kiro → Account and sign in, then refresh."
		}
		if len(msg) > 900 {
			msg = msg[:900]
		}
		resp := map[string]interface{}{"success": false, "error": msg}
		if rpcErr != nil {
			resp["code"] = rpcErr.Code
			if len(rpcErr.Data) > 0 {
				resp["data"] = rpcErr.Data
			}
		} else {
			// the server could not be reached at all (not installed, did not start, exited)
			resp["kiro_unavailable"] = true
		}
		writeJSON(w, http.StatusOK, resp)
		return
	}
	if len(res) == 0 {
		res = json.RawMessage("null")
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "result": res})
}

func (m *Manager) handleReply(w http.ResponseWriter, r *http.Request, key string) {
	var body struct {
		Result json.RawMessage `json:"result"`
		Error  *RPCError       `json:"error"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 16<<20)).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "expected {\"result\"} or {\"error\"}"})
		return
	}
	if err := m.ReplyRequest(key, body.Result, body.Error); err != nil {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": true})
}

func (m *Manager) handleAuth(w http.ResponseWriter, r *http.Request) {
	keySet := m.APIKeySet()
	mode := "kiro_login"
	if keySet {
		mode = "api_key"
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{
		"success":     true,
		"api_key_set": keySet,
		"mode":        mode,
	})
}

func (m *Manager) handleAuthKey(w http.ResponseWriter, r *http.Request) {
	var body struct {
		APIKey    string `json:"api_key"`
		Container string `json:"container"`
		Bin       string `json:"bin"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "expected {\"api_key\"}"})
		return
	}
	apiKey := strings.TrimSpace(body.APIKey)
	if apiKey == "" {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": "the API key is empty"})
		return
	}
	if err := m.SaveSettings(apiKey, strings.TrimSpace(body.Container), strings.TrimSpace(body.Bin)); err != nil {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
		return
	}
	// the running process was started without the key: start again with it
	m.Stop()
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": true})
}

func writeJSON(w http.ResponseWriter, code int, v interface{}) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}
