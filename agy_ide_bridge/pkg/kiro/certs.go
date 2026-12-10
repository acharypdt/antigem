package kiro

import (
	"bytes"
	"context"
	"crypto/x509"
	"encoding/pem"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"
)

// Kiro is a Bun binary: it loads its roots from /etc/ssl/certs, and a container without ca-certificates makes every
// HTTPS call fail ("Cannot open directory /etc/ssl/certs to load OpenSSL certificates"). The bridge therefore keeps a
// CA bundle inside the home it bind-mounts, and copies it into the container when the container has none.

// caBundlePath is the bundle the bridge builds from the phone's own roots, inside the home the container sees too.
func (m *Manager) caBundlePath() string { return filepath.Join(m.HomeDir, ".antigem", "ca-certificates.crt") }

// writeCABundle returns the bridge's CA bundle, building it from the phone's roots the first time. Sources, in order:
// Termux's own bundle, then Android's system roots (one PEM per file), then Go's system pool.
func (m *Manager) writeCABundle() (string, error) {
	path := m.caBundlePath()
	if st, err := os.Stat(path); err == nil && st.Size() > 0 {
		return path, nil
	}
	var sources []string
	if prefix := m.termuxPrefix(); prefix != "" {
		sources = append(sources,
			filepath.Join(prefix, "etc", "tls", "cert.pem"),
			filepath.Join(prefix, "etc", "ssl", "certs", "ca-certificates.crt"),
		)
	}
	for _, src := range sources {
		if data, err := os.ReadFile(src); err == nil && bytes.Contains(data, []byte("BEGIN CERTIFICATE")) {
			if err := writeBundle(path, data); err != nil {
				return "", err
			}
			return path, nil
		}
	}
	var out bytes.Buffer
	seen := make(map[string]bool)
	for _, dir := range []string{
		"/system/etc/security/cacerts",
		"/apex/com.android.conscrypt/cacerts",
		"/etc/ssl/certs",
	} {
		entries, err := os.ReadDir(dir)
		if err != nil {
			continue
		}
		for _, entry := range entries {
			if entry.IsDir() {
				continue
			}
			data, err := os.ReadFile(filepath.Join(dir, entry.Name()))
			if err != nil || !bytes.Contains(data, []byte("BEGIN CERTIFICATE")) || seen[string(data)] {
				continue
			}
			seen[string(data)] = true
			out.Write(bytes.TrimSpace(data))
			out.WriteByte('\n')
		}
	}
	if out.Len() == 0 {
		if pool, err := x509.SystemCertPool(); err == nil {
			for _, der := range pool.Subjects() {
				out.Write(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}))
			}
		}
	}
	if out.Len() == 0 {
		return "", fmt.Errorf("no CA certificates found on this device")
	}
	if err := writeBundle(path, out.Bytes()); err != nil {
		return "", err
	}
	return path, nil
}

func writeBundle(path string, data []byte) error {
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return err
	}
	return os.WriteFile(path, data, 0o600)
}

// certRepairScript makes /etc/ssl/certs usable where Kiro runs: packages first (distribution roots), then the
// phone's own bundle, copied out of the bound home when the container has no package manager or no network.
const certRepairScript = `export PATH="$HOME/.local/bin:/root/.local/bin:/usr/local/bin:$PATH"
bundle=__BUNDLE__
if [ -s /etc/ssl/certs/ca-certificates.crt ]; then echo "certs: present"; exit 0; fi
# fastest and offline-safe: the phone's own roots, already shared through the bound home
if [ -s "$bundle" ]; then
  mkdir -p /etc/ssl/certs 2>/dev/null || true
  cp "$bundle" /etc/ssl/certs/ca-certificates.crt 2>/dev/null || true
  if [ -s /etc/ssl/certs/ca-certificates.crt ]; then echo "certs: copied the phone bundle"; exit 0; fi
fi
if command -v apt-get >/dev/null 2>&1; then
  export DEBIAN_FRONTEND=noninteractive
  apt-get update -q >/dev/null 2>&1 || true
  apt-get install -y -q ca-certificates >/dev/null 2>&1 || true
  command -v update-ca-certificates >/dev/null 2>&1 && update-ca-certificates >/dev/null 2>&1 || true
fi
if [ -s /etc/ssl/certs/ca-certificates.crt ]; then echo "certs: installed"; exit 0; fi
if [ ! -s "$bundle" ]; then echo "certs: missing (no bundle to copy)"; exit 1; fi
mkdir -p /etc/ssl/certs || { echo "certs: missing (cannot create /etc/ssl/certs)"; exit 1; }
cp "$bundle" /etc/ssl/certs/ca-certificates.crt || { echo "certs: missing (cannot write /etc/ssl/certs)"; exit 1; }
echo "certs: copied the phone bundle"
`

