package main

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

type world struct {
	t       *testing.T
	app     *App
	api     *httptest.Server
	mu      sync.Mutex
	users   map[string]string // токен -> пользователь
	created map[string]int
	pushes  []map[string]any
	headers []http.Header
	apnsBad string
}

func newWorld(t *testing.T) *world {
	w := &world{t: t, users: map[string]string{}, created: map[string]int{}}
	syn := httptest.NewServer(http.HandlerFunc(func(rw http.ResponseWriter, r *http.Request) {
		w.mu.Lock()
		defer w.mu.Unlock()
		switch {
		case strings.HasSuffix(r.URL.Path, "/whoami"):
			u := w.users[strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer ")]
			if u == "" {
				writeJSON(rw, 401, map[string]string{"errcode": "M_UNKNOWN_TOKEN"})
				return
			}
			writeJSON(rw, 200, whoami{u, "DEV-" + u})
		case strings.HasSuffix(r.URL.Path, "/register") && r.Method == "GET":
			writeJSON(rw, 200, map[string]string{"nonce": "n"})
		case strings.HasSuffix(r.URL.Path, "/register"):
			writeJSON(rw, 200, map[string]string{"access_token": "svc"})
		case r.Method == "PUT":
			w.created[strings.TrimPrefix(r.URL.Path, "/_synapse/admin/v2/users/")]++
			writeJSON(rw, 200, map[string]any{})
		default:
			writeJSON(rw, 200, map[string]any{})
		}
	}))
	apns := httptest.NewServer(http.HandlerFunc(func(rw http.ResponseWriter, r *http.Request) {
		w.mu.Lock()
		defer w.mu.Unlock()
		var p map[string]any
		json.NewDecoder(r.Body).Decode(&p)
		w.pushes, w.headers = append(w.pushes, p), append(w.headers, r.Header.Clone())
		if w.apnsBad != "" {
			writeJSON(rw, 410, map[string]string{"reason": w.apnsBad})
		}
	}))
	key, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	der, _ := x509.MarshalPKCS8PrivateKey(key)
	p8 := filepath.Join(t.TempDir(), "k.p8")
	os.WriteFile(p8, pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der}), 0o600)
	cfg := Config{DBPath: filepath.Join(t.TempDir(), "g.db"), FamilyName: "Семья", ServerName: "x.test", PublicURL: "https://chat.x.test",
		SynapseURL: syn.URL, SharedSecret: "s", TURNHost: "turn.x.test", TURNSecret: "t", TURNTTL: time.Hour, BundleID: "app.test",
		APNSKeyPath: p8, APNSKeyID: "K", APNSTeamID: "T", APNSProdURL: apns.URL, APNSSandbox: apns.URL,
		InviteTTL: time.Hour, ApprovalTTL: time.Hour, RingDuration: 300 * time.Millisecond}
	app, err := newApp(cfg)
	if err != nil {
		t.Fatal(err)
	}
	app.log = slog.New(slog.NewTextHandler(io.Discard, nil))
	app.limit.max = 1000
	w.app, w.api = app, httptest.NewServer(app.routes())
	t.Cleanup(func() {
		w.api.Close()
		time.Sleep(20 * time.Millisecond)
		syn.Close()
		apns.Close()
		app.store.db.Close()
	})
	return w
}

func (w *world) call(method, path, token string, in any) (int, map[string]any) {
	w.t.Helper()
	b, _ := json.Marshal(in)
	req, _ := http.NewRequest(method, w.api.URL+path, bytes.NewReader(b))
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	res, err := http.DefaultClient.Do(req)
	if err != nil {
		w.t.Fatal(err)
	}
	defer res.Body.Close()
	raw, _ := io.ReadAll(res.Body)
	out := map[string]any{}
	if json.Unmarshal(raw, &out) != nil {
		var l []any
		json.Unmarshal(raw, &l)
		out["list"] = l
	}
	return res.StatusCode, out
}

func (w *world) want(status, got int, body any) {
	w.t.Helper()
	if status != got {
		w.t.Fatalf("ожидался %d, получен %d: %v", status, got, body)
	}
}

type phone struct{ key *ecdsa.PrivateKey }

func newPhone() phone { k, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader); return phone{k} }
func (p phone) pub() string {
	b, _ := p.key.PublicKey.Bytes()
	return base64.StdEncoding.EncodeToString(b)
}
func (p phone) sign(id, action string, ts int64) SignedRequest {
	d := sha256.Sum256(fmt.Appendf(nil, "ryadom-claim\n%s\n%s\n%d", id, action, ts))
	s, _ := ecdsa.SignASN1(rand.Reader, p.key, d[:])
	return SignedRequest{ts, base64.StdEncoding.EncodeToString(s)}
}

