#!/usr/bin/env python3
"""Подготовить восстановление Theseus, переключить выбранный стенд или вернуть исходную БД."""

import argparse
from contextlib import contextmanager
from datetime import datetime, timezone
import hashlib
import os
from pathlib import Path
import re
import shlex
import subprocess
import sys
import tempfile
import uuid


ARCHIVE_NAMES = {
    'prod': re.compile(r'nightly-prod-\d{8}T\d{6}Z-[0-9a-f]{32}\.dump\.age'),
    'test': re.compile(r'(?:nightly|drill)-test-\d{8}T\d{6}Z-[0-9a-f]{32}\.dump\.age'),
}
CANDIDATE_NAME = r'theseus_{}_restore_[0-9]{{14}}_[0-9a-f]{{8}}'
SWITCH_SCRIPT = Path(__file__).with_name('restore_switch.sh')
VPS_ADDRESS = re.compile(r'(?:[a-zA-Z0-9_][a-zA-Z0-9_.-]*@)?[a-zA-Z0-9][a-zA-Z0-9_.-]*')
TIMEOUT_SECONDS = 1800

# Закрытая база-кандидат в существующем кластере. Сценарий не управляет сервисами.
REMOTE_STAGE = r'''
set -eu
candidate="$1"
[[ "$candidate" =~ ^theseus_prod_restore_[0-9]{14}_[0-9a-f]{8}$ ]]
if [ "$(id -u)" != 0 ]; then
    printf '%s\n' 'Для подготовки кандидата требуется административный SSH-вход root.' >&2
    exit 1
fi

exec 9</opt/theseus/deploy.lock
if ! flock -n -x 9; then
    printf '%s\n' 'На VPS идёт другая операция с Theseus. Кандидат не создан.' >&2
    exit 1
fi

pg_admin() {
    /usr/bin/docker --host unix:///var/run/docker.sock exec -i theseus-postgres \
        psql -XAtq --no-password -v ON_ERROR_STOP=1 -U postgres "$@"
}

if [ "$(pg_admin -d postgres -c "SELECT current_setting('server_version_num')::integer / 10000;" </dev/null)" != 17 ]; then
    printf '%s\n' 'Ожидается PostgreSQL 17 в theseus-postgres.' >&2
    exit 1
fi
if [ "$(pg_admin -d postgres -c "SELECT count(*) FROM pg_roles WHERE rolname IN ('theseus_prod_core', 'theseus_prod_agent') AND NOT rolsuper;" </dev/null)" != 2 ]; then
    printf '%s\n' 'Ожидаются установленные роли Theseus prod.' >&2
    exit 1
fi

pg_admin -d postgres -v candidate="$candidate" <<'SQL'
CREATE DATABASE :"candidate" TEMPLATE template0;
REVOKE ALL ON DATABASE :"candidate" FROM PUBLIC;
SQL
pg_admin -d "$candidate" -c 'REVOKE CREATE ON SCHEMA public FROM PUBLIC;' </dev/null

if ! /usr/bin/docker --host unix:///var/run/docker.sock exec -i theseus-postgres \
    pg_restore --no-password --exit-on-error --single-transaction \
    -U postgres -d "$candidate" >/dev/null 2>&1; then
    printf '%s\n' 'pg_restore завершился ошибкой. Содержимое архива и ошибки PostgreSQL скрыты.' >&2
    exit 1
fi

checked="$(pg_admin -d "$candidate" 2>/dev/null <<'SQL'
SELECT count(*) = 2 AND bool_and(pg_get_userbyid(nspowner) = 'theseus_prod_' || nspname)
  FROM pg_namespace WHERE nspname IN ('core', 'agent');
SELECT NOT has_schema_privilege('theseus_prod_core', 'agent', 'USAGE')
   AND NOT has_schema_privilege('theseus_prod_agent', 'core', 'USAGE')
   AND has_schema_privilege('theseus_prod_core', 'core', 'USAGE')
   AND has_schema_privilege('theseus_prod_core', 'core', 'CREATE')
   AND has_schema_privilege('theseus_prod_agent', 'agent', 'USAGE')
   AND has_schema_privilege('theseus_prod_agent', 'agent', 'CREATE')
   AND NOT has_database_privilege('theseus_prod_core', current_database(), 'CONNECT')
   AND NOT has_database_privilege('theseus_prod_agent', current_database(), 'CONNECT');
SELECT NOT EXISTS (
    SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
     WHERE n.nspname IN ('core','agent') AND c.relkind IN ('r','p','S','v','m','f')
       AND pg_get_userbyid(c.relowner) <> 'theseus_prod_' || n.nspname
);
SELECT count(*) > 0 AND bool_and(success) FROM core.flyway_schema_history;
SELECT count(*) > 0 AND bool_and(success) FROM agent.flyway_schema_history;
SELECT to_regclass('core.users') IS NOT NULL AND to_regclass('core.reminders') IS NOT NULL
   AND to_regclass('core.reminder_deliveries') IS NOT NULL AND to_regclass('core.operation_results') IS NOT NULL
   AND to_regclass('agent.incoming_events') IS NOT NULL AND to_regclass('agent.outgoing_operations') IS NOT NULL
   AND to_regclass('agent.onboarding_state') IS NOT NULL;
SQL
)" || checked=
if [ "$checked" != $'t\nt\nt\nt\nt\nt' ]; then
    printf '%s\n' 'Проверка ролей, схем или Flyway кандидата не прошла.' >&2
    exit 1
fi
'''


