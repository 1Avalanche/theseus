# Восстановление базы Theseus на VPS

Этот порядок рассчитан на существующий VPS с PostgreSQL 17 в контейнере `theseus-postgres`. Если потерян весь VPS, сначала разверни инфраструктуру по [инструкции установки](deploy-setup.md), создай роли и верни проверенную конфигурацию сервиса. Используй дамп того же стенда с обеими схемами из одного снимка.

## 1. Выбрать снимок и подготовить окно

1. Определи время снимка и согласуй потерю изменений после него. Запиши исходные SHA релиза, digest обоих образов и версию конфигурации. Выбери совместимую с дампом и проверенную пару образов. Сохрани текущие конфиги и исходный ключ журнала защищённым способом.
2. На Mac сверь зашифрованный архив с его квитанцией из доверенной копии. Закрытый ключ age остаётся на Mac. Для запуска agent нужен исходный `THESEUS_JOURNAL_KEY` того же стенда. Другой ключ не расшифрует старую историю.
3. Проверь изолированное восстановление архива по [инструкции бэкапа](backup.md#локальная-проверка). Проверь запас диска на VPS на текущую БД, восстановленную БД и аварийный дамп.
4. Для prod перед запуском сверяй просроченные напоминания, журнал доставок и незавершённые операции со снимком текущей БД и наблюдениями Telegram. Восстановленный снимок не знает о доставках, уже произошедших после него. Возобновление работы без сверки может привести к повторным отправкам.

## 2. Автоматизированное восстановление

На Mac скопируй архив с NAS в закрытую папку вне репозитория. Рядом должен лежать файл с тем же именем и суффиксом `.sha256`. Укажи стенд `prod` или `test`, адрес VPS и путь к ключу age. Можно передать путь к папке с одной подходящей парой или указать архив явно.

```bash
python3 deploy/backup/stage_prod_restore.py \
  '/абсолютная/папка/с-копией-NAS' \
  --stand prod --vps root@АДРЕС_VPS --identity "$HOME/.config/theseus-backup/identity.agekey"
```

Укажи реальный путь и адрес VPS. Если SSH требует пароль, введи его в штатном запросе в терминале. В ходе одного запуска подготовка и подтверждение используют общее SSH-подключение. Отдельный запуск может запросить пароль снова. Скрипт пароль не получает и не сохраняет. Ключ сервера должен быть известен SSH. Закрытый ключ age остаётся на Mac. [Руководство OpenSSH](https://man.openbsd.org/ssh).

Скрипт сверяет квитанцию, создаёт уникального кандидата под блокировкой `deploy.lock`, передаёт расшифрованный поток по SSH и проверяет схемы, владельцев, права, обязательные таблицы и истории Flyway. Роли приложения не могут подключиться к кандидату до разрешения. Исходная база и сервисы продолжают работать. Запиши имя кандидата из вывода. При ошибке кандидат может остаться на VPS, его нельзя переключать до проверки.

Для проверки только SHA-256 добавь `--check-only` и опусти `--vps` и `--identity`.

После подготовки скрипт печатает имя кандидата и команду переключения. Для немедленного перехода к отчёту и подтверждению добавь к первой команде `--switch-after-stage`. Либо запусти отдельно:

```bash
python3 deploy/backup/stage_prod_restore.py --stand prod --vps root@АДРЕС_VPS \
  --switch ИМЯ_КАНДИДАТА
```

Для test укажи `--stand test` и архив test. Перед остановкой скрипт показывает время снимка, digest образов, свободное место и показатели обеих БД: число напоминаний, просроченных активных напоминаний, доставок после снимка и незавершённых операций. Сверь последствия с данными Telegram. Для переключения введи `SWITCH prod` или `SWITCH test` в соответствии со стендом. Скрипт повторяет проверку состояния после остановки, сохраняет страховой дамп и исходную БД, затем запускает сервисы и проверяет health. Подключение ролей приложения к кандидату разрешается при переключении.

Скрипт печатает команду возврата с тем же именем кандидата. Для её выполнения требуется подтверждение `ROLLBACK prod` или `ROLLBACK test`. Возврат сохраняет заменённую БД отдельно. После проверки test отдельно проверь Siri-test и контрольную доставку.

Если SSH оборвался или команда завершилась ошибкой, сверь имена и состояние БД и сервисов на VPS до повтора. При ошибке до смены БД скрипт пытается запустить ранее работавшие сервисы. После смены БД используй команду возврата либо ручную процедуру ниже. Если текущая БД недоступна для чтения и невозможно сделать страховой дамп, используй ручную процедуру. SQL переключения и возврата проверен на локальном PostgreSQL. Автоматическое переключение и возврат прошли на test на VPS по сообщению владельца. Переключение prod в ходе репетиции не выполнялось.

## Ручная процедура

Ручная альтернатива требует создать чистую базу с именем `theseus_prod_restore_…`, запретить доступ PUBLIC, затем передать поток в `pg_restore --exit-on-error --single-transaction`. Сохрани исходных владельцев объектов и проверь кандидата по шагу 3.

## 3. Проверить кандидата

В административной оболочке VPS подставь точное имя из вывода скрипта.

```bash
db=theseus_prod
candidate='ВСТАВЬ_ИМЯ_КАНДИДАТА'
pg_admin() {
  docker exec -i theseus-postgres psql -X -v ON_ERROR_STOP=1 -U postgres "$@"
}

pg_admin -d "$candidate" -v core_role="${db}_core" -v agent_role="${db}_agent" <<'SQL'
SELECT nspname, pg_get_userbyid(nspowner) AS owner
  FROM pg_namespace WHERE nspname IN ('agent', 'core') ORDER BY nspname;
SELECT has_schema_privilege(:'core_role', 'core', 'USAGE') AS core_access,
       has_schema_privilege(:'agent_role', 'agent', 'USAGE') AS agent_access,
       NOT has_schema_privilege(:'core_role', 'agent', 'USAGE') AS core_isolated,
       NOT has_schema_privilege(:'agent_role', 'core', 'USAGE') AS agent_isolated;
SELECT 'core' AS schema, count(*) AS versions, bool_and(success) AS all_ok FROM core.flyway_schema_history
UNION ALL
SELECT 'agent', count(*), bool_and(success) FROM agent.flyway_schema_history;
SELECT 'users' AS entity, count(*) FROM core.users
UNION ALL SELECT 'reminders', count(*) FROM core.reminders
UNION ALL SELECT 'deliveries', count(*) FROM core.reminder_deliveries
UNION ALL SELECT 'journal', count(*) FROM agent.incoming_events;
SQL
```

Ожидаются оба владельца своего стенда, четыре `true` по доступу, непустые успешные истории Flyway и ожидаемые числа строк. Проверь ожидаемую версию схемы и контрольные записи из архива. Для чтения зашифрованной истории потребуется запуск совместимого agent с исходным ключом. На этапе подготовки prod проводи пробный запуск только на изолированной копии с имитатором Telegram.

## 4. Остановить выбранный стенд и переключить базы

Открой отдельную административную оболочку на VPS под существующей блокировкой. Сохраняй её открытой на время остановки и переключения.

```bash
sudo flock -x /opt/theseus/deploy.lock /bin/bash --noprofile --norc
```

В открывшейся оболочке задай переменные и функцию. Укажи `candidate` из вывода скрипта.

```bash
stand=prod
db=theseus_prod
candidate='ВСТАВЬ_ИМЯ_КАНДИДАТА'
stamp=$(date -u +%Y%m%d%H%M%S)
previous="${db}_before_${stamp}"
parked="${db}_rejected_${stamp}"
pg_admin() {
  docker exec -i theseus-postgres psql -X -v ON_ERROR_STOP=1 -U postgres "$@"
}
```

```bash
umask 077
work=$(mktemp -d "/opt/theseus/backups/$stand/restore.XXXXXX")

compose_stand() {
  docker --config /opt/theseus/docker compose \
    --project-name "theseus-$stand" --project-directory /opt/theseus \
    -f /opt/theseus/docker-compose.yml \
    --env-file "/opt/theseus/$stand/stand.env" \
    --env-file "/opt/theseus/$stand/image.env" "$@"
}

compose_stand stop --timeout 30 agent core
docker exec theseus-postgres pg_dump -Fc -U postgres "$db" > "$work/before.dump"
test -s "$work/before.dump"
docker exec -i theseus-postgres pg_restore --list < "$work/before.dump" > "$work/before.toc"
pg_admin -d postgres -v db="$db" -v candidate="$candidate" <<'SQL'
SELECT datname, count(*) FROM pg_stat_activity
 WHERE datname IN (:'db', :'candidate') GROUP BY datname;
SQL
```

Нужен **успешный** свежий аварийный дамп и пустой список подключений к обеим базам. Если шаг завершился ошибкой, остановись и выясни причину. После сверки доставок разреши ролям prod подключение к кандидату под той же блокировкой.

```bash
printf '%s\n' 'GRANT CONNECT ON DATABASE :"candidate" TO theseus_prod_core, theseus_prod_agent;' |
  pg_admin -d postgres -v candidate="$candidate"
```

```bash
pg_admin -d postgres -v db="$db" -v candidate="$candidate" -v previous="$previous" <<'SQL'
BEGIN;
SET LOCAL lock_timeout = '5s';
ALTER DATABASE :"db" WITH ALLOW_CONNECTIONS false;
ALTER DATABASE :"db" RENAME TO :"previous";
ALTER DATABASE :"candidate" RENAME TO :"db";
COMMIT;
SQL
```

Обе смены имени выполняются в одной транзакции. Обновлённая БД получает исходное имя из действующей конфигурации, предыдущая сохраняется с запрещёнными подключениями. Команды выполняются из базы `postgres`. [Документация PostgreSQL 17](https://www.postgresql.org/docs/17/sql-alterdatabase.html).

## 5. Запустить сервисы и проверить

1. Сверь уже установленные `stand.env` и `image.env` с проверенной парой образов, ролями и ключом журнала. Значения секретов не выводи.
2. Выполни `compose_stand up -d --no-build --pull never core agent`. Дождись `healthy` у обоих. Проверь `docker exec "theseus-$stand-core" curl -fsS http://localhost:8080/health`. У agent проверь свежий пульс polling. При ошибке останови сервисы и используй шаг 6.
3. Проверь `/version`, список и контрольное напоминание из снимка. Ответь реплаем на сообщение до снимка. Создай новое контрольное напоминание и проверь доставку и отсутствие дублей.
4. Запиши время снимка, digest, время начала и завершения каждого шага и результат. Выйди из оболочки для освобождения блокировки. Сохрани аварийный дамп и предыдущую БД до отдельного решения об очистке.

## 6. Вернуть предыдущую БД

Если переключение уже произошло и проверка провалилась, снова останови только этот стенд под `deploy.lock`. Проверь отсутствие подключений к обеим базам. Перед возвратом реши, какие изменения, сделанные после переключения, требуется перенести. Сохранённые в отвергнутой БД записи и уже отправленные Telegram-сообщения останутся отдельно.

```bash
compose_stand stop --timeout 30 agent core
pg_admin -d postgres -v db="$db" -v previous="$previous" -v parked="$parked" <<'SQL'
BEGIN;
SET LOCAL lock_timeout = '5s';
ALTER DATABASE :"db" WITH ALLOW_CONNECTIONS false;
ALTER DATABASE :"db" RENAME TO :"parked";
ALTER DATABASE :"previous" RENAME TO :"db";
ALTER DATABASE :"db" WITH ALLOW_CONNECTIONS true;
COMMIT;
SQL
compose_stand up -d --no-build --pull never core agent
```

Проверь health и состояние контрольной записи.
