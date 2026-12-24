package main

import (
	"context"
	"encoding/json"
	"errors"
	"log/slog"
	"net"
	"net/http"
	"regexp"
	"strings"
	"sync"
	"time"
)

type App struct {
	cfg      Config
	store    *Store
	synapse  *Synapse
	apns     *APNS
	calls    *Calls
	limit    *Limiter
	search   *Limiter // поиск по короткому имени, на человека
	uploads  *Limiter // картинки стикеров, на человека
	presence *Presence
	log      *slog.Logger
	now      func() time.Time
	redeemMu sync.Mutex
	nameMu   sync.Mutex
}

type badRequest string

func (e badRequest) Error() string { return string(e) }

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func (a *App) fail(w http.ResponseWriter, err error) {
	code, status := "internal", 500
	msg := "внутренняя ошибка сервера"
	var br badRequest
	var ae *APNSError
	switch {
	case errors.As(err, &br):
		code, status, msg = "bad_request", 400, err.Error()
	case errors.Is(err, errInvite):
		code, status, msg = "invite_invalid", 410, err.Error()
	case errors.Is(err, errBirthday):
		code, status, msg = "birthday_required", 422, err.Error()
	case errors.Is(err, errNameNeeded):
		code, status, msg = "name_required", 422, err.Error()
	case errors.Is(err, errNameTaken):
		code, status, msg = "name_taken", 409, err.Error()
	case errors.Is(err, errUsernameTaken):
		code, status, msg = "username_taken", 409, err.Error()
	case errors.Is(err, errAdminContact):
		code, status, msg = "admin_contact", 409, err.Error()
	case errors.Is(err, errNotContact):
		code, status, msg = "not_contact", 403, err.Error()
	case errors.Is(err, errStickerImage):
		code, status, msg = "sticker_bad_image", 422, err.Error()
	case errors.Is(err, errStickerSize):
		code, status, msg = "sticker_too_big", 413, err.Error()
	case errors.Is(err, errStickerLast):
		code, status, msg = "sticker_last", 409, err.Error()
	case errors.Is(err, errStickerEmpty):
		code, status, msg = "sticker_empty", 409, err.Error()
	case errors.Is(err, errStickerLimit):
		code, status, msg = "sticker_limit", 409, err.Error()
	case errors.Is(err, errStickerFull):
		code, status, msg = "sticker_storage_full", 507, err.Error()
	case errors.Is(err, errTooMany):
		code, status, msg = "rate_limited", 429, err.Error()
	case errors.Is(err, errCode):
		code, status, msg = "code_wrong", 403, err.Error()
	case errors.Is(err, errSignature):
		code, status, msg = "signature", 403, err.Error()
	case errors.Is(err, errState):
		code, status, msg = "state", 409, err.Error()
	case errors.Is(err, errNotFound):
		code, status, msg = "not_found", 404, "не найдено"
	case errors.Is(err, errNoAPNS):
		code, status, msg = "apns_not_configured", 503, err.Error()
	case errors.As(err, &ae):
		code, status, msg = "apns", 502, err.Error()
	default:
		a.log.Error("ошибка", "err", err)
	}
	writeJSON(w, status, map[string]string{"code": code, "message": msg})
}

// Limiter — простое ограничение частоты по адресу для точек без входа.
type Limiter struct {
	mu   sync.Mutex
	hits map[string][]time.Time
	max  int
	per  time.Duration
}

func (l *Limiter) ok(key string) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	now := time.Now()
	if len(l.hits) > 10000 {
		l.hits = map[string][]time.Time{}
	}
	keep := l.hits[key][:0]
	for _, t := range l.hits[key] {
		if now.Sub(t) < l.per {
			keep = append(keep, t)
		}
	}
	if len(keep) >= l.max {
		l.hits[key] = keep
		return false
	}
	l.hits[key] = append(keep, now)
	return true
}

