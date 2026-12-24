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
	"net/url"
	"os"
	"path/filepath"
	"slices"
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
	rooms   map[string][]string // комната -> участники, у групп адрес начинается с «!g»
	devices map[string][]string
	media   map[string]string // номер файла -> кто загрузил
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
		case strings.HasSuffix(r.URL.Path, "/devices"):
			u, list := strings.Split(r.URL.Path, "/")[5], []Device{}
			for _, d := range w.devices[u] {
				list = append(list, Device{DeviceID: d})
			}
			writeJSON(rw, 200, map[string]any{"devices": list})
		case strings.Contains(r.URL.Path, "/v1/media/x.test/"):
			id := strings.Split(r.URL.Path, "/")[6]
			if w.media[id] == "" {
				writeJSON(rw, 404, map[string]string{"errcode": "M_NOT_FOUND"})
				return
			}
			writeJSON(rw, 200, map[string]any{"media_info": map[string]any{"user_id": w.media[id]}})
			if r.Method == "DELETE" {
				delete(w.media, id)
			}
		case strings.HasSuffix(r.URL.Path, "/register") && r.Method == "GET":
			writeJSON(rw, 200, map[string]string{"nonce": "n"})
		case strings.HasSuffix(r.URL.Path, "/register"):
			writeJSON(rw, 200, map[string]string{"access_token": "svc"})
		case strings.HasSuffix(r.URL.Path, "/joined_rooms"):
			rooms := []string{}
			for id, people := range w.rooms {
				if slices.Contains(people, strings.Split(r.URL.Path, "/")[5]) {
					rooms = append(rooms, id)
				}
			}
			writeJSON(rw, 200, map[string]any{"joined_rooms": rooms})
		case strings.Contains(r.URL.Path, "/v1/rooms/"):
			id := strings.Split(r.URL.Path, "/")[5]
			name := ""
			if strings.HasPrefix(id, "!g") {
				name = "Группа"
			}
			writeJSON(rw, 200, map[string]any{"name": name, "members": w.rooms[id]})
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
	by := "console"
	if !auto {
		w.mu.Lock()
		by = w.users[adminToken]
		w.mu.Unlock()
	}
	inv, err := w.app.createInvite(by, InviteRequest{DisplayName: name, Role: role}, auto)
	if err != nil {
		w.t.Fatal(err)
	}
	p := newPhone()
	st, c := w.call("POST", "/gate/v1/invites/claim", "", ClaimRequest{tokenOf(inv.Link), inv.Code, p.pub(), "iPhone", "05-17", "", false})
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
		return w.call("POST", "/gate/v1/invites/claim", "", ClaimRequest{tok, code, ph.pub(), "iPhone", "05-17", "", false})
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
		st, b := w.call("POST", "/gate/v1/invites/claim", "", ClaimRequest{tokenOf(inv.Link), wrong, p.pub(), "x", "05-17", "", false})
		if i < maxCodeAttempts-1 {
			w.want(403, st, b)
		} else {
			w.want(410, st, b)
		}
	}
	st, b := w.call("POST", "/gate/v1/invites/claim", "", ClaimRequest{tokenOf(inv.Link), inv.Code, p.pub(), "x", "05-17", "", false})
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
	st, b := w.call("POST", "/gate/v1/invites/claim", "", ClaimRequest{tokenOf(inv.Link), inv.Code, p.pub(), "x", "", "", false})
	w.want(422, st, b)
	st, b = w.call("POST", "/gate/v1/invites/claim", "", ClaimRequest{tokenOf(inv.Link), inv.Code, p.pub(), "x", "1960-03-08", "", false})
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
		return w.call("POST", "/gate/v1/invites/claim", "", ClaimRequest{tokenOf(i.Link), i.Code, p.pub(), "x", "05-17", "", false})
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
		st, b := w.call("POST", "/gate/v1/invites/claim", "", ClaimRequest{"x", "1", newPhone().pub(), "x", "05-17", "", false})
		if i < 3 {
			w.want(410, st, b)
		} else {
			w.want(429, st, b)
		}
	}
}

