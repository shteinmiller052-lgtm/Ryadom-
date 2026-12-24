package main

import (
	"context"
	"sync"
	"time"
)

// Сервер знает только, что телефон А звонит телефону Б: он будит Б через VoIP push
// и помнит состояние вызова. Параметры соединения идут между телефонами
// отдельно, внутри сквозного шифрования Matrix.

type Call struct {
	ID       string `json:"id"`
	From     string `json:"from"`
	To       string `json:"to"`
	Video    bool   `json:"video"`
	State    string `json:"state"` // ringing | answered | ended | missed | declined
	AnswerBy string `json:"answeredBy,omitempty"`

	created time.Time
	changed chan struct{}
}

type Calls struct {
	mu sync.Mutex
	m  map[string]*Call
}

func (c *Calls) get(id string) (Call, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if x := c.m[id]; x != nil {
		return *x, true
	}
	return Call{}, false
}

func (c *Calls) add(x *Call) bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	for id, old := range c.m {
		if time.Since(old.created) > 6*time.Hour {
			delete(c.m, id)
		}
	}
	if c.m[x.ID] != nil {
		return false
	}
	x.created, x.changed = time.Now(), make(chan struct{})
	c.m[x.ID] = x
	return true
}

// move переводит вызов в новое состояние. Возвращает false, если переход уже невозможен.
func (c *Calls) move(id, state, device string) (Call, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	x := c.m[id]
	if x == nil {
		return Call{}, false
	}
	ok := x.State == "ringing" || (x.State == "answered" && state == "ended")
	if !ok {
		return *x, false
	}
	x.State = state
	if state == "answered" {
		x.AnswerBy = device
	}
	close(x.changed)
	x.changed = make(chan struct{})
	return *x, true
}

// wait — длинный опрос: разбуженный телефон узнаёт об отмене, не дожидаясь синхронизации.
func (c *Calls) wait(ctx context.Context, id, known string, d time.Duration) (Call, bool) {
	x, ok := c.get(id)
	if !ok || x.State != known {
		return x, ok
	}
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-x.changed:
	case <-t.C:
	case <-ctx.Done():
	}
	return c.get(id)
}

func (a *App) startCall(ctx context.Context, from, id, to string, video bool) (Call, int, error) {
	if len(id) < 16 || len(id) > 64 || from == to {
		return Call{}, 0, badRequest("неверный вызов")
	}
	if card, err := a.find(from, "user_id", to); err != nil {
		return Call{}, 0, err
	} else if !card.IsContact && !a.isAdmin(from) { // администратору звонят все, и он может перезвонить
		return Call{}, 0, errNotContact
	}
	x := &Call{ID: id, From: from, To: to, Video: video, State: "ringing"}
	if !a.calls.add(x) {
		return Call{}, 0, badRequest("вызов уже существует")
	}
	time.AfterFunc(a.cfg.RingDuration, func() { a.finishCall(id, "missed", "") })
	sent, err := a.pushTo(ctx, to, "voip", 30*time.Second, map[string]any{
		"aps": map[string]any{}, "kind": "call", "call_id": id, "from": from, "video": video, "sent_at": time.Now().Unix()})
	if sent > 0 {
		err = nil
	}
	cur, _ := a.calls.get(id)
	return cur, sent, err
}

func (a *App) finishCall(id, state, device string) (Call, bool) {
	x, ok := a.calls.move(id, state, device)
	if ok && state == "missed" {
		go func() {
			ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
			defer cancel()
			a.pushTo(ctx, x.To, "alert", 24*time.Hour, alertPayload("Рядом", "Пропущенный звонок", nil,
				map[string]any{"kind": "missed_call", "call_id": id, "from": x.From, "video": x.Video}))
		}()
	}
	return x, ok
}
