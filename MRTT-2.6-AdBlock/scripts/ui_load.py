#!/usr/bin/env python3
"""Память и процессор приложения в эмуляторе, прошлая сборка против новой: ui_load.py ПРОШЛЫЙ_APK НОВЫЙ_APK."""
import base64, hashlib, os, re, subprocess, sys, time
import xml.etree.ElementTree as ET
from cryptography.hazmat.primitives.ciphers.aead import AESGCM


def adb(*args):
    done = subprocess.run(["adb", *args], capture_output=True, timeout=180)
    return done.stdout.decode("utf-8", "replace") + done.stderr.decode("utf-8", "replace")


def sh(command):
    return adb("shell", command)


def tap(*labels):
    for _ in range(3):
        sh("uiautomator dump /sdcard/ui.xml")
        text = adb("exec-out", "cat", "/sdcard/ui.xml")
        if "<hierarchy" not in text:
            time.sleep(1)
            continue
        for node in ET.fromstring(text[text.index("<hierarchy"):text.rindex(">") + 1]).iter("node"):
            if node.get("text") in labels or node.get("content-desc") in labels:
                x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds")))
                sh(f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}")
                return True
        return False
    return False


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
    before, started = processes(), time.time()
    time.sleep(seconds)
    after, took = processes(), time.time() - started
    parts = {}
    for pid, (title, ticks) in after.items():
        parts[title] = parts.get(title, 0) + (ticks - before.get(pid, ("", 0))[1]) / took
    info = sh("dumpsys meminfo app.mrtt")

    def row(label):
        found = re.search(label + r":\s+(\d+)", info)
        return int(found.group(1)) // 1024 if found else "?"
    return (f"{name}: процессор {sum(parts.values()):.0f}% ядра (" + ", ".join(f"{k} {v:.0f}%" for k, v in parts.items()) +
            f"), память приложения {row('TOTAL PSS')} МБ, Java {row('Java Heap')}, Native {row('Native Heap')}, графика {row('Graphics')}")


def profile_link():
    key, nonce = hashlib.sha256(b"mrtt-chiper-key").digest(), os.urandom(12)
    query = "connect?v=2&host=192.0.2.10&peer=56000&password=example&name=VPS"
    return "mrtt://" + base64.urlsafe_b64encode(nonce + AESGCM(key).encrypt(nonce, query.encode(), None)).decode().rstrip("=")


lines = []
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
    launcher = sh("cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER app.mrtt").split()
    sh("am start -W -n " + launcher[-1])
    time.sleep(8)
    tap("Не менять", "Нет")
    sh(f"am start -a android.intent.action.VIEW -d '{profile_link()}' app.mrtt")
    time.sleep(15)
    lines.append(title + ", " + measure("отключено", 20))
    pressed = tap("Подключить", "Подключиться", "Включить")
    time.sleep(6)
    adb("shell", "screencap -p /sdcard/s.png")
    adb("pull", "/sdcard/s.png", f"/tmp/screens/load-{title}.png")
    lines.append(title + ("" if pressed else " (кнопка не найдена)") + ", " + measure("подключается", 20))
    if "app.mrtt" in sh("logcat -d -b crash"):
        lines.append(title + ": ПАДЕНИЕ " + sh("logcat -d -b crash")[:600].replace("\n", " | "))
    sh("logcat -b crash -c")
    sh("am force-stop app.mrtt")
adb("uninstall", "app.mrtt")
sh("wm size reset; wm density reset")
print("::notice title=Нагрузка::" + "%0A".join(l.replace("%", "%25") for l in lines))
