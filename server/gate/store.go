package main

import (
	"database/sql"
	"errors"
	"strings"
	"time"

	_ "modernc.org/sqlite"
)

const schema = `
CREATE TABLE IF NOT EXISTS kv (k TEXT PRIMARY KEY, v TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS members (
  user_id TEXT PRIMARY KEY, display_name TEXT NOT NULL,
  role TEXT NOT NULL CHECK (role IN ('admin','member')),
  created_at INTEGER NOT NULL, removed_at INTEGER, birthday TEXT NOT NULL DEFAULT '');
CREATE TABLE IF NOT EXISTS invites (
  id TEXT PRIMARY KEY, token_hash TEXT NOT NULL UNIQUE, code_hash TEXT NOT NULL,
  display_name TEXT NOT NULL, role TEXT NOT NULL, user_id TEXT,
  auto_approve INTEGER NOT NULL DEFAULT 0, created_by TEXT NOT NULL,
  created_at INTEGER NOT NULL, expires_at INTEGER NOT NULL,
  attempts INTEGER NOT NULL DEFAULT 0,
  status TEXT NOT NULL CHECK (status IN ('open','claimed','burned','revoked')));
CREATE TABLE IF NOT EXISTS claims (
  id TEXT PRIMARY KEY, invite_id TEXT NOT NULL UNIQUE REFERENCES invites(id),
  public_key TEXT NOT NULL, device_model TEXT NOT NULL, ip TEXT NOT NULL,
  created_at INTEGER NOT NULL, decided_at INTEGER, user_id TEXT, birthday TEXT NOT NULL DEFAULT '', display_name TEXT NOT NULL DEFAULT '',
  status TEXT NOT NULL CHECK (status IN ('pending','approved','rejected','completed')));
CREATE TABLE IF NOT EXISTS push_tokens (
  user_id TEXT NOT NULL, device_id TEXT NOT NULL, kind TEXT NOT NULL CHECK (kind IN ('voip','alert')),
  token TEXT NOT NULL, sandbox INTEGER NOT NULL, updated_at INTEGER NOT NULL,
  PRIMARY KEY (user_id, device_id, kind));
CREATE TABLE IF NOT EXISTS contacts (
  owner TEXT NOT NULL, user TEXT NOT NULL, added_at INTEGER NOT NULL, PRIMARY KEY (owner, user));
CREATE TABLE IF NOT EXISTS media_sent (
  media_id TEXT PRIMARY KEY, sender TEXT NOT NULL, recipient TEXT NOT NULL, at INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS media_saved (
  media_id TEXT NOT NULL, user_id TEXT NOT NULL, device_id TEXT NOT NULL, at INTEGER NOT NULL,
  PRIMARY KEY (media_id, user_id, device_id));
CREATE TABLE IF NOT EXISTS presence (user_id TEXT PRIMARY KEY, at INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS sticker_packs (
  seq INTEGER PRIMARY KEY AUTOINCREMENT, id TEXT NOT NULL UNIQUE, owner TEXT NOT NULL, title TEXT NOT NULL, cover TEXT NOT NULL DEFAULT '',
  published INTEGER NOT NULL DEFAULT 0, revision INTEGER NOT NULL DEFAULT 1, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS sticker_items (
  pack TEXT NOT NULL REFERENCES sticker_packs(id) ON DELETE CASCADE, id TEXT NOT NULL,
  emoji TEXT NOT NULL DEFAULT '', position INTEGER NOT NULL, data BLOB NOT NULL, PRIMARY KEY (pack, id));
CREATE TABLE IF NOT EXISTS sticker_added (
  user_id TEXT NOT NULL, pack TEXT NOT NULL REFERENCES sticker_packs(id) ON DELETE CASCADE,
  added_at INTEGER NOT NULL, PRIMARY KEY (user_id, pack));
CREATE TABLE IF NOT EXISTS audit (at INTEGER NOT NULL, actor TEXT NOT NULL, action TEXT NOT NULL, subject TEXT NOT NULL);
`

type Store struct{ db *sql.DB }

var errNotFound = errors.New("not found")

func openStore(path string) (*Store, error) {
	db, err := sql.Open("sqlite", path+"?_pragma=journal_mode(WAL)&_pragma=busy_timeout(5000)&_pragma=foreign_keys(1)&_txlock=immediate")
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1) // семья небольшая, а одна запись за раз исключает гонки
	if _, err := db.Exec(schema); err != nil {
		return nil, err
	}
	// Столбцы, которых не было в первых базах. Повторное добавление — ожидаемая ошибка.
	for _, c := range []string{"members ADD COLUMN birthday", "claims ADD COLUMN birthday", "claims ADD COLUMN display_name", "members ADD COLUMN username"} {
		if _, err := db.Exec(`ALTER TABLE ` + c + ` TEXT NOT NULL DEFAULT ''`); err != nil && !strings.Contains(err.Error(), "duplicate column") {
			return nil, err
		}
	}
	// Имя удалённого человека остаётся занятым: иначе его мог бы взять другой и принимать чужие сообщения.
	if _, err := db.Exec(`CREATE UNIQUE INDEX IF NOT EXISTS members_username ON members(username) WHERE username<>''`); err != nil {
		return nil, err
	}
	return &Store{db}, nil
}

