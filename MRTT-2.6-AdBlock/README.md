[← MRTT V2](../README.md)　/　Исходный код

# Клиент и сервер

MRTT V2 — независимый форк [ttrroyy/MRTT](https://github.com/ttrroyy/MRTT). Готовые APK этой версии доступны в [релизах MRTT V2](https://github.com/Infinity2346/MRTT-V2/releases/latest).

| Каталог | Назначение |
| :--- | :--- |
| [app](app/) | Android-клиент на Kotlin и Jetpack Compose |
| [go_client](go_client/) | Сетевое ядро клиента на Go |
| [server](server/) | Сервер и панель управления |
| [mdtt](mdtt/) | DNS-туннель для серверной привязки |
| [scripts](scripts/) | Сборка, проверки и описание релизов |

[Архитектура](../docs/architecture.md) · [Сборка APK](../.github/workflows/build-test-apk.yml) · [Подпись](../SECURITY.md) · [Участие](../CONTRIBUTING.md)

## Авторы и лицензии

В основе MRTT — [qWDTT](https://github.com/SpaceNeuroX/proxy-turn-vk-android), [WDTT](https://github.com/amurcanov/proxy-turn-vk-android) и [CSQTT](https://github.com/amurcanov/csqtt). Для сетевых протоколов используются библиотеки [Pion](https://github.com/pion).

[GNU GPL v3](LICENSE). Файлы с отдельными лицензионными заголовками сохраняют свои лицензии. Шрифт Geologica — [SIL OFL 1.1](app/src/main/assets/licenses/Geologica-OFL.txt).

Старые сборки CSQTT 2.5.0 и 2.1.9 Legacy в [релизах оригинала](https://github.com/ttrroyy/MRTT/releases) распространяются по PolyForm Noncommercial 1.0.0. См. `LICENSE` в соответствующих тегах.
