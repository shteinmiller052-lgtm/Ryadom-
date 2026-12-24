package main

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"database/sql"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"math/big"
	"strings"
	"time"
)

// Путь нового человека: приглашение -> контрольный код -> ключ устройства -> учётная запись.
// Новый администратор и новый телефон известного человека ждут ещё и решения администратора.

const maxCodeAttempts = 5

var (
	errInvite    = errors.New("приглашение недействительно, истекло или уже использовано")
	errBirthday  = errors.New("укажите день рождения")
	errCode      = errors.New("неверный контрольный код")
	errState     = errors.New("заявка уже обработана")
	errSignature = errors.New("подпись устройства не подошла")
)

func randomID(n int) string {
	const alphabet = "abcdefghijkmnpqrstuvwxyz23456789" // 32 знака: деление без перекоса
	b := make([]byte, n)
	rand.Read(b)
	for i := range b {
		b[i] = alphabet[b[i]%32]
	}
	return string(b)
}

func randomCode() string {
	n, err := rand.Int(rand.Reader, big.NewInt(1_000_000))
	if err != nil {
		panic(err)
	}
	return fmt.Sprintf("%06d", n)
}

func hash(parts ...string) string {
	h := sha256.Sum256([]byte(strings.Join(parts, "\x00")))
	return hex.EncodeToString(h[:])
}

type InviteRequest struct {
	DisplayName string `json:"displayName"` // пометка для администратора, см. names.go
	Role        string `json:"role"`
	UserID      string `json:"userId"` // заполнен, если это новый телефон уже известного человека
}

type NewInvite struct {
	ID        string `json:"id"`
	Link      string `json:"link"`
	Code      string `json:"code"`
	ExpiresAt int64  `json:"expiresAt"`
}

func (a *App) createInvite(by string, r InviteRequest, auto bool) (NewInvite, error) {
	if r.UserID != "" {
		m, err := a.store.member(r.UserID)
		if err != nil {
			return NewInvite{}, err
		}
		r.DisplayName, r.Role = m.DisplayName, m.Role
	}
	r.DisplayName = strings.TrimSpace(r.DisplayName)
	if r.DisplayName == "" {
		r.DisplayName = unnamed
	}
	if len([]rune(r.DisplayName)) > 60 {
		return NewInvite{}, badRequest("пометка должна быть не длиннее 60 знаков")
	}
	if r.Role == "" {
		r.Role = "member"
	}
	if r.Role != "member" && r.Role != "admin" {
		return NewInvite{}, badRequest("неизвестная роль")
	}
	id, token, code := randomID(12), randomID(32), randomCode()
	exp := a.now().Add(a.cfg.InviteTTL)
	tokenHash := hash(token)
	_, err := a.store.db.Exec(`INSERT INTO invites(id,token_hash,code_hash,display_name,role,user_id,auto_approve,created_by,created_at,expires_at,status)
		VALUES(?,?,?,?,?,?,?,?,?,?,'open')`, id, tokenHash, hash(tokenHash, code), r.DisplayName, r.Role,
		nullable(r.UserID), auto, by, a.now().Unix(), exp.Unix())
	if err != nil {
		return NewInvite{}, err
	}
	a.store.audit(by, "invite.create", id)
	// Токен стоит после «#»: браузер не отправляет эту часть на сервер и в журналы.
	return NewInvite{ID: id, Link: a.cfg.PublicURL + "/i#t=" + token, Code: code, ExpiresAt: exp.Unix()}, nil
}

func nullable(s string) any {
	if s == "" {
		return nil
	}
	return s
}

type ClaimRequest struct {
	Token       string `json:"token"`
	Code        string `json:"code"`
	PublicKey   string `json:"publicKey"`
	DeviceModel string `json:"deviceModel"`
	Birthday    string `json:"birthday"`
	DisplayName string `json:"displayName"`
	AsksName    bool   `json:"asksName"` // приложение умеет спросить имя; старые версии этого поля не присылают
}

// validBirthday принимает «MM-DD» и «YYYY-MM-DD». Для даты без года берётся
// високосный год, чтобы 29 февраля тоже подходило.
func validBirthday(s string, now time.Time) bool {
	if len(s) == 5 {
		s = "2000-" + s
	}
	t, err := time.Parse(time.DateOnly, s)
	return err == nil && t.Year() >= 1900 && t.Before(now)
}

