package main

import (
	"bytes"
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"io"
	"net/http"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode"
	"unicode/utf8"

	"golang.org/x/image/webp"
)

// Наборы стикеров, которые добавляют сами люди. Каталог общий и сквозным шифрованием не защищён, приложение об этом предупреждает.
// Картинки лежат здесь же в базе, поэтому срок хранения вложений их не касается, а резервная копия берёт их вместе с остальным.

const (
	stickerSide     = 512
	stickerBytes    = 128 << 10
	stickersInPack  = 50
	packsPerPerson  = 10
	stickersTotal   = 100 << 20 // база целиком попадает в каждую ночную копию
	packsOnPage     = 50
	stickerDraftTTL = 7 * 24 * time.Hour
)

var (
	errStickerImage = errors.New("картинка не подходит: нужен неподвижный WebP 512×512 без метаданных")
	errStickerSize  = errors.New("картинка больше 128 КБ")
	errStickerLast  = errors.New("в наборе должна остаться хотя бы одна картинка")
	errStickerEmpty = errors.New("в наборе пока нет картинок")
	errStickerLimit = errors.New("достигнут предел: 50 картинок в наборе и 10 наборов на человека")
	errStickerFull  = errors.New("в каталоге закончилось место")
)

// picture уходит в ответ как есть. Под одним номером картинка никогда не меняется.
type picture []byte

type Sticker struct {
	ID    string `json:"id"`
	Emoji string `json:"emoji"`
}

type PackAuthor struct {
	UserID      string `json:"userId"`
	DisplayName string `json:"displayName"`
}

type Pack struct {
	ID        string      `json:"id"`
	Title     string      `json:"title"`
	Cover     string      `json:"cover"`
	Count     int         `json:"count"`
	Revision  int         `json:"revision"`
	Published bool        `json:"published"`
	IsMine    bool        `json:"isMine"`
	IsAdded   bool        `json:"isAdded"`
	CanDelete bool        `json:"canDelete"`
	Author    *PackAuthor `json:"author,omitempty"` // только тому, кто и так видит этого человека
	Stickers  []Sticker   `json:"stickers,omitempty"`
}

// checkSticker пропускает только неподвижный WebP нужного размера без лишних частей: в метаданных бывает место съёмки.
func checkSticker(b []byte) error {
	if len(b) < 20 || string(b[:4]) != "RIFF" || string(b[8:12]) != "WEBP" || int(binary.LittleEndian.Uint32(b[4:])) != len(b)-8 {
		return errStickerImage
	}
	frames := 0
	for at := 12; at < len(b); {
		if at+8 > len(b) || !slices.Contains([]string{"VP8 ", "VP8L", "VP8X", "ALPH", "ICCP"}, string(b[at:at+4])) {
			return errStickerImage
		}
		size := int(binary.LittleEndian.Uint32(b[at+4:]))
		if at+8+size+size%2 > len(b) {
			return errStickerImage
		}
		// Размер самого кадра узнаём до распаковки: заголовок файла может обещать другой, а большой кадр занял бы много памяти.
		if kind, part := string(b[at:at+4]), b[at+8:at+8+size]; kind == "VP8 " || kind == "VP8L" {
			if frames++; frames > 1 || !isStickerFrame(kind, part) {
				return errStickerImage
			}
		}
		at += 8 + size + size%2
	}
	if c, err := webp.DecodeConfig(bytes.NewReader(b)); err != nil || c.Width != stickerSide || c.Height != stickerSide {
		return errStickerImage
	}
	unpacking.Lock()
	defer unpacking.Unlock()
	if _, err := webp.Decode(bytes.NewReader(b)); err != nil {
		return errStickerImage
	}
	return nil
}

var unpacking sync.Mutex

func isStickerFrame(kind string, b []byte) bool {
	if len(b) < 10 {
		return false
	}
	if kind == "VP8L" {
		bits := binary.LittleEndian.Uint32(b[1:])
		return b[0] == 0x2f && bits&0x3fff == stickerSide-1 && bits>>14&0x3fff == stickerSide-1
	}
	width, height := binary.LittleEndian.Uint16(b[6:])&0x3fff, binary.LittleEndian.Uint16(b[8:])&0x3fff
	return b[3] == 0x9d && b[4] == 0x01 && b[5] == 0x2a && width == stickerSide && height == stickerSide
}

