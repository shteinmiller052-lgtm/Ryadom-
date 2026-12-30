#!/usr/bin/env bash
# Выпускает проверенную версию для всех: после этого телефоны предложат обновиться.
# publish.sh Ryadom.apk "Что нового" "Ещё что нового"
# Нужны gh с правом записи и aapt2 в PATH.
set -euo pipefail
apk=${1:?APK}; shift
repo=${RYADOM_REPO:-shteinmiller052-lgtm/Ryadom-}; tag=android
build=$(aapt2 dump badging "$apk" | sed -n "s/^package:.* versionCode='\([0-9]*\)'.*/\1/p")
python3 "$(dirname "$0")/check-dex.py" "$(dirname "$(command -v aapt2)")/dexdump" "$apk" # испорченный файл до людей не дойдёт
work=$(mktemp -d); name=Ryadom-$build.apk; cp "$apk" "$work/$name"
python3 - "$work" "$name" "$build" "$@" <<'PY'
import hashlib, json, sys
folder, name, build, *notes = sys.argv[1:]
data = open(f"{folder}/{name}", "rb").read()
json.dump({"build": int(build), "notes": notes, "apk": name, "sha256": hashlib.sha256(data).hexdigest(), "size": len(data)}, open(f"{folder}/android.json", "w"), ensure_ascii=False)
PY
id=$(gh api "repos/$repo/releases?per_page=100" --jq ".[]|select(.tag_name==\"$tag\").id")
[[ -n $id ]] || id=$(gh api "repos/$repo/releases" -f tag_name=$tag -f name="Рядом для Android" --jq .id)
upload() { # сначала файл, потом описание: телефон не должен узнать о версии раньше, чем её можно скачать
  old=$(gh api "repos/$repo/releases/$id/assets?per_page=100" --jq ".[]|select(.name==\"$1\").id"); [[ -z $old ]] || gh api -X DELETE "repos/$repo/releases/assets/$old"
  gh api -X POST "https://uploads.github.com/repos/$repo/releases/$id/assets?name=$1" -H "Content-Type: $2" --input "$work/$1" --jq .browser_download_url
}
upload "$name" application/vnd.android.package-archive
upload android.json application/json
