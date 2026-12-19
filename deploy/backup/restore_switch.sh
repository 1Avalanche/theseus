#!/usr/bin/env bash
# Выполняется на VPS из stage_prod_restore.py.
set -euo pipefail
umask 077
action="$1"
stand="$2"
candidate="$3"
snapshot="${4:-}"
root=/opt/theseus
[[ "$stand" == prod || "$stand" == test ]]
[[ "$candidate" =~ ^theseus_${stand}_restore_[0-9]{14}_[0-9a-f]{8}$ ]]
[[ "$(id -u)" == 0 ]]
exec 9<"$root/deploy.lock"
flock -nx 9 || { echo 'Другая операция Theseus держит deploy.lock.' >&2; exit 1; }

db="theseus_$stand"
run_id="${candidate#*_restore_}"
previous="${db}_before_${run_id}"
parked="${db}_returned_${run_id}"
records="$root/backups/$stand/recovery-$run_id"
docker_vps=(/usr/bin/docker --host unix:///var/run/docker.sock)

fail() { printf '%s\n' "$*" >&2; exit 1; }
pg_admin() {
    "${docker_vps[@]}" exec -i theseus-postgres psql -XAtq --no-password \
        -v ON_ERROR_STOP=1 -U postgres "$@"
}
database_id() {
    printf '%s\n' "SELECT oid FROM pg_database WHERE datname=:'database' AND datallowconn = :'open'::boolean;" |
        pg_admin -d postgres -v database="$1" -v open="$2"
}

if [[ "$action" == seal ]]; then
    [[ "$snapshot" =~ ^[0-9]{8}T[0-9]{6}Z$ ]]
    oid="$(database_id "$candidate" true)"
    [[ "$oid" =~ ^[0-9]+$ ]]
    mkdir -m 700 -- "$records"
    printf '%s %s\n' "$oid" "$snapshot" > "$records/ready"
    exit 0
fi

[[ "$action" == switch || "$action" == rollback ]]
[[ -f "$records/ready" ]] || fail 'Подготовка этого кандидата не подтверждена.'
read -r candidate_oid snapshot < "$records/ready"
[[ "$candidate_oid" =~ ^[0-9]+$ && "$snapshot" =~ ^[0-9]{8}T[0-9]{6}Z$ ]] || fail 'Повреждена запись готовности кандидата.'
snapshot_utc="${snapshot:0:4}-${snapshot:4:2}-${snapshot:6:2} ${snapshot:9:2}:${snapshot:11:2}:${snapshot:13:2}+00"

compose_stand() {
    "${docker_vps[@]}" --config "$root/docker" compose \
        --project-name "theseus-$stand" --project-directory "$root" -f "$root/docker-compose.yml" \
        --env-file "$root/$stand/stand.env" --env-file "$root/$stand/image.env" "$@" </dev/null
}
release_fingerprint() {
    sha256sum "$root/docker-compose.yml" "$root/$stand/image.env" "$root/$stand/stand.env" |
        sha256sum | cut -d ' ' -f1
}
confirm() {
    printf 'Для продолжения введи %s (120 секунд):\n' "$1"
    local answer
    read -r -t 120 answer && [[ "$answer" == "$1" ]] || fail 'Операция отменена до остановки сервисов.'
}
report() {
    pg_admin -d "$1" -v snapshot="$snapshot_utc" <<'SQL'
SELECT 'напоминаний всего: ' || count(*) FROM core.reminders;
SELECT 'активных с прошедшим сроком: ' || count(*) FROM core.reminders
 WHERE status = 'ACTIVE' AND next_fire_at <= now();
SELECT 'доставок после отметки архива: ' || count(*) FROM core.reminder_deliveries
 WHERE status = 'SENT' AND sent_at >= :'snapshot'::timestamptz;
SELECT 'последнее изменение напоминаний: ' || coalesce(max(updated_at)::text, 'нет') FROM core.reminders;
SELECT 'незавершённых входящих событий: ' || count(*) FROM agent.incoming_events WHERE delivered_at IS NULL;
SELECT 'незавершённых исходящих операций: ' || count(*) FROM agent.outgoing_operations WHERE completed_at IS NULL;
SQL
}

start_services() {
    compose_stand up -d --no-build --pull never core agent
    local attempt service healthy
    for ((attempt=0; attempt<60; attempt++)); do
        healthy=true
        for service in core agent; do
            [[ "$("${docker_vps[@]}" inspect --format '{{.State.Health.Status}}' "theseus-$stand-$service" 2>/dev/null)" == healthy ]] ||
                healthy=false
        done
        if [[ "$healthy" == true ]]; then
            "${docker_vps[@]}" exec "theseus-$stand-core" curl -fsS http://localhost:8080/health >/dev/null
            echo 'Оба сервиса healthy, core /health отвечает.'
            return 0
        fi
        sleep 3
    done
    fail 'Сервисы не стали healthy. Проверь логи и при необходимости запусти возврат.'
}

images="$(compose_stand config --images)"
image_count=0
while IFS= read -r image; do
    [[ "$image" =~ @sha256:[0-9a-f]{64}$ ]] || fail 'В установленной конфигурации нужен digest обоих образов.'
    "${docker_vps[@]}" image inspect "$image" >/dev/null || fail "На VPS нет образа $image."
    image_count=$((image_count + 1))
done <<< "$images"
[[ "$image_count" == 2 ]] || fail 'Ожидались два образа в установленном Compose.'
fingerprint="$(release_fingerprint)"
printf 'Стенд: %s\nСнимок: %s\nОбразы:\n%s\n' "$stand" "$snapshot_utc" "$images"
df -h "$records"
"${docker_vps[@]}" exec theseus-postgres df -h /var/lib/postgresql/data

if [[ "$action" == switch ]]; then
    [[ "$(database_id "$candidate" true)" == "$candidate_oid" ]] || fail 'Кандидат изменился или уже переключен.'
    [[ ! -e "$records/before" ]] || fail 'Переключение уже начиналось. Проверь состояние.'
    original_oid="$(database_id "$db" true)"
    [[ "$original_oid" =~ ^[0-9]+$ && "$original_oid" != "$candidate_oid" ]] || fail 'Исходная БД недоступна.'
    source_bytes="$(printf '%s\n' "SELECT pg_database_size(:'database');" |
        pg_admin -d postgres -v database="$db")"
    free_kib="$(df -Pk "$records" | awk 'END {print $4}')"
    [[ "$source_bytes" =~ ^[0-9]+$ && "$free_kib" =~ ^[0-9]+$ ]] || fail 'Не удалось оценить место для страхового дампа.'
    printf 'Объём текущей БД: %s Б. Свободно для дампа: %s КиБ.\n' "$source_bytes" "$free_kib"
    (( free_kib * 1024 >= source_bytes )) || fail 'Нужен запас места на страховой дамп. Сервисы не остановлены.'
    echo 'Текущая БД:'
    live_report="$(report "$db")"
    printf '%s\n' "$live_report"
    echo 'Кандидат:'
    candidate_report="$(report "$candidate")"
    printf '%s\n' "$candidate_report"
    echo 'Сверь доставки после снимка и незавершённые операции. Переключение заменит текущие данные снимком.'
    confirm "SWITCH $stand"