class StageError(Exception):
    """Ошибка без содержимого архива."""


def select_archive(path, stand='prod'):
    pattern = ARCHIVE_NAMES[stand]
    if path.is_dir():
        candidates = [entry for entry in path.iterdir() if pattern.fullmatch(entry.name) and entry.is_file()
                      and entry.with_name(entry.name + '.sha256').is_file()]
        if len(candidates) != 1:
            raise StageError(f'В папке нужна одна пара архива {stand} и квитанции. Можно указать архив явно')
        path, = candidates
    if not pattern.fullmatch(path.name):
        raise StageError(f'Ожидается архив {stand} с исходным именем')
    return path


def verify_archive(archive, receipt, name):
    fields = receipt.read_text(encoding='ascii').split()
    if len(fields) != 2 or not re.fullmatch(r'[a-fA-F0-9]{64}', fields[0]) or fields[1].lstrip('*') != name:
        raise StageError('Квитанция SHA-256 не соответствует имени архива')
    digest = hashlib.sha256()
    for chunk in iter(lambda: archive.read(1024 * 1024), b''):
        digest.update(chunk)
    if digest.hexdigest() != fields[0].lower():
        raise StageError('SHA-256 архива не совпала')
    archive.seek(0)


def ssh_command(host, script, *args, control_path=None):
    share = ['-o', 'ControlMaster=no', '-o', 'ControlPath=none']
    if control_path:
        share = ['-o', 'ControlMaster=auto', '-o', 'ControlPersist=30', '-o', f'ControlPath={control_path}']
    return [
        'ssh', '-T', '-o', 'StrictHostKeyChecking=yes', '-o', 'ForwardAgent=no',
        '-o', 'ClearAllForwardings=yes', *share,
        host, shlex.join(['bash', '--noprofile', '--norc', '-c', script, 'theseus-restore', *args]),
    ]


def stage(archive, identity, host, candidate, stand='prod', control_path=None):
    ssh = ssh_command(host, REMOTE_STAGE.replace('theseus_prod', f'theseus_{stand}'), candidate, control_path=control_path)
    with subprocess.Popen(['age', '--decrypt', '-i', str(identity)], stdin=archive, stdout=subprocess.PIPE) as decrypt:
        try:
            result = subprocess.run(ssh, stdin=decrypt.stdout, timeout=TIMEOUT_SECONDS,
                                    env=dict(os.environ, SSH_ASKPASS_REQUIRE='never'))
        finally:
            decrypt.stdout.close()
            if sys.exc_info()[0] is not None and decrypt.poll() is None:
                decrypt.kill()
        if result.returncode != 0 and decrypt.poll() is None:
            decrypt.kill()
        if decrypt.wait(timeout=10) != 0 or result.returncode != 0:
            raise StageError('Не прошла расшифровка или загрузка по SSH. Кандидат не готов к переключению')


def run_operation(host, action, stand, candidate, snapshot='', control_path=None):
    local_script = SWITCH_SCRIPT.read_text(encoding='utf-8')
    result = subprocess.run(ssh_command(host, local_script, action, stand, candidate, snapshot, control_path=control_path),
                            stdin=subprocess.DEVNULL if action == 'seal' else None,
                            timeout=TIMEOUT_SECONDS, env=dict(os.environ, SSH_ASKPASS_REQUIRE='never'))
    if result.returncode:
        raise StageError(f'Операция {action} не завершилась. Сверь сообщения VPS и текущее состояние БД')


def print_operation(host, stand, action, candidate):
    print(shlex.join(['python3', sys.argv[0], '--vps', host, '--stand', stand, f'--{action}', candidate]), flush=True)


