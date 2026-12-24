package main

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/sha1"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"sync"
	"time"
)

// Synapse — клиент служебного API. Наружу /_synapse/admin закрыт в Caddy.
type Synapse struct {
	base, serverName, secret string
	http                     *http.Client
	store                    *Store
	mu                       sync.Mutex
}

type synapseError struct {
	Status  int
	ErrCode string `json:"errcode"`
	Msg     string `json:"error"`
}

func (e *synapseError) Error() string {
	return fmt.Sprintf("synapse %d %s: %s", e.Status, e.ErrCode, e.Msg)
}

func (s *Synapse) do(ctx context.Context, method, path, token string, in, out any) error {
	var body io.Reader
	if in != nil {
		b, err := json.Marshal(in)
		if err != nil {
			return err
		}
		body = bytes.NewReader(b)
	}
	req, err := http.NewRequestWithContext(ctx, method, s.base+path, body)
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	res, err := s.http.Do(req)
	if err != nil {
		return err
	}
	defer res.Body.Close()
	data, err := io.ReadAll(io.LimitReader(res.Body, 4<<20))
	if err != nil {
		return err
	}
	if res.StatusCode/100 != 2 {
		e := &synapseError{Status: res.StatusCode}
		_ = json.Unmarshal(data, e)
		return e
	}
	if out != nil {
		return json.Unmarshal(data, out)
	}
	return nil
}

type whoami struct {
	UserID   string `json:"user_id"`
	DeviceID string `json:"device_id"`
}

// Whoami спрашивает Synapse при каждом запросе: отозванное устройство теряет доступ сразу.
func (s *Synapse) Whoami(ctx context.Context, token string) (whoami, error) {
	var w whoami
	err := s.do(ctx, "GET", "/_matrix/client/v3/account/whoami", token, nil, &w)
	return w, err
}

// admin при первом запуске заводит служебную учётную запись и хранит только её токен.
func (s *Synapse) admin(ctx context.Context) (string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if t := s.store.get("synapse_admin_token"); t != "" {
		return t, nil
	}
	var n struct {
		Nonce string `json:"nonce"`
	}
	if err := s.do(ctx, "GET", "/_synapse/admin/v1/register", "", nil, &n); err != nil {
		return "", err
	}
	user, pass := "gate-"+randomID(8), randomID(32)
	mac := hmac.New(sha1.New, []byte(s.secret))
	mac.Write([]byte(n.Nonce + "\x00" + user + "\x00" + pass + "\x00admin"))
	var r struct {
		AccessToken string `json:"access_token"`
	}
	err := s.do(ctx, "POST", "/_synapse/admin/v1/register", "", map[string]any{
		"nonce": n.Nonce, "username": user, "password": pass, "admin": true, "mac": hex.EncodeToString(mac.Sum(nil)),
	}, &r)
	if err != nil {
		return "", err
	}
	return r.AccessToken, s.store.set("synapse_admin_token", r.AccessToken)
}

func (s *Synapse) adminDo(ctx context.Context, method, path string, in, out any) error {
	t, err := s.admin(ctx)
	if err != nil {
		return err
	}
	return s.do(ctx, method, path, t, in, out)
}

// SetPassword создаёт учётную запись или задаёт ей новый одноразовый пароль.
// Уже вошедшие устройства при этом остаются в сети.
func (s *Synapse) SetPassword(ctx context.Context, userID, displayName, password string) error {
	return s.adminDo(ctx, "PUT", "/_synapse/admin/v2/users/"+url.PathEscape(userID), map[string]any{
		"password": password, "logout_devices": false, "displayname": displayName, "admin": false,
	}, nil)
}

func (s *Synapse) ResetPassword(ctx context.Context, userID, password string) error {
	return s.adminDo(ctx, "PUT", "/_synapse/admin/v2/users/"+url.PathEscape(userID), map[string]any{"password": password, "logout_devices": false}, nil)
}

func (s *Synapse) SetName(ctx context.Context, userID, displayName string) error {
	return s.adminDo(ctx, "PUT", "/_synapse/admin/v2/users/"+url.PathEscape(userID), map[string]any{"displayname": displayName}, nil)
}

func (s *Synapse) Deactivate(ctx context.Context, userID string) error {
	return s.adminDo(ctx, "POST", "/_synapse/admin/v1/deactivate/"+url.PathEscape(userID), map[string]any{"erase": false}, nil)
}

type Device struct {
	DeviceID    string `json:"device_id"`
	DisplayName string `json:"display_name"`
	LastSeenTS  int64  `json:"last_seen_ts"`
}

func (s *Synapse) Devices(ctx context.Context, userID string) ([]Device, error) {
	var r struct {
		Devices []Device `json:"devices"`
	}
	err := s.adminDo(ctx, "GET", "/_synapse/admin/v2/users/"+url.PathEscape(userID)+"/devices", nil, &r)
	return r.Devices, err
}

func (s *Synapse) DeleteDevice(ctx context.Context, userID, deviceID string) error {
	return s.adminDo(ctx, "DELETE", "/_synapse/admin/v2/users/"+url.PathEscape(userID)+"/devices/"+url.PathEscape(deviceID), nil, nil)
}

func newSynapse(c Config, st *Store) *Synapse {
	return &Synapse{base: c.SynapseURL, serverName: c.ServerName, secret: c.SharedSecret,
		http: &http.Client{Timeout: 20 * time.Second}, store: st}
}