func tokenOf(link string) string { return link[strings.LastIndex(link, "=")+1:] }

// join проводит человека через всю регистрацию и возвращает его токен.
func (w *world) join(name, role, adminToken string) (string, string) {
	w.t.Helper()
	auto := adminToken == ""
	inv, err := w.app.createInvite("console", InviteRequest{DisplayName: name, Role: role}, auto)
	if err != nil {
		w.t.Fatal(err)
	}
	p := newPhone()
	st, c := w.call("POST", "/gate/v1/invites/claim", "", ClaimRequest{tokenOf(inv.Link), inv.Code, p.pub(), "iPhone", "05-17"})
	w.want(200, st, c)
	id := c["claimId"].(string)
	if !auto {
		st, b := w.call("POST", "/gate/v1/admin/claims/"+id+"/approve", adminToken, nil)
		w.want(200, st, b)
	}
	st, cr := w.call("POST", "/gate/v1/claims/"+id+"/redeem", "", p.sign(id, "redeem", time.Now().Unix()))
	w.want(200, st, cr)
	tok, uid := "tok-"+name, cr["userId"].(string)
	w.mu.Lock()
	w.users[tok] = uid
	w.mu.Unlock()
	st, b := w.call("POST", "/gate/v1/claims/"+id+"/complete", tok, nil)
	w.want(200, st, b)
	st, b = w.call("POST", "/gate/v1/claims/"+id+"/redeem", "", p.sign(id, "redeem", time.Now().Unix()))
	w.want(409, st, b) // после входа заявка больше не выдаёт доступ
	return tok, uid
}

func TestStrangerCannotGetIn(t *testing.T) {
	w := newWorld(t)
	admin, _ := w.join("Админ", "admin", "")
	inv, _ := w.app.createInvite("console", InviteRequest{DisplayName: "Бабушка"}, false)
	p, thief := newPhone(), newPhone()
	claim := func(tok, code string, ph phone) (int, map[string]any) {
		return w.call("POST", "/gate/v1/invites/claim", "", ClaimRequest{tok, code, ph.pub(), "iPhone", "05-17"})
	}
	st, b := claim("нет-такого", inv.Code, p)
	w.want(410, st, b)
	st, c := claim(tokenOf(inv.Link), inv.Code, p)
	w.want(200, st, c)
	id := c["claimId"].(string)
	st, b = claim(tokenOf(inv.Link), inv.Code, thief)
	w.want(410, st, b) // ссылка одноразовая
	now := time.Now().Unix()
	st, b = w.call("POST", "/gate/v1/claims/"+id+"/redeem", "", p.sign(id, "redeem", now))
	w.want(409, st, b) // без решения администратора входа нет
	before := len(w.created)
	st, b = w.call("POST", "/gate/v1/admin/claims/"+id+"/approve", "", nil)
	w.want(401, st, b)
	st, b = w.call("POST", "/gate/v1/admin/claims/"+id+"/approve", admin, nil)
	w.want(200, st, b)
	st, b = w.call("POST", "/gate/v1/claims/"+id+"/redeem", "", thief.sign(id, "redeem", now))
	w.want(403, st, b) // чужой телефон
	st, b = w.call("POST", "/gate/v1/claims/"+id+"/redeem", "", p.sign(id, "status", now))
	w.want(403, st, b) // подпись другого действия не подходит
	st, b = w.call("POST", "/gate/v1/claims/"+id+"/redeem", "", p.sign(id, "redeem", now-3600))
	w.want(400, st, b) // старую подпись нельзя повторить
	if len(w.created) != before {
		t.Fatal("учётная запись появилась раньше времени")
	}
}

func TestCodeGuessingBurnsInvite(t *testing.T) {
	w := newWorld(t)
	inv, _ := w.app.createInvite("console", InviteRequest{DisplayName: "Дядя"}, false)
	wrong := "000000"
	if inv.Code == wrong {
		wrong = "111111"
	}
	p := newPhone()
	for i := range maxCodeAttempts {
		st, b := w.call("POST", "/gate/v1/invites/claim", "", ClaimRequest{tokenOf(inv.Link), wrong, p.pub(), "x", "05-17"})
		if i < maxCodeAttempts-1 {
			w.want(403, st, b)
		} else {
			w.want(410, st, b)
		}
	}
	st, b := w.call("POST", "/gate/v1/invites/claim", "", ClaimRequest{tokenOf(inv.Link), inv.Code, p.pub(), "x", "05-17"})
	w.want(410, st, b)
}