// clientIP берёт адрес, который дописал наш Caddy (последний в списке).
func clientIP(r *http.Request) string {
	if x := r.Header.Get("X-Forwarded-For"); x != "" {
		p := strings.Split(x, ",")
		return strings.TrimSpace(p[len(p)-1])
	}
	h, _, _ := net.SplitHostPort(r.RemoteAddr)
	return h
}

type session struct {
	Member
	DeviceID string
}

func decode[T any](w http.ResponseWriter, r *http.Request) (T, error) {
	var v T
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 64<<10)).Decode(&v); err != nil {
		return v, badRequest("неверный запрос")
	}
	return v, nil
}

func (a *App) authed(admin bool, h func(session, http.ResponseWriter, *http.Request) (any, error)) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		token, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
		if !ok || token == "" {
			writeJSON(w, 401, map[string]string{"code": "unauthorized", "message": "нужен вход"})
			return
		}
		who, err := a.synapse.Whoami(r.Context(), token)
		if err != nil {
			var se *synapseError
			if errors.As(err, &se) && se.Status == 401 {
				writeJSON(w, 401, map[string]string{"code": "unauthorized", "message": "доступ отозван"})
				return
			}
			a.fail(w, err)
			return
		}
		m, err := a.store.member(who.UserID)
		if err != nil || (admin && m.Role != "admin") {
			writeJSON(w, 403, map[string]string{"code": "forbidden", "message": "недостаточно прав"})
			return
		}
		a.reply(w)(h(session{m, who.DeviceID}, w, r))
	}
}

func (a *App) me(s session) any {
	return map[string]any{"userId": s.UserID, "displayName": s.DisplayName, "role": s.Role, "deviceId": s.DeviceID, "familyName": a.cfg.FamilyName, "canRename": true,
		"username": s.Username, "canInvite": true, "canStickers": true, "canGifs": a.cfg.KlipyKey != ""}
}

func (a *App) reply(w http.ResponseWriter) func(any, error) {
	return func(v any, err error) {
		if err != nil {
			a.fail(w, err)
			return
		}
		if image, ok := v.(picture); ok {
			w.Header().Set("Content-Type", "image/webp")
			w.Header().Set("Cache-Control", "private, max-age=31536000, immutable")
			_, _ = w.Write(image)
			return
		}
		if v == nil {
			v = map[string]bool{"ok": true}
		}
		writeJSON(w, 200, v)
	}
}

func (a *App) open(h func(http.ResponseWriter, *http.Request) (any, error)) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if !a.limit.ok(clientIP(r)) {
			writeJSON(w, 429, map[string]string{"code": "rate_limited", "message": "слишком много попыток, подождите минуту"})
			return
		}
		a.reply(w)(h(w, r))
	}
}

var hexToken = regexp.MustCompile(`^[0-9a-fA-F]{64,200}$`)