func (s *Store) get(k string) string {
	var v string
	_ = s.db.QueryRow(`SELECT v FROM kv WHERE k=?`, k).Scan(&v)
	return v
}

func (s *Store) set(k, v string) error {
	_, err := s.db.Exec(`INSERT INTO kv VALUES(?,?) ON CONFLICT(k) DO UPDATE SET v=excluded.v`, k, v)
	return err
}

func (s *Store) audit(actor, action, subject string) {
	_, _ = s.db.Exec(`INSERT INTO audit VALUES(?,?,?,?)`, time.Now().Unix(), actor, action, subject)
}

type Member struct {
	UserID      string `json:"userId"`
	DisplayName string `json:"displayName"`
	Role        string `json:"role"`
	CreatedAt   int64  `json:"createdAt"`
	Birthday    string `json:"birthday"`       // «MM-DD» или «YYYY-MM-DD», год по желанию
	Username    string `json:"username"`       // короткое имя без «@», пустое, пока человек его не выбрал
	Note        string `json:"note,omitempty"` // пометка из приглашения, только для того, кто пригласил
	InvitedBy   string `json:"invitedBy,omitempty"`
}

func (s *Store) member(userID string) (Member, error) {
	var m Member
	err := s.db.QueryRow(`SELECT user_id,display_name,role,created_at,username,birthday FROM members WHERE user_id=? AND removed_at IS NULL`, userID).
		Scan(&m.UserID, &m.DisplayName, &m.Role, &m.CreatedAt, &m.Username, &m.Birthday)
	return m, noRows(err)
}

func noRows(err error) error {
	if errors.Is(err, sql.ErrNoRows) {
		return errNotFound
	}
	return err
}

// members возвращает всех. Наружу этот список уходит только администратору.
func (s *Store) members() ([]Member, error) {
	return s.list(`SELECT m.user_id,m.display_name,m.role,m.created_at,m.username,m.birthday,
		COALESCE((SELECT i.created_by FROM claims c JOIN invites i ON i.id=c.invite_id WHERE c.user_id=m.user_id AND i.user_id IS NULL LIMIT 1),'')
		FROM members m WHERE m.removed_at IS NULL ORDER BY m.display_name`)
}

func (s *Store) list(query string, args ...any) ([]Member, error) {
	rows, err := s.db.Query(query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []Member{}
	for rows.Next() {
		var m Member
		if err := rows.Scan(&m.UserID, &m.DisplayName, &m.Role, &m.CreatedAt, &m.Username, &m.Birthday, &m.InvitedBy); err != nil {
			return nil, err
		}
		out = append(out, m)
	}
	return out, rows.Err()
}

type PushToken struct {
	UserID, DeviceID, Kind, Token string
	Sandbox                       bool
}

func (s *Store) savePushToken(t PushToken) error {
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	// Один и тот же телефон мог раньше принадлежать другой учётной записи.
	if _, err := tx.Exec(`DELETE FROM push_tokens WHERE token=? AND kind=?`, t.Token, t.Kind); err != nil {
		return err
	}
	if _, err := tx.Exec(`INSERT INTO push_tokens VALUES(?,?,?,?,?,?)
		ON CONFLICT(user_id,device_id,kind) DO UPDATE SET token=excluded.token,sandbox=excluded.sandbox,updated_at=excluded.updated_at`,
		t.UserID, t.DeviceID, t.Kind, t.Token, t.Sandbox, time.Now().Unix()); err != nil {
		return err
	}
	return tx.Commit()
}

func (s *Store) pushTokens(userID, kind string) ([]PushToken, error) {
	rows, err := s.db.Query(`SELECT user_id,device_id,kind,token,sandbox FROM push_tokens WHERE user_id=? AND kind=?`, userID, kind)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []PushToken
	for rows.Next() {
		var t PushToken
		if err := rows.Scan(&t.UserID, &t.DeviceID, &t.Kind, &t.Token, &t.Sandbox); err != nil {
			return nil, err
		}
		out = append(out, t)
	}
	return out, rows.Err()
}

func (s *Store) dropToken(token string) {
	_, _ = s.db.Exec(`DELETE FROM push_tokens WHERE token=?`, token)
}

func (s *Store) dropDevice(userID, deviceID string) {
	if deviceID == "" {
		_, _ = s.db.Exec(`DELETE FROM push_tokens WHERE user_id=?`, userID)
		return
	}
	_, _ = s.db.Exec(`DELETE FROM push_tokens WHERE user_id=? AND device_id=?`, userID, deviceID)
}
