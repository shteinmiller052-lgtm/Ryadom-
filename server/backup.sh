#!/usr/bin/env bash
# Резервная копия: база, ключ сервера, вложения (они зашифрованы), gate и настройки.
# С ключом от backup-key.sh каждая часть шифруется на лету. Восстановление: restore.sh.
set -euo pipefail
cd "$(dirname "$0")"
umask 077
keep=7 # сколько последних зашифрованных копий оставлять
out=${1:-backups/$(date +%F-%H%M)}
part=$out.part; rm -rf "$part"; mkdir -p "$part"
trap 'rm -rf "$part"' EXIT
if [[ -s backup.pub ]]; then
  command -v age >/dev/null || { echo "Копия не сделана: нет программы age (apt -y install age)" >&2; exit 1; }
  save() { age -R backup.pub -o "$part/$1.age"; }
else
  echo "Внимание: копия не зашифрована. Создайте ключ: ./backup-key.sh" >&2
  save() { cat > "$part/$1"; }
fi
# Копия не должна занять последнее место: без него остановится сам сервер.
need=$(docker compose exec -T synapse du -sk /data | cut -f1); free=$(df -Pk . | awk 'NR==2 {print $4}')
(( free > need + ${RESERVE_KB:-3000000} )) || { echo "Копия не сделана: мало места на диске (свободно $((free / 1024)) МБ)" >&2; exit 1; }
docker compose exec -T postgres pg_dump -U synapse -Fc synapse | save synapse.dump
docker compose exec -T synapse tar -C /data -cf - signing.key media | save synapse-data.tar
docker compose exec -T gate gate backup /data/backup.db
docker compose exec -T gate cat /data/backup.db | save gate.db
docker compose exec -T gate rm /data/backup.db
tar -cf - .env secrets $([[ ! -f backup.pub ]] || echo backup.pub) | save config.tar
[[ ! -e $out ]] || { echo "Уже есть: $out" >&2; exit 1; }
mv "$part" "$out"
echo "Сохранено в $out"
# Убираются только лишние зашифрованные копии. Незашифрованные скрипт не трогает.
if [[ -z ${1:-} && -s backup.pub ]]; then
  ls -d backups/*/synapse.dump.age | sort -r | tail -n +$((keep + 1)) | while read -r f; do rm -r "$(dirname "$f")"; done
fi