// repairCerts makes sure Kiro can verify TLS where it runs. Cheap and safe to call before every start: when the
// bundle is already there it returns at once.
func (m *Manager) repairCerts() string {
	m.certsMu.Lock()
	defer m.certsMu.Unlock()
	if m.certsOK {
		return "certs: ok"
	}
	if m.Container == "" && m.termuxNative() {
		// Kiro does not run in Termux itself; the runner points its TLS store at the home bundle instead.
		return "certs: not needed here"
	}
	bundle, err := m.writeCABundle()
	if err != nil {
		m.addLog("certs: " + err.Error())
		bundle = ""
	}
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()
	cmd, err := m.shellCommand(ctx, strings.ReplaceAll(certRepairScript, "__BUNDLE__", shellQuote(bundle)))
	if err != nil {
		m.addLog("certs: " + err.Error())
		return "certs: " + err.Error()
	}
	out, _ := cmd.CombinedOutput()
	line := ""
	for _, l := range strings.Split(strings.TrimSpace(string(out)), "\n") {
		if strings.TrimSpace(l) != "" {
			line = strings.TrimSpace(l)
		}
	}
	if line == "" {
		line = "certs: unknown (the container returned no answer)"
	}
	m.addLog(line)
	if strings.HasPrefix(line, "certs: present") || strings.HasPrefix(line, "certs: installed") ||
		strings.HasPrefix(line, "certs: copied") {
		m.certsOK = true
	}
	return line
}

// invalidateCerts forgets a successful certificate repair (a different container needs its own check).
func (m *Manager) invalidateCerts() {
	m.certsMu.Lock()
	m.certsOK = false
	m.certsMu.Unlock()
}

// isCertError reports whether [err] is the missing-CA error Kiro's runtime prints.
func isCertError(err error) bool {
	if err == nil {
		return false
	}
	s := strings.ToLower(err.Error())
	return strings.Contains(s, "/etc/ssl/certs") || strings.Contains(s, "openssl certificates")
}

// certsState is what /status reports: whether the phone bundle exists, and whether the container has its own roots.
func (m *Manager) certsState() map[string]interface{} {
	state := map[string]interface{}{"host_bundle": false, "container_bundle": "unknown"}
	if st, err := os.Stat(m.caBundlePath()); err == nil && st.Size() > 0 {
		state["host_bundle"] = true
	}
	prefix := m.termuxPrefix()
	if m.Container == "" || prefix == "" {
		return state
	}
	for _, root := range []string{
		filepath.Join(prefix, "var/lib/proot-distro/installed-rootfs", m.Container),
		filepath.Join(prefix, "var/lib/proot-distro/containers", m.Container, "rootfs"),
	} {
		if fi, err := os.Stat(filepath.Join(root, "etc")); err != nil || !fi.IsDir() {
			continue
		}
		if fi, err := os.Stat(filepath.Join(root, "etc/ssl/certs/ca-certificates.crt")); err == nil && !fi.IsDir() {
			state["container_bundle"] = "ok"
		} else {
			state["container_bundle"] = "missing"
		}
		break
	}
	return state
}