func TestBirthday(t *testing.T) {
	now := time.Date(2026, 12, 23, 0, 0, 0, 0, time.UTC)
	for s, ok := range map[string]bool{"05-17": true, "02-29": true, "1950-05-17": true, "1951-02-29": false, "2030-01-01": false, "13-01": false, "": false, "вчера": false} {
		if validBirthday(s, now) != ok {
			t.Error(s)
		}
	}
	w := newWorld(t)
	admin, _ := w.join("Админ", "admin", "")
	inv, _ := w.app.createInvite("console", InviteRequest{DisplayName: "Тётя"}, false)
	p := newPhone()
	st, b := w.call("POST", "/gate/v1/invites/claim", "", ClaimRequest{tokenOf(inv.Link), inv.Code, p.pub(), "x", ""})
	w.want(422, st, b)
	st, b = w.call("POST", "/gate/v1/invites/claim", "", ClaimRequest{tokenOf(inv.Link), inv.Code, p.pub(), "x", "1960-03-08"})
	w.want(200, st, b) // приглашение не сгорело
	st, b = w.call("GET", "/gate/v1/members", admin, nil)
	w.want(200, st, b)
	if b["list"].([]any)[0].(map[string]any)["birthday"] != "05-17" {
		t.Fatal(b)
	}
}

func TestExpiredRejectedRevoked(t *testing.T) {
	w := newWorld(t)
	admin, _ := w.join("Админ", "admin", "")
	p := newPhone()
	claim := func(i NewInvite) (int, map[string]any) {
		return w.call("POST", "/gate/v1/invites/claim", "", ClaimRequest{tokenOf(i.Link), i.Code, p.pub(), "x", "05-17"})
	}
	a, _ := w.app.createInvite("console", InviteRequest{DisplayName: "A"}, false)
	w.app.now = func() time.Time { return time.Now().Add(2 * time.Hour) }
	st, b := claim(a)
	w.want(410, st, b)
	w.app.now = time.Now
	c, _ := w.app.createInvite("console", InviteRequest{DisplayName: "C"}, false)
	st, b = w.call("DELETE", "/gate/v1/admin/invites/"+c.ID, admin, nil)
	w.want(200, st, b)
	st, b = claim(c)
	w.want(410, st, b)
	d, _ := w.app.createInvite("console", InviteRequest{DisplayName: "D"}, false)
	st, b = claim(d)
	w.want(200, st, b)
	id := b["claimId"].(string)
	st, b = w.call("POST", "/gate/v1/admin/claims/"+id+"/reject", admin, nil)
	w.want(200, st, b)
	st, b = w.call("POST", "/gate/v1/admin/claims/"+id+"/approve", admin, nil)
	w.want(409, st, b)
	st, b = w.call("POST", "/gate/v1/claims/"+id+"/redeem", "", p.sign(id, "redeem", time.Now().Unix()))
	w.want(409, st, b)
}

func TestRolesAndRemoval(t *testing.T) {
	w := newWorld(t)
	admin, adminID := w.join("Админ", "admin", "")
	mem, memID := w.join("Мама", "member", admin)
	st, b := w.call("POST", "/gate/v1/admin/invites", mem, InviteRequest{DisplayName: "Чужой"})
	w.want(403, st, b)
	st, b = w.call("DELETE", "/gate/v1/admin/members/"+adminID, admin, nil)
	w.want(400, st, b)
	st, b = w.call("GET", "/gate/v1/members", mem, nil)
	w.want(200, st, b)
	if len(b["list"].([]any)) != 2 {
		t.Fatal(b)
	}
	st, b = w.call("DELETE", "/gate/v1/admin/members/"+memID, admin, nil)
	w.want(200, st, b)
	st, b = w.call("GET", "/gate/v1/turn", mem, nil)
	w.want(403, st, b)
}

func (w *world) waitPush(n int) (map[string]any, http.Header) {
	w.t.Helper()
	for range 100 {
		w.mu.Lock()
		if len(w.pushes) >= n {
			p, h := w.pushes[n-1], w.headers[n-1]
			w.mu.Unlock()
			return p, h
		}
		w.mu.Unlock()
		time.Sleep(20 * time.Millisecond)
	}
	w.t.Fatalf("push №%d не пришёл", n)
	return nil, nil
}

