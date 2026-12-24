package main

import (
	"context"
	"errors"
	"strings"
	"unicode"
)

// Имя человек выбирает сам. То, что пригласивший написал в приглашении, служит ему пометкой,
// а именем становится, только если приложение приглашённого старое и о выборе имени не знает.

const unnamed = "Новый участник"

var (
	errNameNeeded = errors.New("выберите, как вас будут называть")
	errNameTaken  = errors.New("такое имя уже есть, добавьте фамилию или другое отличие")
)

// cleanName убирает лишние пробелы и не пропускает невидимые знаки: с ними два имени выглядели бы одинаково.
func cleanName(s string) (string, error) {
	s = strings.Join(strings.Fields(s), " ")
	hasLetter := false
	for _, r := range s {
		if !unicode.IsGraphic(r) && r != '\u200d' { // U+200D склеивает составные эмодзи
			return "", badRequest("в имени есть недопустимые знаки")
		}
		hasLetter = hasLetter || (unicode.IsGraphic(r) && !unicode.IsSpace(r))
	}
	if n := len([]rune(s)); !hasLetter || n > 40 {
		return "", badRequest("имя должно быть от 1 до 40 знаков")
	}
	return s, nil
}

// Латинские буквы, которые не отличить от русских: «Anna» с русской «а» не должна сойти за другую Анну.
var lookalikes = strings.NewReplacer("a", "а", "b", "в", "c", "с", "e", "е", "ё", "е", "h", "н", "k", "к", "m", "м", "o", "о", "p", "р", "t", "т", "x", "х", "y", "у", "\u200d", "", " ", "")

func nameKey(s string) string { return lookalikes.Replace(strings.ToLower(s)) }

// nameFree ищет такое же имя у тех, кто связан с человеком around контактами, и у приглашённых им, но ещё не вошедших.
// Тёзки в разных кругах не мешают друг другу, а посторонний не узнаёт, кто здесь есть.
func (a *App) nameFree(name, around, exceptUser string) error {
	rows, err := a.store.db.Query(`SELECT display_name FROM members WHERE removed_at IS NULL AND user_id<>?1 AND user_id IN
			(SELECT ?2 UNION SELECT user FROM contacts WHERE owner=?2 UNION SELECT owner FROM contacts WHERE user=?2 UNION SELECT user_id FROM members WHERE role='admin')
		UNION ALL SELECT c.display_name FROM claims c JOIN invites i ON i.id=c.invite_id WHERE i.created_by=?2 AND c.display_name<>''
			AND (c.status='pending' OR c.status='approved' AND c.decided_at>?3) AND (c.user_id IS NULL OR c.user_id<>?1)`,
		exceptUser, around, a.now().Add(-a.cfg.ApprovalTTL).Unix())
	if err != nil {
		return err
	}
	defer rows.Close()
	key := nameKey(name)
	for rows.Next() {
		var other string
		if err := rows.Scan(&other); err != nil {
			return err
		}
		if nameKey(other) == key {
			return errNameTaken
		}
	}
	return rows.Err()
}

func (a *App) rename(ctx context.Context, userID, name string) (string, error) {
	a.nameMu.Lock()
	defer a.nameMu.Unlock()
	name, err := cleanName(name)
	if err != nil {
		return "", err
	}
	if err := a.nameFree(name, userID, userID); err != nil {
		return "", err
	}
	// Сначала Synapse: при его сбое имя везде остаётся прежним.
	if err := a.synapse.SetName(ctx, userID, name); err != nil {
		return "", err
	}
	if _, err := a.store.db.Exec(`UPDATE members SET display_name=? WHERE user_id=?`, name, userID); err != nil {
		return "", err
	}
	a.store.audit(userID, "member.rename", userID)
	return name, nil
}

// addNotes напоминает пригласившему, для кого было приглашение, по которому вошёл человек.
func (a *App) addNotes(owner string, ms []Member) error {
	rows, err := a.store.db.Query(`SELECT c.user_id,i.display_name FROM claims c JOIN invites i ON i.id=c.invite_id
		WHERE i.created_by=? AND i.user_id IS NULL AND c.user_id IS NOT NULL AND c.display_name<>'' AND i.display_name<>?`, owner, unnamed)
	if err != nil {
		return err
	}
	defer rows.Close()
	notes := map[string]string{}
	for rows.Next() {
		var user, note string
		if err := rows.Scan(&user, &note); err != nil {
			return err
		}
		notes[user] = note
	}
	for i := range ms {
		ms[i].Note = notes[ms[i].UserID]
	}
	return rows.Err()
}
