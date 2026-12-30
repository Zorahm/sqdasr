# SqdASR

[English](README.md) | **Русский**

**SqdASR** — система голосового ввода в чат для **Minecraft 1.21.11** (клиентский Fabric-мод + серверный Paper/Purpur-плагин + нативный Rust-воркер `TinyASR`) с распознаванием речи на стороне сервера и без открытия лишних портов.

Игрокам с клиентским модом достаточно зайти на сервер с плагином `SqdASR` — клиент автоматически переключится на серверный ASR без локальной установки моделей. Для обычных игроков без мода плагин полностью невидим: никакого лишнего трафика, ошибок и спама в чат.

---

## Возможности

### Клиентский мод (`:mod` — Fabric 1.21.11, Kotlin)
- **Интеграция в `ChatScreen`**: аккуратные кнопки микрофона и расширенного редактора слева от однострочного поля чата, тонкая 1px анимированная полоска Sculk-шиммера при обработке, серый черновик `INTERIM` (`#9A9A9A`) прямо в позиции курсора (с учётом горизонтального скролла `displayPos`) и плавная pop-in анимация (~140 мс) для подтверждённых слов `FINAL` (`#FFFFFF`).
- **Расширенный многострочный редактор (`Ctrl+E`)**: компактное плавающее окно поверх живого мира и чата (без затемнения и блюра) с переносом всех 256 символов по словам, полноценным выделением мышкой (клик, протягивание, двойной клик по слову с учётом кириллицы/латиницы/цифр/дефисов, тройной клик — весь текст), навигацией `↑`/`↓`/`Home`/`End`/`Ctrl+←`/`Ctrl+→`/`Ctrl+Backspace`/`Ctrl+Delete`, безопасной вставкой из буфера (без `\n`, `\r`, `§`), историей правок `Ctrl+Z` / `Ctrl+Y` (обычный набор группируется, а каждая вставка/замена от ASR откатывается одним шагом) и **точечной передиктовкой выделенного фрагмента** с контролем пробелов.
- **Быстрая диктовка (Quick Dictate HUD, клавиша `V`)**: диктовка на ходу без открытия чата и блокировки WASD/обзора; режимы `Hold` / `Toggle` и выбор действия по завершении (`OPEN_CHAT`, `OPEN_EDITOR` или `AUTO_SEND` с окном отмены по `Esc`).
- **Тонкий аудио-конвейер**: фоновый захват через `javax.sound.sampled` (`16 kHz`, 16-bit mono PCM), локальный сглаженный RMS для мгновенного эквалайзера и VAD, чистое JVM-сжатие Opus через Concentus (без нативных `.dll`/`.so`).
- **Автоматический выбор транспорта**:
  1. **Серверный плагин** через ванильный Plugin Messaging (`sqdasr:main`) при заходе на сервер с `SqdASR`.
  2. **Локальный воркер TinyASR** (`127.0.0.1:25599`), если запущен `sqdasr-worker`.
  3. **Встроенный Mock-режим** для мгновенной проверки UI и анимаций в одиночке с реальным сигналом микрофона.

### Серверный плагин (`:plugin` — Paper/Purpur 1.21+, Kotlin)
- **Без лишних портов**: весь обмен идёт по стандартному каналу Bukkit/Paper Plugin Messaging (`sqdasr:main`).
- **Нулевое влияние на TPS**: декодирование Opus (Concentus), сетевые запросы, инференс и постобработка выполняются строго асинхронно в выделенном пуле потоков с последовательной очередью на каждую сессию.
- **Три провайдера `AsrProvider`** (переключаются в `config.yml`):
  - `tinyasr` (по умолчанию): нативный Rust-воркер на базе `TelegramMessenger/TinyASR` (`~34 МиБ` квантованный INT4 пак `en-ru-uk` + Silero VAD), автозапуск и контроль процесса плагином или подключение к внешнему воркеру, живые `INTERIM` + второй проход с пунктуацией `FINAL` и context biasing (`set_context_phrases`).
  - `openai-http`: универсальный асинхронный REST-адаптер для любого OpenAI-совместимого `/v1/audio/transcriptions` (`whisper.cpp` server, `faster-whisper-server`, GigaAM-обёртки, облачные API) с WAV-кодированием и передачей `prompt` (hotwords).
  - `websocket`: универсальный асинхронный стриминговый WebSocket-адаптер с поддержкой протоколов `generic-json`, `vosk` и `sherpa`.
- **Словарь сервера и постобработка**: регистронезависимые замены слов/фраз и regex (`dictionary.replacements`), список `hotwords` + автоматическое добавление ников игроков онлайн (`include-online-players: true`), санитизация `§`/переносов и лимит 256 символов.
- **Права, лимиты и MiniMessage**: права под LuckPerms (`sqdasr.use`, `sqdasr.bypass.cooldown`, `sqdasr.admin`), лимиты длительности, кулдауна, одновременных сессий, размера буфера, таймаута и частоты пакетов; все сообщения оформлены через Adventure MiniMessage (один акцентный hex + `<white>`, переключаемый префикс и воздух в блоках).

---

## Структура монорепы