@contextmanager
def shared_ssh_connection(host):
    # Короткий путь нужен для ограничения длины Unix-сокета на macOS.
    with tempfile.TemporaryDirectory(prefix='theseus-ssh-', dir='/tmp') as directory:
        socket = Path(directory) / 'ssh'
        try:
            yield socket
        finally:
            if socket.exists():
                try:
                    subprocess.run(['ssh', '-S', str(socket), '-O', 'exit', host], check=False, timeout=5,
                                   stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                except (OSError, subprocess.SubprocessError):
                    pass


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('archive', nargs='?', type=Path, help='архив с NAS или папка с одной парой архива и квитанции')
    parser.add_argument('--stand', choices=('prod', 'test'), help='стенд, при подготовке по умолчанию prod')
    parser.add_argument('--identity', type=Path, help='закрытый файл age на Mac')
    parser.add_argument('--vps', metavar='ROOT@HOST', help='адрес VPS или настроенный административный SSH-алиас')
    parser.add_argument('--check-only', action='store_true', help='только сверить квитанцию, без доступа к VPS')
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--switch', metavar='CANDIDATE', help='показать отчёт и запросить подтверждение переключения')
    mode.add_argument('--rollback', metavar='CANDIDATE', help='вернуть сохранённую исходную БД после подтверждения')
    mode.add_argument('--switch-after-stage', action='store_true', help='после подготовки сразу перейти к проверке и подтверждению')
    args = parser.parse_args(argv)
    stand = args.stand or 'prod'
    if not args.check_only and (not args.vps or not VPS_ADDRESS.fullmatch(args.vps)):
        parser.error('укажи --vps root@АДРЕС')
    if args.switch or args.rollback:
        if args.archive or args.identity or args.check_only or not args.stand:
            parser.error('для переключения или возврата укажи явно --stand и имя кандидата, без архива и ключа')
        candidate = args.switch or args.rollback
        if not re.fullmatch(CANDIDATE_NAME.format(stand), candidate):
            parser.error('имя кандидата не соответствует стенду')
        try:
            if args.switch:
                print('Команда возврата для этого кандидата:')
                print_operation(args.vps, stand, 'rollback', candidate)
            run_operation(args.vps, 'switch' if args.switch else 'rollback', stand, candidate)
            return 0
        except (StageError, OSError, subprocess.SubprocessError, KeyboardInterrupt) as error:
            print(str(error) if isinstance(error, StageError) else 'Не удалось завершить SSH-команду.', file=sys.stderr)
            return 1
    if not args.archive or (not args.check_only and not args.identity):
        parser.error('укажи архив или папку и --identity ПУТЬ; для сверки достаточно --check-only')
    if args.switch_after_stage and (args.check_only or not args.stand):
        parser.error('для автоматического перехода к переключению явно укажи --stand')
    candidate = None
    try:
        path = select_archive(args.archive, stand)
        receipt = path.with_name(path.name + '.sha256')
        with path.open('rb') as archive:
            verify_archive(archive, receipt, path.name)
            print('SHA-256 архива совпала с квитанцией.', flush=True)
            if args.check_only:
                return 0
            if not args.identity.is_file():
                raise StageError('Файл ключа age недоступен')
            stamp = datetime.now(timezone.utc).strftime('%Y%m%d%H%M%S')
            candidate = f'theseus_{stand}_restore_{stamp}_{uuid.uuid4().hex[:8]}'
            print(f'Имя кандидата: {candidate}', flush=True)
            with shared_ssh_connection(args.vps) as socket:
                stage(archive, args.identity, args.vps, candidate, stand, control_path=socket)
                run_operation(args.vps, 'seal', stand, candidate, path.name.split('-')[2], control_path=socket)
                print(f'Готов кандидат {candidate}. Рабочая БД и сервисы не переключались.')
                if args.switch_after_stage:
                    print('Команда возврата для этого кандидата:')
                    print_operation(args.vps, stand, 'rollback', candidate)
                    run_operation(args.vps, 'switch', stand, candidate, control_path=socket)
                    return 0
    except (StageError, OSError, UnicodeError, subprocess.SubprocessError, KeyboardInterrupt) as error:
        detail = str(error) if isinstance(error, StageError) else 'Не удалось прочитать файлы или выполнить команду.'
        print(detail, file=sys.stderr)
        if candidate:
            print(f'Проверь состояние кандидата {candidate} и рабочей БД перед повтором.', file=sys.stderr)
        return 1
    print('Команда переключения:')
    print_operation(args.vps, stand, 'switch', candidate)
    return 0


if __name__ == '__main__':
    sys.exit(main())
