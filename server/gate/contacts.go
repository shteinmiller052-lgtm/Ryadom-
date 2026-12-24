package main

import (
	"context"
	"errors"
	"net/url"
	"regexp"
	"strings"
	"time"
)

// Контакты у каждого свои: кого пригласил, кто пригласил и кого человек нашёл и добавил сам.
// Общего списка людей нет, найти человека можно только по точному короткому имени.

const (
	maxOpenInvites = 20
	contactsReady  = "contacts_ready" // отметка в kv: прежние связи перенесены
)

var (
	errUsernameTaken = errors.New("это короткое имя уже занято")
	errAdminContact  = errors.New("администратор есть в контактах у всех")
	errNotContact    = errors.New("чтобы позвонить, сначала добавьте человека в контакты")
	errTooMany       = errors.New("слишком много запросов, подождите минуту")
	usernameShape    = regexp.MustCompile(`^[a-z][a-z0-9_]{3,31}$`)
)

// Короткие имена, под которыми посторонний мог бы выдать себя за службу «Рядом».
var reservedNames = map[string]bool{"admin": true, "administrator": true, "moderator": true, "support": true, "help": true,
	"ryadom": true, "system": true, "security": true, "service": true, "official": true, "podderzhka": true}

// cleanUsername допускает только латиницу: русскую «а» от латинской в поиске не отличить.
func cleanUsername(s string) (string, error) {
	s = strings.ToLower(strings.TrimPrefix(strings.TrimSpace(s), "@"))
	if !usernameShape.MatchString(s) {
		return "", badRequest("короткое имя: от 4 до 32 знаков, латинские буквы, цифры и «_», первой идёт буква")
	}
	return s, nil
}

func (a *App) setUsername(userID, username string) (string, error) {
	username, err := cleanUsername(username)
	if err != nil {
		return "", err
	}
	if reservedNames[username] {
		return "", errUsernameTaken
	}
	if _, err := a.store.db.Exec(`UPDATE members SET username=? WHERE user_id=?`, username, userID); err != nil {
		if strings.Contains(err.Error(), "UNIQUE constraint failed") {
			return "", errUsernameTaken
		}
		return "", err
	}
	a.store.audit(userID, "member.username", userID)
	return username, nil
}

// Card — то, что видно о человеке до добавления в контакты. Дня рождения здесь нет.
type Card struct {
	UserID      string `json:"userId"`
	DisplayName string `json:"displayName"`
	Username    string `json:"username"`
	IsContact   bool   `json:"isContact"`
}

func (a *App) find(viewer, column, value string) (Card, error) {
	var c Card
	err := a.store.db.QueryRow(`SELECT user_id,display_name,username,EXISTS(SELECT 1 FROM contacts WHERE owner=?1 AND user=user_id) OR role='admin' AND user_id<>?1
		FROM members WHERE removed_at IS NULL AND `+column+`=?2`, viewer, value).Scan(&c.UserID, &c.DisplayName, &c.Username, &c.IsContact)
	return c, noRows(err)
}

func (a *App) findByUsername(viewer, username string) (Card, error) {
	username, err := cleanUsername(username)
	if err != nil {
		return Card{}, errNotFound // такого имени ни у кого быть не может
	}
	return a.find(viewer, "username", username)
}

// cards называет людей из общих чатов. Адрес случайный, поэтому знает его только тот, с кем общий чат уже есть.
func (a *App) cards(viewer string, ids []string) ([]Card, error) {
	if len(ids) > 200 {
		return nil, badRequest("не больше 200 человек за раз")
	}
	out := []Card{}
	for _, id := range ids {
		c, err := a.find(viewer, "user_id", id)
		if errors.Is(err, errNotFound) {
			continue
		}
		if err != nil {
			return nil, err
		}
		out = append(out, c)
	}
	return out, nil
}

func (a *App) addContact(owner, user string) (Card, error) {
	if owner == user {
		return Card{}, badRequest("это вы сами")
	}
	c, err := a.find(owner, "user_id", user)
	if err != nil {
		return Card{}, err
	}
	c.IsContact = true
	return c, a.store.link(owner, user, false)
}

// dropContact убирает человека из контактов. Администратор остаётся у всех.
func (a *App) dropContact(owner, user string) error {
	if a.isAdmin(user) {
		return errAdminContact
	}
	_, err := a.store.db.Exec(`DELETE FROM contacts WHERE owner=? AND user=?`, owner, user)
	return err
}

// isAdmin отвечает по списку участников, а не по словам телефона.
func (a *App) isAdmin(user string) bool {
	var yes bool
	err := a.store.db.QueryRow(`SELECT EXISTS(SELECT 1 FROM members WHERE user_id=? AND role='admin' AND removed_at IS NULL)`, user).Scan(&yes)
	return err == nil && yes
}

