package main

import (
	"bytes"
	"io"
	"net/http"
	"os"
	"strings"
	"testing"
	"time"
)

func sticker(t *testing.T, name string) []byte {
	t.Helper()
	b, err := os.ReadFile("testdata/" + name + ".webp")
	if err != nil {
		t.Fatal(err)
	}
	return b
}

// raw посылает и получает байты вместо JSON.
func (w *world) raw(method, path, token string, body []byte) (int, http.Header, []byte) {
	w.t.Helper()
	req, _ := http.NewRequest(method, w.api.URL+path, bytes.NewReader(body))
	req.Header.Set("Authorization", "Bearer "+token)
	res, err := http.DefaultClient.Do(req)
	if err != nil {
		w.t.Fatal(err)
	}
	defer res.Body.Close()
	b, _ := io.ReadAll(res.Body)
	return res.StatusCode, res.Header, b
}

func TestStickerImages(t *testing.T) {
	for _, name := range []string{"alpha", "plain", "icc", "lossless"} {
		if err := checkSticker(sticker(t, name)); err != nil {
			t.Error(name, err)
		}
	}
	alpha, plain, lossless := sticker(t, "alpha"), sticker(t, "plain"), sticker(t, "lossless")
	edit := func(b []byte, at int, to ...byte) []byte {
		b = bytes.Clone(b)
		copy(b[at:], to)
		return b
	}
	bad := map[string][]byte{
		"пусто": nil, "не картинка": []byte("RIFF....WEBP........"), "половина": alpha[:len(alpha)/2], "хвост": append(bytes.Clone(alpha), 0, 0),
		"кадр больше обещанного":  edit(alpha, bytes.Index(alpha, []byte("VP8 "))+14, 0xff, 0x3f, 0xff, 0x3f),
		"большой простой кадр":    edit(plain, 26, 0xff, 0x3f, 0xff, 0x3f),
		"большой кадр без потерь": edit(lossless, 21, 0xff, 0xff, 0xff, 0x1f),
		"длина части за краем":    edit(plain, 16, 0xff, 0xff, 0xff, 0x7f),
	}
	for _, name := range []string{"exif", "xmp", "anim", "big"} {
		bad[name] = sticker(t, name)
	}
	for name, b := range bad {
		if checkSticker(b) != errStickerImage {
			t.Error("прошло:", name)
		}
	}
	// Испорченное содержимое при верной длине не должно ронять сервер.
	for at := 20; at < len(alpha); at += 37 {
		_ = checkSticker(edit(alpha, at, 0xff, 0x00, 0xff))
	}
}