func TestCallLifecycle(t *testing.T) {
	w := newWorld(t)
	a, aid := w.join("А", "admin", "")
	b, bid := w.join("Б", "member", a)
	c, _ := w.join("В", "member", a)
	voip, alert := strings.Repeat("ab", 32), strings.Repeat("cd", 32)
	st, r := w.call("PUT", "/gate/v1/push/voip", b, map[string]any{"token": voip})
	w.want(200, st, r)
	st, r = w.call("PUT", "/gate/v1/push/alert", b, map[string]any{"token": alert})
	w.want(200, st, r)
	start := func(id string) {
		st, r := w.call("POST", "/gate/v1/calls", a, map[string]any{"id": id, "to": bid})
		w.want(200, st, r)
	}
	// Никто не ответил: VoIP push, затем «Пропущенный».
	start("call-0000000000001")
	p, h := w.waitPush(1)
	if h.Get("apns-topic") != "app.test.voip" || h.Get("apns-push-type") != "voip" || p["from"] != aid {
		t.Fatal(p, h)
	}
	p, h = w.waitPush(2)
	if h.Get("apns-push-type") != "alert" || p["kind"] != "missed_call" {
		t.Fatal(p, h)
	}
	// Ответили: пропущенного нет, посторонний член семьи звонок не видит.
	start("call-0000000000002")
	st, r = w.call("GET", "/gate/v1/calls/call-0000000000002", c, nil)
	w.want(404, st, r)
	got := make(chan string, 1)
	go func() {
		_, r := w.call("GET", "/gate/v1/calls/call-0000000000002?known=ringing", a, nil)
		got <- fmt.Sprint(r["state"])
	}()
	time.Sleep(50 * time.Millisecond)
	st, r = w.call("POST", "/gate/v1/calls/call-0000000000002/answer", a, nil)
	w.want(400, st, r)
	st, r = w.call("POST", "/gate/v1/calls/call-0000000000002/answer", b, nil)
	w.want(200, st, r)
	if s := <-got; s != "answered" {
		t.Fatal(s)
	}
	time.Sleep(400 * time.Millisecond)
	w.mu.Lock()
	n := len(w.pushes)
	w.mu.Unlock()
	if n != 3 {
		t.Fatal("лишний push", n)
	}
	// Звонящий положил трубку раньше ответа.
	start("call-0000000000003")
	st, r = w.call("POST", "/gate/v1/calls/call-0000000000003/end", a, nil)
	w.want(200, st, r)
	if r["state"] != "missed" {
		t.Fatal(r)
	}
	st, r = w.call("POST", "/gate/v1/calls/call-0000000000003/answer", b, nil)
	w.want(409, st, r)
}

func TestMatrixPushCarriesNoContent(t *testing.T) {
	w := newWorld(t)
	send := func() *httptest.ResponseRecorder {
		body := `{"notification":{"event_id":"$e","room_id":"!r","type":"m.room.message","sender":"@s:x","sender_display_name":"СЕКРЕТ","room_name":"СЕКРЕТ","content":{"body":"СЕКРЕТ"},"counts":{"unread":3},"devices":[{"app_id":"app.test","pushkey":"aa"},{"app_id":"other","pushkey":"zz"}]}}`
		rec := httptest.NewRecorder()
		w.app.matrixNotify(rec, httptest.NewRequest("POST", "/_matrix/push/v1/notify", strings.NewReader(body)))
		return rec
	}
	rec := send()
	p, _ := w.waitPush(1)
	raw, _ := json.Marshal(p)
	if bytes.Contains(raw, []byte("СЕКРЕТ")) || !bytes.Contains(raw, []byte(`"badge":3`)) || !bytes.Contains(raw, []byte(`"mutable-content":1`)) {
		t.Fatal(string(raw))
	}
	if strings.TrimSpace(rec.Body.String()) != `{"rejected":["zz"]}` {
		t.Fatal(rec.Body.String())
	}
	w.mu.Lock()
	w.apnsBad = "Unregistered"
	w.mu.Unlock()
	if rec = send(); !strings.Contains(rec.Body.String(), `"aa"`) {
		t.Fatal(rec.Body.String())
	}
}

func TestRateLimit(t *testing.T) {
	w := newWorld(t)
	w.app.limit = &Limiter{hits: map[string][]time.Time{}, max: 3, per: time.Minute}
	for i := range 4 {
		st, b := w.call("POST", "/gate/v1/invites/claim", "", ClaimRequest{"x", "1", newPhone().pub(), "x", "05-17"})
		if i < 3 {
			w.want(410, st, b)
		} else {
			w.want(429, st, b)
		}
	}
}
