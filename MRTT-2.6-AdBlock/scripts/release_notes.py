#!/usr/bin/env python3
"""Короткие заметки для GitHub Releases и экрана обновления MRTT."""

import argparse
import json
import re
import textwrap
from pathlib import Path


def build_notes(changes):
    notes = {}
    for item in reversed(changes.get('commits', [])):
        message = item['commit']['message'].strip()
        # Автор может дать понятное пользователю описание отдельной строкой.
        explicit = re.findall(r'^Release-Note:[ \t]*(.+)$', message, re.I | re.M)
        for line in explicit or [message.partition('\n')[0]]:
            line = ' '.join(line.split()).rstrip('.')
            if not line or line.lower() == 'skip':
                continue
            if not explicit and re.match(r'^(merge |add files via upload|план:|plan:|(?:docs|ci|chore|test|build|style|refactor)\b|обновить оформление MRTT V2|\[skip ci\])', line, re.I):
                continue
            line = re.sub(r'^(fix|feat|perf)(\([^)]+\))?!?:\s*', '', line, flags=re.I)
            if line.startswith('Rotate APK signing key for Android 9+'):
                line = 'Сменили ключ подписи. Установите APK поверх прежней версии MRTT V2 без удаления приложения'
            notes.setdefault(line.casefold(), textwrap.shorten(line, width=160, placeholder='…'))

    # AppUpdate.kt распознаёт заголовок и фразу о сервере буквально.
    out = ['### Что изменено', '']
    if notes:
        out.extend('- ' + note for note in list(notes.values())[:4])
    elif changes:
        out.append('Отдельных заметок для этой сборки нет.')
    else:
        out.append('Список изменений недоступен.')
    if any(f['filename'].startswith('MRTT-2.6-AdBlock/server/') and
           not f['filename'].endswith(('_test.go', '.md')) for f in changes.get('files', [])):
        out.extend(['', '**После установки обновите и сервер** через вкладку «Сервер».'])
    return '\n'.join(out) + '\n'


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--changes', type=Path)
    parser.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    changes = json.loads(args.changes.read_text(encoding='utf-8')) if args.changes else {}
    args.out.write_text(build_notes(changes), encoding='utf-8')
