#!/usr/bin/env bash
# Записывает ключ KLIPY для поиска гифок. Ключ не показывается на экране и не остаётся в истории команд.
set -euo pipefail
cd "$(dirname "$0")"
umask 077
[[ -f .env ]] || { echo "Нет файла .env: сначала ./setup.sh"; exit 1; }
read -rsp "Вставьте ключ KLIPY и нажмите Enter (пусто: выключить гифки): " key; echo
key=${key//[[:space:]]/}
[[ $key =~ ^[A-Za-z0-9_-]*$ ]] || { echo "Это не похоже на ключ, ничего не изменено"; exit 1; }
{ grep -v '^KLIPY_KEY=' .env || true; echo "KLIPY_KEY=$key"; } > .env.new
mv .env.new .env
docker compose up -d gate
if [[ -n $key ]]; then echo "Готово: гифки включены"; else echo "Готово: гифки выключены"; fi
