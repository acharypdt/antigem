package kiro

import (
	"encoding/json"
	"os"
	"path/filepath"
)

// config is the bridge's Kiro settings: the API key the app saved (KIRO_API_KEY) and where Kiro runs. A saved Kiro
// login (~/.kiro) is used when the key is empty; the app then only needs `kiro-cli login` in the terminal once.
type config struct {
	APIKey    string `json:"api_key,omitempty"`
	Container string `json:"container,omitempty"`
	Bin       string `json:"bin,omitempty"`
}

func configPath(homeDir string) string { return filepath.Join(homeDir, ".antigem", "kiro.json") }

func readConfig(homeDir string) config {
	var c config
	if raw, err := os.ReadFile(configPath(homeDir)); err == nil {
		_ = json.Unmarshal(raw, &c)
	}
	return c
}

func writeConfig(homeDir string, c config) error {
	path := configPath(homeDir)
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return err
	}
	raw, err := json.MarshalIndent(c, "", "  ")
	if err != nil {
		return err
	}
	return os.WriteFile(path, raw, 0o600)
}

// SaveSettings stores what the app chose (empty values are ignored).
func (m *Manager) SaveSettings(apiKey, container, bin string) error {
	c := readConfig(m.HomeDir)
	if apiKey != "" {
		c.APIKey = apiKey
	}
	if container != "" {
		c.Container = container
		m.Container = container
		m.invalidateCerts()
	}
	if bin != "" {
		c.Bin = bin
		m.BinPath = bin
	}
	return writeConfig(m.HomeDir, c)
}

// ClearAPIKey forgets the saved API key (a stored Kiro login, if any, is used again).
func (m *Manager) ClearAPIKey() error {
	c := readConfig(m.HomeDir)
	c.APIKey = ""
	return writeConfig(m.HomeDir, c)
}

// APIKeySet reports whether the app saved an API key for Kiro.
func (m *Manager) APIKeySet() bool { return readConfig(m.HomeDir).APIKey != "" }
