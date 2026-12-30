#!/usr/bin/env bash
# Проверка настоящего приложения в эмуляторе против настоящего сервера.
# Нужны Docker, KVM, Android SDK (ANDROID_HOME) и сборка с RYADOM_EMULATOR=1 (:app:assembleRelease :app:assembleReleaseAndroidTest),
# а в build/next.apk та же сборка с большим RYADOM_BUILD: на ней проверяется обновление. Снимки экрана: $1.
set -euo pipefail
cd "$(dirname "$0")/.."
shots=$(realpath -m "${1:?папка для снимков}"); api=${2:-36}; mkdir -p "$shots"
work=$(mktemp -d); export ANDROID_AVD_HOME=$work/avd; mkdir -p "$work/avd"; tools=$ANDROID_HOME/cmdline-tools/latest/bin; adb=$ANDROID_HOME/platform-tools/adb
image="system-images;android-$api;default;x86_64" # образ без сервисов Google

../server/tests/up.sh "$work/stand" > "$work/stand.log" 2>&1 || {
  # На машинах GitHub порт 443 иногда занят. Внешний HTTPS и TURN этой проверке не нужны.
  tail -5 "$work/stand.log"
  curl -fsS -H 'Host: chat.ryadom.test' http://127.0.0.1:9080/gate/v1/health || { tail -40 "$work/stand.log"; exit 1; }
}

# Телефон ищет chat.ryadom.test у нашего DNS; 10.0.2.2 внутри эмулятора означает этот компьютер.
host=$(hostname -I | awk '{print $1}')
sudo dnsmasq --no-resolv --server=127.0.0.53 --address=/ryadom.test/10.0.2.2 --listen-address="$host" --bind-interfaces

(yes || true) | "$tools/sdkmanager" --install emulator platform-tools "$image" > "$work/sdk.log" 2>&1 || { tail -20 "$work/sdk.log"; exit 1; }
echo no | "$tools/avdmanager" create avd --force -n ryadom -k "$image" -d pixel_6 > /dev/null
sed -i '/^disk.dataPartition.size/d' "$ANDROID_AVD_HOME/ryadom.avd/config.ini"; echo 'disk.dataPartition.size=3G' >> "$ANDROID_AVD_HOME/ryadom.avd/config.ini"
# На образе Android 16 рисовальщик SwiftShader роняет сам эмулятор, когда под стеклом играют стикеры. Там рисуем через ANGLE.
gpu=swiftshader_indirect; [[ $api = 36* ]] && gpu=swangle_indirect
"$ANDROID_HOME/emulator/emulator" -avd ryadom -no-window -no-audio -no-boot-anim -no-snapshot -memory 3072 -cores "$(nproc)" -no-metrics \
  -gpu "$gpu" -camera-back emulated -camera-front emulated -dns-server "$host" > "$work/emulator.log" 2>&1 &
# Если пропал сам эмулятор, причина видна только в его журнале.
trap '"$adb" get-state > /dev/null 2>&1 || { echo "Эмулятор пропал:"; tail -30 "$work/emulator.log"; sudo dmesg | tail -5; cp "$work/live.txt" "$shots/logcat.txt"; grep -E "UiDevice|UiObject2| [EF] " "$work/live.txt" | tail -40 | cut -c1-250; }; "$adb" emu kill || true' EXIT
timeout 480 "$adb" wait-for-device shell 'while [ "$(getprop sys.boot_completed)" != 1 ]; do sleep 1; done' || { tail -30 "$work/emulator.log"; exit 1; }
"$adb" shell "settings put system screen_off_timeout 1800000; settings put global window_animation_scale 0; settings put global hide_error_dialogs 1; settings put global transition_animation_scale 0; wm dismiss-keyguard"
# Первые минуты система занята собой и не успевает рисовать.
timeout 240 "$adb" shell 'while [ "$(cut -d. -f1 /proc/loadavg)" -gt 5 ]; do sleep 5; done' || true

"$adb" install -r app/build/outputs/apk/release/app-release.apk
"$adb" install -r app/build/outputs/apk/androidTest/release/app-release-androidTest.apk

invite=$(cd "$work/stand" && docker compose exec -T gate gate bootstrap Миша 2>&1)
link=$(grep -oE 'https?://\S+' <<< "$invite"); code=$(grep -oE '[0-9]{6}$' <<< "$invite")

failed=0
run() { # метод, приставка к снимкам, адрес обновлений
  # Второй шаг начинается с нового процесса, но установка и данные остаются.
  "$adb" shell am instrument -w -e class "app.ryadom.FamilyTest#$1" -e prefix "$2" -e sites "${RYADOM_SITES:-https://matrix-client.matrix.org}" -e updates "${3:--}" -e link "'$link'" -e code "$code" \
    app.ryadom.test/androidx.test.runner.AndroidJUnitRunner | tee "$work/$1.log"
  grep -q '^OK (' "$work/$1.log" || failed=1
}
"$adb" logcat -c
"$adb" logcat -b crash -b main > "$work/live.txt" &
run joinChatAndCall 1-
[[ $failed = 1 ]] || run opensAfterRestart 2-
if [[ $failed = 0 ]]; then
  # Три сбоя подряд сразу после запуска: вместо переписки должен открыться отчёт.
  for _ in 1 2 3; do "$adb" shell am start -W -n app.ryadom/.MainActivity > /dev/null; sleep 6; "$adb" shell am crash app.ryadom; sleep 3; done
  run reportsCrash 5-
fi
if [[ $failed = 0 ]]; then
  mkdir "$work/site"; cp build/next.apk "$work/site/"
  echo "{\"build\":2,\"notes\":[\"Проверка обновления\"],\"apk\":\"next.apk\",\"sha256\":\"$(sha256sum build/next.apk | cut -d' ' -f1)\",\"size\":$(stat -c %s build/next.apk)}" > "$work/site/android.json"
  python3 -m http.server 8123 --directory "$work/site" > /dev/null 2>&1 & site=$!
  run updates 3- http://chat.ryadom.test:8123/android.json || true
  kill $site
  "$adb" shell dumpsys package app.ryadom | grep -m1 versionCode | tee "$work/version"
  if grep -q 'versionCode=2 ' "$work/version"; then failed=0; run opensAfterRestart 4-; else failed=1; fi
fi
# В конце: дорога до настоящего сервера иногда рвётся, и это не должно мешать остальным проверкам.
run trustsRealCertificates 0-
"$adb" logcat -d -b crash -b main > "$shots/logcat.txt"
grep -E ' [EWF] (Ryadom|AndroidRuntime|DEBUG|matrix|rustls)' "$shots/logcat.txt" | tail -60 || true
for f in $("$adb" shell 'ls /data/local/tmp/ryadom-*.png'); do "$adb" pull -q "${f%$'\r'}" "$shots/" || true; done
exit $failed
