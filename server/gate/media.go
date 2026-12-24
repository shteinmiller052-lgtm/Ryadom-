package main

import (
	"context"
	"errors"
	"net/http"
	"net/url"
	"regexp"
	"time"
)

// Вложения личных чатов удаляются с сервера, когда их сохранили все телефоны обоих собеседников.
// Чего не подтвердили, и всё из групп, Synapse сам удаляет по сроку (media_retention).

var mediaIDPattern = regexp.MustCompile(`^[A-Za-z0-9_-]{1,255}$`)

const (
	mediaBatch = 100
	mediaTrack = 30 * 24 * time.Hour // дольше записи не нужны: файлов давно нет
)

func checkMediaIDs(ids []string) error {
	if len(ids) == 0 || len(ids) > mediaBatch {
		return badRequest("нужно от 1 до 100 вложений")
	}
	for _, id := range ids {
		if !mediaIDPattern.MatchString(id) {
			return badRequest("неверный номер вложения")
		}
	}
	return nil
}

// mediaSent: отправитель называет получателя. Верим только тому, кто сам загрузил файл, иначе можно было бы стереть чужой.
func (a *App) mediaSent(ctx context.Context, s session, to string, ids []string) error {
	if err := checkMediaIDs(ids); err != nil {
		return err
	}
	if to == s.UserID {
		return badRequest("нужен собеседник")
	}
	if _, err := a.store.member(to); err != nil {
		return err
	}
	for _, id := range ids {
		owner, err := a.synapse.MediaOwner(ctx, id)
		if errors.Is(err, errNotFound) {
			continue // уже удалён, повтор запроса не ошибка
		}
		if err != nil {
			return err
		}
		if owner != s.UserID {
			return errNotFound
		}
		// Получатель записывается один раз и потом не меняется.
		if _, err := a.store.db.Exec(`INSERT INTO media_sent VALUES(?,?,?,?) ON CONFLICT DO NOTHING`, id, s.UserID, to, a.now().Unix()); err != nil {
			return err
		}
	}
	return a.dropSaved(ctx, ids)
}

// mediaSaved: телефон сохранил файл у себя. Запрос может прийти раньше, чем mediaSent.
func (a *App) mediaSaved(ctx context.Context, s session, ids []string) error {
	if err := checkMediaIDs(ids); err != nil {
		return err
	}
	for _, id := range ids {
		if _, err := a.store.db.Exec(`INSERT INTO media_saved VALUES(?,?,?,?) ON CONFLICT DO NOTHING`, id, s.UserID, s.DeviceID, a.now().Unix()); err != nil {
			return err
		}
	}
	return a.dropSaved(ctx, ids)
}

// mediaDelete: «Удалить у всех». Файл стирается сразу, не дожидаясь срока. Чужой стереть нельзя.
func (a *App) mediaDelete(ctx context.Context, s session, ids []string) error {
	if err := checkMediaIDs(ids); err != nil {
		return err
	}
	for _, id := range ids {
		owner, err := a.synapse.MediaOwner(ctx, id)
		if errors.Is(err, errNotFound) {
			continue
		}
		if err != nil {
			return err
		}
		if owner != s.UserID {
			return errNotFound
		}
		if err := a.synapse.DeleteMedia(ctx, id); err != nil && !errors.Is(err, errNotFound) {
			return err
		}
	}
	return nil
}

func (a *App) dropSaved(ctx context.Context, ids []string) error {
	devices := map[string][]Device{} // один запрос к Synapse на человека, а не на файл
	for _, id := range ids {
		var from, to string
		err := noRows(a.store.db.QueryRow(`SELECT sender,recipient FROM media_sent WHERE media_id=?`, id).Scan(&from, &to))
		if errors.Is(err, errNotFound) {
			continue
		}
		if err != nil {
			return err
		}
		ready := true
		for _, user := range []string{from, to} {
			if _, known := devices[user]; !known {
				if devices[user], err = a.synapse.Devices(ctx, user); err != nil {
					return err
				}
			}
			ready = ready && len(devices[user]) > 0
			for _, d := range devices[user] {
				var n int
				if err := a.store.db.QueryRow(`SELECT count(*) FROM media_saved WHERE media_id=? AND user_id=? AND device_id=?`, id, user, d.DeviceID).Scan(&n); err != nil {
					return err
				}
				ready = ready && n > 0
			}
		}
		if !ready {
			continue
		}
		if err := a.synapse.DeleteMedia(ctx, id); err != nil && !errors.Is(err, errNotFound) {
			return err
		}
		if _, err := a.store.db.Exec(`DELETE FROM media_sent WHERE media_id=?`, id); err != nil {
			return err
		}
	}
	old := a.now().Add(-mediaTrack).Unix()
	if _, err := a.store.db.Exec(`DELETE FROM media_saved WHERE at<?`, old); err != nil {
		return err
	}
	_, err := a.store.db.Exec(`DELETE FROM media_sent WHERE at<?`, old)
	return err
}

func (a *App) mediaRoutes(m *http.ServeMux) {
	type request struct {
		To  string   `json:"to"`
		IDs []string `json:"ids"`
	}
	m.HandleFunc("POST /gate/v1/media/sent", a.authed(false, func(s session, w http.ResponseWriter, r *http.Request) (any, error) {
		in, err := decode[request](w, r)
		if err != nil {
			return nil, err
		}
		return nil, a.mediaSent(r.Context(), s, in.To, in.IDs)
	}))
	m.HandleFunc("POST /gate/v1/media/saved", a.authed(false, func(s session, w http.ResponseWriter, r *http.Request) (any, error) {
		in, err := decode[request](w, r)
		if err != nil {
			return nil, err
		}
		return nil, a.mediaSaved(r.Context(), s, in.IDs)
	}))
	m.HandleFunc("POST /gate/v1/media/delete", a.authed(false, func(s session, w http.ResponseWriter, r *http.Request) (any, error) {
		in, err := decode[request](w, r)
		if err != nil {
			return nil, err
		}
		return nil, a.mediaDelete(r.Context(), s, in.IDs)
	}))
}

// MediaOwner говорит, кто загрузил файл.
func (s *Synapse) MediaOwner(ctx context.Context, id string) (string, error) {
	var r struct {
		Info struct {
			UserID string `json:"user_id"`
		} `json:"media_info"`
	}
	err := s.adminDo(ctx, "GET", "/_synapse/admin/v1/media/"+url.PathEscape(s.serverName)+"/"+id, nil, &r)
	return r.Info.UserID, mediaGone(err)
}

func (s *Synapse) DeleteMedia(ctx context.Context, id string) error {
	return mediaGone(s.adminDo(ctx, "DELETE", "/_synapse/admin/v1/media/"+url.PathEscape(s.serverName)+"/"+id, nil, nil))
}

func mediaGone(err error) error {
	var e *synapseError
	if errors.As(err, &e) && e.Status == http.StatusNotFound {
		return errNotFound
	}
	return err
}
