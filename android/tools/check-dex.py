#!/usr/bin/env python3
"""Проверяет готовый APK: всё, на что ссылается наш код внутри наших классов, в нём действительно есть.

Сборка по частям однажды оставила в APK устаревший класс, и экран звонка падал с NoSuchFieldError, хотя исходный код был верным.
Запуск: python3 tools/check-dex.py <dexdump> <apk>
"""
import re, subprocess, sys, tempfile, zipfile
from pathlib import Path

OURS = "Lapp/ryadom/"
LINK = re.compile(r"(%s[^;]*;)\.([^:\s]+):(\S+) // (?:field|method)@" % OURS)
parents, members, used = {}, {}, set()
name = kind = None

dexdump, apk = sys.argv[1:]
with tempfile.TemporaryDirectory() as folder, zipfile.ZipFile(apk) as z:
    parts = [n for n in z.namelist() if re.fullmatch(r"classes\d*\.dex", n)]
    for part in parts:
        run = subprocess.Popen([dexdump, "-d", z.extract(part, folder)], stdout=subprocess.PIPE, text=True, errors="replace")
        for line in run.stdout:
            if "|" in line and OURS not in line:
                continue # команды, где нашего кода нет: их большинство
            if m := re.match(r"\s+Class descriptor\s+: '(.+)'", line):
                name = m[1]
                parents[name], members[name] = [], set()
            elif m := re.match(r"\s+(?:Superclass\s+: |#\d+\s+: )'(L.+;)'", line):
                parents[name].append(m[1])
            elif m := re.match(r"\s+name\s+: '(.+)'", line):
                kind = m[1]
            elif (m := re.match(r"\s+type\s+: '(.+)'", line)) and kind:
                members[name].add((kind, m[1]))
                kind = None
            elif OURS in line and (m := LINK.search(line)):
                used.add((m[1], m[2], m[3], name))
        if run.wait():
            sys.exit(f"dexdump не прочитал {part}")

def has(cls, member):
    """Внешний предок (Android, Kotlin) сюда не входит, поэтому за него ручаться нельзя, и ссылка считается верной."""
    if cls not in members:
        return not cls.startswith(OURS)
    return member in members[cls] or any(has(p, member) for p in parents[cls] if p != "Ljava/lang/Object;") or member[0] in OBJECT

OBJECT = {"getClass", "hashCode", "equals", "toString", "notify", "notifyAll", "wait", "clone"}
missing = sorted((c, n, t, w) for c, n, t, w in used if not has(c, (n, t)))
for cls, member, kind, where in missing:
    print(f"нет {cls}.{member}:{kind}, нужен в {where}")
if not used or not members:
    sys.exit("в APK не нашлось нашего кода")
print(f"проверено ссылок: {len(used)}, не найдено: {len(missing)}")
sys.exit(1 if missing else 0)
