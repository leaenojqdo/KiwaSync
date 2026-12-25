// Code copied into github.com/rclone/rclone/librclone/gomobile during build-librclone.sh.
// Minimal, documented shim exposing process environment configuration before RcloneInitialize()
// so KiwaSync confines rclone strictly to app-private directories and encrypted config state.

package gomobile

import (
	"errors"
	"os"
)

var allowedEnvKeys = map[string]bool{
	"RCLONE_CONFIG":          true,
	"RCLONE_CONFIG_PASS":     true,
	"RCLONE_ASK_PASSWORD":    true,
	"RCLONE_CACHE_DIR":       true,
	"RCLONE_TEMP_DIR":        true,
	"RCLONE_LOG_LEVEL":       true,
	"TMPDIR":                 true,
	"HOME":                   true,
	"XDG_CONFIG_HOME":        true,
	"XDG_CACHE_HOME":         true,
	"GOMEMLIMIT":             true,
	"GODEBUG":                true,
	"SSL_CERT_FILE":          true,
	"SSL_CERT_DIR":           true,
}

// RcloneSetEnv sets an allowlisted environment variable inside the Go runtime.
func RcloneSetEnv(key string, value string) error {
	if !allowedEnvKeys[key] {
		return errors.New("kiwasync: env key not allowlisted: " + key)
	}
	return os.Setenv(key, value)
}

// RcloneUnsetEnv unsets an allowlisted environment variable inside the Go runtime.
func RcloneUnsetEnv(key string) error {
	if !allowedEnvKeys[key] {
		return errors.New("kiwasync: env key not allowlisted: " + key)
	}
	return os.Unsetenv(key)
}

// RcloneSetConfigPath configures RCLONE_CONFIG strictly before RcloneInitialize().
func RcloneSetConfigPath(path string) error {
	if path == "" {
		return errors.New("kiwasync: empty config path")
	}
	return os.Setenv("RCLONE_CONFIG", path)
}

// RcloneGetConfigPath returns the currently configured RCLONE_CONFIG path.
func RcloneGetConfigPath() string {
	return os.Getenv("RCLONE_CONFIG")
}

// RcloneSetConfigPassword sets RCLONE_CONFIG_PASS and disables interactive CLI password prompts.
func RcloneSetConfigPassword(password string) error {
	if err := os.Setenv("RCLONE_ASK_PASSWORD", "false"); err != nil {
		return err
	}
	if password == "" {
		return os.Unsetenv("RCLONE_CONFIG_PASS")
	}
	return os.Setenv("RCLONE_CONFIG_PASS", password)
}

// RcloneClearConfigPassword clears RCLONE_CONFIG_PASS from the Go runtime environment.
func RcloneClearConfigPassword() error {
	return os.Unsetenv("RCLONE_CONFIG_PASS")
}
