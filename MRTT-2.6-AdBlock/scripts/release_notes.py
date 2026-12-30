#!/usr/bin/env python3
"""Короткие заметки для GitHub Releases и экрана обновления MRTT."""

import argparse
import json
import os
import re
import textwrap
from pathlib import Path


def format_release(lines, repo, tag, version, alert=''):
    base = f'https://github.com/{repo}/releases/download/{tag}'
    apk = f'{base}/MRTT-{version}'
    button = ('https://img.shields.io/badge/Universal-APK-68f2d2'
              '?style=for-the-badge&logo=android&logoColor=68f2d2&labelColor=102d40')
    out = []
    if alert:
        out.extend(['> [!IMPORTANT]', '> ' + alert, ''])
    # AppUpdate.kt читает только текст между двумя заголовками третьего уровня.
    out.extend(['### Что изменено', '', '\n\n'.join(lines), '', '### Скачать для Android 9+', '',
                f'[![Скачать универсальный APK]({button})]({apk}-universal.apk)', '',
                '<details>', '<summary>Выбрать APK под своё устройство</summary>', '',
                f'- [ARM64]({apk}-arm64-v8a.apk) — большинство современных телефонов',
                f'- [ARM 32-bit]({apk}-armeabi-v7a.apk) — старые устройства на ARM',
                f'- [x86_64]({apk}-x86_64.apk) — устройства и эмуляторы на x86-64', '',
                f'[Контрольные суммы SHA-256]({base}/SHA256SUMS.txt)', '', '</details>', ''])
    return '\n'.join(out)


def build_notes(changes, repo, tag, version):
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

    lines = list(notes.values())[:4] or ['Отдельных заметок для этой сборки нет.']
    lines = [line if line.endswith(('!', '?', '…')) else line + '.' for line in lines]
    if len(lines) > 1:
        lines = ['- ' + line for line in lines]
    alert = ''
    if any(f['filename'].startswith('MRTT-2.6-AdBlock/server/') and
           not f['filename'].endswith(('_test.go', '.md')) for f in changes.get('files', [])):
        alert = 'После установки **обновите и сервер** через вкладку «Сервер».'
    return format_release(lines, repo, tag, version, alert)


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--changes', type=Path)
    parser.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    changes = json.loads(args.changes.read_text(encoding='utf-8')) if args.changes else {}
    args.out.write_text(build_notes(changes, os.environ['GITHUB_REPOSITORY'], os.environ['TAG'],
                                   os.environ['APP_VERSION']), encoding='utf-8')
