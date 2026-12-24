# Сервер

Займёт около часа. Нужны компьютер с Windows, виртуальный сервер и домен.

## 1. Что купить

- **VPS в России:** Ubuntu 24.04, 2 ядра, 4 ГБ памяти, 40 ГБ SSD, отдельный адрес IPv4. Берите сначала на месяц.
- **Домен**, например `example.ru`. Ниже подставляйте свой.

В настройках домена создайте две записи типа A с адресом сервера: `chat` и `turn`.

## 2. Войти на сервер

Откройте на Windows «Терминал» (PowerShell):

```powershell
ssh root@АДРЕС_СЕРВЕРА
```

## 3. Подготовить

```bash
apt update && apt -y upgrade
curl -fsSL https://get.docker.com | sh
apt -y install ufw unattended-upgrades
ufw allow 22/tcp && ufw allow 80/tcp && ufw allow 443/tcp
ufw allow 3478 && ufw allow 5349/tcp && ufw allow 49160:49999/udp
ufw --force enable
```

Если у хостинга есть свой межсетевой экран, откройте те же порты и там.

## 4. Загрузить код

На GitHub откройте репозиторий, нажмите **Code → Download ZIP** и распакуйте. В PowerShell на Windows:

```powershell
scp -r ПУТЬ_К_ПАПКЕ\server root@АДРЕС_СЕРВЕРА:/opt/ryadom
```

## 5. Запустить

На сервере:

```bash
cd /opt/ryadom
sed -i 's/\r$//' setup.sh backup.sh coturn/start.sh   # на случай, если Windows изменила концы строк
chmod +x *.sh && ./setup.sh
docker compose up -d --build
docker compose ps        # через минуту все строки должны быть Up
docker compose exec gate gate doctor
```

До настройки Apple проверка сообщит, что ключа APNs нет. Для пробной версии это нормально.

## 6. Первое приглашение

```bash
docker compose exec gate gate bootstrap "Ваше имя"
```

Появятся ссылка и код. Это приглашение администратора, одобрять его никому не нужно. Остальных вы приглашаете уже из приложения.

## 7. Проверка из США

Попросите родных открыть `https://chat.example.ru/gate/v1/health`. Должно появиться `"ok":true`. Проверьте и по Wi‑Fi, и по мобильной сети.

## Обслуживание

| Задача | Команда в `/opt/ryadom` |
|---|---|
| Обновить `gate` | `./backup.sh`, затем `curl -fsSL https://github.com/shteinmiller052-lgtm/Ryadom-/archive/ВЕРСИЯ.tar.gz \| tar -xz --strip-components=2 --wildcards '*/server/gate/*'`, затем `docker compose up -d --build gate`. Файл `.env` и папка `secrets` не меняются |
| Включить шифрование копий | один раз: `apt -y install age && ./backup-key.sh`, показанную строку сохранить в менеджере паролей |
| Резервная копия | `./backup.sh`, затем скачайте папку `backups` на компьютер. Остаются 7 последних зашифрованных копий, незашифрованные скрипт не трогает |
| Восстановить копию | на новом сервере после шагов 3 и 4, вместо шага 5: `apt -y install age && ./restore.sh ПАПКА_КОПИИ`, вставить сохранённую строку, затем `docker compose up -d --build` |
| Копия каждую ночь | `echo '0 4 * * * root cd /opt/ryadom && ./backup.sh' > /etc/cron.d/ryadom` |
| Включить поиск гифок | Ключ создаётся на [partner.klipy.com](https://partner.klipy.com), затем `./gif-key.sh`. Пустой ключ выключает поиск |
| Обновить настройки Synapse | `./backup.sh`, затем та же команда `curl` с `--wildcards '*/server/synapse/*'`, затем `./setup.sh` и `docker compose restart synapse`. Секреты берутся из прежнего `.env` |
| Обновить страницу приглашения | та же команда `curl` с `--wildcards '*/server/caddy/site/*'`, перезапуск не нужен |
| Обновить программу | загрузить новую папку `server` поверх, затем `docker compose up -d --build` |
| Посмотреть ошибки | `docker compose logs --tail 100 gate synapse coturn` |

Ключа от копий на сервере нет. Если потерять его, старые копии не откроет никто: создайте новый ключ и сделайте свежую копию.

Файл `.env` и папка `secrets` содержат ключи сервера. Не пересылайте их и не загружайте в GitHub.