type ClaimResult struct {
	ClaimID     string `json:"claimId"`
	DisplayName string `json:"displayName"`
	FamilyName  string `json:"familyName"`
	Status      string `json:"status"`
	invitedBy   string
}

func parseKey(b64 string) (*ecdsa.PublicKey, error) {
	raw, err := base64.StdEncoding.DecodeString(b64)
	if err != nil {
		return nil, err
	}
	return ecdsa.ParseUncompressedPublicKey(elliptic.P256(), raw)
}

func (a *App) claimInvite(r ClaimRequest, ip string) (ClaimResult, error) {
	var out ClaimResult
	if _, err := parseKey(r.PublicKey); err != nil {
		return out, badRequest("неверный ключ устройства")
	}
	if rs := []rune(r.DeviceModel); len(rs) > 60 {
		r.DeviceModel = string(rs[:60])
	}
	// До транзакции: соединение с базой одно, и второй запрос внутри неё ждал бы вечно.
	// Ошибку имени показываем только после верного кода, чтобы посторонний не узнавал, кто здесь есть.
	a.nameMu.Lock()
	defer a.nameMu.Unlock()
	var nameErr error
	if r.DisplayName != "" {
		if r.DisplayName, nameErr = cleanName(r.DisplayName); nameErr == nil {
			var around string
			_ = a.store.db.QueryRow(`SELECT created_by FROM invites WHERE token_hash=?`, hash(r.Token)).Scan(&around)
			nameErr = a.nameFree(r.DisplayName, around, "")
		}
	} else if r.AsksName {
		nameErr = errNameNeeded
	}
	tx, err := a.store.db.Begin()
	if err != nil {
		return out, err
	}
	defer tx.Rollback()
	var id, codeHash, status string
	var attempts int
	var expires int64
	var auto, known bool
	tokenHash := hash(r.Token)
	err = tx.QueryRow(`SELECT id,code_hash,display_name,attempts,expires_at,status,auto_approve,user_id IS NOT NULL,created_by FROM invites WHERE token_hash=?`, tokenHash).
		Scan(&id, &codeHash, &out.DisplayName, &attempts, &expires, &status, &auto, &known, &out.invitedBy)
	if errors.Is(err, sql.ErrNoRows) || (err == nil && (status != "open" || a.now().Unix() >= expires)) {
		return ClaimResult{}, errInvite
	}
	if err != nil {
		return ClaimResult{}, err
	}
	if subtle.ConstantTimeCompare([]byte(hash(tokenHash, r.Code)), []byte(codeHash)) != 1 {
		next := "open"
		if attempts+1 >= maxCodeAttempts {
			next = "burned"
		}
		if _, err := tx.Exec(`UPDATE invites SET attempts=attempts+1,status=? WHERE id=?`, next, id); err != nil {
			return ClaimResult{}, err
		}
		if err := tx.Commit(); err != nil {
			return ClaimResult{}, err
		}
		if next == "burned" {
			a.store.audit("-", "invite.burned", id)
			return ClaimResult{}, errInvite
		}
		return ClaimResult{}, errCode
	}
	// Код верный, приглашение пока не расходуется: телефон спросит дату и пришлёт заявку ещё раз.
	if known {
		r.Birthday, r.DisplayName = "", ""
	} else if nameErr != nil {
		return ClaimResult{}, nameErr
	} else if !validBirthday(r.Birthday, a.now()) {
		return ClaimResult{}, errBirthday
	}
	if r.DisplayName != "" {
		out.DisplayName = r.DisplayName
	}
	out.ClaimID, out.FamilyName, out.Status = randomID(20), a.cfg.FamilyName, "pending"
	var decided any
	if auto {
		out.Status, decided = "approved", a.now().Unix()
	}
	if _, err := tx.Exec(`UPDATE invites SET status='claimed' WHERE id=?`, id); err != nil {
		return ClaimResult{}, err
	}
	if _, err := tx.Exec(`INSERT INTO claims(id,invite_id,public_key,device_model,ip,created_at,decided_at,status,birthday,display_name) VALUES(?,?,?,?,?,?,?,?,?,?)`,
		out.ClaimID, id, r.PublicKey, r.DeviceModel, ip, a.now().Unix(), decided, out.Status, r.Birthday, r.DisplayName); err != nil {
		return ClaimResult{}, err
	}
	return out, tx.Commit()
}

