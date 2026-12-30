<div align="center">

<img src="MRTT-2.6-AdBlock/docs/icon.svg" width="116" alt="MRTT">

# MRTT

**Интернет через звонки: туннель на TURN-серверах VK · MAX · OK · WB + блокировщик рекламы**

[![Сборка](https://img.shields.io/github/v/release/Infinity2346/MRTT-V2?label=%D1%81%D0%B1%D0%BE%D1%80%D0%BA%D0%B0&color=2ea043&style=for-the-badge)](https://github.com/Infinity2346/MRTT-V2/releases/latest)
[![Скачиваний](https://img.shields.io/github/downloads/Infinity2346/MRTT-V2/total?label=%D1%81%D0%BA%D0%B0%D1%87%D0%B0%D0%BB%D0%B8&color=1f6feb&style=for-the-badge)](https://github.com/Infinity2346/MRTT-V2/releases)
[![Android](https://img.shields.io/badge/Android-9.0%2B-3ddc84?style=for-the-badge&logo=android&logoColor=white)](#%D1%81%D0%BA%D0%B0%D1%87%D0%B0%D1%82%D1%8C)
[![Лицензия](https://img.shields.io/badge/GPL--3.0-a8b9cc?style=for-the-badge)](MRTT-2.6-AdBlock/LICENSE)

[**Скачать APK**](https://github.com/Infinity2346/MRTT-V2/releases/latest) ·
[Документация](docs/README.md) ·
[Что нового](CHANGELOG.md) ·
[План работ](Plan.md) ·
[Как сообщить о проблеме](.github/ISSUE_TEMPLATE/bug_report.yml)

</div>

---

## Что это

MRTT — приложение для Android, которое выпускает весь трафик телефона в интернет **через
TURN-серверы звонков** (VK, MAX, OK (Beta), WB). Для оператора это обычный звонок, а внутри
звонка идут обычные IP-пакеты: приложение поднимает VPN, Go-ядро заворачивает трафик в
несколько параллельных потоков, сервер на VPS разбирает их и выпускает в сеть.

Сверху — AdBlock, свои списки и правила, DNS на каждый сайт и приложение, профили и
подписки, панель администратора и установка сервера прямо из приложения.

<table>
<tr>
<td width="50%" valign="top">

**Туннель**

- до 100 параллельных воркеров (TURN-выделений) на устройство
- один поток раздаётся по всем воркерам сразу, пакеты нумеруются и собираются по порядку
- ровный темп под каждый relay: скорость подстраивается по отчётам о потерях
- обфускация под RTP-медиа, запасные пути получения кредов
- MTU 1380, NAT и выпуск в интернет на сервере

</td>
<td width="50%" valign="top">

**Приложение**

- AdBlock: свои списки, домены и IP, локальный фильтр без туннеля
- DNS: авто/свой/DoH, отдельный DNS для приложений, российские геобазы
- профили, подписки `mrtt://` и `mrttsub://`, конфиг по ссылке и QR
- панель администратора: устройства, трафик, привязки сервисов
- журнал на экране и в файле, диагностика по шагам

</td>
</tr>
</table>

## Как это работает

```mermaid
flowchart LR
    subgraph Phone["Телефон"]
        App["Приложения"] --> VPN["VPN (TUN)"]
        VPN --> Core["Go-ядро<br/>диспетчер"]
        Core --> Reorder["Сборка по номерам<br/>0xF1"]
    end
    subgraph Relays["TURN-серверы звонков"]
        R1["relay 1"]
        R2["relay 2"]
        R3["relay N"]
    end
    subgraph VPS["Ваш сервер"]
        Srv["mrtt-server<br/>TUN + NAT"]
    end
    Core -->|"воркер 1"| R1
    Core -->|"воркер 2"| R2
    Core -->|"воркер N"| R3
    R1 --> Srv
    R2 --> Srv
    R3 --> Srv
    Srv --> Net(("Интернет"))
    Relays -.->|"отчёты о потерях 4 раза в секунду"| Core
```

Подробно — в [docs/architecture.md](docs/architecture.md).

## Скачать

| Файл | Для кого |
| --- | --- |
| [`MRTT-2.6.1-universal.apk`](https://github.com/Infinity2346/MRTT-V2/releases/latest) | универсальный, подходит любому устройству |
| [`MRTT-2.6.1-arm64-v8a.apk`](https://github.com/Infinity2346/MRTT-V2/releases/latest) | современные 64-битные телефоны (меньше размер) |
| [`MRTT-2.6.1-armeabi-v7a.apk`](https://github.com/Infinity2346/MRTT-V2/releases/latest) | старые 32-битные устройства |
| [`MRTT-2.6.1-x86_64.apk`](https://github.com/Infinity2346/MRTT-V2/releases/latest) | планшеты и эмуляторы x86_64 |

В каждом релизе есть `SHA256SUMS.txt` — сверяйте, если качаете не с GitHub.
Подпись: **v3 с ротацией ключа для Android 9+**, отпечаток сертификата указан в описании релиза.
Если Android пишет, что подписи нет или она неверна — **не переподписывайте** файл,
сначала сравните SHA-256.

## Быстрый старт

1. **Установить APK** и выдать разрешение VPN.
2. **Поднять сервер** — вкладка «Сервер» → установка на VPS прямо из приложения
   (бинарник уже внутри APK, качать ничего не нужно).
3. **Создать конфиг** в панели, отсканировать QR или вставить ссылку `mrtt://` на телефоне.
4. **Выбрать сервис и число воркеров**, подключиться. Для скорости: больше воркеров —
   больше суммарная полоса (но и больше расход батареи и трафика на служебные пакеты).

> После обновления приложения сервер обновляется из приложения же. Если в описании релиза
> написано «нужен обновлённый сервер» — без этого новые исправления не заработают.

## Скорость: чего ждать

| Что | Значение |
| --- | --- |
| Одно TURN-выделение | ~1.5–2 Мбит/с, ограничение на стороне сервиса |
| 100 воркеров | теоретически до ~25 МБ/с, на практике меньше |
| Почему «рвано» без темпа | relay выбрасывает пачки сверх нормы, TCP принимает это за потери и встаёт |
| Что сделано | отправка ровным шагом + отчёт о потерях с телефона 4 раза в секунду |

Скорость упирается не в код клиента, а в relay: 100 МБ/с этим транспортом не получить —
для этого нужно порядка тысячи звонков. Разбор и замеры — в [Plan.md](Plan.md) и
[ИДЕИ-УСКОРЕНИЕ.md](ИДЕИ-УСКОРЕНИЕ.md).

## Если что-то не работает

| Строка в журнале | Что означает |
| --- | --- |
| `[СТАТИСТИКА]` | активные воркеры, трафик, скорость |
| `[ПОРЯДОК] принято … пропущено … потери … ‰` | сборка по номерам: сколько дошло и сколько потерялось |
| `[ТЕМП]` (сервер) | сервер снижает скорость воркера: relay не пропускает больше |
| `[RAW] Раздача с номерами (0xF1) включена` | сервер раздаёт поток по всем воркерам |
| `[ВОРКЕР #N] [ПРЯМОЙ]` | воркер поднялся и работает без DTLS |

Пошаговый разбор проблем — [docs/troubleshooting.md](docs/troubleshooting.md),
частые вопросы — [docs/faq.md](docs/faq.md).

## Структура репозитория

```text
MRTT-V2/
├── MRTT-2.6-AdBlock/
│   ├── app/                 Android-приложение (Kotlin, Compose), VpnService, TUN
│   ├── go_client/           клиент туннеля на Go: TURN, obfs, диспетчер, сборка 0xF1
│   ├── server/              сервер на Go: TUN, NAT, воркеры, темп, панель
│   ├── mdtt/                DNS-туннель для режима серверной привязки
│   ├── scripts/             служебные скрипты (в том числе описание релиза)
│   └── docs/                значок и внутренние заметки
├── docs/                    архитектура, диагностика, FAQ, оптимизации
├── .github/workflows/       сборка APK, тесты, публикация релиза
├── Plan.md                  что сделано и что дальше
├── CHANGELOG.md             история сборок
└── SECURITY.md              безопасность, подпись и как сообщить об уязвимости
```

## Документация

| Документ | О чём |
| --- | --- |
| [docs/README.md](docs/README.md) | индекс документации |
| [docs/architecture.md](docs/architecture.md) | как устроен туннель, раздача по номерам, темп |
| [docs/troubleshooting.md](docs/troubleshooting.md) | что смотреть в журнале и что делать |
| [docs/faq.md](docs/faq.md) | частые вопросы |
| [docs/optimizations.md](docs/optimizations.md) | где код тормозит: скорость, CPU, память |
| [docs/server-scale.md](docs/server-scale.md) | поведение сервера под нагрузкой |
| [docs/whitelist-tunnels.md](docs/whitelist-tunnels.md) | белые списки и туннели |
| [Plan.md](Plan.md) | план и разбор по сборкам |
| [CHANGELOG.md](CHANGELOG.md) | что менялось в каждой сборке |

## Сборка

Всё делает GitHub Actions ([`.github/workflows/build-test-apk.yml`](.github/workflows/build-test-apk.yml)):
тесты Go, сборка `llama-server`, юнит-тесты Android, четыре APK, подпись v1+v2+v3, проверка
целостности и публикация релиза с описанием, собранным из коммитов.

Локально:

```bash
cd MRTT-2.6-AdBlock
(cd server && go test ./...)
(cd go_client && go test -ldflags=-checklinkname=0 ./...)
./gradlew :app:assembleUniversalRelease
```

Ключ подписи в репозитории не хранится: сборка берёт его из GitHub Secrets
(`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`). Как это устроено и как
перенести ключ — [SECURITY.md](SECURITY.md).

## Участие

Issues и pull request'ы приветствуются: баги — по шаблону
[bug_report](.github/ISSUE_TEMPLATE/bug_report.yml), идеи — по шаблону
[feature_request](.github/ISSUE_TEMPLATE/feature_request.yml). Перед PR прочитайте
[CONTRIBUTING.md](CONTRIBUTING.md).

## Правовая оговорка

Туннелирование трафика через сервисы звонков нарушает их правила использования: аккаунт,
создающий звонок, может быть ограничен или заблокирован. Проект учебный, ответственность за
использование — на вас. Не используйте чужие аккаунты и не создавайте нагрузку на сервисы
сверх разумного.

## Благодарности

- [qWDTT](https://github.com/SpaceNeuroX/proxy-turn-vk-android) — ядро клиента и сервера, на котором основан MRTT
- [WDTT](https://github.com/amurcanov/proxy-turn-vk-android) — исходный проект, из которого вырос qWDTT
- [CSQTT](https://github.com/amurcanov/csqtt) — туннель через TURN-серверы звонков VK
- [pion](https://github.com/pion) — TURN, DTLS и SRTP на Go

<div align="center">

**[↑ Наверх](#mrtt)** · Сделано с уважением к чужому трафику и своему времени

</div>