func (s *Store) link(owner, user string, mutual bool) error {
	const add = `INSERT INTO contacts(owner,user,added_at) VALUES(?,?,?) ON CONFLICT DO NOTHING`
	if _, err := s.db.Exec(add, owner, user, time.Now().Unix()); err != nil || !mutual {
		return err
	}
	return s.link(user, owner, false)
}

// contacts возвращает самого человека, его контакты и администратора: он есть у каждого. День рождения виден, только если добавили друг друга.
func (s *Store) contacts(owner string) ([]Member, error) {
	return s.list(`SELECT m.user_id,m.display_name,m.role,m.created_at,m.username,
		CASE WHEN m.user_id=?1 OR EXISTS(SELECT 1 FROM contacts b WHERE b.owner=m.user_id AND b.user=?1) THEN m.birthday ELSE '' END,''
		FROM members m WHERE m.removed_at IS NULL AND (m.user_id=?1 OR m.role='admin' OR m.user_id IN (SELECT user FROM contacts WHERE owner=?1))
		ORDER BY m.display_name`, owner)
}

// invite создаёт приглашение от имени обычного участника.
func (a *App) invite(by string, note string) (NewInvite, error) {
	var open int
	if err := a.store.db.QueryRow(`SELECT COUNT(*) FROM invites WHERE created_by=? AND status='open' AND expires_at>?`, by, a.now().Unix()).Scan(&open); err != nil {
		return NewInvite{}, err
	}
	if open >= maxOpenInvites {
		return NewInvite{}, badRequest("слишком много неиспользованных приглашений, отмените лишние")
	}
	return a.createInvite(by, InviteRequest{DisplayName: note}, true)
}

// carryOver один раз переносит прежние связи: кто кого пригласил и у кого уже есть личный чат.
func (a *App) carryOver(ctx context.Context) error {
	if a.store.get(contactsReady) != "" {
		return nil
	}
	rows, err := a.store.db.Query(`SELECT i.created_by,c.user_id FROM claims c JOIN invites i ON i.id=c.invite_id
		JOIN members m ON m.user_id=i.created_by WHERE i.user_id IS NULL AND c.user_id IS NOT NULL AND c.user_id<>i.created_by`)
	if err != nil {
		return err
	}
	var pairs [][2]string
	for rows.Next() {
		var p [2]string
		if err := rows.Scan(&p[0], &p[1]); err != nil {
			rows.Close()
			return err
		}
		pairs = append(pairs, p)
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return err
	}
	ms, err := a.store.members()
	if err != nil {
		return err
	}
	known, seen := map[string]bool{}, map[string]bool{}
	for _, m := range ms {
		known[m.UserID] = true
	}
	for _, m := range ms {
		rooms, err := a.synapse.JoinedRooms(ctx, m.UserID)
		if err != nil {
			return err
		}
		for _, room := range rooms {
			if seen[room] {
				continue
			}
			seen[room] = true
			people, err := a.synapse.DirectPeople(ctx, room)
			var se *synapseError
			if errors.As(err, &se) && se.Status == 404 {
				continue // комнату успели удалить
			}
			if err != nil {
				return err
			}
			if len(people) == 2 && known[people[0]] && known[people[1]] {
				pairs = append(pairs, [2]string{people[0], people[1]})
			}
		}
	}
	for _, p := range pairs {
		if err := a.store.link(p[0], p[1], true); err != nil {
			return err
		}
	}
	return a.store.set(contactsReady, "1")
}

// carryOverUntilDone ждёт Synapse: при общем запуске он поднимается позже.
func (a *App) carryOverUntilDone(ctx context.Context) {
	for pause := 2 * time.Second; ; pause = min(2*pause, time.Minute) {
		err := a.carryOver(ctx)
		if err == nil {
			return
		}
		a.log.Warn("прежние контакты ещё не перенесены", "err", err)
		select {
		case <-ctx.Done():
			return
		case <-time.After(pause):
		}
	}
}

func (s *Synapse) JoinedRooms(ctx context.Context, userID string) ([]string, error) {
	var r struct {
		Rooms []string `json:"joined_rooms"`
	}
	err := s.adminDo(ctx, "GET", "/_synapse/admin/v1/users/"+url.PathEscape(userID)+"/joined_rooms", nil, &r)
	return r.Rooms, err
}

// DirectPeople возвращает участников комнаты без названия. У группы название есть всегда.
func (s *Synapse) DirectPeople(ctx context.Context, room string) ([]string, error) {
	path := "/_synapse/admin/v1/rooms/" + url.PathEscape(room)
	var info struct {
		Name string `json:"name"`
	}
	if err := s.adminDo(ctx, "GET", path, nil, &info); err != nil || info.Name != "" {
		return nil, err
	}
	var r struct {
		Members []string `json:"members"`
	}
	err := s.adminDo(ctx, "GET", path+"/members", nil, &r)
	return r.Members, err
}