func TestOwnName(t *testing.T) {
	w := newWorld(t)
	admin, adminID := w.join("Админ", "admin", "")
	inv, _ := w.app.createInvite(adminID, InviteRequest{DisplayName: "сосед Коля"}, false)
	p := newPhone()
	claim := func(code, birthday, name string) (int, map[string]any) {
		return w.call("POST", "/gate/v1/invites/claim", "", ClaimRequest{tokenOf(inv.Link), code, p.pub(), "x", birthday, name, true})
	}
	wrong := "000000"
	if inv.Code == wrong {
		wrong = "111111"
	}
	st, b := claim(wrong, "", "Админ")
	w.want(403, st, b) // без верного кода не видно, что имя занято
	st, b = claim(inv.Code, "", "")
	w.want(422, st, b)
	if b["code"] != "name_required" {
		t.Fatal(b)
	}
	for _, name := range []string{"админ", " Aдмин ", "А д м и н"} { // первая буква второго имени латинская
		st, b = claim(inv.Code, "", name)
		w.want(409, st, b)
	}
	for _, name := range []string{"   ", "\u200d", "Ко\u202eля", strings.Repeat("я", 41)} {
		st, b = claim(inv.Code, "", name)
		if st == 200 || st == 422 && b["code"] != "name_required" {
			t.Fatalf("%q: %d %v", name, st, b)
		}
	}
	st, b = claim(inv.Code, "", "Николай  Котов")
	w.want(422, st, b)
	if b["code"] != "birthday_required" {
		t.Fatal(b)
	}
	st, c := claim(inv.Code, "05-17", "Николай  Котов")
	w.want(200, st, c)
	if c["displayName"] != "Николай Котов" {
		t.Fatal(c)
	}
	st, b = w.call("GET", "/gate/v1/admin/claims", admin, nil)
	w.want(200, st, b)
	got := b["list"].([]any)[0].(map[string]any)
	if got["chosenName"] != "Николай Котов" || got["note"] != "сосед Коля" || got["displayName"] != "Николай Котов (сосед Коля)" {
		t.Fatal(got)
	}
	// Имя занято, пока заявка ждёт.
	other, _ := w.app.createInvite(adminID, InviteRequest{}, false)
	st, b = w.call("POST", "/gate/v1/invites/claim", "", ClaimRequest{tokenOf(other.Link), other.Code, newPhone().pub(), "x", "05-17", "николай котов", true})
	w.want(409, st, b)
	id := c["claimId"].(string)
	st, b = w.call("POST", "/gate/v1/admin/claims/"+id+"/approve", admin, nil)
	w.want(200, st, b)
	st, cr := w.call("POST", "/gate/v1/claims/"+id+"/redeem", "", p.sign(id, "redeem", time.Now().Unix()))
	w.want(200, st, cr)
	if cr["displayName"] != "Николай Котов" {
		t.Fatal(cr)
	}
	uid := cr["userId"].(string)
	w.mu.Lock()
	w.users["kolya"] = uid
	w.mu.Unlock()

	// Смена имени: занятое нельзя, своё в другом написании можно.
	st, b = w.call("PUT", "/gate/v1/me/name", "kolya", map[string]string{"displayName": "АДМИН"})
	w.want(409, st, b)
	st, b = w.call("PUT", "/gate/v1/me/name", "kolya", map[string]string{"displayName": "николай котов"})
	w.want(200, st, b)
	st, b = w.call("PUT", "/gate/v1/me/name", "kolya", map[string]string{"displayName": "Кот 🐈"})
	w.want(200, st, b)
	if b["displayName"] != "Кот 🐈" || b["canRename"] != true {
		t.Fatal(b)
	}
	st, b = w.call("GET", "/gate/v1/me", "kolya", nil)
	w.want(200, st, b)
	if b["displayName"] != "Кот 🐈" {
		t.Fatal(b)
	}
	st, b = w.call("PUT", "/gate/v1/me/name", "", map[string]string{"displayName": "Кто-то"})
	w.want(401, st, b)

	// Второй телефон: имя не спрашивают, и берётся нынешнее, а не то, что было при приглашении.
	second, _ := w.app.createInvite(adminID, InviteRequest{UserID: uid}, false)
	st, b = w.call("PUT", "/gate/v1/me/name", "kolya", map[string]string{"displayName": "Коля"})
	w.want(200, st, b)
	p2 := newPhone()
	st, c = w.call("POST", "/gate/v1/invites/claim", "", ClaimRequest{tokenOf(second.Link), second.Code, p2.pub(), "x", "", "", true})
	w.want(200, st, c)
	id = c["claimId"].(string)
	st, b = w.call("POST", "/gate/v1/admin/claims/"+id+"/approve", admin, nil)
	w.want(200, st, b)
	st, cr = w.call("POST", "/gate/v1/claims/"+id+"/redeem", "", p2.sign(id, "redeem", time.Now().Unix()))
	w.want(200, st, cr)
	if cr["displayName"] != "Коля" || cr["userId"] != uid || cr["newDevice"] != true {
		t.Fatal(cr)
	}
}

