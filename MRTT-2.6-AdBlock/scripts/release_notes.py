#!/usr/bin/env python3
"""Собирает текст заметок к релизу MRTT.

Раньше описание релиза было зашито в workflow и не менялось от сборки к сборке:
одни и те же «Исходники», один и тот же список изменений от сборки 131. Теперь
раздел «Что изменено» берётся из коммитов, которые вошли в эту сборку (сравнение
с предыдущим релизом через GitHub compare API), поэтому текст каждый раз разный
и соответствует тому, что реально поменялось.

Вход:  --changes  JSON от `gh api repos/{owner}/{repo}/compare/{prev}...{sha}`
       --history  JSON от `gh release list --json tagName,name,publishedAt`
Выход: --out      готовый markdown для `gh release create --notes-file`.
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

# Служебные коммиты, которые не интересны в описании сборки.
SKIP_PREFIXES = ("merge ", "план:", "plan:", "plan ", "docs:", "chore(release)")
MAX_BULLETS = 20


def load_json(path: str) -> dict:
    if not path:
        return {}
    p = Path(path)
    if not p.exists() or p.stat().st_size == 0:
        return {}
    try:
        return json.loads(p.read_text(encoding="utf-8"))
    except json.JSONDecodeError:
        return {}


def clean_subject(message: str) -> str:
    first = (message or "").strip().splitlines()[0] if (message or "").strip() else ""
    first = first.strip()
    # Conventional-commit префиксы вида "fix: ..." оставляем, а вот хвостовые
    # точки убираем, чтобы список читался ровно.
    first = re.sub(r"\s+", " ", first)
    return first.rstrip(".")


def bullet_list(changes: dict) -> tuple[list[str], int]:
    commits = changes.get("commits") or []
    bullets: list[str] = []
    seen: set[str] = set()
    skipped = 0
    # Новые сверху: GitHub отдаёт коммиты в хронологическом порядке.
    for c in reversed(commits):
        msg = ((c.get("commit") or {}).get("message")) or ""
        subject = clean_subject(msg)
        if not subject:
            skipped += 1
            continue
        low = subject.lower()
        if low.startswith(SKIP_PREFIXES):
            skipped += 1
            continue
        key = low
        if key in seen:
            skipped += 1
            continue
        seen.add(key)
        bullets.append(subject)
    return bullets, skipped


def diff_stats(changes: dict) -> tuple[int, int, int]:
    files = changes.get("files") or []
    adds = sum(int(f.get("additions") or 0) for f in files)
    dels = sum(int(f.get("deletions") or 0) for f in files)
    return len(files), adds, dels


def server_touched(changes: dict) -> bool:
    for f in changes.get("files") or []:
        name = f.get("filename") or ""
        if name.startswith("MRTT-2.6-AdBlock/server/"):
            return True
    return False


def client_only(changes: dict) -> bool:
    files = changes.get("files") or []
    if not files:
        return False
    return not server_touched(changes)


def human_tags(history: dict, current: str, repo: str, limit: int = 8) -> list[str]:
    rows = []
    for rel in history if isinstance(history, list) else []:
        # gh api отдаёт tag_name, gh release list --json — tagName: понимаем оба.
        tag = rel.get("tag_name") or rel.get("tagName") or ""
        if not tag or tag == current:
            continue
        name = rel.get("name") or tag
        url = f"https://github.com/{repo}/releases/tag/{tag}" if repo else tag
        m = re.search(r"сборка\s+(\d+)", name, re.IGNORECASE)
        rows.append(f"[сборка {m.group(1)}]({url})" if m else f"[{tag}]({url})")
        if len(rows) >= limit:
            break
    return rows


def build_notes(args: argparse.Namespace, changes: dict, history: dict) -> str:
    bullets, skipped = bullet_list(changes)
    n_files, adds, dels = diff_stats(changes)
    out: list[str] = []

    out.append(f"## MRTT {args.version} — сборка {args.build}")
    out.append("")
    out.append(
        f"Собрано из `MRTT-2.6-AdBlock` (`app.mrtt`, `versionCode {args.code}`, "
        f"ветка `{args.branch}`, коммит `{args.sha[:12]}`)."
    )
    out.append("")
    out.append("### Что изменено в этой сборке")
    if bullets:
        shown = bullets[:MAX_BULLETS]
        for b in shown:
            out.append(f"- {b}")
        rest = len(bullets) - len(shown)
        if rest > 0:
            out.append(f"- …и ещё {rest} коммит(ов) — полный список в истории коммитов.")
    elif changes:
        out.append(
            "- В этой сборке нет новых коммитов по сравнению с предыдущим релизом: "
            "пересобрано то же самое (например, повторный запуск сборки)."
        )
    else:
        out.append("- Предыдущий релиз не найден, поэтому список изменений пуст: это первый выпуск ветки.")
    if n_files:
        out.append("")
        out.append(
            f"Всего в сравнении с предыдущим релизом: **{n_files}** файл(ов), "
            f"**+{adds}** / **−{dels}** строк."
        )
    out.append("")

    out.append("### Сервер")
    if server_touched(changes):
        out.append(
            "- **Нужен обновлённый сервер:** менялись файлы сервера. Новый бинарник сервера "
            "лежит внутри APK (`assets/server-*`), его можно залить из приложения."
        )
    elif client_only(changes):
        out.append("- Серверные файлы не менялись — сервер с прошлой сборки подходит, обновлять не нужно.")
    else:
        out.append("- Серверные файлы в этой сборке не менялись.")
    out.append("")

    out.append("### Подпись APK")
    out.append("- **v3 с ротацией ключа (Android 9+)**. Установите APK поверх официальной версии, не удаляя приложение.")
    out.append(f"- Источник ключа: `{args.signing_source}`")
    out.append(f"- SHA-256 сертификата: `{args.signing_sha}`")
    out.append(
        "- **Важно:** если после скачивания Android или MT Manager пишет, что подписи нет или "
        "она неверна, **не переподписывайте** файл — сначала сверьте его SHA-256 с таблицей ниже "
        "(битая загрузка ломает подписи и архив одновременно)."
    )
    out.append("")
    out.append("| Файл | Назначение |")
    out.append("|---|---|")
    out.append(f"| `MRTT-{args.version}-universal.apk` | Универсальный APK для любого устройства |")
    out.append(f"| `MRTT-{args.version}-arm64-v8a.apk` | Современные 64-битные Android-смартфоны |")
    out.append(f"| `MRTT-{args.version}-armeabi-v7a.apk` | 32-битные ARM-устройства |")
    out.append(f"| `MRTT-{args.version}-x86_64.apk` | Планшеты и эмуляторы x86_64 |")
    out.append("| `SHA256SUMS.txt` | Контрольные суммы SHA-256 |")
    out.append("")

    out.append("### Контрольные суммы SHA-256")
    out.append("")
    out.append("```text")
    sums = Path(args.sums).read_text(encoding="utf-8").strip() if args.sums and Path(args.sums).exists() else ""
    out.append(sums or "SHA256SUMS.txt не найден")
    out.append("```")
    out.append("")

    out.append("<details><summary>Исходники и прошлые сборки</summary>")
    out.append("")
    out.append("- Архив исходников: `MRTT-V2-mrtt-2.6.1.zip` из ветки `main`")
    out.append(
        "- SHA-256 архива: `bae8d576bfe124bd781997251ed20750b40cf29c53dc3875f3b5882d6be8649b`"
    )
    out.append(
        "- Архив «как есть» не компилируется, поэтому внесены минимальные правки (6 файлов): "
        "неверные имена полей и функций в `SmartAiChat.kt`, `SmartAiEngine.kt`, `TunnelManager.kt`, "
        "пропущенный параметр в `AdminTab.kt`, импорты в `OkOwnerDialog.kt`, устаревшие вызовы "
        "в `SmartAiScenariosTest.kt`."
    )
    tags = human_tags(history, args.tag, args.repo)
    if tags:
        out.append("")
        out.append("Прошлые сборки: " + ", ".join(tags) + ".")
    out.append("")
    out.append("</details>")
    out.append("")
    return "\n".join(out)


def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--version", required=True)
    ap.add_argument("--code", default="")
    ap.add_argument("--build", default="")
    ap.add_argument("--branch", default="")
    ap.add_argument("--sha", default="")
    ap.add_argument("--tag", default="")
    ap.add_argument("--repo", default="")
    ap.add_argument("--changes", default="")
    ap.add_argument("--history", default="")
    ap.add_argument("--sums", default="")
    ap.add_argument("--signing-source", default="неизвестно")
    ap.add_argument("--signing-sha", default="неизвестно")
    ap.add_argument("--out", required=True)
    args = ap.parse_args(argv)

    notes = build_notes(args, load_json(args.changes), load_json(args.history))
    Path(args.out).write_text(notes, encoding="utf-8")
    print(notes)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
