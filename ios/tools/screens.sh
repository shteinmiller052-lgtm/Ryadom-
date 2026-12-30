#!/bin/bash
# Снимает главные экраны с выдуманными людьми. Каждый шаг ограничен по времени: зависший симулятор не сожжёт минуты.
set -uo pipefail
out=build/screens; mkdir -p $out
limit() { perl -e 'alarm shift; exec @ARGV or die' "$@"; }
say() { echo "$(date +%T) $*"; }
pick() { xcrun simctl list devices available -j | jq -r --arg k "$1" '[.devices | to_entries | sort_by(.key) | reverse[] | select(.key | contains("iOS")) | .value[] | select(.name | startswith($k))][0].udid'; }

phone=$(pick iPhone); say "iPhone $phone"
limit 900 xcodebuild build-for-testing -project Ryadom.xcodeproj -scheme RyadomTrial -configuration Debug -destination 'generic/platform=iOS Simulator' \
  -derivedDataPath build/sim -clonedSourcePackagesDirPath build/packages -skipPackagePluginValidation \
  CODE_SIGN_IDENTITY=- ARCHS=x86_64 ONLY_ACTIVE_ARCH=NO ENABLE_DEBUG_DYLIB=NO COMPILER_INDEX_STORE_ENABLE=NO \
  'OTHER_LDFLAGS=$(inherited) -Wl,-undefined,dynamic_lookup -Wl,-no_fixup_chains' > build/sim.log 2>&1
code=$?; say "сборка: $code"
tail -60 build/sim.log > $out/build-tail.log
[[ $code == 0 ]] || { grep -E "error:|fatal" build/sim.log | sort -u | head -40; exit 1; }
# Симулятор только после сборки: вместе они мешают друг другу и сборка идёт вдвое дольше.
limit 420 xcrun simctl bootstatus "$phone" -b > $out/boot.log 2>&1; say "симулятор готов: $?"

app=build/sim/Build/Products/Debug-iphonesimulator/Ryadom.app
id=$(plutil -extract CFBundleIdentifier raw $app/Info.plist)

shoot() { # устройство, имя файла, тема, экран
  limit 60 xcrun simctl launch --terminate-running-process "$1" "$id" -demo YES -theme "$3" -screen "$4" ${6:-} > $out/launch.log 2>&1 || { say "не запустилось: $2"; cat $out/launch.log; }
  sleep "${5:-5}"
  if ! pgrep -f "Ryadom.app/Ryadom" > /dev/null; then
    say "приложение закрылось: $2"; cat $out/launch.log
    limit 60 xcrun simctl spawn "$1" log show --last 1m --style compact --predicate 'process == "Ryadom" OR eventMessage CONTAINS "app.ryadom"' 2>&1 | tail -150 > "$out/$2-died.log"
  fi
  limit 40 xcrun simctl io "$1" screenshot "$out/$2.png" > /dev/null 2>&1 || say "нет снимка: $2"
}

[[ $MODE == 2 ]] && { xcrun simctl shutdown "$phone"; phone=$(xcrun simctl list devices available | grep -E "iPad (Pro|Air)" | head -1 | grep -oE "[0-9A-F-]{36}"); say "iPad $phone"; limit 420 xcrun simctl bootstatus "$phone" -b > $out/boot2.log 2>&1; }
xctest=$(ls build/sim/Build/Products/*.xctestrun | head -1)
limit 200 xcrun simctl install "$phone" $app; say "установлено: $?"
shoot "$phone" videochat light videochat 45
mkdir -p $out/reports; look() { sleep 5; ls -t ~/Library/Logs/DiagnosticReports | head -5; cp ~/Library/Logs/DiagnosticReports/*yadom* $out/reports/ 2>/dev/null; cp "$(xcrun simctl get_app_container "$phone" "$id" data)"/tmp/stall-*.txt $out/reports/ 2>/dev/null; limit 90 xcrun simctl spawn "$phone" log show --last 6m --style compact --predicate 'process == "Ryadom" AND (messageType == error OR messageType == fault) OR eventMessage CONTAINS "app.ryadom.family" AND process IN {"SpringBoard","ReportCrash","runningboardd"}' > $out/reports/log-$1.txt 2>&1; }
look start
for n in 1 2; do
  limit 900 xcodebuild test-without-building -xctestrun "$xctest" -destination "id=$phone" -only-testing:LaunchTests/LaunchTests/testSmallCall -resultBundlePath build/r$n.xcresult > $out/r$n.log 2>&1
  code=$?; say "ИТОГ testSmallCall: $code"; grep -E "error:" $out/r$n.log
  limit 60 xcrun xcresulttool export attachments --path build/r$n.xcresult --output-path $out/r$n > /dev/null 2>&1
  look $n
  [[ $code == 0 ]] && break
done
cp ~/Library/Logs/DiagnosticReports/Ryadom* $out/ 2>/dev/null
exit 0
