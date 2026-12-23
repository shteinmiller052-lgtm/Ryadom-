#!/bin/bash
# Снимает главные экраны с выдуманными людьми. Каждый шаг ограничен по времени: зависший симулятор не сожжёт минуты.
set -uo pipefail
out=build/screens; mkdir -p $out
limit() { perl -e 'alarm shift; exec @ARGV or die' "$@"; }
say() { echo "$(date +%T) $*"; }
pick() { xcrun simctl list devices available -j | jq -r --arg k "$1" '[.devices | to_entries | sort_by(.key) | reverse[] | select(.key | contains("iOS")) | .value[] | select(.name | startswith($k))][0].udid'; }

phone=$(pick iPhone); say "iPhone $phone"
(limit 420 xcrun simctl bootstatus "$phone" -b > $out/boot.log 2>&1; say "симулятор готов: $?") &
boot=$!

limit 660 xcodebuild build -project Ryadom.xcodeproj -scheme RyadomTrial -configuration Debug -destination 'generic/platform=iOS Simulator' \
  -derivedDataPath build/sim -clonedSourcePackagesDirPath build/packages -skipPackagePluginValidation \
  CODE_SIGN_IDENTITY=- ARCHS=x86_64 ONLY_ACTIVE_ARCH=NO ENABLE_DEBUG_DYLIB=NO \
  'OTHER_LDFLAGS=$(inherited) -Wl,-undefined,dynamic_lookup -Wl,-no_fixup_chains' > build/sim.log 2>&1
code=$?; say "сборка: $code"
tail -60 build/sim.log > $out/build-tail.log
[[ $code == 0 ]] || { grep -E "error:|fatal" build/sim.log | sort -u | head -40; exit 1; }
wait $boot

app=build/sim/Build/Products/Debug-iphonesimulator/Ryadom.app
id=$(plutil -extract CFBundleIdentifier raw $app/Info.plist)

shoot() { # устройство, имя файла, тема, экран
  limit 60 xcrun simctl launch --terminate-running-process "$1" "$id" -demo YES -theme "$3" -screen "$4" > $out/launch.log 2>&1 || { say "не запустилось: $2"; cat $out/launch.log; }
  sleep "${5:-5}"
  limit 40 xcrun simctl io "$1" screenshot "$out/$2.png" > /dev/null 2>&1 || say "нет снимка: $2"
}

limit 120 xcrun simctl install "$phone" $app; say "установлено: $?"
xcrun simctl status_bar "$phone" override --time 9:41 || true
shoot "$phone" light-chats light chats 20
for s in chat contacts claim profile profile2 safety me crop appearance invite notifications calls settings call welcome code; do shoot "$phone" light-$s light $s; done
for s in chats chat contacts profile appearance calls settings welcome; do shoot "$phone" dark-$s dark $s; done
say "iPhone снят"
xcrun simctl shutdown "$phone"
cp ~/Library/Logs/DiagnosticReports/Ryadom* $out/ 2>/dev/null

pad=$(pick iPad)
limit 240 xcrun simctl bootstatus "$pad" -b > /dev/null 2>&1; say "iPad готов: $?"
limit 120 xcrun simctl install "$pad" $app
shoot "$pad" ipad-chat light chat 20
shoot "$pad" ipad-chats dark chats
say "готово"; ls $out | head -60
