// gate — небольшой сервер «Рядом»: приглашения, push, вызовы и доступ к TURN.
package main

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"
)

func newApp(cfg Config) (*App, error) {
	st, err := openStore(cfg.DBPath)
	if err != nil {
		return nil, err
	}
	log := slog.New(slog.NewTextHandler(os.Stderr, nil))
	push, err := newAPNS(cfg)
	if err != nil {
		if !errors.Is(err, errNoAPNS) {
			return nil, fmt.Errorf("APNs: %w", err)
		}
		log.Warn("push выключены: " + err.Error())
	}
	return &App{cfg: cfg, store: st, synapse: newSynapse(cfg, st), apns: push, log: log, now: time.Now, presence: newPresence(),
		calls:   &Calls{m: map[string]*Call{}},
		limit:   &Limiter{hits: map[string][]time.Time{}, max: 40, per: time.Minute},
		search:  &Limiter{hits: map[string][]time.Time{}, max: 30, per: time.Minute},
		uploads: &Limiter{hits: map[string][]time.Time{}, max: 120, per: time.Minute}}, nil
}

func main() {
	if err := run(); err != nil {
		fmt.Fprintln(os.Stderr, "Ошибка:", err)
		os.Exit(1)
	}
}

func run() error {
	cmd := "serve"
	if len(os.Args) > 1 {
		cmd = os.Args[1]
	}
	if cmd == "health" {
		c := http.Client{Timeout: 3 * time.Second}
		res, err := c.Get("http://127.0.0.1" + env("GATE_LISTEN", ":8080") + "/gate/v1/health")
		if err != nil {
			return err
		}
		if res.StatusCode != 200 {
			return errors.New(res.Status)
		}
		return nil
	}
	cfg, err := loadConfig()
	if err != nil {
		return err
	}
	app, err := newApp(cfg)
	if err != nil {
		return err
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	switch cmd {
	case "serve":
		return app.serve(ctx)
	case "bootstrap": // первое приглашение: запускается только из консоли сервера
		if len(os.Args) < 3 {
			return errors.New(`укажите имя: gate bootstrap "Имя"`)
		}
		inv, err := app.createInvite("console", InviteRequest{DisplayName: os.Args[2], Role: "admin"}, true)
		if err != nil {
			return err
		}
		fmt.Printf("Приглашение администратора (действует 48 часов, один раз):\n\n%s\n\nКонтрольный код: %s\n", inv.Link, inv.Code)
		return nil
	case "doctor":
		return app.doctor(ctx)
	case "backup": // согласованная копия базы без остановки сервера
		if len(os.Args) < 3 {
			return errors.New("укажите файл: gate backup /data/backup.db")
		}
		_ = os.Remove(os.Args[2])
		_, err := app.store.db.Exec(`VACUUM INTO ?`, os.Args[2])
		return err
	}
	return errors.New("команды: serve, bootstrap, doctor, backup, health")
}

func (a *App) serve(ctx context.Context) error {
	pub := &http.Server{Addr: a.cfg.Listen, Handler: a.routes(), ReadHeaderTimeout: 10 * time.Second}
	in := http.NewServeMux()
	in.HandleFunc("POST /_matrix/push/v1/notify", a.matrixNotify)
	priv := &http.Server{Addr: a.cfg.ListenInternal, Handler: in, ReadHeaderTimeout: 10 * time.Second}
	errs := make(chan error, 2)
	go a.carryOverUntilDone(ctx)
	go func() { errs <- pub.ListenAndServe() }()
	go func() { errs <- priv.ListenAndServe() }()
	a.log.Info("gate запущен", "public", a.cfg.Listen, "internal", a.cfg.ListenInternal)
	select {
	case err := <-errs:
		return err
	case <-ctx.Done():
		sctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = priv.Shutdown(sctx)
		return pub.Shutdown(sctx)
	}
}

// doctor проверяет то, что чаще всего мешает на новом сервере.
func (a *App) doctor(ctx context.Context) error {
	bad := false
	check := func(name string, err error) {
		if err != nil {
			bad = true
			fmt.Printf("✗ %s: %v\n", name, err)
		} else {
			fmt.Printf("✓ %s\n", name)
		}
	}
	_, err := a.synapse.admin(ctx)
	check("Synapse и служебный доступ", err)
	if a.apns == nil {
		check("Ключ APNs", errNoAPNS)
	} else {
		// Заведомо неверный токен: ответ BadDeviceToken значит, что связь и ключ в порядке.
		err := a.apns.send(ctx, fmt.Sprintf("%064d", 0), false, "alert", time.Minute, alertPayload("", "", nil, nil))
		var ae *APNSError
		if errors.As(err, &ae) && ae.Reason == "BadDeviceToken" {
			err = nil
		}
		check("Связь с Apple и ключ APNs", err)
	}
	conn, err := net.DialTimeout("tcp", a.cfg.TURNHost+":3478", 5*time.Second)
	if err == nil {
		conn.Close()
	}
	check("TURN "+a.cfg.TURNHost+":3478", err)
	if bad {
		return errors.New("есть проблемы, см. выше")
	}
	return nil
}
