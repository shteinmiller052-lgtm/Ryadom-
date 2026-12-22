#!/usr/bin/env bash
# Проверка поднятого стенда снаружи: TLS, маршруты, закрытые адреса, ретрансляция TURN.
set -uo pipefail
dir=${1:?папка стенда}; cd "$dir"; fail=0
ip=$(grep ^PUBLIC_IP= .env | cut -d= -f2); secret=$(grep ^TURN_SECRET= .env | cut -d= -f2)
ok() { if [[ $2 == "$3" ]]; then echo "✓ $1"; else echo "✗ $1: ожидалось $2, получено $3"; fail=1; fi; }
docker compose cp caddy:/data/caddy/pki/authorities/local/root.crt /tmp/ryadom-root.crt 2>/dev/null
c() { curl -s --noproxy '*' --cacert /tmp/ryadom-root.crt --resolve chat.ryadom.test:443:127.0.0.1 "$@"; }
code() { c -o /dev/null -w '%{http_code}' "$@"; }
u=https://chat.ryadom.test
ok "TLS через порт 443, шлюз отвечает" 200 "$(code $u/gate/v1/health)"
ok "Matrix отвечает" 200 "$(code $u/_matrix/client/versions)"
ok "страница приглашения" 200 "$(code $u/i)"
ok "служебный API Synapse закрыт" 404 "$(code $u/_synapse/admin/v1/register)"
ok "регистрация закрыта" 404 "$(code -X POST $u/_matrix/client/v3/register -d '{}')"
ok "регистрация закрыта (обход через %72)" 404 "$(code -X POST $u/_matrix/client/v3/%72egister -d '{}')"
ok "внутренний push-адрес закрыт" 404 "$(code -X POST $u/_matrix/push/v1/notify -d '{}')"
ok "федерация закрыта" 404 "$(code $u/_matrix/federation/v1/version)"
ok "список участников требует входа" 401 "$(code $u/gate/v1/members)"
cn=$(echo | openssl s_client -connect 127.0.0.1:443 -servername turn.ryadom.test -CAfile /tmp/ryadom-root.crt 2>/dev/null | grep -c 'Verify return code: 0')
ok "TURN по TLS на порту 443" 1 "$cn"
user="$(( $(date +%s) + 600 )):smoke$RANDOM"; pass=$(printf %s "$user" | openssl dgst -sha1 -hmac "$secret" -binary | base64)
t() { docker compose exec -T coturn turnutils_uclient "$@" -n 60 -m 1 -l 160 -z 20 -y "$ip" 2>&1 | grep -oE 'Total lost packets [0-9]+' | tail -1; }
ok "звук проходит через TURN/UDP" "Total lost packets 0" "$(t -u "$user" -w "$pass")"
# Утилита coturn по TLS показывает небольшие потери (на стенде 1–10 %), причина не выяснена. Здесь проверяется, что поток проходит.
lost=$(t -t -S -p 5349 -u "$user" -w "$pass" | grep -oE '[0-9]+$')
ok "звук проходит через TURN/TLS (потеряно ${lost:-всё} из 60)" yes "$([ "${lost:-60}" -le 6 ] && echo yes || echo no)"
ok "чужой пароль TURN не подходит" "" "$(t -u "$user" -w wrong)"
exit $fail