func (a *App) routes() http.Handler {
	m := http.NewServeMux()
	m.HandleFunc("GET /gate/v1/health", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, 200, map[string]any{"ok": true, "family": a.cfg.FamilyName, "push": a.apns != nil})
	})

	// Регистрация: единственные точки, доступные без входа.
	m.HandleFunc("POST /gate/v1/invites/claim", a.open(func(w http.ResponseWriter, r *http.Request) (any, error) {
		in, err := decode[ClaimRequest](w, r)
		if err != nil {
			return nil, err
		}
		out, err := a.claimInvite(in, clientIP(r))
		if err == nil {
			if out.Status == "pending" {
				go a.notifyAdmins("Кто-то ждёт вашего разрешения на вход")
			} else {
				go a.notify("По вашему приглашению вошёл новый человек", out.invitedBy)
			}
		}
		return out, err
	}))
	m.HandleFunc("POST /gate/v1/claims/{id}/status", a.open(func(w http.ResponseWriter, r *http.Request) (any, error) {
		in, err := decode[SignedRequest](w, r)
		if err != nil {
			return nil, err
		}
		c, err := a.verifyClaim(r.PathValue("id"), "status", in)
		if err != nil {
			return nil, err
		}
		return map[string]string{"status": c.Status}, nil
	}))
	m.HandleFunc("POST /gate/v1/claims/{id}/redeem", a.open(func(w http.ResponseWriter, r *http.Request) (any, error) {
		in, err := decode[SignedRequest](w, r)
		if err != nil {
			return nil, err
		}
		c, err := a.verifyClaim(r.PathValue("id"), "redeem", in)
		if err != nil {
			return nil, err
		}
		return a.redeemClaim(r.Context(), c)
	}))

	// Для вошедших членов семьи.
	m.HandleFunc("POST /gate/v1/claims/{id}/complete", a.authed(false, func(s session, _ http.ResponseWriter, r *http.Request) (any, error) {
		return nil, a.completeClaim(r.Context(), r.PathValue("id"), s.UserID, s.DisplayName)
	}))
	m.HandleFunc("GET /gate/v1/me", a.authed(false, func(s session, _ http.ResponseWriter, _ *http.Request) (any, error) {
		return a.me(s), nil
	}))
	m.HandleFunc("PUT /gate/v1/me/name", a.authed(false, func(s session, w http.ResponseWriter, r *http.Request) (any, error) {
		in, err := decode[struct {
			DisplayName string `json:"displayName"`
		}](w, r)
		if err != nil {
			return nil, err
		}
		if s.DisplayName, err = a.rename(r.Context(), s.UserID, in.DisplayName); err != nil {
			return nil, err
		}
		return a.me(s), nil
	}))
	m.HandleFunc("GET /gate/v1/android", newRelease(a.cfg.AndroidURL).download)
	m.HandleFunc("PUT /gate/v1/me/username", a.authed(false, func(s session, w http.ResponseWriter, r *http.Request) (any, error) {
		in, err := decode[struct {
			Username string `json:"username"`
		}](w, r)
		if err != nil {
			return nil, err
		}
		if !a.search.ok(s.UserID) { // ответ «занято» тоже подсказывает, какие имена есть
			return nil, errTooMany
		}
		if s.Username, err = a.setUsername(s.UserID, in.Username); err != nil {
			return nil, err
		}
		return a.me(s), nil
	}))

	// Контакты. Путь members остался от версий, где все видели всех.
	m.HandleFunc("GET /gate/v1/members", a.authed(false, func(s session, _ http.ResponseWriter, _ *http.Request) (any, error) {
		ms, err := a.store.contacts(s.UserID)
		if err != nil {
			return nil, err
		}
		return ms, a.addNotes(s.UserID, ms)
	}))
	m.HandleFunc("PUT /gate/v1/contacts/{user}", a.authed(false, func(s session, _ http.ResponseWriter, r *http.Request) (any, error) {
		return a.addContact(s.UserID, r.PathValue("user"))
	}))
	m.HandleFunc("DELETE /gate/v1/contacts/{user}", a.authed(false, func(s session, _ http.ResponseWriter, r *http.Request) (any, error) {
		return nil, a.dropContact(s.UserID, r.PathValue("user"))
	}))
	m.HandleFunc("GET /gate/v1/people", a.authed(false, func(s session, _ http.ResponseWriter, r *http.Request) (any, error) {
		if !a.search.ok(s.UserID) {
			return nil, errTooMany
		}
		return a.findByUsername(s.UserID, r.URL.Query().Get("username"))
	}))
	m.HandleFunc("POST /gate/v1/people", a.authed(false, func(s session, w http.ResponseWriter, r *http.Request) (any, error) {
		in, err := decode[struct {
			IDs []string `json:"ids"`
		}](w, r)
		if err != nil {
			return nil, err
		}
		return a.cards(s.UserID, in.IDs)
	}))
	m.HandleFunc("POST /gate/v1/presence", a.authed(false, func(s session, w http.ResponseWriter, r *http.Request) (any, error) {
		in, err := decode[struct {
			Active bool     `json:"active"`
			Ask    []string `json:"ask"`
		}](w, r)
		if err != nil {
			return nil, err
		}
		return a.seen(s, in.Active, in.Ask)
	}))
	m.HandleFunc("POST /gate/v1/invites", a.authed(false, func(s session, w http.ResponseWriter, r *http.Request) (any, error) {
		in, err := decode[struct {
			Note string `json:"note"`
		}](w, r)
		if err != nil {
			return nil, err
		}
		return a.invite(s.UserID, in.Note)
	}))
	m.HandleFunc("GET /gate/v1/invites", a.authed(false, func(s session, _ http.ResponseWriter, _ *http.Request) (any, error) {
		return a.openInvites(s.UserID)
	}))
	m.HandleFunc("DELETE /gate/v1/invites/{id}", a.authed(false, func(s session, _ http.ResponseWriter, r *http.Request) (any, error) {
		a.store.audit(s.UserID, "invite.revoke", r.PathValue("id"))
		_, err := a.store.db.Exec(`UPDATE invites SET status='revoked' WHERE id=? AND created_by=? AND status='open'`, r.PathValue("id"), s.UserID)
		return nil, err
	}))
	// Гифки ищет сам телефон: KLIPY запрещает вести запросы и картинки через чужой сервер. Отсюда берётся только ключ, чтобы его не было в открытом коде.
	m.HandleFunc("GET /gate/v1/gifs", a.authed(false, func(session, http.ResponseWriter, *http.Request) (any, error) {
		if a.cfg.KlipyKey == "" {
			return nil, errNotFound
		}
		return map[string]string{"provider": "klipy", "key": a.cfg.KlipyKey}, nil
	}))
	m.HandleFunc("GET /gate/v1/turn", a.authed(false, func(s session, _ http.ResponseWriter, _ *http.Request) (any, error) {
		account, _, _ := strings.Cut(strings.TrimPrefix(s.UserID, "@"), ":")
		return map[string]any{"iceServers": turnServers(a.cfg, account, a.now()), "ttl": int(a.cfg.TURNTTL.Seconds())}, nil
	}))
	m.HandleFunc("PUT /gate/v1/push/{kind}", a.authed(false, func(s session, w http.ResponseWriter, r *http.Request) (any, error) {
		in, err := decode[struct {
			Token   string `json:"token"`
			Sandbox bool   `json:"sandbox"`
		}](w, r)
		if err != nil {
			return nil, err
		}
		kind := r.PathValue("kind")
		if (kind != "voip" && kind != "alert") || !hexToken.MatchString(in.Token) {
			return nil, badRequest("неверный токен")
		}
		return nil, a.store.savePushToken(PushToken{s.UserID, s.DeviceID, kind, in.Token, in.Sandbox})
	}))
	m.HandleFunc("POST /gate/v1/push/test", a.authed(false, func(s session, _ http.ResponseWriter, r *http.Request) (any, error) {
		sent, err := a.pushTo(r.Context(), s.UserID, "alert", time.Minute,
			alertPayload("Рядом", "Проверка: уведомления работают", nil, map[string]any{"kind": "test"}))
		if sent == 0 && err == nil {
			return nil, badRequest("сервер ещё не получил токен этого телефона")
		}
		if sent == 0 {
			return nil, err
		}
		return map[string]int{"sent": sent}, nil
	}))
	m.HandleFunc("GET /gate/v1/devices", a.authed(false, func(s session, _ http.ResponseWriter, r *http.Request) (any, error) {
		return a.synapse.Devices(r.Context(), s.UserID)
	}))
	m.HandleFunc("DELETE /gate/v1/devices/{device}", a.authed(false, func(s session, _ http.ResponseWriter, r *http.Request) (any, error) {
		return nil, a.revokeDevice(r.Context(), s.UserID, s.UserID, r.PathValue("device"))
	}))

	// Звонки.
	m.HandleFunc("POST /gate/v1/calls", a.authed(false, func(s session, w http.ResponseWriter, r *http.Request) (any, error) {
		in, err := decode[struct {
			ID    string `json:"id"`
			To    string `json:"to"`
			Video bool   `json:"video"`
		}](w, r)
		if err != nil {
			return nil, err
		}
		c, sent, err := a.startCall(r.Context(), s.UserID, in.ID, in.To, in.Video)
		if c.ID == "" {
			return nil, err
		}
		// Сбой push не отменяет звонок: открытое приложение получит его через синхронизацию.
		return map[string]any{"call": c, "pushed": sent}, nil
	}))
	m.HandleFunc("GET /gate/v1/calls/{id}", a.authed(false, func(s session, _ http.ResponseWriter, r *http.Request) (any, error) {
		c, ok := a.calls.wait(r.Context(), r.PathValue("id"), r.URL.Query().Get("known"), 25*time.Second)
		if !ok || (s.UserID != c.From && s.UserID != c.To) {
			return nil, errNotFound
		}
		return c, nil
	}))
	m.HandleFunc("POST /gate/v1/calls/{id}/{action}", a.authed(false, func(s session, _ http.ResponseWriter, r *http.Request) (any, error) {
		id := r.PathValue("id")
		c, ok := a.calls.get(id)
		if !ok || (s.UserID != c.From && s.UserID != c.To) {
			return nil, errNotFound
		}
		state := ""
		switch action := r.PathValue("action"); {
		case action == "answer" && s.UserID == c.To:
			state = "answered"
		case action == "decline" && s.UserID == c.To:
			state = "declined"
		case action == "end" && c.State == "ringing" && s.UserID == c.From:
			state = "missed"
		case action == "end":
			state = "ended"
		default:
			return nil, badRequest("неизвестное действие")
		}
		c, moved := a.finishCall(id, state, s.DeviceID)
		if state == "answered" && !moved && c.AnswerBy != s.DeviceID {
			return nil, errState // трубку уже взяли на другом устройстве или звонок отменён
		}
		return c, nil
	}))

	// Администратор.
	m.HandleFunc("POST /gate/v1/admin/invites", a.authed(true, func(s session, w http.ResponseWriter, r *http.Request) (any, error) {
		in, err := decode[InviteRequest](w, r)
		if err != nil {
			return nil, err
		}
		// Нового человека впускают ссылка и код. Новый телефон уже существующего человека и новый администратор
		// ждут ещё и решения: иначе перехваченное приглашение открыло бы чужую учётную запись.
		return a.createInvite(s.UserID, in, in.UserID == "" && in.Role != "admin")
	}))
	m.HandleFunc("GET /gate/v1/admin/invites", a.authed(true, func(s session, _ http.ResponseWriter, _ *http.Request) (any, error) {
		return a.openInvites(s.UserID)
	}))
	m.HandleFunc("DELETE /gate/v1/admin/invites/{id}", a.authed(true, func(s session, _ http.ResponseWriter, r *http.Request) (any, error) {
		a.store.audit(s.UserID, "invite.revoke", r.PathValue("id"))
		_, err := a.store.db.Exec(`UPDATE invites SET status='revoked' WHERE id=? AND status='open'`, r.PathValue("id"))
		return nil, err
	}))
	m.HandleFunc("GET /gate/v1/admin/claims", a.authed(true, func(session, http.ResponseWriter, *http.Request) (any, error) {
		return a.pendingClaims()
	}))
	m.HandleFunc("POST /gate/v1/admin/claims/{id}/{decision}", a.authed(true, func(s session, _ http.ResponseWriter, r *http.Request) (any, error) {
		d := r.PathValue("decision")
		if d != "approve" && d != "reject" {
			return nil, badRequest("неизвестное решение")
		}
		return nil, a.decideClaim(s.UserID, r.PathValue("id"), d == "approve")
	}))
	m.HandleFunc("GET /gate/v1/admin/members", a.authed(true, func(session, http.ResponseWriter, *http.Request) (any, error) {
		return a.store.members()
	}))
	m.HandleFunc("GET /gate/v1/admin/members/{user}/devices", a.authed(true, func(_ session, _ http.ResponseWriter, r *http.Request) (any, error) {
		if _, err := a.store.member(r.PathValue("user")); err != nil {
			return nil, err
		}
		return a.synapse.Devices(r.Context(), r.PathValue("user"))
	}))
	m.HandleFunc("DELETE /gate/v1/admin/members/{user}/devices/{device}", a.authed(true, func(s session, _ http.ResponseWriter, r *http.Request) (any, error) {
		if _, err := a.store.member(r.PathValue("user")); err != nil {
			return nil, err
		}
		return nil, a.revokeDevice(r.Context(), s.UserID, r.PathValue("user"), r.PathValue("device"))
	}))
	m.HandleFunc("DELETE /gate/v1/admin/members/{user}", a.authed(true, func(s session, _ http.ResponseWriter, r *http.Request) (any, error) {
		u := r.PathValue("user")
		if u == s.UserID {
			return nil, badRequest("нельзя удалить самого себя")
		}
		if _, err := a.store.member(u); err != nil {
			return nil, err
		}
		// Сначала закрываем вход здесь: даже при сбое Synapse человек потеряет доступ к шлюзу.
		if _, err := a.store.db.Exec(`UPDATE members SET removed_at=? WHERE user_id=?`, a.now().Unix(), u); err != nil {
			return nil, err
		}
		a.store.dropDevice(u, "")
		if err := a.closeInvited(u); err != nil {
			return nil, err
		}
		a.store.audit(s.UserID, "member.remove", u)
		if err := a.synapse.Deactivate(r.Context(), u); err != nil {
			_, _ = a.store.db.Exec(`UPDATE members SET removed_at=NULL WHERE user_id=?`, u) // чтобы можно было повторить
			return nil, err
		}
		return nil, a.store.dropStickersOf(u)
	}))
	a.mediaRoutes(m)
	a.stickerRoutes(m)
	return m
}

