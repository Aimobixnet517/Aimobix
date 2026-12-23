//go:build !has_config_key

// Aimobix local modification of anonvector/SlipNet (AGPL-3.0).
//
// Upstream reads the config-encryption key only from the compile-time
// -X main.configKey value. Aimobix additionally accepts the key at RUNTIME
// from the SLIPNET_CONFIG_KEY environment variable (and the alias
// SLIPNET_CONFIG_ENCRYPTION_KEY), so a user can paste the upstream/community
// key inside the app's SlipNet settings and open slipnet-enc:// profiles
// without rebuilding the CLI. The environment takes precedence over the
// build-time value, which itself takes precedence over nothing (keyless).
package main

import (
	"encoding/hex"
	"os"
	"strings"
)

// configKey is set via -ldflags "-X main.configKey=<hex>" at build time.
var configKey string

func configKeyBytes() []byte {
	for _, env := range []string{"SLIPNET_CONFIG_KEY", "SLIPNET_CONFIG_ENCRYPTION_KEY"} {
		if k := strings.TrimSpace(os.Getenv(env)); k != "" {
			key, err := hex.DecodeString(k)
			if err == nil && len(key) == 32 {
				return key
			}
		}
	}
	if configKey == "" {
		return nil
	}
	key, err := hex.DecodeString(configKey)
	if err != nil || len(key) != 32 {
		return nil
	}
	return key
}
