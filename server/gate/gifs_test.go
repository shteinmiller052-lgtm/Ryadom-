package main

import "testing"

func TestGifKey(t *testing.T) {
	w := newWorld(t)
	mama, _ := w.join("Мама", "admin", "")
	if _, b := w.call("GET", "/gate/v1/me", mama, nil); b["canGifs"] != false {
		t.Fatal("без ключа поиска быть не должно", b)
	}
	code, b := w.call("GET", "/gate/v1/gifs", mama, nil)
	w.want(404, code, b)

	w.app.cfg.KlipyKey = "test-key"
	if _, b := w.call("GET", "/gate/v1/me", mama, nil); b["canGifs"] != true {
		t.Fatal(b)
	}
	code, b = w.call("GET", "/gate/v1/gifs", mama, nil)
	w.want(200, code, b)
	if b["provider"] != "klipy" || b["key"] != "test-key" {
		t.Fatal(b)
	}
	code, b = w.call("GET", "/gate/v1/gifs", "чужой", nil)
	w.want(401, code, b)
}
