#!/usr/bin/env bash
# Первичная настройка сервера «Рядом». Повторный запуск не меняет уже созданные секреты.
set -euo pipefail
cd "$(dirname "$0")"
umask 077

if [[ ! -f .env ]]; then
  DOMAIN=${DOMAIN:-}; FAMILY_NAME=${FAMILY_NAME:-}; PUBLIC_IP=${PUBLIC_IP:-}
  [[ -n $DOMAIN ]] || read -rp "Домен (например example.ru): " DOMAIN
  [[ -n $FAMILY_NAME ]] || read -rp "Название семьи (например Семья Ивановых): " FAMILY_NAME
  [[ -n $PUBLIC_IP ]] || read -rp "Публичный IP этого сервера: " PUBLIC_IP
  [[ $DOMAIN =~ ^[a-z0-9.-]+\.[a-z0-9-]+$ ]] || { echo "Домен пишется строчными латинскими буквами"; exit 1; }
  [[ $PUBLIC_IP =~ ^[0-9.]+$ ]] || { echo "Нужен адрес IPv4"; exit 1; }
  s() { openssl rand -hex 32; }
  cat > .env <<ENV
DOMAIN=$DOMAIN
PUBLIC_IP=$PUBLIC_IP
FAMILY_NAME=$FAMILY_NAME

MATRIX_SERVER_NAME=chat.$DOMAIN
PUBLIC_URL=https://chat.$DOMAIN
TURN_HOST=turn.$DOMAIN

POSTGRES_PASSWORD=$(s)
SYNAPSE_SHARED_SECRET=$(s)
TURN_SECRET=$(s)
MACAROON_SECRET=$(s)
FORM_SECRET=$(s)

# Заполните после создания ключа APNs
IOS_BUNDLE_ID=
APNS_KEY_PATH=
APNS_KEY_ID=
APNS_TEAM_ID=
ENV
fi

get() { grep -m1 "^$1=" .env | cut -d= -f2-; }
mkdir -p generated secrets
sed -e "s|@DOMAIN@|$(get DOMAIN)|g" -e "s|@POSTGRES_PASSWORD@|$(get POSTGRES_PASSWORD)|" \
    -e "s|@SYNAPSE_SHARED_SECRET@|$(get SYNAPSE_SHARED_SECRET)|" -e "s|@MACAROON_SECRET@|$(get MACAROON_SECRET)|" \
    -e "s|@FORM_SECRET@|$(get FORM_SECRET)|" synapse/homeserver.yaml.tmpl > generated/homeserver.yaml
# Контейнеры работают не от root; сами папки закрыты от других пользователей сервера.
chmod 711 generated; chmod 644 generated/homeserver.yaml; chmod 755 secrets
chmod 644 synapse/log.config caddy/Caddyfile caddy/site/* haproxy/haproxy.cfg coturn/start.sh
chmod 755 synapse caddy caddy/site caddy/extra haproxy coturn; find secrets -name '*.p8' -exec chmod 644 {} +
chmod 700 .

docker compose run --rm --no-deps --user 0 --entrypoint sh synapse -c \
  'mkdir -p /data/media && python -m synapse.app.homeserver -c /config/homeserver.yaml --generate-keys && chown -R 991:991 /data'
echo "Готово. Дальше: docker compose up -d --build"