type Claim struct {
	ID          string `json:"id"`
	DisplayName string `json:"displayName"`
	PublicKey   string `json:"publicKey"`
	DeviceModel string `json:"deviceModel"`
	IP          string `json:"ip"`
	CreatedAt   int64  `json:"createdAt"`
	NewDevice   bool   `json:"newDevice"`
	Status      string `json:"status"`
	ChosenName  string `json:"chosenName"` // как человек назвал себя сам
	Note        string `json:"note"`       // что администратор написал в приглашении

	name                                            string // будущее имя участника
	role, userID, inviteUserID, birthday, invitedBy string
	decidedAt                                       int64
}

// У известного человека имя берётся нынешнее: после приглашения он мог его сменить.
const claimSelect = `SELECT c.id,COALESCE(m.display_name,i.display_name),c.display_name,c.public_key,c.device_model,c.ip,c.created_at,i.user_id IS NOT NULL,c.status,
	i.role,COALESCE(c.user_id,''),COALESCE(i.user_id,''),COALESCE(c.decided_at,0),c.birthday,i.created_by
	FROM claims c JOIN invites i ON i.id=c.invite_id LEFT JOIN members m ON m.user_id=i.user_id `

func scanClaim(row interface{ Scan(...any) error }) (Claim, error) {
	var c Claim
	err := row.Scan(&c.ID, &c.name, &c.ChosenName, &c.PublicKey, &c.DeviceModel, &c.IP, &c.CreatedAt, &c.NewDevice, &c.Status,
		&c.role, &c.userID, &c.inviteUserID, &c.decidedAt, &c.birthday, &c.invitedBy)
	if errors.Is(err, sql.ErrNoRows) {
		err = errNotFound
	}
	c.DisplayName = c.name
	if c.ChosenName != "" {
		if c.name != unnamed {
			c.Note = c.name
		}
		c.name, c.DisplayName = c.ChosenName, c.ChosenName
		if c.Note != "" && c.Note != c.ChosenName {
			// Старые приложения администратора показывают только displayName, а знать нужно и то и другое.
			c.DisplayName += " (" + c.Note + ")"
		}
	}
	return c, err
}

func (a *App) claim(id string) (Claim, error) {
	return scanClaim(a.store.db.QueryRow(claimSelect+`WHERE c.id=?`, id))
}

