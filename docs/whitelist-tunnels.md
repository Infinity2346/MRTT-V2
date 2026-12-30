# Через что ещё можно сделать туннель

Собрано 25.12.2026. VK, MAX и OK в MRTT уже есть — здесь **только остальное**.
Все живые способы сегодня: данные едут внутри WebRTC-звонка на сервисе из белых списков —
либо в канале данных (DataChannel, SCTP/DTLS), либо закодированные в видеопоток (VP8).
Звук не годится: Opus с шумоподавлением уничтожает данные.

## Видеозвонки и мессенджеры, кроме VK/MAX/OK

| Сервис | Канал | Состояние (декабрь 2026) |
|---|---|---|
| **Яндекс Телемост** | DataChannel, сообщение до 8 КБ, до десятков Мбит/с | Работает, но их релей «гаснет», когда идёт плотный поток кадров. Нужен резервный сервис |
| **MTS Link** (my.mts-link.ru) | только видео (VP8; их релей пропускает VP9) | Работает, в наборе по умолчанию у olcRTC |
| **DION** (dion.vc) | DataChannel | Работает, в наборе по умолчанию |
| **Контур.Толк** (ktalk.ru) | DataChannel, движок Jitsi, оба конца — гости | Работает с 03.12.2026 (olcRTC 0.17.0) |
| **SaluteJazz** (Сбер) | DataChannel | С 29.11.2026 анонимную комнату не создать — только с аккаунтом |
| **VK Teams (WorkSpace)** | звонок гостем, без аккаунта и капчи | Живо: Turnable 0.10, qWDTT 1.5, CSQTT. Отдельный сервис, не «VK Звонки» |
| **Bitrix24** | через ссылку на доску | Работает в OpenFlux 0.18 |
| **Blink** | DataChannel (на LiveKit) | Работает, но нужен вход через приложение Blink |
| **Jitsi** (meet.jit.si) | DataChannel | Работает, но в белых списках РФ его нет — годится только для проверки |
| WB Stream / VK Звонки / MAX как гость | — | Закрыты для сторонних (октябрь–декабрь 2026) |

## Не через звонки

- **Релей на облаке в РФ**: телефон → VLESS/Reality на виртуалку в Yandex Cloud / VK Cloud /
  Timeweb → ваш VPS. По замерам работает через раз и зависит от оператора: один и тот же
  диапазон адресов на Билайне проходит, на МТС нет. Как единственный путь — ненадёжно.
- **WebSocket/HTTPS с разрешённым Host** (маскировка под сайт из списка) — в части замеров
  проходит, но это уже не «сервис», а подбор домена под конкретного оператора.
- **Cloudflare-фронтинг** — только домашний Wi-Fi.
- **DNS/ICMP** — медленно и режется.

## Готовые проекты

- **whitelist-bypass** (Go/Pion, DC + видео, Android-VPN, headless-создатель на сервере):
  Телемост, DION, Bitrix24, Blink, WB Stream, VK. <https://github.com/kulikov0/whitelist-bypass>
- **olcRTC** (Go-библиотека + CLI + gomobile для Android): jitsi, telemost, mtslink, dion,
  ktalk, salutejazz, vkcalls, wbstream, max. <https://github.com/ghostlane-project/olcrtc>
- **WireTurn** (Android, много ядер сразу: olcRTC, Turnable, FreeTurn, WebDAV-tunnel, qWDTT,
  OpenFlux, CSQTT). <https://github.com/spkprsnts/WireTurn>
- **OpenFlux** — свои транспорты: Яндекс, Авито, МТС Линк, Bitrix24.
- **Turnable** — VK через аккаунт и VK Teams гостем.
- **AntiWhitelist** — WireGuard поверх TURN ВК/Телемоста. <https://github.com/YakovSava/anti-whitelist-rus>
- **olcOS** — готовое приложение + установщик сервера. <https://github.com/olcOS/olcos>

## Что взять в MRTT (по возрастанию труда)

1. **Телемост (DataChannel) + MTS Link (видео)** — два разных сервиса, оба живые; по образцу
   `whitelist-bypass`. Сервер — тот же VPS.
2. **olcRTC как Go-библиотека (gomobile)** — сразу dion, ktalk, mtslink, telemost и оба режима.
3. **VK Teams гостем** — без аккаунтов и капчи, но нужен разбор их звонка.