// База, созданная прежней версией, открывается, и старое приложение без выбора имени входит как раньше.
func TestOldDatabaseAndOldApp(t *testing.T) {
	path := t.TempDir() + "/old.db"
	s, err := openStore(path)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(`ALTER TABLE claims DROP COLUMN display_name`); err != nil {
		t.Fatal(err)
	}
	s.db.Close()
	if s, err = openStore(path); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(`SELECT display_name FROM claims`); err != nil {
		t.Fatal(err)
	}
	s.db.Close()

	w := newWorld(t)
	w.join("Админ", "admin", "")
	inv, _ := w.app.createInvite("console", InviteRequest{DisplayName: "Тётя Оля"}, false)
	st, b := w.call("POST", "/gate/v1/invites/claim", "", map[string]string{"token": tokenOf(inv.Link), "code": inv.Code, "publicKey": newPhone().pub(), "deviceModel": "x", "birthday": "05-17"})
	w.want(200, st, b)
	if b["displayName"] != "Тётя Оля" {
		t.Fatal(b)
	}
}

// Новый человек входит по ссылке и коду сразу, а новый телефон и новый администратор ждут решения.
func TestWhoWaitsForApproval(t *testing.T) {
	w := newWorld(t)
	admin, adminID := w.join("Админ", "admin", "")
	enter := func(r InviteRequest, name string) (phone, map[string]any) {
		st, inv := w.call("POST", "/gate/v1/admin/invites", admin, r)
		w.want(200, st, inv)
		p := newPhone()
		st, c := w.call("POST", "/gate/v1/invites/claim", "", ClaimRequest{tokenOf(inv["link"].(string)), inv["code"].(string), p.pub(), "x", "05-17", name, true})
		w.want(200, st, c)
		return p, c
	}
	p, c := enter(InviteRequest{DisplayName: "сосед Коля", Role: "member"}, "Кот")
	if c["status"] != "approved" {
		t.Fatal(c)
	}
	id := c["claimId"].(string)
	st, cr := w.call("POST", "/gate/v1/claims/"+id+"/redeem", "", p.sign(id, "redeem", time.Now().Unix()))
	w.want(200, st, cr)
	w.mu.Lock()
	w.users["kot"] = cr["userId"].(string)
	w.mu.Unlock()
	for token, note := range map[string]any{admin: "сосед Коля", "kot": nil} { // пометку видит только администратор
		st, b := w.call("GET", "/gate/v1/members", token, nil)
		w.want(200, st, b)
		for _, m := range b["list"].([]any) {
			if m := m.(map[string]any); m["displayName"] == "Кот" && m["note"] != note {
				t.Fatal(token, m)
			}
		}
	}
	for _, r := range []InviteRequest{{UserID: adminID}, {UserID: cr["userId"].(string)}, {DisplayName: "Второй", Role: "admin"}} {
		p, c := enter(r, "Имя "+r.Role)
		id := c["claimId"].(string)
		st, b := w.call("POST", "/gate/v1/claims/"+id+"/redeem", "", p.sign(id, "redeem", time.Now().Unix()))
		if c["status"] != "pending" || st != 409 {
			t.Fatal(r, c, st, b)
		}
	}
}

// Кнопка на странице приглашения ведёт на последнюю версию и переживает недоступность GitHub.
func TestAndroidDownload(t *testing.T) {
	answer, status := `{"build":12,"apk":"Ryadom-12.apk"}`, 200
	hub := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(status)
		io.WriteString(w, answer)
	}))
	defer hub.Close()
	r := newRelease(hub.URL + "/")
	get := func() (int, string) {
		w := httptest.NewRecorder()
		r.download(w, httptest.NewRequest("GET", "/gate/v1/android", nil))
		return w.Code, w.Header().Get("Location")
	}
	status = 500
	if code, _ := get(); code != 502 {
		t.Fatal(code)
	}
	status = 200
	if code, to := get(); code != 302 || to != hub.URL+"/Ryadom-12.apk" {
		t.Fatal(code, to)
	}
	for _, bad := range []string{`{"apk":"../../evil.apk"}`, `{"apk":"https://evil/x.apk"}`, `{`} { // остаётся прошлый ответ
		answer, r.next = bad, time.Time{}
		if code, to := get(); code != 302 || to != hub.URL+"/Ryadom-12.apk" {
			t.Fatal(bad, code, to)
		}
	}
}

