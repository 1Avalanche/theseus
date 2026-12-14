#!/usr/bin/env python3
"""Проверка дампа в одноразовом PostgreSQL без сети и доступа к рабочим томам."""

import argparse
import contextlib
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time
import uuid


class RestoreError(Exception):
    """Техническая ошибка без содержимого дампа и ответов PostgreSQL."""


def run(args, *, source=None, output=subprocess.PIPE, timeout=300):
    try:
        result = subprocess.run(args, stdin=source, stdout=output, stderr=subprocess.PIPE,
                                timeout=timeout, check=False)
    except (OSError, subprocess.TimeoutExpired):
        raise RestoreError('Команда проверки недоступна или превысила время ожидания') from None
    if result.returncode:
        raise RestoreError('Команда проверки завершилась с кодом ' + str(result.returncode))
    return result.stdout


class Sandbox:
    """Создаёт собственный контейнер; существующие контейнеры не принимает."""

    def __init__(self, stand, image='postgres:17-alpine', runner=run):
        if stand not in ('prod', 'test'):
            raise RestoreError('Неизвестный стенд')
        if not re.fullmatch(r'postgres:(?:17(?:\.\d+)?-alpine)|postgres@sha256:[0-9a-f]{64}', image):
            raise RestoreError('Нужен официальный образ PostgreSQL 17 Alpine или его digest')
        self.stand = stand
        self.image = image
        self.runner = runner
        self.name = 'theseus-restore-check-' + uuid.uuid4().hex

    def docker(self, *args, **kwargs):
        return self.runner(['docker', *args], **kwargs)

    def sql(self, sql, database='theseus_restore'):
        # SQL и пользовательские данные не передаются в аргументах процессов.
        with contextlib.ExitStack() as stack:
            stream = stack.enter_context(tempfile.TemporaryFile())
            stream.write(sql.encode())
            stream.seek(0)
            raw = self.docker('exec', '-i', self.name, 'psql', '-XAtq', '-v', 'ON_ERROR_STOP=1',
                              '-U', 'postgres', '-d', database, source=stream)
        return raw.decode().strip()

    def __enter__(self):
        try:
            self.docker('run', '--detach', '--pull=never', '--name', self.name,
                        '--network=none', '--memory=512m', '--memory-swap=512m', '--cpus=1',
                        '--tmpfs', '/var/lib/postgresql/data:rw,nosuid,noexec,size=1g',
                        '-e', 'POSTGRES_HOST_AUTH_METHOD=trust', self.image)
            deadline = time.monotonic() + 60
            while True:
                try:
                    self.docker('exec', self.name, 'pg_isready', '-h', '127.0.0.1',
                                '-U', 'postgres', timeout=5)
                    break
                except RestoreError:
                    if time.monotonic() >= deadline:
                        raise RestoreError('Изолированный PostgreSQL не запустился') from None
                    time.sleep(0.5)
            self.sql(f'CREATE ROLE theseus_{self.stand}_core NOLOGIN;\n'
                     f'CREATE ROLE theseus_{self.stand}_agent NOLOGIN;\n'
                     'CREATE DATABASE theseus_restore TEMPLATE template0;', 'postgres')
            self.sql('REVOKE ALL ON DATABASE theseus_restore FROM PUBLIC;\n'
                     f'GRANT CONNECT ON DATABASE theseus_restore TO theseus_{self.stand}_core, '
                     f'theseus_{self.stand}_agent;\n'
                     'REVOKE CREATE ON SCHEMA public FROM PUBLIC;')
            return self
        except BaseException:
            self.__exit__(*sys.exc_info())
            raise

    def __exit__(self, exc_type, exc_value, traceback):
        try:
            self.docker('rm', '--force', '--volumes', self.name, timeout=30)
        except RestoreError:
            if exc_type is None:
                raise
            print('Не удалось удалить одноразовый контейнер ' + self.name, file=sys.stderr)

    def restore(self, dump):
        with Path(dump).open('rb') as stream:
            self.docker('exec', '-i', self.name, 'pg_restore', '--exit-on-error',
                        '--single-transaction', '-U', 'postgres', '-d', 'theseus_restore', source=stream)

    def inspect(self):
        """Проверяет владельцев, доступ и миграции; возвращает только технические итоги."""
        schemas = self.sql("SELECT nspname || ':' || pg_get_userbyid(nspowner) "
                           "FROM pg_namespace WHERE nspname IN ('core','agent') ORDER BY nspname;")
        expected = '\n'.join(f'{schema}:theseus_{self.stand}_{schema}' for schema in ('agent', 'core'))
        if schemas != expected:
            raise RestoreError('Нет обеих схем или неверные владельцы схем')
        required = ('core.users', 'core.reminders', 'core.reminder_deliveries', 'core.operation_results',
                    'agent.incoming_events', 'agent.outgoing_operations', 'agent.onboarding_state')
        for table in required:
            if self.sql(f"SELECT to_regclass('{table}') IS NOT NULL;") != 't':
                raise RestoreError('Нет обязательной таблицы приложения')
        for schema, other in (('core', 'agent'), ('agent', 'core')):
            role = f'theseus_{self.stand}_{schema}'
            if self.sql(f"SELECT has_schema_privilege('{role}', '{schema}', 'USAGE') "
                        f"AND has_schema_privilege('{role}', '{schema}', 'CREATE') "
                        f"AND NOT has_schema_privilege('{role}', '{other}', 'USAGE') "
                        f"AND NOT has_schema_privilege('{role}', '{other}', 'CREATE');") != 't':
                raise RestoreError('Нарушена изоляция ролей схем')
            invalid = self.sql("SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace "
                               f"WHERE n.nspname='{schema}' AND c.relkind IN ('r','p','S','v','m','f') "
                               f"AND pg_get_userbyid(c.relowner)<>'{role}';")
            if invalid != '0':
                raise RestoreError('Неверные владельцы объектов схемы')
            if self.sql(f'SELECT count(*) > 0 AND bool_and(success) FROM {schema}.flyway_schema_history;') != 't':
                raise RestoreError('История миграций отсутствует, пуста или содержит ошибку')
        tables = self.sql("SELECT quote_ident(n.nspname) || '.' || quote_ident(c.relname) "
                          "FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace "
                          "WHERE n.nspname IN ('core','agent') AND c.relkind IN ('r','p') ORDER BY 1;")
        counts = {}
        for table in tables.splitlines():
            counts[table] = int(self.sql('SELECT count(*) FROM ' + table + ';'))
        return counts


def verify(dump, stand, image='postgres:17-alpine', expected_sha256=None):
    dump = Path(dump)
    if not dump.is_file() or dump.stat().st_size == 0:
        raise RestoreError('Нужен непустой файл дампа')
    digest = hashlib.sha256()
    with dump.open('rb') as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(chunk)
    checksum = digest.hexdigest()
    if expected_sha256 is not None and checksum != expected_sha256:
        raise RestoreError('SHA-256 дампа не совпадает')
    started = time.monotonic()
    with Sandbox(stand, image) as sandbox:
        sandbox.restore(dump)
        counts = sandbox.inspect()
    return {'stand': stand, 'dump_sha256': checksum, 'rows': counts,
            'elapsed_seconds': round(time.monotonic() - started, 3)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('dump', type=Path)
    parser.add_argument('--stand', choices=('prod', 'test'), required=True)
    parser.add_argument('--image', default='postgres:17-alpine')
    parser.add_argument('--sha256')
    args = parser.parse_args()
    try:
        print(json.dumps(verify(args.dump, args.stand, args.image, args.sha256), ensure_ascii=False))
    except (RestoreError, OSError, ValueError):
        print('Проверка восстановления не пройдена; содержимое дампа и ошибки PostgreSQL скрыты.',
              file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())