func (a *App) pendingClaims() ([]Claim, error) {
	rows, err := a.store.db.Query(claimSelect + `WHERE c.status='pending' ORDER BY c.created_at`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []Claim{}
	for rows.Next() {
		c, err := scanClaim(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, c)
	}
	return out, rows.Err()
}

func (a *App) decideClaim(admin, id string, approve bool) error {
	status := "rejected"
	if approve {
		status = "approved"
	}
	res, err := a.store.db.Exec(`UPDATE claims SET status=?,decided_at=? WHERE id=? AND status='pending'`, status, a.now().Unix(), id)
	if err != nil {
		return err
	}
	if n, _ := res.RowsAffected(); n != 1 {
		return errState
	}
	a.store.audit(admin, "claim."+status, id)
	return nil
}

type SignedRequest struct {
	Timestamp int64  `json:"timestamp"`
	Signature string `json:"signature"` // ECDSA P-256, DER, base64
}

// verifyClaim доказывает, что запрос прислал тот самый телефон, который подал заявку.
func (a *App) verifyClaim(id, action string, r SignedRequest) (Claim, error) {
	c, err := a.claim(id)
	if err != nil {
		return c, errSignature // не подсказываем, существует ли заявка
	}
	if d := a.now().Unix() - r.Timestamp; d > 300 || d < -300 {
		return c, badRequest("проверьте дату и время на телефоне")
	}
	key, err := parseKey(c.PublicKey)
	if err != nil {
		return c, err
	}
	sig, err := base64.StdEncoding.DecodeString(r.Signature)
	if err != nil {
		return c, errSignature
	}
	digest := sha256.Sum256(fmt.Appendf(nil, "ryadom-claim\n%s\n%s\n%d", id, action, r.Timestamp))
	if !ecdsa.VerifyASN1(key, digest[:], sig) {
		return c, errSignature
	}
	return c, nil
}

type Credentials struct {
	Homeserver  string `json:"homeserver"`
	UserID      string `json:"userId"`
	Password    string `json:"password"` // одноразовый: сервер «Рядом» его не хранит
	DisplayName string `json:"displayName"`
	Role        string `json:"role"`
	NewDevice   bool   `json:"newDevice"`
}

// redeemClaim можно повторить, пока телефон не подтвердил вход: ответ мог потеряться в сети.
func (a *App) redeemClaim(ctx context.Context, c Claim) (Credentials, error) {
	a.redeemMu.Lock()
	defer a.redeemMu.Unlock()
	c, err := a.claim(c.ID)
	if err != nil {
		return Credentials{}, err
	}
	if c.Status != "approved" {
		return Credentials{}, errState
	}
	if a.now().Unix() > c.decidedAt+int64(a.cfg.ApprovalTTL.Seconds()) {
		return Credentials{}, errInvite
	}
	userID := c.userID
	if userID == "" {
		if userID = c.inviteUserID; userID == "" {
			// Имя не попадает в идентификатор, поэтому его не видит и Apple в push.
			userID = "@" + randomID(10) + ":" + a.cfg.ServerName
		} else if _, err := a.store.member(userID); err != nil {
			return Credentials{}, errState // человека удалили, пока заявка ждала
		}
		if _, err := a.store.db.Exec(`UPDATE claims SET user_id=? WHERE id=?`, userID, c.ID); err != nil {
			return Credentials{}, err
		}
	}
	password := randomID(40)
	if err := a.synapse.SetPassword(ctx, userID, c.name, password); err != nil {
		return Credentials{}, err
	}
	if _, err := a.store.db.Exec(`INSERT INTO members(user_id,display_name,role,created_at,birthday) VALUES(?,?,?,?,?) ON CONFLICT(user_id) DO NOTHING`,
		userID, c.name, c.role, time.Now().Unix(), c.birthday); err != nil {
		return Credentials{}, err
	}
	if _, err := a.store.member(c.invitedBy); err == nil && c.inviteUserID == "" {
		if err := a.store.link(c.invitedBy, userID, true); err != nil {
			return Credentials{}, err
		}
	}
	return Credentials{a.cfg.PublicURL, userID, password, c.name, c.role, c.NewDevice}, nil
}

func (a *App) completeClaim(ctx context.Context, claimID, userID, displayName string) error {
	res, err := a.store.db.Exec(`UPDATE claims SET status='completed' WHERE id=? AND user_id=? AND status='approved'`, claimID, userID)
	if err != nil {
		return err
	}
	if n, _ := res.RowsAffected(); n != 1 {
		return errState
	}
	// Одноразовый пароль больше не нужен никому: заменяем его неизвестным.
	return a.synapse.SetPassword(ctx, userID, displayName, randomID(48))
}

// closeEntry завершает начатые входы человека и меняет пароль. Телефоны, которые уже вошли, остаются в сети.
func (a *App) closeEntry(ctx context.Context, userID string) error {
	a.redeemMu.Lock()
	defer a.redeemMu.Unlock()
	if _, err := a.store.db.Exec(`UPDATE claims SET status='completed' WHERE user_id=? AND status='approved'`, userID); err != nil {
		return err
	}
	return a.synapse.ResetPassword(ctx, userID, randomID(48))
}

// closeInvited: вместе с человеком перестают действовать его приглашения и ещё не законченные входы, его и по его приглашениям.
func (a *App) closeInvited(userID string) error {
	a.redeemMu.Lock()
	defer a.redeemMu.Unlock()
	if _, err := a.store.db.Exec(`UPDATE invites SET status='revoked' WHERE created_by=? AND status='open'`, userID); err != nil {
		return err
	}
	_, err := a.store.db.Exec(`UPDATE claims SET status='rejected' WHERE status IN ('pending','approved') AND
		(user_id=?1 OR invite_id IN (SELECT id FROM invites WHERE user_id=?1) OR user_id IS NULL AND invite_id IN (SELECT id FROM invites WHERE created_by=?1))`, userID)
	return err
}
