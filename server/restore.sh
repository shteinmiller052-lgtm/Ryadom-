#!/usr/bin/env bash
# Восстанавливает копию на новом сервере, где «Рядом» ещё не запускали: ./restore.sh папка_копии
set -euo pipefail
cd "$(dirname "$0")"
umask 077
from=${1:?папка с копией}
[[ ! -e .env ]] || { echo "Здесь уже есть настроенный сервер (.env), ничего не меняю."; exit 1; }
[[ -z $(docker compose ls -aq --filter name='^ryadom$') && -z $(docker volume ls -q --filter name='^ryadom_') ]] || { echo "Здесь уже есть данные «Рядом», ничего не меняю."; exit 1; }
if [[ -f $from/synapse.dump.age ]]; then
  command -v age >/dev/null || { echo "Сначала: apt -y install age"; exit 1; }
  read -rsp "Вставьте ключ резервных копий и нажмите Enter: " key; echo
  part() { age -d -i <(printf '%s\n' "${key//[[:space:]]/}") "$from/$1.age"; }
else
  part() { cat "$from/$1"; }
fi
for f in config.tar synapse.dump synapse-data.tar gate.db; do part "$f" > /dev/null || { echo "Не открывается: $f"; exit 1; }; done
part config.tar | tar -xf -
./setup.sh
part synapse-data.tar | docker compose run --rm -T --no-deps --user 0 --entrypoint sh synapse -c 'tar -C /data -xf - && chown -R 991:991 /data'
docker compose up -d --wait postgres
part synapse.dump | docker compose exec -T postgres pg_restore -U synapse -d synapse --no-owner --exit-on-error
docker compose build gate
part gate.db | docker compose run --rm -T --no-deps --user 0 --entrypoint sh gate -c 'cat > /data/gate.db && chown -R gate /data'
echo "Готово. Дальше: docker compose up -d --build"
