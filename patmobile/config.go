package patmobile

import (
	"encoding/json"
	"os"
	"strings"

	"github.com/la5nta/pat/app"
	"github.com/la5nta/pat/cfg"
)

// ConfigPath returns the location of Pat's config.json for dataDir.
func ConfigPath(dataDir string) string {
	return configDir(dataDir) + "/config.json"
}

// HasCallsign reports whether a config exists with mycall set.
// Used by the app to decide whether to show first-run setup.
func HasCallsign(dataDir string) bool {
	c, err := app.ReadConfig(ConfigPath(dataDir))
	return err == nil && strings.TrimSpace(c.MyCall) != ""
}

// GetCallsign returns the configured callsign (or "").
func GetCallsign(dataDir string) string {
	c, _ := app.ReadConfig(ConfigPath(dataDir))
	return c.MyCall
}

// GetLocator returns the configured Maidenhead locator (or "").
func GetLocator(dataDir string) string {
	c, _ := app.ReadConfig(ConfigPath(dataDir))
	return string(c.Locator)
}

// SaveBasicConfig creates or updates config.json with the first-run
// fields, leaving every other setting untouched. An empty password keeps
// the existing one. Restart Pat (or reload from the web UI) to apply.
func SaveBasicConfig(dataDir, mycall, password, locator, httpAddr string) error {
	if err := initDirs(dataDir); err != nil {
		return err
	}
	path := ConfigPath(dataDir)
	c, err := app.ReadConfig(path)
	switch {
	case os.IsNotExist(err):
		c = defaultConfig()
	case err != nil:
		return err
	}
	c.MyCall = strings.ToUpper(strings.TrimSpace(mycall))
	if password != "" {
		c.SecureLoginPassword = password
	}
	c.Locator = cfg.MaidenheadLocator(strings.TrimSpace(locator))
	if httpAddr != "" {
		c.HTTPAddr = httpAddr
	}
	return app.WriteConfig(c, path)
}

// GetConfigJSON returns the raw config.json (for an "advanced" editor).
func GetConfigJSON(dataDir string) (string, error) {
	b, err := os.ReadFile(ConfigPath(dataDir))
	return string(b), err
}

// SetConfigJSON validates and writes a full config.json.
func SetConfigJSON(dataDir, raw string) error {
	var c cfg.Config
	if err := json.Unmarshal([]byte(raw), &c); err != nil {
		return err
	}
	return app.WriteConfig(c, ConfigPath(dataDir))
}

// defaultConfig returns a deep-enough copy of Pat's defaults so we never
// mutate the package-level maps in cfg.DefaultConfig.
func defaultConfig() cfg.Config {
	var c cfg.Config
	b, _ := json.Marshal(cfg.DefaultConfig)
	_ = json.Unmarshal(b, &c)
	return c
}