else
    [[ -f "$records/before" ]] || fail 'Для этой базы нет записи о переключении.'
    read -r original_oid original_fingerprint < "$records/before"
    [[ "$original_oid" =~ ^[0-9]+$ ]]
    [[ "$fingerprint" == "$original_fingerprint" ]] || fail 'Конфигурация или образы изменились после переключения.'
    [[ "$(database_id "$db" true)" == "$candidate_oid" && "$(database_id "$previous" false)" == "$original_oid" ]] ||
        fail 'Имена или идентификаторы БД не совпадают с записью о переключении.'
    echo 'Восстановленная рабочая БД:'
    live_report="$(report "$db")"
    printf '%s\n' "$live_report"
    echo 'Возврат сохранит эту копию отдельно. Записи после переключения останутся в ней.'
    confirm "ROLLBACK $stand"
fi

started=()
started_count=0
for service in core agent; do
    if [[ "$("${docker_vps[@]}" inspect --format '{{.State.Running}}' "theseus-$stand-$service" 2>/dev/null)" == true ]]; then
        started+=("$service")
        started_count=$((started_count + 1))
    fi
done
prechange_oid="$(database_id "$db" true)"
resume_before_change() {
    local code=$?
    if ((code != 0 && started_count > 0)) && [[ "$(database_id "$db" true)" == "$prechange_oid" ]]; then
        compose_stand start "${started[@]}" || echo 'Не удалось снова запустить исходные сервисы.' >&2
    fi
}
trap resume_before_change EXIT
compose_stand stop --timeout 30 agent core
[[ "$(database_id "$db" true)" == "$prechange_oid" && "$(report "$db")" == "$live_report" ]] ||
    fail 'Состояние изменилось после проверки. Переключение отменено.'
[[ "$(release_fingerprint)" == "$fingerprint" ]] || fail 'Конфигурация изменилась после проверки.'

if [[ "$action" == switch ]]; then
    [[ "$(report "$candidate")" == "$candidate_report" ]] || fail 'Состояние кандидата изменилось после проверки.'
    "${docker_vps[@]}" exec theseus-postgres pg_dump --no-password -Fc -U postgres "$db" > "$records/before.dump"
    "${docker_vps[@]}" exec -i theseus-postgres pg_restore --list < "$records/before.dump" >/dev/null
    [[ "$(report "$db")" == "$live_report" ]] || fail 'Текущая БД изменилась во время создания страхового дампа.'
    printf '%s %s\n' "$original_oid" "$fingerprint" > "$records/before"
    pg_admin -d postgres -v db="$db" -v candidate="$candidate" -v previous="$previous" \
        -v core_role="${db}_core" -v agent_role="${db}_agent" <<'SQL'
BEGIN;
SET LOCAL lock_timeout = '5s';
ALTER DATABASE :"db" WITH ALLOW_CONNECTIONS false;
ALTER DATABASE :"db" RENAME TO :"previous";
GRANT CONNECT ON DATABASE :"candidate" TO :"core_role", :"agent_role";
ALTER DATABASE :"candidate" RENAME TO :"db";
COMMIT;
SQL
    printf 'База переключена. Исходная БД: %s. Ключ возврата: %s.\n' "$previous" "$candidate"
else
    pg_admin -d postgres -v db="$db" -v previous="$previous" -v parked="$parked" <<'SQL'
BEGIN;
SET LOCAL lock_timeout = '5s';
ALTER DATABASE :"db" WITH ALLOW_CONNECTIONS false;
ALTER DATABASE :"db" RENAME TO :"parked";
ALTER DATABASE :"previous" RENAME TO :"db";
ALTER DATABASE :"db" WITH ALLOW_CONNECTIONS true;
COMMIT;
SQL
    printf 'Исходная база возвращена. Данные репетиции сохранены в %s.\n' "$parked"
fi
start_services
