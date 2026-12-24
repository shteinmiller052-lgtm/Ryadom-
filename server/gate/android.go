package main

import (
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"regexp"
	"sync"
	"time"
)

// Release узнаёт, какой APK выпущен последним. Файлы лежат в релизе GitHub, а имя APK меняется с каждой версией.
type Release struct {
	base string // адрес папки релиза, с чертой в конце
	http *http.Client
	mu   sync.Mutex
	apk  string
	next time.Time
}

var apkName = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._-]*\.apk$`)

func newRelease(base string) *Release {
	return &Release{base: base, http: &http.Client{Timeout: 8 * time.Second}}
}

// url спрашивает GitHub не чаще раза в пять минут. Если он не отвечает, годится прошлый ответ.
func (r *Release) url() (string, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if time.Now().After(r.next) {
		if name, err := r.latest(); err == nil {
			r.apk, r.next = name, time.Now().Add(5*time.Minute)
		} else {
			r.next = time.Now().Add(20 * time.Second)
			if r.apk == "" {
				r.next = time.Time{}
				return "", err
			}
		}
	}
	return r.base + r.apk, nil
}

func (r *Release) latest() (string, error) {
	res, err := r.http.Get(r.base + "android.json")
	if err != nil {
		return "", err
	}
	defer res.Body.Close()
	var v struct{ APK string }
	if res.StatusCode != 200 {
		return "", errors.New("релиз Android: " + res.Status)
	}
	if err := json.NewDecoder(io.LimitReader(res.Body, 64<<10)).Decode(&v); err != nil {
		return "", err
	}
	if !apkName.MatchString(v.APK) {
		return "", errors.New("релиз Android: странное имя файла")
	}
	return v.APK, nil
}

// download отправляет на свежий APK со страницы приглашения.
func (r *Release) download(w http.ResponseWriter, req *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	to, err := r.url()
	if err != nil {
		w.Header().Set("Content-Type", "text/plain; charset=utf-8")
		w.WriteHeader(http.StatusBadGateway)
		io.WriteString(w, "Сейчас не получилось найти файл. Попробуйте через минуту.")
		return
	}
	http.Redirect(w, req, to, http.StatusFound)
}