| Модуль | Папка | Назначение |
| :--- | :--- | :--- |
| `:common` | `common/` | Общий чистый Kotlin-контракт протокола (`sqdasr:main`, DTO пакетов, бинарный `AsrPacketCodec`, статусы, ошибки). |
| `:mod` | `mod/` | Клиентский Fabric-мод под Minecraft 1.21.11 (`sqdasr-fabric-<version>+mc1.21.11.jar`). |
| `:plugin` | `plugin/` | Автономный shaded Paper/Purpur 1.21+ плагин (`sqdasr-plugin-<version>.jar`). |
| `worker` | `worker/` | Нативный Rust-воркер `sqdasr-worker` на движке `dkaraush/tinyasr` (Apache-2.0). |

---

## Установка и быстрый старт

### 1. Клиентский мод (Fabric 1.21.11)
Требования: **Fabric Loader `>= 0.20.1`**, **Fabric API**, **Fabric Language Kotlin `>= 1.14.2+kotlin.2.4.21`**, **Java 21**.

1. Положи `sqdasr-fabric-1.0.0+mc1.21.11.jar` в папку `mods/` клиента.
2. Зайди на сервер с плагином `SqdASR` (в тултипе иконки микрофона появится **Серверный ASR**) либо открой одиночный мир для проверки в **Mock**-режиме.

### 2. Сервер Paper / Purpur (провайдер `tinyasr`)
1. Положи `sqdasr-plugin-1.0.0.jar` в папку `plugins/` и один раз запусти сервер — создадутся `plugins/SqdASR/config.yml`, `plugins/SqdASR/models/` и `plugins/SqdASR/bin/`.
2. Скачай языковую модель `en-ru-uk` и Silero VAD (`~33.7 МиБ` суммарно, распаковывать `.gz` не нужно) в `plugins/SqdASR/models/`:
   ```bash
   curl -fSL -o plugins/SqdASR/models/en-ru-uk.tzf.gz \
     https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/en-ru-uk.tzf.gz
   curl -fSL -o plugins/SqdASR/models/silero_vad.onnx.gz \
     https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/silero_vad.onnx.gz
   ```
3. Собери `sqdasr-worker` под ОС сервера (Rust `>= 1.85`):
   ```bash
   cd worker && cargo build --release
   cp target/release/sqdasr-worker /path/to/server/plugins/SqdASR/bin/sqdasr-worker
   chmod +x /path/to/server/plugins/SqdASR/bin/sqdasr-worker
   ```
4. Выполни `/sqdasr reload` (или перезапусти сервер) и проверь состояние командой `/sqdasr status`.

---

## Управление, хоткеи и команды

### Управление на клиенте
| Клавиша / Действие | Где работает | Действие |
| :--- | :--- | :--- |
| **`V`** (переназначается) | В игре | Быстрая диктовка (Quick Dictate HUD, Hold или Toggle) |
| **`Esc`** | Quick Dictate / Автоотправка | Отменяет активную диктовку или таймер автоотправки |
| **Кнопка микрофона** | Чат / Расширенный редактор | Старт / завершение / отмена записи (в редакторе заменяет выделение) |
| **`Ctrl+E`** / **Кнопка редактора** | Чат / Расширенный редактор | Открыть многострочный редактор / вернуть текст обратно в чат |
| **`Enter`** | Расширенный редактор | Отправить сообщение в чат и закрыть окно |
| **`Ctrl+Z`** / **`Ctrl+Y`** | Расширенный редактор | Отмена / повтор (каждая вставка ASR — один атомарный шаг) |

### Серверные команды (`/sqdasr`)
| Команда | Право | Описание |
| :--- | :--- | :--- |
| `/sqdasr help` | все | Список доступных команд |
| `/sqdasr lang <код\|auto>` | `sqdasr.use` | Выбор языка распознавания для игрока |
| `/sqdasr status` | `sqdasr.admin` | Активный провайдер, статус готовности, сессии и среднее время |
| `/sqdasr reload` | `sqdasr.admin` | Горячая перезагрузка `config.yml`, словаря и провайдера + рассылка `ServerConfig` клиентам |

### Локальные команды клиента (`/sqdasrc` или `/sqdasr-client`)
- `/sqdasrc status` — текущий транспорт, язык, режим хоткея и микрофон
- `/sqdasrc mock <auto|local|always|never>` — режим выбора транспорта
- `/sqdasrc mode <hold|toggle>` — поведение клавиши Quick Dictate
- `/sqdasrc quick <open_chat|open_editor|auto_send>` — действие после Quick Dictate
- `/sqdasrc lang <код>` — локальная подсказка языка (`ru`, `en`, `uk` и т.д.)
- `/sqdasrc mics` / `/sqdasrc mic <default|имя>` — список и выбор микрофона
- `/sqdasrc reload` — перечитать `config/sqdasr.json`

---

## Сборка из исходников

Требования: **JDK 21**, **Gradle 9.3+**, а для `worker/` — **Rust 1.85+**.

```bash
# Сборка и тесты :common, :mod и :plugin
./gradlew :common:build :mod:build :plugin:build

# Готовые артефакты:
#   mod/build/libs/sqdasr-fabric-1.0.0+mc1.21.11.jar
#   plugin/build/libs/sqdasr-plugin-1.0.0.jar

# Сборка нативного воркера TinyASR
cd worker
cargo build --release
# Артефакт: worker/target/release/sqdasr-worker(.exe)
```