func (a *App) revokeDevice(ctx context.Context, actor, user, device string) error {
	if err := a.closeEntry(ctx, user); err != nil {
		return err
	}
	if err := a.synapse.DeleteDevice(ctx, user, device); err != nil {
		return err
	}
	a.store.dropDevice(user, device)
	a.store.audit(actor, "device.revoke", user+"/"+device)
	return nil
}

func (a *App) openInvites(by string) (any, error) {
	rows, err := a.store.db.Query(`SELECT id,display_name,expires_at,attempts FROM invites WHERE created_by=? AND status='open' AND expires_at>? ORDER BY created_at DESC`, by, a.now().Unix())
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	type item struct {
		ID          string `json:"id"`
		DisplayName string `json:"displayName"`
		ExpiresAt   int64  `json:"expiresAt"`
		Attempts    int    `json:"attempts"`
	}
	out := []item{}
	for rows.Next() {
		var i item
		if err := rows.Scan(&i.ID, &i.DisplayName, &i.ExpiresAt, &i.Attempts); err != nil {
			return nil, err
		}
		out = append(out, i)
	}
	return out, rows.Err()
}

func (a *App) notifyAdmins(text string) {
	ms, _ := a.store.members()
	var to []string
	for _, m := range ms {
		if m.Role == "admin" {
			to = append(to, m.UserID)
		}
	}
	a.notify(text, to...)
}

func (a *App) notify(text string, users ...string) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	for _, u := range users {
		a.pushTo(ctx, u, "alert", 24*time.Hour, alertPayload("Рядом", text, nil, map[string]any{"kind": "claim"}))
	}
}
