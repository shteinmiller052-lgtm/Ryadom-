#!/usr/bin/env bash
# Резервная копия: база, ключ сервера, вложения (они зашифрованы), gate и настройки.
# Храните копию отдельно от сервера: в ней есть секреты.
set -euo pipefail
cd "$(dirname "$0")"
umask 077
out=${1:-backups/$(date +%F-%H%M)}; mkdir -p "$out"
docker compose exec -T postgres pg_dump -U synapse -Fc synapse > "$out/synapse.dump"
docker compose exec -T synapse tar -C /data -cf - signing.key media > "$out/synapse-data.tar"
docker compose exec -T gate gate backup /data/backup.db && docker compose exec -T gate cat /data/backup.db > "$out/gate.db"
docker compose exec -T gate rm /data/backup.db
tar -cf "$out/config.tar" .env secrets
echo "Сохранено в $out"