func plainText(s string) bool {
	return utf8.ValidString(s) && !strings.ContainsFunc(s, func(r rune) bool {
		return unicode.IsControl(r) || r == '\u2028' || r == '\u2029' || unicode.Is(unicode.Cf, r) && r != '\u200d'
	})
}

func cleanPackTitle(s string) (string, error) {
	s = strings.TrimSpace(s)
	if n := utf8.RuneCountInString(s); n < 1 || n > 32 || !plainText(s) {
		return "", badRequest("название набора: от 1 до 32 знаков")
	}
	return s, nil
}

// packs читает наборы, которые видны человеку: опубликованные и свои черновики.
func (a *App) packs(s session, where, order string, args ...any) ([]Pack, error) {
	rows, err := a.store.db.Query(`SELECT p.id,p.title,p.cover,p.published,p.revision,p.owner,
		(SELECT COUNT(*) FROM sticker_items WHERE pack=p.id),
		COALESCE((SELECT id FROM sticker_items WHERE pack=p.id ORDER BY position LIMIT 1),''),
		EXISTS(SELECT 1 FROM sticker_added WHERE pack=p.id AND user_id=?1),
		COALESCE((SELECT display_name FROM members m WHERE m.user_id=p.owner AND m.removed_at IS NULL
			AND (p.owner=?1 OR ?2 OR m.role='admin' OR EXISTS(SELECT 1 FROM contacts WHERE owner=?1 AND user=p.owner))),'')
		FROM sticker_packs p WHERE (p.published OR p.owner=?1) AND `+where+` ORDER BY `+order,
		append([]any{s.UserID, s.Role == "admin"}, args...)...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []Pack{}
	for rows.Next() {
		var p Pack
		var owner, first, author string
		if err := rows.Scan(&p.ID, &p.Title, &p.Cover, &p.Published, &p.Revision, &owner, &p.Count, &first, &p.IsAdded, &author); err != nil {
			return nil, err
		}
		if p.Cover == "" {
			p.Cover = first
		}
		p.IsMine = owner == s.UserID
		p.CanDelete = p.IsMine || s.Role == "admin"
		if author != "" {
			p.Author = &PackAuthor{owner, author}
		}
		out = append(out, p)
	}
	return out, rows.Err()
}

// fill добавляет список картинок. Отдельным проходом: соединение с базой одно.
func (a *App) fill(packs []Pack) ([]Pack, error) {
	for i := range packs {
		rows, err := a.store.db.Query(`SELECT id,emoji FROM sticker_items WHERE pack=? ORDER BY position`, packs[i].ID)
		if err != nil {
			return nil, err
		}
		for rows.Next() {
			var one Sticker
			if err := rows.Scan(&one.ID, &one.Emoji); err != nil {
				rows.Close()
				return nil, err
			}
			packs[i].Stickers = append(packs[i].Stickers, one)
		}
		if err := rows.Err(); err != nil {
			return nil, err
		}
	}
	return packs, nil
}

func (a *App) pack(s session, id string) (Pack, error) {
	found, err := a.packs(s, "p.id=?3", "p.id", id)
	if err != nil {
		return Pack{}, err
	}
	if len(found) == 0 {
		return Pack{}, errNotFound
	}
	found, err = a.fill(found)
	if err != nil {
		return Pack{}, err
	}
	return found[0], nil
}

// catalog отдаёт опубликованные наборы, новые сверху. Регистр сравниваем здесь: SQLite не знает русских букв.
func (a *App) catalog(s session, query, after string) (any, error) {
	from := 0
	if after != "" {
		n, err := strconv.Atoi(after)
		if err != nil || n < 0 {
			return nil, badRequest("неверная страница")
		}
		from = n
	}
	all, err := a.packs(s, "p.published AND (?3=0 OR p.seq<?3)", "p.seq DESC", from)
	if err != nil {
		return nil, err
	}
	query = strings.ToLower(strings.TrimSpace(query))
	found := slices.DeleteFunc(all, func(p Pack) bool { return !strings.Contains(strings.ToLower(p.Title), query) })
	next := ""
	if len(found) > packsOnPage {
		found = found[:packsOnPage]
		var seq int
		if err := a.store.db.QueryRow(`SELECT seq FROM sticker_packs WHERE id=?`, found[packsOnPage-1].ID).Scan(&seq); err != nil {
			return nil, err
		}
		next = strconv.Itoa(seq)
	}
	return map[string]any{"packs": found, "next": next}, nil
}

func (a *App) myPacks(s session) (any, error) {
	added, err := a.packs(s, "EXISTS(SELECT 1 FROM sticker_added WHERE pack=p.id AND user_id=?1)", "(SELECT added_at FROM sticker_added WHERE pack=p.id AND user_id=?1),p.seq")
	if err != nil {
		return nil, err
	}
	own, err := a.packs(s, "p.owner=?1", "p.seq")
	if err != nil {
		return nil, err
	}
	if added, err = a.fill(added); err != nil {
		return nil, err
	}
	if own, err = a.fill(own); err != nil {
		return nil, err
	}
	return map[string]any{"added": added, "own": own}, nil
}

func (a *App) stickerPicture(s session, pack, id string) (any, error) {
	var data []byte
	err := a.store.db.QueryRow(`SELECT i.data FROM sticker_items i JOIN sticker_packs p ON p.id=i.pack
		WHERE i.pack=? AND i.id=? AND (p.published OR p.owner=?)`, pack, id, s.UserID).Scan(&data)
	return picture(data), noRows(err)
}

func (a *App) addPack(s session, id string) error {
	r, err := a.store.db.Exec(`INSERT INTO sticker_added SELECT ?1,id,?2 FROM sticker_packs WHERE id=?3 AND (published OR owner=?1)
		ON CONFLICT DO UPDATE SET added_at=added_at`, s.UserID, a.now().Unix(), id)
	return changed(r, err)
}

// changed отвечает «не найдено», если запрос ничего не поменял.
func changed(r sql.Result, err error) error {
	if err != nil {
		return err
	}
	if n, _ := r.RowsAffected(); n == 0 {
		return errNotFound
	}
	return nil
}

func (a *App) createPack(s session, title string) (any, error) {
	title, err := cleanPackTitle(title)
	if err != nil {
		return nil, err
	}
	now := a.now()
	if _, err := a.store.db.Exec(`DELETE FROM sticker_packs WHERE NOT published AND updated_at<?`, now.Add(-stickerDraftTTL).Unix()); err != nil {
		return nil, err
	}
	b := make([]byte, 8)
	rand.Read(b)
	id := "u-" + hex.EncodeToString(b)
	r, err := a.store.db.Exec(`INSERT INTO sticker_packs(id,owner,title,created_at,updated_at) SELECT ?1,?2,?3,?4,?4
		WHERE (SELECT COUNT(*) FROM sticker_packs WHERE owner=?2)<?5`, id, s.UserID, title, now.Unix(), packsPerPerson)
	if err := changed(r, err); errors.Is(err, errNotFound) {
		return nil, errStickerLimit
	} else if err != nil {
		return nil, err
	}
	return a.pack(s, id)
}

// editing выполняет правку своего набора целиком или никак и отмечает новую версию.
func (a *App) editing(s session, pack string, edit func(tx *sql.Tx, published bool) error) error {
	tx, err := a.store.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var published bool
	if err := tx.QueryRow(`SELECT published FROM sticker_packs WHERE id=? AND owner=?`, pack, s.UserID).Scan(&published); err != nil {
		return noRows(err)
	}
	if err := edit(tx, published); err != nil {
		return err
	}
	if _, err := tx.Exec(`UPDATE sticker_packs SET revision=revision+1,updated_at=? WHERE id=?`, a.now().Unix(), pack); err != nil {
		return err
	}
	return tx.Commit()
}

func (a *App) addSticker(s session, w http.ResponseWriter, r *http.Request, pack, emoji string) (any, error) {
	if !a.uploads.ok(s.UserID) {
		return nil, errTooMany
	}
	if len(emoji) > 32 || !plainText(emoji) {
		return nil, badRequest("неверный эмодзи")
	}
	data, err := io.ReadAll(http.MaxBytesReader(w, r.Body, stickerBytes))
	var tooBig *http.MaxBytesError
	if errors.As(err, &tooBig) {
		return nil, errStickerSize
	}
	if err != nil {
		return nil, badRequest("картинка не дошла")
	}
	if err := checkSticker(data); err != nil {
		return nil, err
	}
	sum := sha256.Sum256(data)
	one := Sticker{hex.EncodeToString(sum[:8]), emoji}
	err = a.editing(s, pack, func(tx *sql.Tx, _ bool) error {
		var known bool
		var count, total int
		if err := tx.QueryRow(`SELECT EXISTS(SELECT 1 FROM sticker_items WHERE pack=?1 AND id=?2),(SELECT COUNT(*) FROM sticker_items WHERE pack=?1),
			(SELECT COALESCE(SUM(LENGTH(data)),0) FROM sticker_items)`, pack, one.ID).Scan(&known, &count, &total); err != nil {
			return err
		}
		if known { // повтор после обрыва связи
			_, err := tx.Exec(`UPDATE sticker_items SET emoji=? WHERE pack=? AND id=?`, emoji, pack, one.ID)
			return err
		}
		if count >= stickersInPack {
			return errStickerLimit
		}
		if total+len(data) > stickersTotal {
			return errStickerFull
		}
		_, err := tx.Exec(`INSERT INTO sticker_items(pack,id,emoji,position,data) VALUES(?1,?2,?3,(SELECT COALESCE(MAX(position),0)+1 FROM sticker_items WHERE pack=?1),?4)`,
			pack, one.ID, emoji, data)
		return err
	})
	return one, err
}

type PackEdit struct {
	Title     *string  `json:"title"`
	Cover     *string  `json:"cover"`
	Order     []string `json:"order"`
	Published *bool    `json:"published"`
}

func (a *App) editPack(s session, pack string, in PackEdit) (any, error) {
	err := a.editing(s, pack, func(tx *sql.Tx, wasPublished bool) error {
		if in.Title != nil {
			title, err := cleanPackTitle(*in.Title)
			if err != nil {
				return err
			}
			if _, err := tx.Exec(`UPDATE sticker_packs SET title=? WHERE id=?`, title, pack); err != nil {
				return err
			}
		}
		var count int
		if err := tx.QueryRow(`SELECT COUNT(*) FROM sticker_items WHERE pack=?`, pack).Scan(&count); err != nil {
			return err
		}
		if in.Order != nil {
			if len(in.Order) != count {
				return badRequest("в порядке должны быть все картинки набора")
			}
			seen := map[string]bool{}
			for i, id := range in.Order {
				r, err := tx.Exec(`UPDATE sticker_items SET position=? WHERE pack=? AND id=?`, i+1, pack, id)
				if err := changed(r, err); errors.Is(err, errNotFound) || err == nil && seen[id] {
					return badRequest("в порядке должны быть все картинки набора")
				} else if err != nil {
					return err
				}
				seen[id] = true
			}
		}
		if in.Cover != nil {
			r, err := tx.Exec(`UPDATE sticker_packs SET cover=?1 WHERE id=?2 AND (?1='' OR EXISTS(SELECT 1 FROM sticker_items WHERE pack=?2 AND id=?1))`, *in.Cover, pack)
			if err := changed(r, err); errors.Is(err, errNotFound) {
				return badRequest("такой картинки в наборе нет")
			} else if err != nil {
				return err
			}
		}
		if in.Published == nil || *in.Published == wasPublished {
			return nil
		}
		if *in.Published {
			if count == 0 {
				return errStickerEmpty
			}
			if _, err := tx.Exec(`INSERT INTO sticker_added VALUES(?,?,?) ON CONFLICT DO NOTHING`, s.UserID, pack, a.now().Unix()); err != nil {
				return err
			}
		}
		_, err := tx.Exec(`UPDATE sticker_packs SET published=? WHERE id=?`, *in.Published, pack)
		return err
	})
	if err != nil {
		return nil, err
	}
	return a.pack(s, pack)
}

func (a *App) dropSticker(s session, pack, id string) error {
	return a.editing(s, pack, func(tx *sql.Tx, published bool) error {
		r, err := tx.Exec(`DELETE FROM sticker_items WHERE pack=? AND id=?`, pack, id)
		if err := changed(r, err); err != nil {
			return err
		}
		var left int
		if err := tx.QueryRow(`SELECT COUNT(*) FROM sticker_items WHERE pack=?`, pack).Scan(&left); err != nil {
			return err
		}
		if published && left == 0 {
			return errStickerLast
		}
		_, err = tx.Exec(`UPDATE sticker_packs SET cover='' WHERE id=? AND cover=?`, pack, id)
		return err
	})
}

func (a *App) dropPack(s session, pack string) error {
	// Чужой черновик администратору не виден, поэтому и удалить его нельзя.
	r, err := a.store.db.Exec(`DELETE FROM sticker_packs WHERE id=? AND (owner=? OR published AND ?)`, pack, s.UserID, s.Role == "admin")
	if err := changed(r, err); err != nil {
		return err
	}
	a.store.audit(s.UserID, "stickers.delete", pack)
	return nil
}

// dropStickersOf убирает черновики удалённого человека. Опубликованные наборы остаются, лишнее убирает администратор.
func (s *Store) dropStickersOf(user string) error {
	if _, err := s.db.Exec(`DELETE FROM sticker_added WHERE user_id=?`, user); err != nil {
		return err
	}
	_, err := s.db.Exec(`DELETE FROM sticker_packs WHERE owner=? AND NOT published`, user)
	return err
}

func (a *App) stickerRoutes(m *http.ServeMux) {
	m.HandleFunc("GET /gate/v1/stickers/packs", a.authed(false, func(s session, _ http.ResponseWriter, r *http.Request) (any, error) {
		return a.catalog(s, r.URL.Query().Get("query"), r.URL.Query().Get("after"))
	}))
	m.HandleFunc("POST /gate/v1/stickers/packs", a.authed(false, func(s session, w http.ResponseWriter, r *http.Request) (any, error) {
		in, err := decode[struct {
			Title string `json:"title"`
		}](w, r)
		if err != nil {
			return nil, err
		}
		return a.createPack(s, in.Title)
	}))
	m.HandleFunc("GET /gate/v1/stickers/packs/{id}", a.authed(false, func(s session, _ http.ResponseWriter, r *http.Request) (any, error) {
		return a.pack(s, r.PathValue("id"))
	}))
	m.HandleFunc("PUT /gate/v1/stickers/packs/{id}", a.authed(false, func(s session, w http.ResponseWriter, r *http.Request) (any, error) {
		in, err := decode[PackEdit](w, r)
		if err != nil {
			return nil, err
		}
		return a.editPack(s, r.PathValue("id"), in)
	}))
	m.HandleFunc("DELETE /gate/v1/stickers/packs/{id}", a.authed(false, func(s session, _ http.ResponseWriter, r *http.Request) (any, error) {
		return nil, a.dropPack(s, r.PathValue("id"))
	}))
	m.HandleFunc("GET /gate/v1/stickers/packs/{id}/{sticker}", a.authed(false, func(s session, _ http.ResponseWriter, r *http.Request) (any, error) {
		return a.stickerPicture(s, r.PathValue("id"), r.PathValue("sticker"))
	}))
	m.HandleFunc("POST /gate/v1/stickers/packs/{id}/stickers", a.authed(false, func(s session, w http.ResponseWriter, r *http.Request) (any, error) {
		return a.addSticker(s, w, r, r.PathValue("id"), r.URL.Query().Get("emoji"))
	}))
	m.HandleFunc("DELETE /gate/v1/stickers/packs/{id}/stickers/{sticker}", a.authed(false, func(s session, _ http.ResponseWriter, r *http.Request) (any, error) {
		return nil, a.dropSticker(s, r.PathValue("id"), r.PathValue("sticker"))
	}))
	m.HandleFunc("GET /gate/v1/stickers/mine", a.authed(false, func(s session, _ http.ResponseWriter, _ *http.Request) (any, error) {
		return a.myPacks(s)
	}))
	m.HandleFunc("PUT /gate/v1/stickers/mine/{id}", a.authed(false, func(s session, _ http.ResponseWriter, r *http.Request) (any, error) {
		return nil, a.addPack(s, r.PathValue("id"))
	}))
	m.HandleFunc("DELETE /gate/v1/stickers/mine/{id}", a.authed(false, func(s session, _ http.ResponseWriter, r *http.Request) (any, error) {
		_, err := a.store.db.Exec(`DELETE FROM sticker_added WHERE user_id=? AND pack=?`, s.UserID, r.PathValue("id"))
		return nil, err
	}))
}
