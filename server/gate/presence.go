package main

import (
	"sync"
	"time"
)

// Кто сейчас в сети. Телефон с открытым на экране приложением сообщает об этом каждые 20 секунд, фоновая работа не считается.
// Статус видят только взаимные контакты и все в паре с администратором.

const onlineFor = 50 * time.Second // переживает одно потерянное сообщение

// Presence помнит телефоны с открытым приложением. После перезапуска сервера они напомнят о себе сами.
type Presence struct {
	mu      sync.Mutex
	active  map[string]map[string]time.Time // человек, телефон, когда сообщал
	written map[string]time.Time
}

func newPresence() *Presence {
	return &Presence{active: map[string]map[string]time.Time{}, written: map[string]time.Time{}}
}

// mark отмечает телефон и говорит, пора ли записать время в базу.
func (p *Presence) mark(user, device string, active bool, now time.Time) bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	if active {
		if p.active[user] == nil {
			p.active[user] = map[string]time.Time{}
		}
		p.active[user][device] = now
		if now.Sub(p.written[user]) < 30*time.Second {
			return false
		}
	} else {
		if _, ok := p.active[user][device]; !ok {
			return false // приложение и так считалось закрытым
		}
		delete(p.active[user], device)
	}
	p.written[user] = now
	return true
}

func (p *Presence) online(user string, now time.Time) bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	for device, at := range p.active[user] {
		if now.Sub(at) < onlineFor {
			return true
		}
		delete(p.active[user], device)
	}
	return false
}

// Seen: LastSeen в секундах, ноль значит, что человек ещё ни разу не появлялся.
type Seen struct {
	UserID   string `json:"userId"`
	Online   bool   `json:"online"`
	LastSeen int64  `json:"lastSeen"`
}

func (a *App) seen(s session, active bool, ask []string) (any, error) {
	if len(ask) > 200 {
		return nil, badRequest("не больше 200 человек за раз")
	}
	now := a.now()
	if a.presence.mark(s.UserID, s.DeviceID, active, now) {
		if _, err := a.store.db.Exec(`INSERT INTO presence VALUES(?,?) ON CONFLICT(user_id) DO UPDATE SET at=excluded.at`, s.UserID, now.Unix()); err != nil {
			return nil, err
		}
	}
	people := []Seen{}
	for _, id := range ask {
		var last int64
		err := a.store.db.QueryRow(`SELECT COALESCE((SELECT at FROM presence WHERE user_id=m.user_id),0) FROM members m WHERE m.user_id=?1 AND m.removed_at IS NULL
			AND (EXISTS(SELECT 1 FROM contacts WHERE owner=?2 AND user=m.user_id) AND EXISTS(SELECT 1 FROM contacts WHERE owner=m.user_id AND user=?2)
				OR m.user_id<>?2 AND EXISTS(SELECT 1 FROM members WHERE user_id IN (m.user_id,?2) AND role='admin' AND removed_at IS NULL))`,
			id, s.UserID).Scan(&last)
		if noRows(err) == errNotFound {
			continue
		}
		if err != nil {
			return nil, err
		}
		people = append(people, Seen{id, a.presence.online(id, now), last})
	}
	return map[string]any{"people": people}, nil
}