func (w *world) people(token string) map[string]map[string]any {
	w.t.Helper()
	st, b := w.call("GET", "/gate/v1/members", token, nil)
	w.want(200, st, b)
	out := map[string]map[string]any{}
	for _, m := range b["list"].([]any) {
		m := m.(map[string]any)
		out[m["displayName"].(string)] = m
	}
	return out
}

// Каждый видит только своих, а найти чужого можно лишь по точному короткому имени.
func TestContactsAndSearch(t *testing.T) {
	w := newWorld(t)
	admin, adminID := w.join("Админ", "admin", "")
	mama, _ := w.join("Мама", "member", admin)
	papa, papaID := w.join("Папа", "member", admin)

	// Приглашает любой, и связь получается взаимной.
	st, inv := w.call("POST", "/gate/v1/invites", mama, map[string]string{"note": "подруга", "role": "admin", "userId": papaID})
	w.want(200, st, inv)
	st, b := w.call("GET", "/gate/v1/invites", papa, nil)
	if w.want(200, st, b); len(b["list"].([]any)) != 0 {
		t.Fatal("чужие приглашения видны", b)
	}
	w.call("DELETE", "/gate/v1/invites/"+inv["id"].(string), papa, nil) // чужое не отменить
	p := newPhone()
	st, c := w.call("POST", "/gate/v1/invites/claim", "", ClaimRequest{tokenOf(inv["link"].(string)), inv["code"].(string), p.pub(), "x", "05-17", "Папа", true})
	w.want(200, st, c) // тёзка из другого круга не мешает
	id := c["claimId"].(string)
	st, cr := w.call("POST", "/gate/v1/claims/"+id+"/redeem", "", p.sign(id, "redeem", time.Now().Unix()))
	if w.want(200, st, cr); cr["role"] != "member" || cr["userId"] == papaID {
		t.Fatal(cr)
	}
	friend := cr["userId"].(string)
	w.mu.Lock()
	w.users["friend"] = friend
	w.mu.Unlock()
	if m := w.people(mama); len(m) != 3 || m["Папа"]["userId"] != friend || m["Папа"]["note"] != "подруга" {
		t.Fatal(m)
	}
	if m := w.people("friend"); len(m) != 3 || m["Мама"]["note"] != nil || m["Админ"]["role"] != "admin" {
		t.Fatal(m)
	}
	if m := w.people(admin); len(m) != 3 || m["Папа"]["userId"] != papaID {
		t.Fatal(m)
	}

	// Короткое имя.
	set := func(token, name string) int {
		st, _ := w.call("PUT", "/gate/v1/me/username", token, map[string]string{"username": name})
		return st
	}
	for _, bad := range []string{"", "abc", "1abcd", "мама", "ma ma", "ma-ma", strings.Repeat("a", 33)} {
		w.want(400, set(mama, bad), bad)
	}
	w.want(409, set(mama, "Admin"), "служебное имя")
	w.want(200, set(papa, "@Papa_77"), "")
	w.want(200, set(papa, "papa_77"), "своё ещё раз")
	w.want(409, set("friend", "PAPA_77"), "занятое")
	find := func(token, name string) (int, map[string]any) {
		return w.call("GET", "/gate/v1/people?username="+url.QueryEscape(name), token, nil)
	}
	for _, miss := range []string{"papa_7", "papa%", "", "Папа"} {
		st, b = find("friend", miss)
		w.want(404, st, b)
	}
	st, b = find("friend", "@PAPA_77")
	if w.want(200, st, b); b["userId"] != papaID || b["isContact"] != false || b["birthday"] != nil {
		t.Fatal(b)
	}

	st, b = w.call("POST", "/gate/v1/people", "friend", map[string][]string{"ids": {adminID, "@net:x.test"}})
	if w.want(200, st, b); len(b["list"].([]any)) != 1 || b["list"].([]any)[0].(map[string]any)["displayName"] != "Админ" {
		t.Fatal(b)
	}

	// Писать найденному можно сразу, а звонить только тому, кто у звонящего в контактах.
	ring := func(token, to string) int {
		st, _ := w.call("POST", "/gate/v1/calls", token, map[string]any{"id": randomID(20), "to": to})
		return st
	}
	w.want(403, ring("friend", papaID), "звонок не из контактов")

	// Добавление одностороннее, день рождения виден только взаимным контактам.
	st, b = w.call("PUT", "/gate/v1/contacts/"+papaID, "friend", nil)
	w.want(200, st, b)
	if m := w.people("friend"); m["Папа"] == nil || len(m) != 3 { // сам человек тоже «Папа», поэтому имён три
		t.Fatal(m)
	}
	st, b = w.call("GET", "/gate/v1/members", "friend", nil)
	for _, x := range b["list"].([]any) {
		if x := x.(map[string]any); x["userId"] == papaID && x["birthday"] != "" {
			t.Fatal("день рождения виден незнакомцу", x)
		}
	}
	w.want(200, ring("friend", papaID), "звонок контакту")
	w.want(403, ring(papa, friend), "обратный звонок не из контактов")
	if m := w.people(papa); len(m) != 2 {
		t.Fatal(m)
	}
	st, b = w.call("PUT", "/gate/v1/contacts/"+friend, papa, nil)
	w.want(200, st, b)
	st, b = w.call("DELETE", "/gate/v1/contacts/"+adminID, papa, nil)
	if w.want(409, st, b); b["code"] != "admin_contact" && b["error"] != "admin_contact" {
		t.Fatal(b)
	}
	// Администратор есть у каждого, хотя friend его не добавлял. Звонить и видеть «в сети» можно в обе стороны, а список администратора остаётся своим.
	if m := w.people(papa); m["Админ"] == nil {
		t.Fatal(m)
	}
	st, b = w.call("POST", "/gate/v1/people", "friend", map[string][]string{"ids": {adminID}})
	if w.want(200, st, b); b["list"].([]any)[0].(map[string]any)["isContact"] != true {
		t.Fatal(b)
	}
	w.want(200, ring("friend", adminID), "звонок администратору")
	w.want(200, ring(admin, friend), "звонок от администратора")
	for token, ask := range map[string]string{"friend": adminID, admin: friend} {
		st, b = w.call("POST", "/gate/v1/presence", token, map[string]any{"active": true, "ask": []string{ask}})
		if w.want(200, st, b); len(b["people"].([]any)) != 1 {
			t.Fatal(b)
		}
	}
	if m := w.people(admin); len(m) != 3 || m["Папа"]["userId"] != papaID {
		t.Fatal(m)
	}
	st, b = w.call("PUT", "/gate/v1/contacts/@net:x.test", papa, nil)
	w.want(404, st, b)
	st, b = w.call("PUT", "/gate/v1/contacts/"+papaID, papa, nil)
	w.want(400, st, b)

	// Всех видит только администратор. Удалённый не находится, его имя никому не достаётся, а его приглашения гаснут.
	st, b = w.call("GET", "/gate/v1/admin/members", mama, nil)
	w.want(403, st, b)
	st, b = w.call("GET", "/gate/v1/admin/members", admin, nil)
	if w.want(200, st, b); len(b["list"].([]any)) != 4 {
		t.Fatal(b)
	}
	st, late := w.call("POST", "/gate/v1/invites", papa, map[string]string{})
	w.want(200, st, late)
	st, b = w.call("DELETE", "/gate/v1/admin/members/"+papaID, admin, nil)
	w.want(200, st, b)
	st, b = find("friend", "papa_77")
	w.want(404, st, b)
	w.want(409, set("friend", "papa_77"), "имя удалённого")
	st, b = w.call("POST", "/gate/v1/invites/claim", "", ClaimRequest{tokenOf(late["link"].(string)), late["code"].(string), p.pub(), "x", "05-17", "Кто-то", true})
	w.want(410, st, b)

	w.app.search.max = 1
	if st, _ = find(mama, "nobody"); st != 404 && st != 429 {
		t.Fatal(st)
	}
	st, b = find(mama, "nobody")
	w.want(429, st, b)
	for range maxOpenInvites {
		w.call("POST", "/gate/v1/invites", mama, map[string]string{})
	}
	st, b = w.call("POST", "/gate/v1/invites", mama, map[string]string{})
	w.want(400, st, b)
}

