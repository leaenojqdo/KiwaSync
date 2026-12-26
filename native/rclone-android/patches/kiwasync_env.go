// Code copied into github.com/rclone/rclone/librclone/gomobile during build-librclone.sh.
// Minimal, documented shim exposing:
// 1. Allowlisted process environment configuration before RcloneInitialize()
//    so KiwaSync confines rclone strictly to app-private directories and encrypted config state.
// 2. Official RCLONE_ENCRYPT_V0: config decrypt/encrypt helpers reusing rclone's exact
//    key derivation and NaCl secretbox format (100% compatible with desktop rclone).
// 3. Official rclone serve RC registrations (http, webdav, dlna) so KiwaSync shares remotes
//    via serve/start, serve/stop, serve/stopall, serve/list and serve/types without
//    reimplementing protocols. FTP can be added here later via the same RC API.

package gomobile

import (
	"bufio"
	"bytes"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"os"
	"strings"
	"unicode/utf8"

	_ "github.com/rclone/rclone/cmd/serve/dlna"
	_ "github.com/rclone/rclone/cmd/serve/http"
	_ "github.com/rclone/rclone/cmd/serve/webdav"
	"github.com/unknwon/goconfig"
	"golang.org/x/crypto/nacl/secretbox"
	"golang.org/x/text/unicode/norm"
)

var allowedEnvKeys = map[string]bool{
	"RCLONE_CONFIG":       true,
	"RCLONE_CONFIG_PASS":  true,
	"RCLONE_ASK_PASSWORD": true,
	"RCLONE_CACHE_DIR":    true,
	"RCLONE_TEMP_DIR":     true,
	"RCLONE_LOG_LEVEL":    true,
	"TMPDIR":              true,
	"HOME":                true,
	"XDG_CONFIG_HOME":     true,
	"XDG_CACHE_HOME":      true,
	"GOMEMLIMIT":          true,
	"GODEBUG":             true,
	"SSL_CERT_FILE":       true,
	"SSL_CERT_DIR":        true,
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

// deriveRcloneConfigKey matches official github.com/rclone/rclone/fs/config/crypt.go.
func deriveRcloneConfigKey(password string) ([32]byte, error) {
	var key [32]byte
	if !utf8.ValidString(password) {
		return key, errors.New("kiwasync: invalid UTF-8 in config password")
	}
	if len(password) == 0 || len(strings.TrimSpace(password)) == 0 {
		return key, errors.New("kiwasync: empty config password")
	}
	normalized := norm.NFKC.String(password)
	sum := sha256.Sum256([]byte("[" + normalized + "][rclone-config]"))
	copy(key[:], sum[:])
	for i := range sum {
		sum[i] = 0
	}
	return key, nil
}

// RcloneDecryptConfigBytes decrypts an official RCLONE_ENCRYPT_V0: configuration file in memory
// without altering global process configKey state.
func RcloneDecryptConfigBytes(raw []byte, password string) ([]byte, error) {
	reader := bufio.NewReader(bytes.NewReader(raw))
	foundHeader := false
	for {
		line, err := reader.ReadString('\n')
		if err != nil && err != io.EOF {
			return nil, err
		}
		trimmed := strings.TrimSpace(strings.TrimPrefix(line, "\xef\xbb\xbf"))
		if len(trimmed) > 0 && !strings.HasPrefix(trimmed, "#") && !strings.HasPrefix(trimmed, ";") {
			if trimmed == "RCLONE_ENCRYPT_V0:" {
				foundHeader = true
				break
			}
			if strings.HasPrefix(trimmed, "RCLONE_ENCRYPT_V") {
				return nil, errors.New("kiwasync: unsupported rclone encryption format")
			}
			return nil, errors.New("kiwasync: configuration is not encrypted with RCLONE_ENCRYPT_V0")
		}
		if err == io.EOF {
			break
		}
	}
	if !foundHeader {
		return nil, errors.New("kiwasync: missing RCLONE_ENCRYPT_V0 header")
	}

	key, err := deriveRcloneConfigKey(password)
	if err != nil {
		return nil, err
	}
	defer func() {
		for i := range key {
			key[i] = 0
		}
	}()

	dec := base64.NewDecoder(base64.StdEncoding, reader)
	box, err := io.ReadAll(dec)
	if err != nil {
		return nil, fmt.Errorf("kiwasync: invalid base64 payload: %w", err)
	}
	if len(box) < 24+secretbox.Overhead {
		return nil, errors.New("kiwasync: encrypted configuration data too short")
	}

	var nonce [24]byte
	copy(nonce[:], box[:24])
	out, ok := secretbox.Open(nil, box[24:], &nonce, &key)
	if !ok {
		return nil, errors.New("kiwasync: incorrect password or corrupted configuration")
	}
	return out, nil
}

// RcloneEncryptConfigBytes encrypts plaintext INI bytes using official RCLONE_ENCRYPT_V0: format
// compatible with desktop rclone without mutating global configKey state.
func RcloneEncryptConfigBytes(plaintext []byte, password string) ([]byte, error) {
	key, err := deriveRcloneConfigKey(password)
	if err != nil {
		return nil, err
	}
	defer func() {
		for i := range key {
			key[i] = 0
		}
	}()

	var nonce [24]byte
	if _, err := io.ReadFull(rand.Reader, nonce[:]); err != nil {
		return nil, err
	}

	var buf bytes.Buffer
	_, _ = buf.WriteString("# Encrypted rclone configuration File\n\nRCLONE_ENCRYPT_V0:\n")
	enc := base64.NewEncoder(base64.StdEncoding, &buf)
	if _, err := enc.Write(nonce[:]); err != nil {
		return nil, err
	}
	sealed := secretbox.Seal(nil, plaintext, &nonce, &key)
	if _, err := enc.Write(sealed); err != nil {
		return nil, err
	}
	if err := enc.Close(); err != nil {
		return nil, err
	}
	buf.WriteByte('\n')
	return buf.Bytes(), nil
}

// RcloneValidateConfigBytes validates plaintext INI bytes using goconfig (same parser as rclone).
func RcloneValidateConfigBytes(plaintext []byte) error {
	if _, err := goconfig.LoadFromReader(bytes.NewReader(plaintext)); err != nil {
		return fmt.Errorf("kiwasync: invalid rclone INI syntax: %w", err)
	}
	return nil
}
