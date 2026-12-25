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

limit 120 xcrun simctl install "$phone" $app; say "установлено: $?"
xcrun simctl status_bar "$phone" override --time 9:41 || true
# Если приложение зависло, сохраняем, чем занят главный поток.
watch_hang() {
  local busy=0 n=0
  while sleep 4; do
    p=$(pgrep -f "Ryadom.app/Ryadom" | head -1); [[ $p ]] || { busy=0; continue; }
    ps -o %cpu= -p "$p" | awk '{exit !($1 > 85)}' && busy=$((busy + 1)) || busy=0
    if (( busy >= 4 && n < 3 )); then n=$((n + 1)); say "приложение занято, снимаю стек"; limit 280 sudo sample "$p" 2 -mayDie -file $out/hang-$n.txt > /dev/null 2>&1; busy=0; fi
  done
}
watch_hang & hang=$!
xctest=$(ls build/sim/Build/Products/*.xctestrun | head -1)
for n in 1 2 3 4 5 6 7; do
  limit 420 xcodebuild test-without-building -xctestrun "$xctest" -destination "id=$phone" -only-testing:LaunchTests/LaunchTests/testHistoryAndMedia -only-testing:LaunchTests/LaunchTests/testQuoteAmongMedia -resultBundlePath build/r$n.xcresult > $out/r$n.log 2>&1
  say "ИТОГ $n: $?"; grep -E "error:|Test Case.*(passed|failed)" $out/r$n.log
done
limit 60 xcrun xcresulttool export attachments --path build/r1.xcresult --output-path $out/again > /dev/null 2>&1
kill $hang; exit 0
