#!/usr/bin/env bash
# Создаёт ключ для резервных копий. На сервере остаётся только открытая часть: ею можно зашифровать, но не прочитать.
set -euo pipefail
cd "$(dirname "$0")"
command -v age-keygen >/dev/null || { echo "Сначала: apt -y install age"; exit 1; }
if [[ -f backup.pub ]]; then
  read -rp "Ключ уже есть. Новый подойдёт только к новым копиям, прежний храните для старых. Создать новый? (да/нет) " a
  [[ $a == да ]] || exit 0
fi
key=$(age-keygen 2>/dev/null | grep '^AGE-SECRET-KEY-')
printf '\nСохраните эту строку в менеджере паролей. Не в чате и не на сервере.\nБез неё копии не откроет никто, и показана она один раз:\n\n%s\n\n' "$key"
read -rsp "Вставьте её сюда из менеджера паролей для проверки и нажмите Enter: " again; echo
[[ ${again//[[:space:]]/} == "$key" ]] || { echo "Не совпало, ничего не изменилось. Запустите ещё раз."; exit 1; }
age-keygen -y <<<"$key" > backup.pub.new
mv backup.pub.new backup.pub
echo "Готово: новые копии шифруются. Очистите экран командой clear."