// После обновления остаются приглашённые и те, с кем уже есть личный чат; соседи по группе контактами не становятся.
func TestCarryOver(t *testing.T) {
	w := newWorld(t)
	admin, _ := w.join("Админ", "admin", "")
	mama, mamaID := w.join("Мама", "member", admin)
	_, papaID := w.join("Папа", "member", admin)
	_, olyaID := w.join("Оля", "member", admin)
	if _, err := w.app.store.db.Exec(`DELETE FROM contacts`); err != nil {
		t.Fatal(err)
	}
	w.mu.Lock()
	w.rooms = map[string][]string{"!d1": {mamaID, papaID}, "!g1": {mamaID, olyaID}, "!d2": {mamaID, "@gone:x.test"}}
	w.mu.Unlock()
	for range 2 {
		if err := w.app.carryOver(t.Context()); err != nil {
			t.Fatal(err)
		}
	}
	if m := w.people(mama); len(m) != 3 || m["Админ"] == nil || m["Папа"] == nil {
		t.Fatal(m)
	}
	if m := w.people(admin); len(m) != 4 {
		t.Fatal(m)
	}
	// Второй раз ничего не возвращается: удалённый контакт остаётся удалённым.
	w.call("DELETE", "/gate/v1/contacts/"+papaID, mama, nil)
	if err := w.app.carryOver(t.Context()); err != nil {
		t.Fatal(err)
	}
	if m := w.people(mama); m["Папа"] != nil {
		t.Fatal(m)
	}
}

