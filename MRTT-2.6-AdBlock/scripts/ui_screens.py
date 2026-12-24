#!/usr/bin/env python3
"""Снимки MRTT в эмуляторе на разных размерах экрана: ui_screens.py APK ПАПКА [ПРОШЛЫЙ_APK]."""
import base64, glob, hashlib, json, os, re, subprocess, sys, time
import xml.etree.ElementTree as ET
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from PIL import Image, ImageDraw

APK, OUT = sys.argv[1], sys.argv[2]
os.makedirs(OUT, exist_ok=True)
TABS = ["Подкл.", "Профили", "Транспорт", "Серверы", "Логи", "Маршрут", "AdBlock", "AI"]
SIZES = [(320, 568), (360, 800), (412, 915), (915, 412), (673, 841), (800, 1280), (1280, 800), (1200, 900), (360, 380)]
notes, blobs = [], []


def adb(*args, binary=False):
    done = subprocess.run(["adb", *args], capture_output=True, timeout=120)
    return done.stdout if binary else done.stdout.decode("utf-8", "replace") + done.stderr.decode("utf-8", "replace")


def sh(command):
    return adb("shell", command)


def shot(name):
    data = adb("exec-out", "screencap", "-p", binary=True)
    with open(f"{OUT}/{name}.png", "wb") as f:
        f.write(data)


def nodes():
    for _ in range(3):
        sh("uiautomator dump /sdcard/ui.xml")
        text = adb("exec-out", "cat", "/sdcard/ui.xml", binary=True).decode("utf-8", "replace")
        if "<hierarchy" in text:
            return [n.attrib for n in ET.fromstring(text[text.index("<hierarchy"):text.rindex(">") + 1]).iter("node")]
        time.sleep(1)
    return []


def find(label, last=False):
    found = [n for n in nodes() if label in (n.get("text"), n.get("content-desc"))]
    if not found:
        return None
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", found[-1 if last else 0]["bounds"]))
    return (x1 + x2) // 2, (y1 + y2) // 2


def tap(label, last=False, must=True):
    at = find(label, last)
    if at is None:
        if must:
            notes.append(f"нет «{label}»")
        return False
    sh(f"input tap {at[0]} {at[1]}")
    time.sleep(1.2)
    return True


def alive(where):
    if not sh("pidof app.mrtt").strip():
        notes.append(f"УПАЛ: {where}")
        start()


def start():
    # Значок может быть праздничным, поэтому запускаем тот, что включён сейчас.
    found = sh("cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER app.mrtt").split()
    sh("am start -W -n " + (found[-1] if found and "/" in found[-1] else "app.mrtt/com.mrtt.client.MainActivity"))
    time.sleep(4)


def size(w, h):
    sh(f"wm size {w}x{h}")
    sh("wm density 160")
    time.sleep(3)


