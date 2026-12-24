package main

import (
	"errors"
	"os"
	"strings"
	"time"
)

// Config целиком берётся из переменных окружения (см. server/.env.example).
type Config struct {
	Listen         string // публичный API, наружу его отдаёт Caddy
	ListenInternal string // только для Synapse внутри сети Docker
	DBPath         string
	FamilyName     string

	ServerName   string // домен в идентификаторах пользователей
	PublicURL    string // https://chat.example.ru
	SynapseURL   string // http://synapse:8008
	SharedSecret string // registration_shared_secret из homeserver.yaml

	TURNHost   string
	TURNSecret string
	TURNTTL    time.Duration
	TURNTLS443 bool

	APNSKeyPath  string
	APNSKeyID    string
	APNSTeamID   string
	BundleID     string
	APNSProdURL  string
	APNSSandbox  string
	InviteTTL    time.Duration
	ApprovalTTL  time.Duration
	RingDuration time.Duration
	AndroidURL   string // папка релиза с android.json и APK
	KlipyKey     string // ключ базы гифок, пусто: поиска гифок нет
}

func env(key, def string) string {
	if v := strings.TrimSpace(os.Getenv(key)); v != "" {
		return v
	}
	return def
}

func loadConfig() (Config, error) {
	c := Config{
		Listen:         env("GATE_LISTEN", ":8080"),
		ListenInternal: env("GATE_LISTEN_INTERNAL", ":8081"),
		DBPath:         env("GATE_DB", "/data/gate.db"),
		FamilyName:     env("FAMILY_NAME", "Рядом"),
		ServerName:     env("MATRIX_SERVER_NAME", ""),
		PublicURL:      strings.TrimRight(env("PUBLIC_URL", ""), "/"),
		SynapseURL:     strings.TrimRight(env("SYNAPSE_URL", "http://synapse:8008"), "/"),
		SharedSecret:   env("SYNAPSE_SHARED_SECRET", ""),
		AndroidURL:     strings.TrimRight(env("ANDROID_RELEASE_URL", "https://github.com/shteinmiller052-lgtm/Ryadom-/releases/download/android"), "/") + "/",
		KlipyKey:       env("KLIPY_KEY", ""),
		TURNHost:       env("TURN_HOST", ""),
		TURNSecret:     env("TURN_SECRET", ""),
		TURNTTL:        12 * time.Hour,
		TURNTLS443:     env("TURN_TLS_443", "true") == "true",
		APNSKeyPath:    env("APNS_KEY_PATH", ""),
		APNSKeyID:      env("APNS_KEY_ID", ""),
		APNSTeamID:     env("APNS_TEAM_ID", ""),
		BundleID:       env("IOS_BUNDLE_ID", ""),
		APNSProdURL:    env("APNS_PROD_URL", "https://api.push.apple.com"),
		APNSSandbox:    env("APNS_SANDBOX_URL", "https://api.sandbox.push.apple.com"),
		InviteTTL:      48 * time.Hour,
		ApprovalTTL:    24 * time.Hour,
		RingDuration:   45 * time.Second,
	}
	for k, v := range map[string]string{
		"MATRIX_SERVER_NAME": c.ServerName, "PUBLIC_URL": c.PublicURL,
		"SYNAPSE_SHARED_SECRET": c.SharedSecret, "TURN_HOST": c.TURNHost, "TURN_SECRET": c.TURNSecret,
	} {
		if v == "" {
			return c, errors.New("не задана переменная " + k)
		}
	}
	return c, nil
}
