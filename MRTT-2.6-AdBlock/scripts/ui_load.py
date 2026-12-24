#!/usr/bin/env python3
"""Память и процессор приложения в эмуляторе, прошлая сборка против новой: ui_load.py ПРОШЛЫЙ_APK НОВЫЙ_APK."""
import base64, hashlib, json, os, re, subprocess, sys, time
import xml.etree.ElementTree as ET
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from PIL import Image


def adb(*args):
    done = subprocess.run(["adb", *args], capture_output=True, timeout=180)
    return done.stdout.decode("utf-8", "replace") + done.stderr.decode("utf-8", "replace")


def sh(command):
    return adb("shell", command)


def locate(*labels):
    for _ in range(3):
        sh("uiautomator dump /sdcard/ui.xml")
        text = adb("exec-out", "cat", "/sdcard/ui.xml")
        if "<hierarchy" not in text:
            time.sleep(1)
            continue
        for node in ET.fromstring(text[text.index("<hierarchy"):text.rindex(">") + 1]).iter("node"):
            if node.get("text") in labels or node.get("content-desc") in labels:
                x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds")))
                return (x1 + x2) // 2, (y1 + y2) // 2
        return None
    return None


def tap(*labels):
    at = locate(*labels)
    if at:
        sh(f"input tap {at[0]} {at[1]}")
    return at


def threads():
    found = {}
    for line in sh("cat /proc/$(pidof app.mrtt)/task/*/stat").splitlines():
        if ")" in line:
            fields = line[line.rindex(")") + 2:].split()
            found[line.split()[0]] = (line[line.index("(") + 1:line.rindex(")")], int(fields[11]) + int(fields[12]))
    return found


def processes():
    uid = re.search(r"(?:userId|appId)=(\d+)", sh("dumpsys package app.mrtt")).group(1)
    found = {}
    for pid in sh(f"ps -A -o PID,UID | awk '$2=={uid}{{print $1}}'").split():
        stat = sh(f"cat /proc/{pid}/stat")
        if ")" in stat:
            fields = stat[stat.rindex(")") + 2:].split()
            found[pid] = (stat[stat.index("(") + 1:stat.rindex(")")], int(fields[11]) + int(fields[12]))
    return found


def measure(name, seconds):
    sh("dumpsys gfxinfo app.mrtt reset")
    before, own, started = processes(), threads(), time.time()
    time.sleep(seconds)
    after, took = processes(), time.time() - started
    parts = {}
    for pid, (title, ticks) in after.items():
        parts[title] = parts.get(title, 0) + (ticks - before.get(pid, ("", 0))[1]) / took
    busy = sorted(((ticks - own.get(tid, ("", 0))[1], title) for tid, (title, ticks) in threads().items()), reverse=True)[:5]
    frames = re.search(r"Total frames rendered: (\d+)", sh("dumpsys gfxinfo app.mrtt"))
    info = sh("dumpsys meminfo app.mrtt")

    def row(label):
        found = re.search(label + r":\s+(\d+)", info)
        return int(found.group(1)) // 1024 if found else "?"
    return (f"{name}: процессор {sum(parts.values()):.0f}% ядра (" + ", ".join(f"{k} {v:.0f}%" for k, v in parts.items()) +
            f"), память приложения {row('TOTAL PSS')} МБ, Java {row('Java Heap')}, Native {row('Native Heap')}, графика {row('Graphics')}, "
            f"кадров в секунду {int(frames.group(1)) / took if frames else -1:.0f}, потоки: " + ", ".join(f"{t} {v / took:.0f}%" for v, t in busy))


def profile_link():
    key, nonce = hashlib.sha256(b"mrtt-chiper-key").digest(), os.urandom(12)
    query = "connect?v=2&host=192.0.2.10&peer=56000&password=example&name=VPS"
    return "mrtt://" + base64.urlsafe_b64encode(nonce + AESGCM(key).encrypt(nonce, query.encode(), None)).decode().rstrip("=")


lines, shots = [], []
adb("root")
time.sleep(4)
adb("wait-for-device")
sh("wm size 1080x2400; wm density 420")
sh("svc power stayon true")
for title, apk in (("прошлая", sys.argv[1]), ("новая", sys.argv[2])):
    adb("uninstall", "app.mrtt")
    print(adb("install", "-r", "-g", apk))
    sh("appops set app.mrtt ACTIVATE_VPN allow")
    sh("dumpsys deviceidle whitelist +app.mrtt")
    launcher = sh("cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER app.mrtt").split()[-1]
    # Пока экран движется, найти на нём кнопку нельзя: ищем без анимаций.
    sh("settings put global animator_duration_scale 0")
    sh("am start -W -n " + launcher)
    time.sleep(8)
    tap("Не менять", "Нет")
    sh(f"am start -a android.intent.action.VIEW -d '{profile_link()}' app.mrtt")
    time.sleep(15)
    # Все приложения через VPN: без выбора приложений туннель не запускается.
    tap("Подкл.")
    time.sleep(2)
    for label in ("Подключить", "Выбрать приложения", "ЧС", "Подкл."):
        if not tap(label):
            lines.append(f"{title}: нет «{label}»")
        time.sleep(4)
    button = locate("Подключить")
    sh("am force-stop app.mrtt; settings put global animator_duration_scale 1")
    sh("am start -W -n " + launcher)
    time.sleep(15)
    lines.append(title + ", " + measure("отключено", 20))
    if button:
        sh(f"input tap {button[0]} {button[1]}")
    time.sleep(8)
    sh("screencap -p /sdcard/s.png")
    adb("pull", "/sdcard/s.png", "/tmp/s.png")
    shots.append("/tmp/screens/load-%d.jpg" % len(shots))
    Image.open("/tmp/s.png").convert("RGB").resize((540, 1200)).save(shots[-1])
    lines.append(title + ("" if button else " (кнопка не найдена)") + ", " + measure("подключается", 20))
    if "app.mrtt" in sh("logcat -d -b crash"):
        lines.append(title + ": ПАДЕНИЕ " + sh("logcat -d -b crash")[:600].replace("\n", " | "))
    sh("logcat -b crash -c")
    sh("am force-stop app.mrtt")
adb("uninstall", "app.mrtt")
sh("wm size reset; wm density reset")
for path in shots:
    body = json.dumps({"content": base64.b64encode(open(path, "rb").read()).decode(), "encoding": "base64"})
    done = subprocess.run(["gh", "api", f"repos/{os.environ.get('GITHUB_REPOSITORY', '')}/git/blobs", "--input", "-", "-q", ".sha"],
                          input=body.encode(), capture_output=True)
    lines.append("снимок " + done.stdout.decode().strip())
print("::notice title=Нагрузка::" + "%0A".join(l.replace("%", "%25") for l in lines))
