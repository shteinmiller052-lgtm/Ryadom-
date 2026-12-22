#!/usr/bin/env bash
# Поднимает настоящий стек рядом с фальшивым APNs для сквозных тестов.
set -euo pipefail
src=$(cd "$(dirname "$0")/.." && pwd); dir=${1:?папка для стенда}
mkdir -p "$dir"; cp -r "$src"/. "$dir"/; cd "$dir"
rm -f .env
DOMAIN=ryadom.test FAMILY_NAME="Тестовая семья" PUBLIC_IP=$(hostname -I | awk '{print $1}') ./setup.sh
openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out secrets/test.p8 2>/dev/null; chmod 644 secrets/test.p8
sed -i -e 's|^IOS_BUNDLE_ID=.*|IOS_BUNDLE_ID=app.ryadom.test|' -e 's|^APNS_KEY_PATH=.*|APNS_KEY_PATH=/secrets/test.p8|' \
  -e 's|^APNS_KEY_ID=.*|APNS_KEY_ID=TESTKEY|' -e 's|^APNS_TEAM_ID=.*|APNS_TEAM_ID=TESTTEAM|' \
  -e 's|^PUBLIC_URL=.*|PUBLIC_URL=http://chat.ryadom.test:9080|' .env
printf 'CADDY_GLOBAL=local_certs\nAPNS_PROD_URL=http://172.29.77.1:9090\nAPNS_SANDBOX_URL=http://172.29.77.1:9090\n' >> .env
# Synapse сообщает клиентам этот адрес при входе
sed -i 's|^public_baseurl:.*|public_baseurl: "http://chat.ryadom.test:9080/"|' generated/homeserver.yaml
printf 'http://chat.ryadom.test:9080 {\n\timport app\n}\n' > caddy/extra/test.caddy
cat > docker-compose.override.yml <<'Y'
services:
  caddy:
    ports: [ "9080:9080" ]
Y
[[ -z ${VENDOR:-} ]] || (cd gate && go mod vendor)   # сборка без доступа контейнера в сеть
docker compose up -d --build --wait --wait-timeout 150 synapse gate caddy
docker compose up -d haproxy coturn
