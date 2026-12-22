# Push, звонок на заблокированный экран и TestFlight

Нужен [Apple Developer Program](https://developer.apple.com/programs/enroll/), 99 долларов в год.

## Идентификаторы

На [developer.apple.com](https://developer.apple.com/account/resources/identifiers/list) создайте:

1. App Group `group.app.ryadom.family`.
2. App ID `app.ryadom.family` с возможностями **Push Notifications** и **App Groups**.
3. App ID `app.ryadom.family.notifications` с возможностью **App Groups**.

В обоих App ID выберите созданную группу. Если имя занято, придумайте своё и замените `APP_ID` в `ios/Config/Base.xcconfig`.

## Ключ APNs

1. В разделе **Keys** создайте ключ с **Apple Push Notifications service (APNs)** и скачайте файл `.p8`. Скачать его можно один раз.
2. Положите файл на сервер в `/opt/ryadom/secrets/apns.p8` и выполните `chmod 644 /opt/ryadom/secrets/apns.p8`.
3. Заполните в `/opt/ryadom/.env`:

```
IOS_BUNDLE_ID=app.ryadom.family
APNS_KEY_PATH=/secrets/apns.p8
APNS_KEY_ID=десять знаков из названия ключа
APNS_TEAM_ID=Team ID со страницы Membership
```

4. Примените и проверьте:

```bash
docker compose up -d gate
docker compose exec gate gate doctor
```

Строка «Связь с Apple и ключ APNs» должна быть с галочкой. Один ключ годится и для сообщений, и для звонков.

## TestFlight

Подпись и отправка в TestFlight из GitHub настраиваются после появления аккаунта: нужны сертификат, профили и ключ App Store Connect, которые хранятся в секретах репозитория. Сборка в TestFlight действует 90 дней, затем нужна новая.

## Проверка на телефоне

Откройте **Настройки → Проверка уведомлений**: все строки должны быть зелёными. Затем отправьте пробное уведомление, заблокируйте телефон и попросите кого-нибудь позвонить.