func TestMediaDeletedOnlyWhenEveryPhoneSavedIt(t *testing.T) {
	w := newWorld(t)
	mom, momID := w.join("Мама", "admin", "")
	son, sonID := w.join("Сын", "member", mom)
	stranger, strangerID := w.join("Чужой", "member", mom)
	w.mu.Lock()
	w.devices = map[string][]string{momID: {"DEV-" + momID}, sonID: {"DEV-" + sonID, "TABLET"}, strangerID: {"DEV-" + strangerID}}
	w.media = map[string]string{"photo": momID, "small": momID, "group": momID}
	w.mu.Unlock()
	alive := func(id string) bool { w.mu.Lock(); defer w.mu.Unlock(); return w.media[id] != "" }
	sent := func(token, to string, ids ...string) int {
		st, _ := w.call("POST", "/gate/v1/media/sent", token, map[string]any{"to": to, "ids": ids})
		return st
	}
	saved := func(token string, ids ...string) int {
		st, _ := w.call("POST", "/gate/v1/media/saved", token, map[string]any{"ids": ids})
		return st
	}
	check := func(what string, ok bool) {
		t.Helper()
		if !ok {
			t.Fatal(what)
		}
	}
	// Чужой не может объявить чужой файл своим и стереть его.
	check("чужой файл", sent(stranger, momID, "photo") == 404)
	check("чужое подтверждение", saved(stranger, "photo") < 300 && alive("photo"))
	// Подтверждение может прийти раньше, чем отправитель назвал получателя.
	check("сын сохранил", saved(son, "photo", "small", "group") < 300)
	check("мама отправила", sent(mom, sonID, "photo", "small") < 300 && alive("photo"))
	// Получателя нельзя подменить позже.
	check("повтор", sent(mom, strangerID, "photo") < 300)
	check("мама сохранила", saved(mom, "photo", "small", "group") < 300)
	check("планшет ещё не скачал", alive("photo"))
	w.mu.Lock()
	w.devices[sonID] = w.devices[sonID][:1]
	w.mu.Unlock()
	check("последнее подтверждение", saved(son, "photo", "small") < 300 && !alive("photo") && !alive("small"))
	check("вложение группы", alive("group"))
	foreign, _ := w.call("POST", "/gate/v1/media/delete", son, map[string]any{"ids": []string{"group"}})
	check("чужое удалить нельзя", foreign == 404 && alive("group"))
	own, _ := w.call("POST", "/gate/v1/media/delete", mom, map[string]any{"ids": []string{"group", "photo"}})
	check("своё удаляется сразу", own < 300 && !alive("group"))
	check("повтор после удаления", sent(mom, sonID, "photo") < 300 && saved(son, "photo") < 300)
	check("плохой номер", saved(son, "../users") == 400 && saved(son) == 400)
}

