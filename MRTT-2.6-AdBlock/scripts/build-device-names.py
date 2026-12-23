#!/usr/bin/env python3
"""Собирает assets/device_names.tsv: точные названия телефонов по модели.

Источник — официальный список Google Play в виде by_brand.json из
https://github.com/androidtrackers/certified-android-devices (MIT).
Запуск: build-device-names.py by_brand.json app/src/main/assets/device_names.tsv
Строка: модель <TAB> устройство <TAB> бренд <TAB> название.
"""
import collections
import json
import sys


def clean(text):
    return " ".join(text.replace("\\'", "'").replace("\\", "").split())


source, target = sys.argv[1:3]
rows = collections.defaultdict(list)
for brand, items in json.load(open(source, encoding="utf-8")).items():
    for item in items:
        model, device, name = (clean(item[key]) for key in ("model", "device", "name"))
        if model and name and name.lower() not in (model.lower(), device.lower()):
            names = rows[(model, device, clean(brand))]
            if name not in names:
                names.append(name)
with open(target, "w", encoding="utf-8", newline="\n") as out:
    count = 0
    for (model, device, brand), names in sorted(rows.items()):
        # Одна модель под двумя названиями: показываем оба, а не гадаем.
        if len(names) <= 2:
            out.write("\t".join((model, device, brand, " / ".join(names))) + "\n")
            count += 1
print(count)
