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
shoot "$phone" light-call light call 30 # первый запуск самый медленный
sleep 5; xcrun simctl io "$phone" screenshot $out/light-call-later.png
shoot "$phone" light-second light group 28
sleep 20; xcrun simctl io "$phone" screenshot $out/light-second-later.png # второй запуск бывает пустым: медленно или сломано?
for s in ${SCREENS:-contacts chats calls chat}; do shoot "$phone" light-$s light $s 28; done
# Самый крупный из обычных размеров шрифта системы.
shoot "$phone" light-editedbig light editedbig 28 "-UIPreferredContentSizeCategoryName UICTContentSizeCategoryXXXL"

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
# Настоящие нажатия: отправка и завершение звонка у края кнопок.
xctest=$(ls build/sim/Build/Products/*.xctestrun | head -1)
limit 2100 xcodebuild test-without-building -xctestrun "$xctest" -destination "id=$phone" -only-testing:LaunchTests/LaunchTests/testTapsNearEdges -only-testing:LaunchTests/LaunchTests/testPermissions -only-testing:LaunchTests/LaunchTests/testVoice -only-testing:LaunchTests/LaunchTests/testStickers -only-testing:LaunchTests/LaunchTests/testSearch -only-testing:LaunchTests/LaunchTests/testJumpFromChats -only-testing:LaunchTests/LaunchTests/testQuoteAmongMedia -only-testing:LaunchTests/LaunchTests/testManyJumps -only-testing:LaunchTests/LaunchTests/testPacks -only-testing:LaunchTests/LaunchTests/testGifs -only-testing:LaunchTests/LaunchTests/testKeyboardSwipe -only-testing:LaunchTests/LaunchTests/testJumpsAndCards \
  -resultBundlePath build/taps.xcresult > $out/taps.log 2>&1; taps=$?; say "нажатия: $taps"
grep -E "error:|Test Case|Executed|КОДИРОВЩИК" $out/taps.log
# Переход к найденному однажды подвесил чат, поэтому повторяем его несколько раз.
limit 900 xcodebuild test-without-building -xctestrun "$xctest" -destination "id=$phone" -only-testing:LaunchTests/LaunchTests/testHistoryAndMedia -test-iterations 2 \
  -resultBundlePath build/again.xcresult > $out/again.log 2>&1; again=$?; say "повторы: $again"; kill $hang
grep -E "error:|Test Case" $out/again.log
limit 60 xcrun xcresulttool export attachments --path build/taps.xcresult --output-path $out/taps > /dev/null 2>&1
limit 60 xcrun xcresulttool export attachments --path build/again.xcresult --output-path $out/again > /dev/null 2>&1
cp ~/Library/Logs/DiagnosticReports/Ryadom* $out/ 2>/dev/null

say "готово"; ls $out | head -60
exit $((taps + again))