func TestEntryClosesWithPhoneAndPerson(t *testing.T) {
	w := newWorld(t)
	admin, _ := w.join("Админ", "admin", "")
	// enter проходит путь до пароля, но вход не подтверждает.
	enter := func(token, name string, redeem bool) (phone, string, string) {
		_, inv := w.call("POST", "/gate/v1/invites", token, map[string]string{})
		p := newPhone()
		code, c := w.call("POST", "/gate/v1/invites/claim", "", ClaimRequest{Token: tokenOf(inv["link"].(string)), Code: inv["code"].(string),
			PublicKey: p.pub(), Birthday: "05-05", DisplayName: name, AsksName: true})
		w.want(200, code, c)
		id := c["claimId"].(string)
		if !redeem {
			return p, id, ""
		}
		code, r := w.call("POST", "/gate/v1/claims/"+id+"/redeem", "", p.sign(id, "redeem", time.Now().Unix()))
		w.want(200, code, r)
		user := r["userId"].(string)
		w.mu.Lock()
		w.users["t-"+user] = user
		w.mu.Unlock()
		return p, id, user
	}
	redeem := func(p phone, id string) int {
		code, _ := w.call("POST", "/gate/v1/claims/"+id+"/redeem", "", p.sign(id, "redeem", time.Now().Unix()))
		return code
	}

	p, id, user := enter(admin, "Юра", true)
	w.want(200, redeem(p, id), "ответ потерялся: повтор разрешён")
	before := w.created[user]
	code, b := w.call("DELETE", "/gate/v1/admin/members/"+url.PathEscape(user)+"/devices/D", admin, nil)
	w.want(200, code, b)
	if w.created[user] != before+1 {
		t.Fatal("пароль не сменился")
	}
	w.want(409, redeem(p, id), "после отключения телефона")

	p, id, user = enter(admin, "Оля", true)
	p2, id2, _ := enter("t-"+user, "Гость", false)
	code, b = w.call("DELETE", "/gate/v1/admin/members/"+url.PathEscape(user), admin, nil)
	w.want(200, code, b)
	w.want(409, redeem(p, id), "после удаления")
	w.want(409, redeem(p2, id2), "гость удалённого, не успевший войти")
}

func TestPresenceIsForMutualContacts(t *testing.T) {
	w := newWorld(t)
	mom, momID := w.join("Мама", "admin", "")
	son, sonID := w.join("Сын", "member", mom)
	stranger, strangerID := w.join("Гость", "member", mom)
	now := time.Now()
	w.app.now = func() time.Time { return now }
	ask := func(token string, active bool, ids ...string) map[string]Seen {
		t.Helper()
		st, b := w.call("POST", "/gate/v1/presence", token, map[string]any{"active": active, "ask": ids})
		w.want(200, st, b)
		out := map[string]Seen{}
		for _, one := range b["people"].([]any) {
			p := one.(map[string]any)
			out[p["userId"].(string)] = Seen{p["userId"].(string), p["online"].(bool), int64(p["lastSeen"].(float64))}
		}
		return out
	}
	check := func(what string, ok bool) {
		t.Helper()
		if !ok {
			t.Fatal(what)
		}
	}
	check("ещё не появлялся", ask(mom, true, sonID)[sonID] == Seen{sonID, false, 0})
	came := now
	check("сын видит маму", ask(son, true, momID, strangerID)[momID] == Seen{momID, true, came.Unix()})
	check("мама видит сына", ask(mom, true, sonID)[sonID].Online)
	// Незнакомые друг другу и добавленные только с одной стороны статуса не видят.
	check("чужой", len(ask(son, true, strangerID)) == 0)
	st, b := w.call("PUT", "/gate/v1/contacts/"+sonID, stranger, nil)
	w.want(200, st, b)
	check("одностороннее добавление", len(ask(stranger, true, sonID)) == 0 && len(ask(son, true, strangerID)) == 0)

	now = now.Add(10 * time.Second)
	ask(son, false)
	check("закрыл приложение", ask(mom, true, sonID)[sonID] == Seen{sonID, false, now.Unix()})
	left := now
	now = now.Add(time.Hour)
	ask(son, false) // фоновая работа времени не меняет
	check("был час назад", ask(mom, true, sonID)[sonID] == Seen{sonID, false, left.Unix()})
	ask(son, true)
	now = now.Add(2 * time.Minute)
	check("пропал без прощания", !ask(mom, true, sonID)[sonID].Online)
	st, _ = w.call("POST", "/gate/v1/presence", "nobody", map[string]any{"active": true})
	check("без входа", st == 401)
}
