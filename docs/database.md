# Схема БД v1

Статус: утверждена владельцем 2026-11-02 (этап 1). Миграции Flyway пишутся по этому документу на этапах 2–4; после применения первой миграции документ описывает фактическую схему, а изменения идут только новыми аддитивными миграциями.

**Реализация:**
- Миграция `core/src/main/resources/db/migration/core/V1__users_reminders_deliveries.sql` применяет `users`, `reminders`, `reminder_deliveries` по схеме ниже. Core выполняет её при старте.
- Миграция core `V2__accounts_and_operations.sql` создаёт `invites`, `llm_usage`, `operation_results`. Agent применяет собственную `V1__system_operations_and_onboarding.sql`: `outgoing_operations`, `incoming_events`, `onboarding_state`.
- Миграция core `V3__erased_operations.sql` создаёт `erased_operations`; agent `V2__erased_journal.sql` создаёт `erased_journal`. Таблицы сохраняют минимальные идентификаторы для защиты от повторов после тестового удаления пользователя.
- Миграция core `V4__combined_deliveries.sql` расширяет допустимые виды доставки значением `SCHEDULED_AND_SNOOZED`; новые поля напоминаний не добавляются. Agent `V3__pending_actions.sql` создаёт индекс карточек подтверждения без открытого содержимого.
- Миграция core `V5__shared_expenses.sql` добавляет [таблицы общих расходов](#общие-расходы).
- Миграция core `V6__expense_monthly_reviews.sql` добавляет сроки и состояние месячных вопросов и время последнего изменения состава счёта.
- Agent `V4__dialog.sql` создаёт `dialog_sessions` и `dialog_messages`. Новый админ создаётся в `ONBOARDING`; существующая строка не меняется. Подтверждения используют `pending_actions` и зашифрованный журнал `outgoing_operations`.
- Agent `V5__reminder_message_links.sql` создаёт ссылки отправленных ответов агента на напоминания для Telegram reply; пользовательский текст в этих ссылках не хранится.
- Agent `V6__reminder_reply_lists.sql` создаёт связи отправленных списков с упорядоченными ссылками на напоминания.
- Agent `V7__erase_reply_lists_on_legacy_delete.sql` добавляет очистку этих связей по успешной операции завершения удаления пользователя и очищает связи для уже записанных успешных операций.
- Разовые напоминания имеют `recurrence_rule = null`; серии хранят RRULE, переносы отдельных срабатываний используют `parent_id`.

Решения и причины — `docs/DECISIONS.md`, раздел 11.

## Общее

- Один PostgreSQL, две схемы: `core` (сервис core) и `agent` (сервис agent). Каждый сервис мигрирует только свою схему своим Flyway (`flyway.schemas`), отдельные таблицы истории `flyway_schema_history` в каждой схеме. Сервис подключается под своей ролью БД с правами только на свою схему.
- agent **не читает** схему `core` — только через MCP/REST. Связь между схемами — логическая (`user_id`), без внешних ключей между схемами.
- Время — `timestamptz` (UTC). Локальное «настенное» время — `timestamp` (без зоны) **всегда в паре** с IANA-таймзоной.
- Статусы — enum в коде + `check` в БД. Значения в БД — `UPPER_SNAKE`.
- На этапе 4 реализована мягкая обработка неизвестного состояния напоминания и частоты RRULE: запись не отправляется и не изменяется, явная операция даёт `unsupported_state`, остальные записи обрабатываются. В подготовленной версии `1.0.4` чтение неизвестных роли, статуса и рода пользователя и рода инвайта сохраняет исходные значения; неподдерживаемый профиль не разрешает доступ, отправку, автоматическое возобновление серии или изменение. Неизвестная роль записи истории agent пропускается при чтении, сама строка остаётся в БД. Эти изменения не меняют применённые миграции и ограничения БД; будущие значения в регрессиях моделируются только в одноразовой БД. Произвольные ошибки или повреждение данных не скрываются.
- Каждая таблица с пользовательскими данными имеет `user_id` и индекс, начинающийся с него.
- Идентификаторы core — `bigint generated always as identity`, кроме явно описанных ключей событий и UUID операций и карточек подтверждения. Таблицы `dialog_sessions` и `dialog_messages` используют `bigserial`.
- `created_at`/`updated_at` выставляет код через `Clock` (не `default now()`), чтобы время было тестируемым.

## Диаграммы

Mermaid `erDiagram`, рендерится GitHub/GitLab и IntelliJ (плагин Mermaid). Показаны ключи и связи; полный список колонок — в таблицах ниже. Меняется вместе с таблицами.

### `core`

```mermaid
erDiagram
    users |o--o| invites : "активировал"
    users ||--o{ reminders : "владеет"
    users ||--o{ reminder_deliveries : ""
    users ||--o{ llm_usage : ""
    users |o--o{ operation_results : "пользовательская операция"
    reminders ||--o{ reminder_deliveries : "срабатывания"
    reminders |o--o{ reminders : "parent_id: перенос срабатывания серии"

    users {
        bigint id PK
        bigint telegram_chat_id UK
        text role "USER | ADMIN"
        text status "ONBOARDING | ACTIVE | REVOKED"
        text name
        text gender "MALE | FEMALE | UNSPECIFIED"
        text timezone "IANA"
        numeric monthly_cost_limit_usd
    }
    invites {
        bigint id PK
        text code_hash UK
        text gender
        text label
        timestamptz expires_at
        timestamptz used_at
        bigint used_by_user_id FK
        timestamptz revoked_at
    }
    reminders {
        bigint id PK
        bigint user_id FK
        text text
        text timezone "IANA"
        timestamp start_local
        text recurrence_rule "RRULE; null = разовое"
        timestamptz_array excluded_occurrences
        bigint parent_id FK
        text status "ACTIVE | PAUSED | DONE | DELETED"
        timestamptz paused_until
        timestamptz snoozed_until
        timestamptz next_fire_at
    }
    reminder_deliveries {
        bigint id PK
        bigint reminder_id FK
        bigint user_id FK
        timestamptz occurrence_at
        text kind "SCHEDULED | SNOOZED | SCHEDULED_AND_SNOOZED"
        text status "SENT | FAILED"
        boolean late
        bigint telegram_message_id
    }
    llm_usage {
        bigint id PK
        bigint user_id FK
        text role "MAIN | SUMMARY | ROUTER"
        text model
        int tokens_in
        int tokens_out
        numeric cost_usd
    }
    operation_results {
        uuid id PK "operation_id"
        bigint user_id FK "null для служебных операций"
        text subject "пользователь или сервис agent"
        text channel "MCP | REST"
        text operation "инструмент или метод + маршрут"
        text request_hash
        jsonb result "доменный результат; без кода инвайта"
        timestamptz created_at
    }
    erased_operations {
        uuid id PK "ключ удалённой операции"
    }
```

### `agent`

`user_id` — логическая ссылка на `core.users.id`, без внешнего ключа между схемами (пунктир). Карточки используют `pending_actions` и `outgoing_operations`.

```mermaid
erDiagram
    core_users ||..o{ dialog_sessions : "user_id"
    core_users ||..o{ pending_actions : "user_id"
    core_users ||..o| onboarding_state : "user_id"
    core_users ||..o{ outgoing_operations : "user_id"
    core_users ||..o{ incoming_events : "user_id"
    core_users ||..o{ reminder_message_links : "user_id"
    dialog_sessions ||--o{ dialog_messages : "session_id"
    outgoing_operations ||--o| pending_actions : "id"

    core_users {
        bigint id "core.users.id"
    }
    dialog_sessions {
        bigint id PK
        bigint user_id
        bigint chat_id
        timestamptz last_activity_at
        timestamptz closed_at
        text summary
        jsonb state "нумерация списка"
    }
    dialog_messages {
        bigint id PK
        bigint session_id FK
        bigint user_id
        text event_id
        text role "USER | ASSISTANT"
        text content
    }
    reminder_message_links {
        bigint user_id PK
        bigint telegram_message_id PK
        bigint reminder_id
        text reminder_kind "one_time | recurring"
        text timezone
        timestamptz created_at
    }
    pending_actions {
        uuid id PK,FK
        bigint user_id
        text kind "CONFIRM_DELETE | CONFIRM_DUPLICATE | CONFIRM_SERIES_RESET"
        uuid operation_id UK
        timestamptz created_at
        timestamptz expires_at
        timestamptz resolved_at
        text resolution
    }
    onboarding_state {
        bigint user_id PK
        text step
        jsonb data
    }
    outgoing_operations {
        uuid id PK
        text event_key UK
        bigint user_id
        text request_encrypted
        text response_encrypted
    }
    incoming_events {
        text id PK
        bigint user_id
        bigint chat_id
        text payload_encrypted
        text reply_encrypted
    }
    erased_journal {
        text kind PK "EVENT | OPERATION"
        text key_hash PK "SHA-256"
    }
```

### Статусы `reminders`

```mermaid
stateDiagram-v2
    [*] --> ACTIVE : create_reminder
    ACTIVE --> DONE : разовое отправлено / серия исчерпана
    ACTIVE --> PAUSED : pause_reminder (только серия)
    PAUSED --> ACTIVE : resume_reminder / наступил paused_until
    DONE --> ACTIVE : snooze_reminder
    ACTIVE --> DELETED : delete_reminder
    PAUSED --> DELETED : delete_reminder
    DONE --> DELETED : delete_reminder
```

### Статусы `users`

```mermaid
stateDiagram-v2
    [*] --> ONBOARDING : активация инвайта / админ из конфига
    ONBOARDING --> ACTIVE : заполнены name и timezone
    ONBOARDING --> REVOKED : /revoke
    ACTIVE --> REVOKED : /revoke
    REVOKED --> ACTIVE : /restore (онбординг был завершён)
    REVOKED --> ONBOARDING : /restore (онбординг не завершён)
```

## Схема `core`

### Общие расходы

`expense_monthly_reviews` содержит `user_id`, `account_id`, срок `due_at`, время доставки `delivered_at`, время ответа `answered_at`, Telegram `message_id` и срок повторной попытки `retry_after`. Ключ — пара владельца и счёта, внешний ключ удаляет вопрос вместе со счётом. Частичный индекс охватывает вопросы без доставки и ответа.

Миграция core `V5__shared_expenses.sql` добавляет шесть таблиц. Каждая содержит `user_id`, а дочерние записи также содержат `account_id`.

```mermaid
erDiagram
    users ||--o{ expense_accounts : "владеет"
    expense_accounts ||--o{ expense_participants : "состав"
    expense_accounts ||--o{ expense_categories : "категории"
    expense_accounts ||--o{ expense_purchases : "покупки"
    expense_accounts ||--o{ expense_repayments : "возвраты"
    expense_purchases ||--|{ expense_shares : "доли"
    expense_participants ||--o{ expense_shares : "участник"
    expense_participants ||--o{ expense_purchases : "плательщик"
    expense_participants ||--o{ expense_repayments : "отправитель или получатель"
    expense_categories |o--o{ expense_purchases : "категория"
```

| Таблица | Поля и ограничения |
|---|---|
| `expense_accounts` | `id`, `user_id`, название, снимок часового пояса, время создания и архивации, версия, необязательный `owner_participant_id` и `members_changed_at`. Последнее поле заполняется при добавлении, выбытии или возвращении участника. Время архивации не раньше создания, версия неотрицательна. |
| `expense_participants` | `id`, название, позиция от 0 до 29, признак активности и необязательная дата `new_expenses_since`. Позиция уникальна внутри счёта. Дата фиксирует день добавления в зоне счёта при явном выборе учёта только новых расходов. |
| `expense_categories` | `id`, название и нормализованное название, уникальное внутри счёта. |
| `expense_purchases` | `id`, дата, описание, плательщик, необязательная категория, способ задания суммы `TOTAL` или `PER_PARTICIPANT`, неотрицательная сумма в копейках и признак аннулирования. |
| `expense_shares` | Составной первичный ключ из владельца, счёта, покупки и участника. Доля в копейках неотрицательна, включая нулевую. |
| `expense_repayments` | `id`, дата, отправитель, получатель, положительная сумма в копейках и признак аннулирования. Отправитель и получатель различны. |

Миграция core `V7__allow_zero_expense_purchases.sql` изменяет ограничение суммы покупки, разрешая ноль. Ограничение суммы возврата сохраняется. Миграция `V8__expense_participant_new_expenses_since.sql` добавляет необязательное поле даты. Для ранее сохранённых участников значение отсутствует.

Составные внешние ключи проверяют принадлежность участников, категорий, покупок и долей одному счёту и владельцу. Ссылки на участников и категории проверяются в конце транзакции, чтобы каскадное удаление одной ветки счёта не зависело от порядка удаления соседних веток. При удалении пользователя счёт и связанные записи удаляются каскадно существующей процедурой полного удаления тестового пользователя.

Подтверждённое удаление отдельного счёта каскадно удаляет его связанные строки. Квитанции расходов со снимком этого счёта удаляются в той же транзакции, их UUID переносятся в `erased_operations` и больше не исполняются. Квитанция самого удаления сохраняется для безопасного повтора. Содержимое истории агента и резервные копии при этом не меняются.

Групповое удаление повторно читает все счета заданной области под блокировкой владельца и сверяет метку снимка состава, версий и статусов. Проверенные счета и связанные квитанции удаляются в одной транзакции. При очистке архива активные счета и их квитанции сохраняются.

Индексы поддерживают активные счета, архив и выборки по счёту, дате, плательщику, категории и участнику. Архив читается по убыванию времени архивации и ID, продолжение задаётся парой этих значений.

`ExpenseRepository` выполняет операции в транзакции под блокировкой строки активного владельца. Создание и повторное открытие проверяют лимит трёх активных счетов, добавление участника — лимит 30 за историю счёта. Изменение проверяет версию и статус счёта, пакет покупок сохраняется целиком. При изменении данных версия увеличивается. Сохраняются исходный способ ввода суммы и рассчитанные доли.

### `users` — пользователи

| Колонка | Тип | Null | Описание |
|---|---|---|---|
| `id` | bigint PK | | внутренний id пользователя; именно он ходит между сервисами как `userId` |
| `telegram_chat_id` | bigint unique | | chatId личного чата с ботом |
| `role` | text | | `USER` \| `ADMIN` |
| `status` | text | | `ONBOARDING` \| `ACTIVE` \| `REVOKED` |
| `name` | text | да | как обращаться; заполняется в онбординге |
| `gender` | text | | грамматический род: `MALE` \| `FEMALE` \| `UNSPECIFIED` |
| `timezone` | text | да | IANA (`Europe/Moscow`); заполняется в онбординге, валидируется кодом |
| `monthly_cost_limit_usd` | numeric(12,6) | да | поле лимита; `null` — без лимита. В текущей реализации квоты выключены |
| `created_at` | timestamptz | | |
| `updated_at` | timestamptz | | |
| `onboarded_at` | timestamptz | да | момент перехода `ONBOARDING → ACTIVE` |
| `revoked_at` | timestamptz | да | |

- Переходы статуса: `ONBOARDING → ACTIVE` (код, когда заполнены `name` и `timezone`) · `ACTIVE/ONBOARDING → REVOKED` (админ, `/revoke`) · `REVOKED → ACTIVE` (админ, `/restore`; если онбординг не был завершён — `REVOKED → ONBOARDING`). При восстановлении `revoked_at` сбрасывается.
- Пока пользователь в `REVOKED`, планировщик не отправляет уведомления; наступившее разовое напоминание закрывается без доставки, после восстановления оно не досылается. Срабатывания серии за время отзыва не досылаются.
- Админ создаётся core при старте из конфига (`THESEUS_ADMIN_CHAT_ID`), идемпотентно, со статусом `ONBOARDING` и ролью `ADMIN`; дальше — обычный онбординг. Существующая строка не меняется.
- check: `status = 'ACTIVE'` ⇒ `name` и `timezone` не null.

### `invites` — инвайты

| Колонка | Тип | Null | Описание |
|---|---|---|---|
| `id` | bigint PK | | |
| `code_hash` | text unique | | SHA-256 от кода (hex); открытого кода в таблице нет. Agent хранит содержимое системного события и ответа в зашифрованном виде |
| `gender` | text | | род будущего пользователя: `MALE` \| `FEMALE` \| `UNSPECIFIED` |
| `label` | text | да | пометка админа («для мамы») — видна в `/users` и в уведомлении об активации |
| `created_at` | timestamptz | | |
| `expires_at` | timestamptz | | `created_at` + TTL (конфиг, по умолчанию 72 ч) |
| `used_at` | timestamptz | да | |
| `used_by_user_id` | bigint FK → users | да | |
| `revoked_at` | timestamptz | да | |

- Состояние инвайта **вычисляется**, не хранится: `USED` (есть `used_at`) → `REVOKED` (есть `revoked_at`) → `EXPIRED` (`expires_at ≤ now`) → иначе `ACTIVE`. Так нет рассинхрона статуса и времени.
- Код: 16 символов из алфавита без похожих символов (base32 Crockford), `SecureRandom`; уходит в deep link `t.me/<bot>?start=<код>` (лимит payload 64 символа — с запасом).
- Активация — одна транзакция: `select … for update` по `code_hash`, проверка состояния, создание пользователя, `used_at`/`used_by_user_id`.
- check: `used_at` и `used_by_user_id` заданы оба или ни один.

### `reminders` — напоминания

Одна строка — одно разовое напоминание **или** одна серия. Расписание задаётся одинаково: локальное время старта + таймзона (+ RRULE для серии). Колонка `next_fire_at` — производная: ближайшее срабатывание в UTC, её пересчитывает код после любого изменения и после каждой отправки; по ней работает планировщик.

| Колонка | Тип | Null | Описание |
|---|---|---|---|
| `id` | bigint PK | | |
| `user_id` | bigint FK → users | | |
| `text` | text | | что напомнить (до 1000 символов, check) |
| `timezone` | text | | IANA-таймзона, в которой задано расписание (снимок таймзоны пользователя на момент создания) |
| `start_local` | timestamp | | разовое — момент срабатывания; серия — первое срабатывание (`DTSTART` из RFC 5545), локальное время |
| `recurrence_rule` | text | да | `null` — разовое; иначе правило повторения в формате `RRULE` из RFC 5545, без `DTSTART` (`FREQ=WEEKLY;BYDAY=MO,WE`), собирает код |
| `excluded_occurrences` | timestamptz[] | | исключённые срабатывания серии (`EXDATE` из RFC 5545): пропуск, перенос одного срабатывания; по умолчанию `{}` |
| `parent_id` | bigint FK → reminders | да | для разового напоминания, созданного переносом одного срабатывания серии |
| `status` | text | | `ACTIVE` \| `PAUSED` \| `DONE` \| `DELETED` |
| `paused_until` | timestamptz | да | только для `PAUSED`; `null` — пауза бессрочная |
| `snoozed_until` | timestamptz | да | отложенное срабатывание (snooze); после отправки сбрасывается |
| `next_fire_at` | timestamptz | да | ближайшее срабатывание: `min(следующее по расписанию, snoozed_until)`; `null` — срабатываний больше нет |
| `last_fired_at` | timestamptz | да | |
| `created_at` | timestamptz | | |
| `updated_at` | timestamptz | | |
| `deleted_at` | timestamptz | да | |

- Статусы: `ACTIVE` — ждёт срабатывания · `PAUSED` — серия на паузе (только серии) · `DONE` — разовое отправлено / серия исчерпана (`UNTIL`/`COUNT`) · `DELETED` — удалено пользователем (мягкое удаление; физически не удаляем в v1).
  Это уточнение «`PENDING → SENT`» из `DECISIONS.md` §2: для разового `ACTIVE → DONE`, а факт отправки каждого срабатывания пишется в `reminder_deliveries`.
- check: `recurrence_rule is null` ⇒ `status <> 'PAUSED'` и `excluded_occurrences = '{}'`; `paused_until is not null` ⇒ `status = 'PAUSED'`; `status in ('DONE','DELETED')` ⇒ `next_fire_at is null`.
- Индексы: `(user_id, status)`; частичный `(next_fire_at) where status = 'ACTIVE'` — для планировщика; частичный `(paused_until) where status = 'PAUSED'` — для автоснятия паузы.
- Несуществующее локальное время (переход на летнее) сдвигается вперёд на величину перехода, неоднозначное (переход на зимнее) — берётся более раннее смещение. Считает код, кейсы — в тестах этапа 4.
- Смена таймзоны пользователя существующие напоминания **не** пересчитывает; новые получают текущую зону профиля. Зона самого напоминания возвращается в `ReminderView` и явно показывается, если отличается от профиля. Массовое изменение зон требует отдельного явного действия.
- Изменение расписания серии атомарно очищает исключения и отменяет активных и приостановленных потомков переносов после подтверждения последствий, включая потомков переноса, превращённого в серию. Изменение только текста или передача прежнего расписания их сохраняет. Пауза очищает `snoozed_until`, возобновление его не восстанавливает. Snooze при `PAUSED` запрещён.
- При совпадении обычного и отложенного срабатывания серии по одному моменту отправляется одно уведомление и погашаются оба основания. После простоя разовое досылается с пометкой опоздания; серия — только последнее пропущенное обычное срабатывание и просроченный snooze, затем будущие. За время паузы / отзыва доступа досыла нет (`docs/api/mcp.md`).

### `reminder_deliveries` — журнал отправок

| Колонка | Тип | Null | Описание |
|---|---|---|---|
| `id` | bigint PK | | |
| `reminder_id` | bigint FK → reminders | | |
| `user_id` | bigint FK → users | | денормализовано для фильтрации по пользователю |
| `occurrence_at` | timestamptz | | плановое время срабатывания (для snooze — время отложенного срабатывания) |
| `kind` | text | | `SCHEDULED` \| `SNOOZED` \| `SCHEDULED_AND_SNOOZED` (совпавшие основания одной доставки) |
| `status` | text | | `SENT` \| `FAILED` |
| `late` | boolean | | отправлено с опозданием (досыл после простоя) |
| `sent_at` | timestamptz | да | |
| `telegram_message_id` | bigint | да | id сообщения-уведомления; для reply и кнопок |
| `error` | text | да | причина `FAILED` (без текста напоминания) |
| `created_at` | timestamptz | | |

- unique `(reminder_id, occurrence_at, kind)` — защита журнала от повторной записи одного основания. Доставка Telegram остаётся «как минимум один раз»: сбой после отправки до коммита может дать повтор (§13 `DECISIONS.md`).
- Индексы: `(user_id, created_at)`; unique `(user_id, telegram_message_id)` — поиск напоминания по reply.
- Совпавшие обычное и отложенное срабатывания записываются одной строкой с `kind = 'SCHEDULED_AND_SNOOZED'` и одним `telegram_message_id`; оба основания погашаются одной транзакцией. Миграция `V4` расширяет check допустимых видов доставки.

### `llm_usage` — учёт вызовов LLM

| Колонка | Тип | Null | Описание |
|---|---|---|---|
| `id` | bigint PK | | |
| `user_id` | bigint FK → users | | |
| `role` | text | | роль модели: `MAIN` \| `SUMMARY` \| `ROUTER` |
| `model` | text | | фактическая модель из ответа OpenRouter (после fallback) |
| `generation_id` | text | да | id генерации OpenRouter — для сверки |
| `tokens_in` | integer | | |
| `tokens_out` | integer | | |
| `tokens_cached` | integer | | по умолчанию 0 |
| `cost_usd` | numeric(12,8) | | стоимость из ответа OpenRouter |
| `latency_ms` | integer | да | |
| `created_at` | timestamptz | | |

- Индекс `(user_id, created_at)`. Тексты запросов/ответов **не** хранятся.

### `operation_results` — результаты изменяющих операций

Таблица создана миграцией `V2`. Используется изменяющими REST-запросами с `Idempotency-Key` и MCP-запросами с `_meta["theseus/operation_id"]`. Правила повторов — `docs/api/mcp.md` и `docs/api/rest.md`.

| Колонка | Тип | Null | Описание |
|---|---|---|---|
| `id` | uuid PK | | UUID операции, назначенный кодом агента; уникален для MCP и REST вместе в БД стенда |
| `user_id` | bigint FK → users | да | пользовательская операция; `null` у служебных операций, в том числе до регистрации |
| `subject` | text | | стабильный субъект операции: пользователь либо аутентифицированный сервис agent |
| `channel` | text | | `MCP` \| `REST` |
| `operation` | text | | имя инструмента либо HTTP-метод и маршрут с конкретными идентификаторами |
| `request_hash` | text | | SHA-256 канонического запроса; субъект, канал и операция проверяются отдельно; отсутствие поля отличается от `null` |
| `result` | jsonb | | исходный доменный результат; у REST также HTTP-статус; для создания инвайта только квитанция без открытого кода |
| `created_at` | timestamptz | | |

- Запись результата и доменное изменение коммитятся одной транзакцией. Уникальность ключа и транзакционная синхронизация исключают одновременное исполнение одного ключа; при конфликте не возвращается результат другого субъекта.
- Перед выдачей сохранённого результата заново проверяются аутентификация, применимые права и принадлежность данных. Повтор возвращает исходный результат без пересчёта времени; актуальное состояние читается отдельно.
- Индекс `(user_id, created_at)`. Записи автоматически по времени не удаляются. При тестовом полном удалении пользователя связанные квитанции очищаются; их UUID сохраняются в `erased_operations`, чтобы старый ключ не запустил действие заново.
- Исходный payload с `invite_code` не хранится: `request_hash` содержит только хэш, `result` — квитанцию без открытого кода. Повтор запроса создания инвайта возвращает `code: null` и `code_unavailable: true`, без создания нового инвайта (`docs/api/rest.md`).
- Agent сохраняет исходящие операции, карточки подтверждений и системные события в своей схеме; содержимое запроса, события и ответа зашифровано.

### `erased_operations` — ключи удалённых операций

Миграция core `V3`: `id uuid` — первичный ключ без связи с пользователем, запроса или результата. При тестовом удалении сюда переносятся UUID затронутых квитанций, после чего квитанции удаляются. Повтор такого UUID возвращает `410 user_erased`.

## Схема `agent`

### `erased_journal` — отметки удалённых записей журнала

Миграция agent `V2`: составной первичный ключ `kind text` (`EVENT` или `OPERATION`) и `key_hash text` (SHA-256 ключа события или операции). Таблица не хранит `user_id`, `chat_id`, имя, запрос или ответ. Отметки не дают техническому повтору восстановить удалённое событие или операцию.

`/hard_delete ID` на test сначала блокирует пользователя в core, затем очищает в agent его входящие события, исходящие операции, состояние онбординга и связанные административные кэши; после этого core удаляет профиль, напоминания и доставки, usage, использованные инвайты и соответствующие квитанции. Чат синхронизирован общей блокировкой обработки и удаления. При восстановлении после потерянного ответа agent проверяет текущий `user_id` чата, чтобы не очистить данные новой регистрации. Команда не меняет старые бэкапы или сообщения Telegram.

### `outgoing_operations` — исходящие операции и подтверждения

| Колонка | Тип | Null | Описание |
|---|---|---|---|
| `id` | uuid PK | | ключ операции core или идентификатор карточки подтверждения |
| `event_key` | text unique | | стабильный идентификатор шага исходного события |
| `user_id` | bigint | да | логическая ссылка на пользователя core |
| `method`, `path` | text | | HTTP-метод и маршрут либо `MCP` / `CONFIRM` и имя инструмента |
| `request_encrypted` | text | | зашифрованное тело запроса |
| `response_status` | integer | да | HTTP-статус ответа |
| `response_encrypted` | text | да | зашифрованное тело ответа |
| `created_at`, `completed_at` | timestamptz | `completed_at` | время создания и завершения |

Индексы: `(user_id, created_at)` и частичный `(created_at)` для незавершённых записей. Завершённая операция хранит ответ, повтор события использует исходный UUID. Карточка `CONFIRM` хранит зашифрованные аргументы, снимок и время подтверждения; отдельная операция `MCP` сохраняет UUID до вызова core.

### `incoming_events` — системные события Telegram

| Колонка | Тип | Null | Описание |
|---|---|---|---|
| `id` | text PK | | идентификатор события |
| `user_id` | bigint | да | логическая ссылка на пользователя core |
| `chat_id` | bigint | | чат получателя |
| `payload_encrypted` | text | | зашифрованный снимок системного входа, профиля и предложения зоны; для обычного диалога — маркер без входного текста |
| `reply_encrypted` | text | да | зашифрованный ответ с кнопками и уведомлением админу |
| `created_at`, `delivered_at` | timestamptz | `delivered_at` | время создания и доставки |

Индексы: `(user_id, created_at)` и частичный `(created_at)` для недоставленных событий. Запись предшествует исполнению, после рестарта недоставленные события восстанавливаются. Незавершённый диалог не запускает новый вызов LLM; отдельно восстанавливаются сохранённые MCP-операции с исходными ключами. Завершённый ответ переиспользуется. Отправка в Telegram может повториться при сбое после отправки и до фиксации доставки.

Содержимое обоих журналов защищено AES-256-GCM ключом `THESEUS_JOURNAL_KEY` из env; nonce случаен, дополнительная аутентификация привязывает данные к записи и их назначению. Открытые коды инвайтов в таблицах не хранятся. Ключ нужен для чтения записей и восстановления операций; правила сохранения ключа — `docs/operations.md`.

### `dialog_sessions` — сессии диалога

Agent создаёт таблицу миграцией `V4__dialog.sql`. После более чем 4 часов бездействия начинается новая сессия. Старая закрывается с `closed_at = last_activity_at + 4 часа`; её саммари и состояние в новую сессию не переносятся. В первом запросе новой сессии доступны до 9 последних текстовых сообщений прежних сессий пользователя и чата, ещё не удалённых по сроку хранения. При следующей активности окно расширяется до 19 предыдущих сообщений.

| Колонка | Тип | Null | Описание |
|---|---|---|---|
| `id` | bigint PK | | |
| `user_id` | bigint | | id пользователя core |
| `chat_id` | bigint | | |
| `started_at` | timestamptz | | |
| `last_activity_at` | timestamptz | | |
| `closed_at` | timestamptz | да | |
| `summary` | text | да | зашифрованное скользящее саммари сообщений старше окна истории |
| `summary_until_message_id` | bigint | да | последнее сообщение, вошедшее в саммари |
| `state` | jsonb | | `references`: нумерация последнего списка (`номер → reminderId` и, для срабатывания, локальная дата); по умолчанию `{}` |

- Индекс `(user_id, last_activity_at)`; частичный unique `(user_id) where closed_at is null` — одна открытая сессия на пользователя.
- Саммари используется в открытой сессии; фоновая задача удаляет закрытую сессию через 30 дней от `closed_at`. Это отдельный срок от срока хранения сырых сообщений.

### `dialog_messages` — сообщения

Agent создаёт таблицу миграцией `V4__dialog.sql`.

| Колонка | Тип | Null | Описание |
|---|---|---|---|
| `id` | bigint PK | | |
| `session_id` | bigint FK → dialog_sessions | | |
| `user_id` | bigint | | |
| `event_id` | text | | идентификатор входящего события для идемпотентной записи |
| `role` | text | | `USER` \| `ASSISTANT` |
| `content` | text | | зашифрованный текст пользователя, ресурсная отметка нажатия кнопки либо итоговый ответ агента |
| `created_at` | timestamptz | | |

- Индексы `(session_id, id)`, `(user_id, created_at)`; unique `(user_id, event_id, role)`.
- Фоновая задача удаляет сообщения через 30 дней после создания. При удалении сессии её оставшиеся сообщения удаляются каскадно. Содержимое сообщений и саммари шифруется AES-256-GCM ключом `THESEUS_JOURNAL_KEY` с привязкой к записи; идентификаторы, даты и нумерация списка в `state` хранятся без шифрования.

### `reminder_message_links` — связь ответа агента с напоминанием

Agent создаёт таблицу миграцией `V5__reminder_message_links.sql`. Она связывает фактически отправленное сообщение агента с единственной подтверждённой целью из журнала MCP; текст сообщения не разбирается и в таблицу не записывается.

| Колонка | Тип | Null | Описание |
|---|---|---|---|
| `user_id` | bigint PK | | логическая ссылка на пользователя core |
| `telegram_message_id` | bigint PK | | положительный id отправленного сообщения Telegram |
| `reminder_id` | bigint | | положительный id напоминания core |
| `reminder_kind` | text | | `one_time` или `recurring` |
| `timezone` | text | | IANA-таймзона напоминания |
| `created_at` | timestamptz | | время сохранения связи |

Первичный ключ `(user_id, telegram_message_id)` ограничивает поиск пользователем; индекс `created_at` используется очисткой. Связь хранится до 30 дней от создания и удаляется фоновой очисткой либо при `/hard_delete`. Она не связана с сессией диалога и доступна после закрытия сессии через 4 часа. Старые сообщения, для которых id не был сохранён, автоматически не получают связи; пользователь может проверить reply на новом ответе после обновления.

### `reminder_reply_lists` — ссылки пунктов отправленного сообщения

Миграция agent `V6__reminder_reply_lists.sql` создаёт таблицу для разрешения номеров в reply на конкретное сообщение.

V7 добавляет триггер на журнал исходящих операций. При успешном `POST /users/{id}/hard-delete/complete` он удаляет списки пользователя, в том числе при работе старого агента. При применении миграция также очищает списки по существующим успешным квитанциям. Подготовка удаления и ошибки очистку не запускают.

Для ответа из нескольких сообщений агент сохраняет части и ключи исходных операций в завершённой записи `REPLY_PARTS` журнала `outgoing_operations`. Данные записи шифруются как остальные результаты журнала и удаляются при очистке данных пользователя.

Привязки расходов содержат тип экрана и данные показанной страницы. Новая версия ключа и записи привязки позволяет читать прежние связи. Доставленный контекст восстанавливается по событию с проверкой владельца и чата. Ожидание выбора домена после «удали все» хранится в версионированном ключе частей ответа зашифрованного журнала. Оно содержит тип ожидаемого ответа, исходное действие и время создания. После отправки отдельная запись связывает событие с фактическим Telegram message_id. При продолжении проверяются владелец, чат, последнее событие сессии и срок в один час.

| Поле | Тип | Назначение |
|---|---|---|
| `user_id` | bigint | владелец сообщения |
| `telegram_message_id` | bigint | идентификатор отправленного сообщения |
| `items` | jsonb | упорядоченные идентификаторы напоминаний, исходное срабатывание и признак необходимости выбора |
| `created_at` | timestamptz | время сохранения связи |

Первичный ключ — `(user_id, telegram_message_id)`, индекс `created_at` поддерживает фоновую очистку. Связи сохраняются до 30 дней и удаляются при очистке данных пользователя. Текст сообщения в таблицу не записывается.

Сохранение в БД следует за отправкой Telegram и не является общей с ней транзакцией. При сбое между отправкой и записью исходное сообщение может остаться без связи; повторная доставка может создать новое сообщение и связь для него.

### `pending_actions` — индекс карточек подтверждения

Миграция agent `V3` создаёт индекс карточек удаления, создания поверх дубля и сброса исключений. Открытое содержимое карточки не дублируется: запрос, цель, снимок и ответ хранятся зашифрованными в записи `CONFIRM` таблицы `outgoing_operations`.

| Колонка | Тип | Null | Описание |
|---|---|---|---|
| `id` | uuid PK, FK → outgoing_operations | | идентификатор карточки; удаление записи журнала каскадно удаляет индекс |
| `user_id` | bigint | | логическая ссылка на пользователя core |
| `kind` | text | | `CONFIRM_DELETE` \| `CONFIRM_DUPLICATE` \| `CONFIRM_SERIES_RESET` |
| `operation_id` | uuid unique | | UUID будущего MCP-вызова, назначается при создании карточки |
| `created_at`, `expires_at` | timestamptz | | время создания и истечения через час |
| `resolved_at` | timestamptz | да | время разрешения |
| `resolution` | text | да | `CONFIRMED` \| `CANCELLED` \| `EXPIRED` |

Индекс `(user_id, created_at)`. Callback содержит `rem:yes:<UUID>` или `rem:no:<UUID>`. Core атомарно сверяет `fingerprint` и время создания с данными при изменении; прошедшее срабатывание и изменившиеся данные требуют новой карточки. Если действие уже зафиксировано в core, повтор с тем же ключом возвращает прежний результат и не исполняет его второй раз. Отмена после начатого исполнения сначала выясняет его исход.

### `onboarding_state` — состояние выбора часового пояса

FSM онбординга детерминированный; шаг выводится из профиля в core (`name`/`timezone` пусты), здесь — только промежуточное состояние, которого в профиле нет.

| Колонка | Тип | Null | Описание |
|---|---|---|---|
| `user_id` | bigint PK | | |
| `step` | text | | `AWAIT_NAME` \| `AWAIT_TIMEZONE` \| `AWAIT_TIMEZONE_CONFIRM` |
| `data` | jsonb | | предложенная таймзона и идентификатор подтверждения |
| `updated_at` | timestamptz | | |

- В реализации запись используется при выборе таймзоны во время онбординга и при смене зоны активным пользователем. Этап имени и отсутствие таймзоны определяются профилем core. Строка удаляется после подтверждения зоны или отмены её смены.