def sheet(name, files, height=760):
    images = [Image.open(f).convert("RGB") for f in files if os.path.getsize(f) > 100]
    if not images:
        return
    images = [i.resize((max(1, i.width * min(height, i.height) // i.height), min(height, i.height))) for i in images]
    columns = 4 if images[0].width > images[0].height else 8
    rows = [images[i:i + columns] for i in range(0, len(images), columns)]
    canvas = Image.new("RGB", (max(sum(i.width + 8 for i in r) for r in rows), sum(max(i.height for i in r) + 8 for r in rows)), "#f0f")
    y = 0
    for row in rows:
        x = 0
        for image in row:
            canvas.paste(image, (x, y))
            x += image.width + 8
        y += max(i.height for i in row) + 8
    path = f"{OUT}/sheet-{name}.jpg"
    canvas.save(path, quality=82)
    # Снимок доступен и через API: файлы сборки скачиваются не из каждой сети.
    body = json.dumps({"content": base64.b64encode(open(path, "rb").read()).decode(), "encoding": "base64"})
    done = subprocess.run(["gh", "api", f"repos/{os.environ.get('GITHUB_REPOSITORY', '')}/git/blobs", "--input", "-", "-q", ".sha"],
                          input=body.encode(), capture_output=True)
    blobs.append(f"{name}={done.stdout.decode().strip() or done.stderr.decode()[:80]}")


def profile_link():
    key = hashlib.sha256(b"mrtt-chiper-key").digest()
    nonce = os.urandom(12)
    query = "connect?v=2&host=192.0.2.10&peer=56000&password=example&name=%D0%9C%D0%BE%D0%B9%20VPS&sa=%7B%22cc%22%3A%22NL%22%7D"
    return "mrtt://" + base64.urlsafe_b64encode(nonce + AESGCM(key).encrypt(nonce, query.encode(), None)).decode().rstrip("=")


sh("dumpsys deviceidle whitelist +app.mrtt")
if len(sys.argv) > 3:
    # Обновление: прошлая сборка находит новую, скачивает, проверяет и предлагает поставить.
    print(adb("install", "-r", "-g", sys.argv[3]))
    sh("appops set app.mrtt REQUEST_INSTALL_PACKAGES allow")
    size(412, 915)
    start()
    tap("Не менять", must=False) or (time.sleep(4), tap("Не менять", must=False))
    sh(f"am start -a android.intent.action.VIEW -d '{profile_link()}' app.mrtt")
    time.sleep(8)
    tap("Проверить обновления")
    time.sleep(10)
    shot("update-1")
    notes.append("журнал обновления: " + " / ".join(l[-150:] for l in sh("logcat -d -s MRTT").splitlines() if "pdate check" in l)[-900:])
    if tap("Обновить"):
        time.sleep(4)
        shot("update-2")
        time.sleep(35)
        shot("update-3")
        tap("Установить")
        time.sleep(5)
        shot("update-3-system")
        if tap("Update", must=False) or tap("Install", must=False):
            time.sleep(25)
            shot("update-4")
    version = re.search(r"versionCode=(\d+)", sh("dumpsys package app.mrtt"))
    notes.append("после обновления versionCode " + (version.group(1) if version else "?"))
    sh("am force-stop app.mrtt")
    start()
    tap("Не менять", must=False)
    tap("Профили", last=True)
    shot("update-5")
    time.sleep(4)
    shot("update-6")
    notes.append("профиль после обновления: " + ("на месте" if find("Мой VPS") else "ПРОПАЛ"))
    sheet("update", sorted(glob.glob(f"{OUT}/update-*.png")))
    sh("pm clear app.mrtt")
    sh("pm grant app.mrtt android.permission.POST_NOTIFICATIONS")
print(adb("install", "-r", "-g", APK))
sh("settings put secure show_ime_with_hard_keyboard 1")
sh("logcat -c")
size(412, 915)

# Первый запуск с анимациями: праздник, частицы, кнопка.
start()
time.sleep(4)
shot("first-1")
alive("первый запуск")
for scale in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
    sh(f"settings put global {scale} 0")
sh("am force-stop app.mrtt")
start()
tap("Не менять", must=False) or tap("Нет", must=False)
shot("first-2")
sh(f"am start -a android.intent.action.VIEW -d '{profile_link()}' app.mrtt")
time.sleep(8)
shot("first-3")
alive("добавление профиля")
notes.append("тексты первого экрана: " + ", ".join(sorted({n.get("text") or n.get("content-desc") for n in nodes()} - {""}))[:400])

for w, h in SIZES:
    size(w, h)
    files = []
    for tab in TABS:
        if h > 390:
            tap(tab, last=True)
        time.sleep(.8)
        name = f"{w}x{h}-{TABS.index(tab)}"
        shot(name)
        files.append(f"{OUT}/{name}.png")
        alive(f"{w}x{h} {tab}")
        if h <= 390:
            break
    sheet(f"{w}x{h}", files)

# Клавиатура в чате: вертикально и горизонтально.
files = []
for w, h in ((412, 915), (915, 412), (1280, 800)):
    size(w, h)
    tap("AI", last=True)
    tap("Чат", must=False) or tap("Чат с ИИ", must=False)
    shot(f"chat-{w}")
    field = next((n for n in nodes() if n.get("class") == "android.widget.EditText"), None)
    if field:
        x1, y1, x2, y2 = map(int, re.findall(r"\d+", field["bounds"]))
        sh(f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}")
        time.sleep(2.5)
        shot(f"chat-{w}-keyboard")
        sh("input text hello")
        sh("input keyevent 66")
        time.sleep(3)
        shot(f"chat-{w}-sent")
        sh("input keyevent 4")
        time.sleep(1)
    else:
        notes.append(f"нет поля чата {w}x{h}")
    alive(f"чат {w}x{h}")
    files += sorted(glob.glob(f"{OUT}/chat-{w}*.png"))
sheet("keyboard", files)

# Окна.
files = []
for w, h in ((360, 800), (915, 412)):
    size(w, h)
    tap("Подкл.", last=True)
    tap("Настройки")
    shot(f"dialog-{w}-1")
    if tap("Фон, кнопка и праздники"):
        shot(f"dialog-{w}-2")
        if tap("Поделиться оформлением", must=False):
            shot(f"dialog-{w}-3")
            sh("input keyevent 111")
            time.sleep(1)
        if tap("Какие праздники", must=False):
            shot(f"dialog-{w}-4")
            sh("input keyevent 111")
            time.sleep(1)
        shot(f"dialog-{w}-5")
        sh("input keyevent 111")
        time.sleep(1)
    sh("input keyevent 111")
    time.sleep(1)
    shot(f"dialog-{w}-6")
    alive(f"окна {w}x{h}")
    files += sorted(glob.glob(f"{OUT}/dialog-{w}-*.png"))
sheet("dialogs", files)

# Выбор WB на экране «Транспорт»: подписи сервисов целиком и подсказка про серверную привязку.
files = []
for w, h in ((320, 568), (360, 800), (915, 412)):
    size(w, h)
    tap("Транспорт", last=True)
    tap("WB (Beta)")
    shot(f"wb-{w}")
    alive(f"WB {w}x{h}")
    files.append(f"{OUT}/wb-{w}.png")
tap("VK")
sheet("wb", files)

# Боковое меню: капля под пальцем и перетаскивание с Профилей на Логи.
files = []
for night in ("no", "yes"):
    sh(f"cmd uimode night {night}")
    size(915, 412)
    tap("Профили", last=True)
    start_at, end_at = find("Профили", last=True), find("Логи", last=True)
    if start_at and end_at:
        x, middle = start_at[0], (start_at[1] + end_at[1]) // 2
        sh(f"input motionevent DOWN {x} {start_at[1]}")
        for y in range(start_at[1], middle, 6):
            sh(f"input motionevent MOVE {x} {y}")
        time.sleep(.5)
        shot(f"rail-{night}-1")
        for y in range(middle, end_at[1] + 1, 6):
            sh(f"input motionevent MOVE {x} {y}")
        sh(f"input motionevent UP {x} {end_at[1]}")
        time.sleep(1.5)
        shot(f"rail-{night}-2")
        chosen = [n.get("content-desc") or n.get("text") for n in nodes() if n.get("selected") == "true"]
        notes.append(f"после перетаскивания выбрано: {chosen}")
    else:
        notes.append("нет бокового меню")
sh("cmd uimode night no")
files = sorted(glob.glob(f"{OUT}/rail-*.png"))
sheet("rail", files)

# Праздник вручную: вместе с фоном меняется и значок, хотя его переключатель выключен.
size(412, 915)
tap("Подкл.", last=True)
tap("Настройки")
tap("Фон, кнопка и праздники")
if not find("Какие праздники"):
    sh("input swipe 200 600 200 300 300")
    time.sleep(1)
shot("holiday-1")
tap("Какие праздники")
for _ in range(6):
    if find("Хэллоуин"):
        break
    sh("input swipe 200 600 200 300 300")
    time.sleep(1)
row = find("Хэллоуин")
button = next((n for n in nodes() if n.get("text") == "Выбрать" and row and
               abs(sum(map(int, re.findall(r"\d+", n["bounds"])[1::2])) // 2 - row[1]) < 30), None)
shot("holiday-2")
if button:
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", button["bounds"]))
    sh(f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}")
    time.sleep(3)
    shot("holiday-3")
    sh("input keyevent 3")
    time.sleep(8)
    shot("holiday-4")
    package = sh("dumpsys package app.mrtt")
    enabled = re.search(r"enabledComponents:\s*((?:\n?\s*com\.mrtt\S+)+)", package)
    notes.append("значок после выбора Хэллоуина: " + (" ".join(enabled.group(1).split()) if enabled else "обычный"))
    start_icon = sh("cmd package resolve-activity --brief -c android.intent.category.LAUNCHER app.mrtt").split()
    notes.append("запуск: " + (start_icon[-1] if start_icon else "?"))
    sh("monkey -p app.mrtt -c android.intent.category.LAUNCHER 1")
    time.sleep(4)
    shot("holiday-5")
    alive("праздник вручную")
else:
    notes.append("нет «Выбрать» у Хэллоуина")
sheet("holiday", sorted(glob.glob(f"{OUT}/holiday-*.png")))

# Другая тема и крупный шрифт.
for label, before, after in (("night", "cmd uimode night yes", "cmd uimode night no"),
                             ("font200", "settings put system font_scale 2.0", "settings put system font_scale 1.0")):
    sh(before)
    size(360, 800)
    files = []
    for tab in TABS:
        tap(tab, last=True)
        shot(f"{label}-{TABS.index(tab)}")
        files.append(f"{OUT}/{label}-{TABS.index(tab)}.png")
        alive(f"{label} {tab}")
    sheet(label, files)
    sh(after)
sheet("first", sorted(glob.glob(f"{OUT}/first-*.png")))

crash = sh("logcat -d -b crash")
with open(f"{OUT}/crash.txt", "w") as f:
    f.write(crash)
fatal = "\n".join(crash.splitlines()[:40]) if "app.mrtt" in crash else ""


def say(kind, title, text):
    text = text.replace("%", "%25").replace("\r", "").replace("\n", "%0A")[:3800]
    print(f"::{kind} title={title}::{text}")


say("notice", "Снимки", "\n".join(blobs))
say("notice", "Заметки", "\n".join(notes) or "без замечаний")
if fatal or any(n.startswith("УПАЛ") for n in notes):
    say("error", "Падение", fatal or "процесс исчез")
    sys.exit(1)
