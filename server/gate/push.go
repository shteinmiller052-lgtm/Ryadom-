package main

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"sync"
	"time"
)

var errNoAPNS = errors.New("ключ APNs не настроен на сервере")

type APNSError struct {
	Status int
	Reason string `json:"reason"`
}

func (e *APNSError) Error() string { return fmt.Sprintf("APNs %d: %s", e.Status, e.Reason) }

// Gone — токен больше не действует, его надо забыть.
func (e *APNSError) Gone() bool {
	return e.Status == http.StatusGone || e.Reason == "BadDeviceToken" || e.Reason == "DeviceTokenNotForTopic"
}

type APNS struct {
	key                 *ecdsa.PrivateKey
	keyID, teamID       string
	bundle, prod, sandb string
	http                *http.Client
	mu                  sync.Mutex
	jwt                 string
	issued              time.Time
}

func newAPNS(c Config) (*APNS, error) {
	if c.APNSKeyPath == "" || c.APNSKeyID == "" || c.APNSTeamID == "" || c.BundleID == "" {
		return nil, errNoAPNS
	}
	raw, err := os.ReadFile(c.APNSKeyPath)
	if err != nil {
		return nil, err
	}
	block, _ := pem.Decode(raw)
	if block == nil {
		return nil, errors.New("файл .p8 повреждён")
	}
	k, err := x509.ParsePKCS8PrivateKey(block.Bytes)
	if err != nil {
		return nil, err
	}
	ec, ok := k.(*ecdsa.PrivateKey)
	if !ok {
		return nil, errors.New("файл .p8 содержит ключ другого типа")
	}
	return &APNS{key: ec, keyID: c.APNSKeyID, teamID: c.APNSTeamID, bundle: c.BundleID, prod: c.APNSProdURL, sandb: c.APNSSandbox,
		http: &http.Client{Timeout: 10 * time.Second}}, nil
}

// token: Apple требует обновлять JWT не чаще раза в 20 минут и не реже раза в час.
func (p *APNS) token() (string, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.jwt != "" && time.Since(p.issued) < 40*time.Minute {
		return p.jwt, nil
	}
	now := time.Now()
	enc := base64.RawURLEncoding
	body := enc.EncodeToString(fmt.Appendf(nil, `{"alg":"ES256","kid":%q}`, p.keyID)) + "." +
		enc.EncodeToString(fmt.Appendf(nil, `{"iss":%q,"iat":%d}`, p.teamID, now.Unix()))
	d := sha256.Sum256([]byte(body))
	r, s, err := ecdsa.Sign(rand.Reader, p.key, d[:])
	if err != nil {
		return "", err
	}
	sig := make([]byte, 64)
	r.FillBytes(sig[:32])
	s.FillBytes(sig[32:])
	p.jwt, p.issued = body+"."+enc.EncodeToString(sig), now
	return p.jwt, nil
}

func (p *APNS) send(ctx context.Context, token string, sandbox bool, kind string, ttl time.Duration, payload any) error {
	if p == nil {
		return errNoAPNS
	}
	jwt, err := p.token()
	if err != nil {
		return err
	}
	body, err := json.Marshal(payload)
	if err != nil {
		return err
	}
	base, topic := p.prod, p.bundle
	if sandbox {
		base = p.sandb
	}
	if kind == "voip" {
		topic += ".voip"
	}
	req, err := http.NewRequestWithContext(ctx, "POST", base+"/3/device/"+token, bytes.NewReader(body))
	if err != nil {
		return err
	}
	req.Header.Set("authorization", "bearer "+jwt)
	req.Header.Set("apns-topic", topic)
	req.Header.Set("apns-push-type", kind)
	req.Header.Set("apns-priority", "10")
	req.Header.Set("apns-expiration", fmt.Sprint(time.Now().Add(ttl).Unix()))
	res, err := p.http.Do(req)
	if err != nil {
		return err
	}
	defer res.Body.Close()
	data, _ := io.ReadAll(io.LimitReader(res.Body, 4096))
	if res.StatusCode != 200 {
		e := &APNSError{Status: res.StatusCode}
		_ = json.Unmarshal(data, e)
		return e
	}
	return nil
}

// alertPayload: только нейтральный текст. Имя и содержание подставляет сам
// телефон в Notification Service Extension после расшифровки.
func alertPayload(title, body string, badge *int, extra map[string]any) map[string]any {
	aps := map[string]any{"alert": map[string]string{"title": title, "body": body}, "sound": "default", "mutable-content": 1}
	if badge != nil {
		aps["badge"] = *badge
	}
	out := map[string]any{"aps": aps}
	for k, v := range extra {
		out[k] = v
	}
	return out
}

func (a *App) pushTo(ctx context.Context, userID, kind string, ttl time.Duration, payload any) (sent int, last error) {
	tokens, err := a.store.pushTokens(userID, kind)
	if err != nil {
		return 0, err
	}
	for _, t := range tokens {
		err := a.apns.send(ctx, t.Token, t.Sandbox, kind, ttl, payload)
		var ae *APNSError
		if errors.As(err, &ae) && ae.Gone() {
			a.store.dropToken(t.Token)
		}
		if err != nil {
			last = err
			a.log.Warn("push не доставлен", "kind", kind, "err", err)
			continue
		}
		sent++
	}
	return sent, last
}

// matrixNotify реализует Matrix Push Gateway API: сюда Synapse сообщает о новом событии.
func (a *App) matrixNotify(w http.ResponseWriter, r *http.Request) {
	var in struct {
		Notification struct {
			EventID string `json:"event_id"`
			RoomID  string `json:"room_id"`
			Counts  struct {
				Unread *int `json:"unread"`
			} `json:"counts"`
			Devices []struct {
				AppID   string `json:"app_id"`
				PushKey string `json:"pushkey"`
			} `json:"devices"`
		} `json:"notification"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&in); err != nil {
		writeJSON(w, 400, map[string]string{"error": "bad json"})
		return
	}
	n := in.Notification
	rejected := []string{}
	for _, d := range n.Devices {
		if d.AppID != a.cfg.BundleID && d.AppID != a.cfg.BundleID+".dev" {
			rejected = append(rejected, d.PushKey)
			continue
		}
		var payload map[string]any
		if n.EventID == "" { // Synapse просит обновить только счётчик
			b := 0
			if n.Counts.Unread != nil {
				b = *n.Counts.Unread
			}
			payload = map[string]any{"aps": map[string]any{"badge": b}}
		} else {
			payload = alertPayload("Рядом", "Новое сообщение", n.Counts.Unread, map[string]any{
				"kind": "message", "event_id": n.EventID, "room_id": n.RoomID})
		}
		err := a.apns.send(r.Context(), d.PushKey, d.AppID != a.cfg.BundleID, "alert", 7*24*time.Hour, payload)
		var ae *APNSError
		switch {
		case err == nil, errors.Is(err, errNoAPNS):
		case errors.As(err, &ae) && ae.Gone():
			rejected = append(rejected, d.PushKey)
		default:
			a.log.Warn("APNs временно недоступен, Synapse повторит", "err", err)
			writeJSON(w, 502, map[string]string{"error": "apns"})
			return
		}
	}
	writeJSON(w, 200, map[string]any{"rejected": rejected})
}