func TestStickerPacks(t *testing.T) {
	w := newWorld(t)
	now := time.Now()
	w.app.now = func() time.Time { return now }
	admin, _ := w.join("Админ", "admin", "")
	mama, mamaID := w.join("Мама", "member", admin)
	papa, _ := w.join("Папа", "member", admin)
	const root = "/gate/v1/stickers/"
	create := func(token, title string) string {
		t.Helper()
		st, b := w.call("POST", root+"packs", token, map[string]string{"title": title})
		w.want(200, st, b)
		return b["id"].(string)
	}
	list := func(token, query string) []any {
		t.Helper()
		st, b := w.call("GET", root+"packs?query="+query, token, nil)
		w.want(200, st, b)
		return b["packs"].([]any)
	}
	mine := func(token, kind string) []any {
		t.Helper()
		st, b := w.call("GET", root+"mine", token, nil)
		w.want(200, st, b)
		return b[kind].([]any)
	}

	if _, b := w.call("GET", "/gate/v1/me", mama, nil); b["canStickers"] != true {
		t.Fatal(b)
	}
	for _, title := range []string{"", "  ", "а\nб", strings.Repeat("я", 33), "а\u202eб"} {
		st, b := w.call("POST", root+"packs", mama, map[string]string{"title": title})
		w.want(400, st, b)
	}
	id := create(mama, " Дача ")
	pack := root + "packs/" + id
	st, b := w.call("PUT", pack, mama, map[string]any{"published": true})
	if w.want(409, st, b); b["code"] != "sticker_empty" {
		t.Fatal(b)
	}

	// Картинки.
	var ids []string
	for _, name := range []string{"alpha", "plain", "alpha"} { // повтор не создаёт вторую
		st, _, raw := w.raw("POST", pack+"/stickers?emoji=%F0%9F%98%82", mama, sticker(t, name))
		w.want(200, st, string(raw))
		if one := strings.Split(string(raw), `"`)[3]; len(ids) < 2 {
			ids = append(ids, one)
		}
	}
	st, _, raw := w.raw("POST", pack+"/stickers", mama, make([]byte, stickerBytes+1))
	w.want(413, st, string(raw))
	st, _, raw = w.raw("POST", pack+"/stickers", mama, sticker(t, "exif"))
	w.want(422, st, string(raw))
	st, _, raw = w.raw("POST", pack+"/stickers", papa, sticker(t, "icc"))
	w.want(404, st, string(raw))

	// Черновик видит только автор, даже администратору он не виден.
	for _, token := range []string{papa, admin} {
		for _, path := range []string{pack, pack + "/" + ids[0]} {
			st, b = w.call("GET", path, token, nil)
			w.want(404, st, b)
		}
		st, b = w.call("PUT", root+"mine/"+id, token, nil)
		w.want(404, st, b)
		st, b = w.call("DELETE", pack, token, nil)
		w.want(404, st, b)
	}
	if len(list(papa, "")) != 0 || len(mine(mama, "own")) != 1 || len(mine(mama, "added")) != 0 {
		t.Fatal("черновик виден не там")
	}

	// Порядок, обложка, публикация.
	for _, order := range [][]string{{ids[0]}, {ids[0], ids[0]}, {ids[0], "нет"}} {
		st, b = w.call("PUT", pack, mama, map[string]any{"title": "Не должно сохраниться", "order": order})
		w.want(400, st, b)
	}
	st, b = w.call("PUT", pack, mama, map[string]any{"order": []string{ids[1], ids[0]}, "published": true})
	w.want(200, st, b)
	if b["title"] != "Дача" || b["cover"] != ids[1] || b["count"] != 2.0 || b["isAdded"] != true || b["stickers"].([]any)[0].(map[string]any)["emoji"] != "😂" {
		t.Fatal(b)
	}
	st, b = w.call("PUT", pack, papa, map[string]any{"title": "Чужой"})
	w.want(404, st, b)
	st, b = w.call("PUT", pack, admin, map[string]any{"title": "Чужой"})
	w.want(404, st, b)

	// Каталог. Папа маму не добавлял, поэтому имени автора не видит, а администратор видит.
	seen := list(papa, "%D0%B4%D0%90%D1%87")
	if len(seen) != 1 || seen[0].(map[string]any)["author"] != nil || seen[0].(map[string]any)["canDelete"] != false {
		t.Fatal(seen)
	}
	if a := list(admin, "")[0].(map[string]any); a["author"].(map[string]any)["userId"] != mamaID || a["canDelete"] != true {
		t.Fatal(a)
	}
	if len(list(papa, "%25")) != 0 {
		t.Fatal("поиск понял знак процента как шаблон")
	}
	st, head, raw := w.raw("GET", pack+"/"+ids[0], papa, nil)
	if w.want(200, st, string(raw)); !bytes.Equal(raw, sticker(t, "alpha")) || head.Get("Content-Type") != "image/webp" || !strings.Contains(head.Get("Cache-Control"), "immutable") {
		t.Fatal(head)
	}
	for range 2 {
		st, b = w.call("PUT", root+"mine/"+id, papa, nil)
		w.want(200, st, b)
	}
	if got := mine(papa, "added"); len(got) != 1 || len(got[0].(map[string]any)["stickers"].([]any)) != 2 || len(mine(papa, "own")) != 0 {
		t.Fatal(got)
	}
	st, b = w.call("DELETE", root+"mine/"+id, papa, nil)
	w.want(200, st, b)
	if len(mine(papa, "added")) != 0 {
		t.Fatal("не убрался")
	}

	// Последнюю картинку опубликованного набора убрать нельзя.
	st, b = w.call("DELETE", pack+"/stickers/"+ids[1], mama, nil)
	w.want(200, st, b)
	st, b = w.call("DELETE", pack+"/stickers/"+ids[0], mama, nil)
	if w.want(409, st, b); b["code"] != "sticker_last" {
		t.Fatal(b)
	}

	// Предел наборов. Забытые черновики через неделю освобождают место.
	for range packsPerPerson - 1 {
		create(mama, "Черновик")
	}
	st, b = w.call("POST", root+"packs", mama, map[string]string{"title": "Лишний"})
	w.want(409, st, b)
	now = now.Add(stickerDraftTTL + time.Hour)
	create(mama, "Новый")
	if len(mine(mama, "own")) != 2 {
		t.Fatal(mine(mama, "own"))
	}

	// Страницы каталога.
	for i := range packsOnPage {
		if _, err := w.app.store.db.Exec(`INSERT INTO sticker_packs(id,owner,title,published,created_at,updated_at) VALUES(?,'@x','Набор',1,0,0)`, "u-"+randomID(16)+string(rune('a'+i%26))); err != nil {
			t.Fatal(err)
		}
	}
	st, b = w.call("GET", root+"packs", papa, nil)
	if w.want(200, st, b); len(b["packs"].([]any)) != packsOnPage || b["next"] == "" {
		t.Fatal(b)
	}
	st, b = w.call("GET", root+"packs?after="+b["next"].(string), papa, nil)
	if w.want(200, st, b); len(b["packs"].([]any)) != 1 || b["next"] != "" {
		t.Fatal(b)
	}

	// Удалённый человек: черновики пропали, опубликованное осталось без имени. Администратор убирает набор у всех.
	w.call("PUT", root+"mine/"+id, papa, nil)
	st, b = w.call("DELETE", "/gate/v1/admin/members/"+mamaID, admin, nil)
	w.want(200, st, b)
	var left int
	w.app.store.db.QueryRow(`SELECT COUNT(*) FROM sticker_packs WHERE owner=?`, mamaID).Scan(&left)
	if left != 1 {
		t.Fatal(left)
	}
	st, b = w.call("DELETE", pack, papa, nil)
	w.want(404, st, b)
	st, b = w.call("DELETE", pack, admin, nil)
	w.want(200, st, b)
	w.app.store.db.QueryRow(`SELECT (SELECT COUNT(*) FROM sticker_items)+(SELECT COUNT(*) FROM sticker_added)`).Scan(&left)
	if left != 0 || len(mine(papa, "added")) != 0 {
		t.Fatal("после удаления остались картинки", left)
	}
	st, b = w.call("GET", root+"packs", "nobody", nil)
	w.want(401, st, b)
}
