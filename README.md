# Minecraft Modpack Assistant

ИИ-помощник по модпаку и мост между сервером Minecraft 1.20.1 (Fabric или Forge) и Telegram / Discord — **один
серверный мод, без внешних сервисов**. Ставится на любой хостинг, куда можно положить jar и конфиг (Pterodactyl и подобные:
Zenix.sg, Aternos-подобные панели с доступом по SFTP). Python, ssh и отдельный процесс не нужны.

Под конкретную сборку ничего не зашито: название и заметки о ней задаются в конфиге (`llm.packName`,
`llm.packNotes`), версию игры, моды, рецепты и квесты мод узнаёт сам из работающего сервера.

- **`mod/`** — серверный мод для Fabric и Forge (две сборки из одного кода): ИИ (Claude API напрямую, [Anthropic Java SDK](https://github.com/anthropics/anthropic-sdk-java)),
  Telegram-бот (long polling на `java.net.http`), Discord-бот (REST + Gateway на `java.net.http.WebSocket`),
  индекс знаний о сборке в памяти. Игрокам ставить не нужно.
- **`brain/`, `deploy/`, `start-brain.bat`** — **устарели** (старая схема с Python-сервисом и подпиской Claude Code),
  см. [Устаревшее](#устаревшее).

План и история этапов — в [ROADMAP.md](ROADMAP.md).

## Что умеет

- **Telegram:** `/ai <вопрос>`, упоминание бота или reply на его ответ (продолжает разговор), скриншоты.
  `/online` — кто на сервере, `/chatid` — id чата.
- **Discord:** то же, но потоки разведены по каналам — события, чат, вопросы к ИИ, статус (см. [Discord](#discord)).
  В канале вопросов отвечает на любое сообщение, в остальных — на `!ai <вопрос>`, упоминание или reply;
  `!online` — кто на сервере.
- **В игре:** `/ai <вопрос>` — ИИ видит, что у игрока в руках, на какой блок он смотрит, где он, и весь его инвентарь;
  ответ видят все, предметы в ответе показывают игровую подсказку при наведении, длинный ответ открывается книгой.
  Повторный `/ai` в течение 15 минут продолжает разговор; `/ai re <id> …` — уточнить конкретный ответ.
- **Мост чата:** игровой чат → Telegram / Discord и сообщения оттуда → игра (`[TG] Имя: текст`, `[DS] Имя: текст`).
- **События сервера в Telegram и Discord:** старт/стоп, вход/выход, смерти, достижения; вопросы `/ai` из игры
  дублируются в мессенджер, и reply на них продолжает разговор, начатый в игре.
- **Закреп со статусом:** бот держит в чате событий (Telegram) или в канале статуса (Discord) одно сообщение —
  онлайн/выключен, кто играет, адрес и кнопка «Открыть панель»; правит его при входе/выходе, старте/остановке сервера.
- **Знания о сборке:** при старте сервера мод выгружает итоговые предметы, теги и рецепты (с датапаками и
  изменениями сборки) и строит индекс в памяти с русскими названиями (из jar-файлов модов и ресурспаков),
  квестами (FTB Quests или Waybound — мод квестов Better MC начиная с v65) и прогрессом команд. Инструменты ИИ: `find_item`, `item_recipes`, `search_quests`, `team_progress`,
  `tag_items`, `list_mods`, живые `player_inventory`, `me_storage` (AE2), `nearby_containers` (с подсветкой
  сундуков), файлы сервера только на чтение (`list_files`, `read_file`, `grep_files`) и веб-поиск.

## Как это работает

```
┌─ Minecraft-сервер (Fabric/Forge) ─ один jar ────────────────────────┐
│ /ai, события, чат ──► Assistant (рабочие потоки) ──► Claude API      │
│ индекс сборки (в памяти) ◄── выгрузка предметов/рецептов при старте │
│ Telegram-бот (long polling) ◄──► группа в Telegram                   │
│ Discord-бот (REST + Gateway)  ◄──► каналы сервера Discord            │
└──────────────────────────────────────────────────────────────────────┘
```

Все вызовы ИИ, Telegram и Discord идут вне главного потока сервера; живые данные (инвентарь, ME-сеть, сундуки) мод
читает в серверном потоке по запросу инструмента и отдаёт модели.

## Установка

Нужны сервер Minecraft 1.20.1 и ключ Claude API. Загрузчик — любой из двух, у каждого свой jar:

| Сервер | Jar | Что ещё нужно на сервере |
|---|---|---|
| Fabric (например, Better MC [FABRIC] BMC2) | `modpack-bridge-fabric-<версия>.jar` | Fabric API |
| Forge 47.x (например, Better MC [FORGE] BMC4) | `modpack-bridge-forge-<версия>.jar` | [Kotlin for Forge](https://www.curseforge.com/minecraft/mc-mods/kotlin-for-forge) 4.10+ (в Better MC уже есть) |

1. **Ключ API.** [console.anthropic.com](https://console.anthropic.com/) → API Keys → создать ключ, пополнить баланс.
   Оплата по факту использования (см. [Стоимость](#стоимость)).
2. **Telegram** (не обязательно). В [@BotFather](https://t.me/BotFather): `/newbot` → токен; `/setprivacy` → **Disable**.
   Создать группу, добавить бота и дать ему право закреплять сообщения.
   **Discord** (не обязательно) — см. раздел [Discord](#discord). Можно включить оба или только один.
3. **Мод.** Взять jar под свой загрузчик из [Releases](../../releases) или собрать: `cd mod` →
   `.\gradlew.bat build` → `mod/fabric/build/libs/` и `mod/forge/build/libs/`. Положить в `mods/` сервера.
   Jar большой (~50 МБ): внутри едут Anthropic SDK и его библиотеки (jar-in-jar; загрузчик сам убирает
   дубликаты с другими модами). На Forge Kotlin не вшит — его даёт Kotlin for Forge.
4. **Запустить сервер один раз** — мод создаст `config/modpack-bridge.json`. Остановить и заполнить:

```jsonc
{
  "llm": {
    "provider": "anthropic",
    "apiKey": "sk-ant-…",             // или переменная окружения ANTHROPIC_API_KEY
    "baseUrl": "",                    // свой прокси к API; пусто — api.anthropic.com
    "packName": "Название сборки",    // для ИИ и справки бота; пусто — «модпак»
    "packNotes": "RPG, квесты FTB…",  // что ИИ стоит знать о сборке (свободный текст)
    "model": "claude-opus-5-5",       // claude-opus-5-5 | claude-sonnet-5-5 | claude-haiku-5-5 (или opus/sonnet/haiku)
    "effort": "medium",               // low | medium | high | xhigh | max — глубина размышлений
    "maxTurns": 30,                   // запросов к API на один вопрос (каждый вызов инструмента — ход)
    "maxTokens": 16000,
    "timeoutSeconds": 240,
    "questionsPerUserPerDay": 50,
    "maxParallel": 2,                 // одновременных вопросов
    "webSearch": true,                // разрешить веб-поиск (оплачивается отдельно)
    "fallbacks": true                 // серверный запасной вариант при отказе классификаторов (Opus/Sonnet 5.5)
  },
  "telegram": {
    "token": "123456:ABC…",           // от BotFather; пусто — Telegram выключен
    "allowedChatIds": [-100…],        // id группы: написать /chatid боту в группе
    "eventsChatId": null,             // null — первый из allowedChatIds
    "status": {                       // закреплённое сообщение со статусом
      "pinned": true,
      "address": "mc.example.com",    // адрес для подключения
      "panelUrl": "https://…"         // кнопка «Открыть панель»; пусто — без кнопки
    }
  },
  "discord": {
    "token": "MTEx…",                 // токен бота из Developer Portal; пусто — Discord выключен
    "channels": {                     // id каналов; любой можно оставить пустым — поток выключен
      "events": "123…",               // старт/стоп сервера, вход/выход, смерти, достижения
      "chat": "123…",                 // игровой чат в обе стороны
      "ai": "123…",                   // вопросы к ИИ и ответы; пусто — вопросы принимаются в chat (!ai, упоминание)
      "status": "123…"                // сообщение со статусом сервера; пусто — не вести
    },
    "status": {
      "pinned": true,                 // закреплять сообщение статуса (нужно право Manage Messages)
      "address": "mc.example.com",
      "panelUrl": "https://…"
    }
  },
  "events": { "server": true, "joinLeave": true, "death": true, "advancement": true, "chat": true },
  "export": true
}
```

5. Запустить сервер. В группе Telegram и в канале событий Discord появится «🟢 Сервер запущен»; в игре работает `/ai`.

**Pterodactyl / Zenix.sg и подобные панели:** jar — в `mods/` через файловый менеджер или SFTP, конфиг правится
там же; ключ можно не писать в файл, а задать переменной окружения `ANTHROPIC_API_KEY` в настройках запуска,
если панель это позволяет. Конфиг закрыт от чтения ИИ, секреты в лог сервера не попадают.

Без ключа мод работает как мост Telegram / Discord ↔ игра и статус-бот, а на `/ai` отвечает, что ИИ не настроен.

## Discord

Бот отправляет сообщения через REST API Discord и слушает входящие через Gateway (WebSocket) — всё на стандартном
`java.net.http`, без JDA и других библиотек. Каждый поток идёт в свой канал (`discord.channels`):

| Канал | Что там | Что бот читает оттуда |
|---|---|---|
| `events` | 🟢/🔴 старт и остановка сервера, ➕/➖ вход и выход, 💀 смерти, 🏅 достижения | только команды (`!online`, `!help`) и вопросы по упоминанию |
| `chat` | 💬 игровой чат | всё остальное пересылается в игру как `[DS] Имя: текст`; `!ai …`, упоминание бота и reply на его ответ — вопрос к ИИ |
| `ai` | вопросы к ИИ и ответы, копии вопросов `/ai` из игры | любое сообщение — вопрос; reply на ответ продолжает разговор; можно приложить скриншот |
| `status` | одно сообщение со статусом сервера (онлайн, игроки, адрес, кнопка панели); бот его редактирует | — |

Если `ai` пуст, вопросы принимаются в `chat` (по `!ai`, упоминанию или reply), туда же идут копии вопросов из игры.
Любой id можно оставить пустым — этот поток выключен. Один и тот же канал можно указать в нескольких полях.

**Как завести бота:**

1. [Discord Developer Portal](https://discord.com/developers/applications) → **New Application** → вкладка **Bot**.
   **Reset Token** → скопировать токен в `discord.token` (показывается один раз).
2. Там же, в **Privileged Gateway Intents**, включить **Message Content Intent** — без него бот не видит текст
   сообщений (в логе будет `gateway закрыл соединение (4014)`). Presence и Server Members не нужны.
3. Вкладка **OAuth2 → URL Generator**: scope `bot`, права **View Channels**, **Send Messages**,
   **Read Message History**, **Manage Messages** (чтобы закреплять статус; если не закреплять — не нужно).
   Открыть полученную ссылку и пригласить бота на сервер.
4. Id каналов: Discord → Настройки пользователя → Расширенные → **Режим разработчика**; затем правый клик по каналу →
   **Копировать ID канала**. Вставить в `discord.channels`. У бота должен быть доступ к этим каналам (права роли или
   настройки канала).
5. Перезапустить сервер Minecraft. В логе: `discord: подключён как <имя бота>` и список каналов.

Полезно знать:

- Длинные ответы ИИ режутся на сообщения по 2000 символов, блоки кода не разрываются; первый кусок — reply на вопрос.
- Упоминания в пересланном тексте (`@everyone`, `@роль`) никого не пингуют.
- Лимит частоты Discord (429) бот выжидает сам; при обрыве связи переподключается и возобновляет сессию gateway.
- Id сообщения статуса хранится в `<сервер>/modpack-bridge/status-message-discord.json`, поэтому после перезапуска
  бот правит то же сообщение, а не пишет новое; удалили — отправит новое.
- Slash-команд (`/ai` в меню Discord) нет: это потребовало бы регистрации команд и взаимодействий; команды — текстом
  с `!` (`!ai`, `!online`, `!help`), `/ai` текстом тоже понимается.

## Стоимость

Платите только за токены Claude API (и веб-поиск: $10 за 1000 запросов). Системный промпт и описания
инструментов кэшируются, повторные ходы читают их по цене кэша. Типичный вопрос — 3–6 ходов с инструментами,
≈ 30–80 тыс. входных токенов (в основном из кэша) и 2–4 тыс. выходных:

| Модель | Цена за 1M токенов (вход / выход) | Примерно за вопрос |
|---|---|---|
| `claude-opus-5-5` (по умолчанию) | $4 / $20 | $0.10–0.30 |
| `claude-sonnet-5-5` | $2 / $10 | $0.05–0.15 |
| `claude-haiku-5-5` | $0.10 / $0.50 | ~$0.01 |

Точная стоимость каждого ответа пишется в лог сервера (`LLM: ok, ходов N, … $0.1234`). Лимит
`questionsPerUserPerDay` ограничивает расход на человека.

## Переведённые квесты

Если у сборки есть русская локализация квестов (книгу квестов задаёт сервер, поэтому переведённые файлы
копируются с клиента на сервер), положите английские оригиналы рядом — индекс будет искать по обоим языкам,
а промпт сам учтёт, что квесты переведены:

- **FTB Quests:** переведённый `config/ftbquests`, оригиналы в `<сервер>/modpack-bridge/quests-original/quests`.
- **Waybound:** переведённый `config/waybound/quests/pack.json`, оригинал в
  `<сервер>/modpack-bridge/quests-original/waybound/pack.json` (подойдёт и `config/waybound_backup_en_us/pack.json`,
  как в русском переводе BMC4). Waybound хранит живую копию книги в `<мир>/data/waybound.dat` — мод читает именно её,
  а `pack.json` из config — только если данных мира ещё нет; прогресс партий берётся оттуда же.

## Разработка

```powershell
cd mod
.\gradlew.bat build                # оба jar + тесты (JUnit: SNBT и квесты, индекс, Telegram, Discord, лимиты, доступ к файлам)
.\gradlew.bat :fabric:runServer    # тестовый сервер Fabric в mod/fabric/run
.\gradlew.bat :forge:runServer     # тестовый сервер Forge в mod/forge/run
```

Для сборки Gradle сам скачает JDK 25 в свой кэш (этого требует Loom); мод собирается под Java 17. Сборка —
[Architectury Loom](https://github.com/architectury/architectury-loom), маппинги Mojang, три модуля:

- `common/` — весь код мода: ИИ, Telegram, Discord, индекс, игровая логика на классах Minecraft. Ничего не знает
  о загрузчике, кроме интерфейса `Platform` (пути, список модов, хранилища блоков) и методов `ModpackBridge.on*`,
  в которые загрузчик передаёт события сервера.
- `fabric/` — `FabricBridge` (события Fabric API), `FabricPlatform` (Fabric Loader, Transfer API), миксин
  достижений.
- `forge/` — `ForgeBridge` (события `MinecraftForge.EVENT_BUS`), `ForgePlatform` (FML, `IItemHandler`).

Структура общего кода (`mod/common/src/main/java/dev/modpack/bridge/`):

- `llm/` — `LlmProvider` (интерфейс бэкенда), `AnthropicProvider` (Claude API: ручной цикл tool use, адаптивное
  мышление, effort, web_search/web_fetch, кэширование промпта, fallbacks), `Assistant` (очередь и таймауты),
  `Prompts`, `FileAccess`/`FileTools`, `DailyLimit`, `ModelPricing`. Другой бэкенд (OpenAI-совместимый) —
  ещё одна реализация `LlmProvider`.
- `knowledge/` — `Snbt`, `Quests`, `LangNames`, `TextIndex` (BM25 в памяти вместо SQLite FTS5), `KnowledgeIndex`,
  `KnowledgeTools`, `LiveFormat`.
- `notify/` — общее для мессенджеров: `Notifier` (контракт канала уведомлений: start/stop, событие сервера,
  копия вопроса из игры), `Notifiers` (все включённые боты + фильтр `events`), `ServerEvent` и `EventText`
  (текст события в разметке `Markup` мессенджера), `StatusBoard` (логика сообщения-статуса, мессенджер даёт
  `Target`), `TextSplit` (нарезка длинных ответов).
- `telegram/` — `TelegramApi`, `TelegramBot` (реализует `Notifier`), `TelegramFormat`, `TelegramStatus`, `Events`.
- `discord/` — `DiscordApi` (REST, лимиты 429), `DiscordGateway` (WebSocket: identify, heartbeat, resume,
  переподключение), `DiscordMessage` (разбор MESSAGE_CREATE), `DiscordBot` (реализует `Notifier`, маршрутизация по
  каналам), `DiscordFormat`, `DiscordStatus`.
- `game/GameQuestions` + `GameAi` — `/ai` в игре; `ModpackBridge` — сборка всего вместе.

## Безопасность

- Модели доступны только чтение файлов внутри папки сервера, инструменты сборки и веб-поиск; никакой записи
  и команд. Закрыты `config/modpack-bridge.json` (ключи), `server.properties`, списки ops/whitelist/банов, `*.env`,
  папка `modpack-bridge/` (выгрузка). Проверяется каждый путь и каждый шаблон (`llm/FileAccess`).
- Ключ API и токены Telegram и Discord никогда не пишутся в лог (из текстов ошибок Discord токен вырезается).
- Telegram-бот отвечает только в чатах из `allowedChatIds`, Discord-бот читает только каналы из `discord.channels`;
  есть дневной лимит вопросов на человека и в игре, и в мессенджерах.

## Устаревшее

До декабря 2026 ИИ работал в отдельном Python-сервисе `brain/` (Claude Agent SDK через подписку Claude Code,
aiogram, WebSocket-мост), а `deploy/` содержал скрипты для своего Linux-сервера с ssh. Теперь всё это заменяет
мод; `brain/`, `deploy/`, `start-brain.bat` оставлены только как история и будут удалены — мод их не использует,
а старые поля конфига (`url`, `token`, `brain`) при первом запуске новой версии убираются автоматически.
