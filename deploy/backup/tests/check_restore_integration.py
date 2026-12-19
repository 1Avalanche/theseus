"""Отдельная проверка с настоящим PostgreSQL; не входит в быстрый unittest discover."""

import importlib.util
from pathlib import Path
import shlex
import subprocess
import tempfile
import unittest

SPEC = importlib.util.spec_from_file_location('restore_check', Path(__file__).resolve().parents[1] / 'restore_check.py')
m = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(m)
STAGE_SPEC = importlib.util.spec_from_file_location('stage_prod_restore', Path(__file__).resolve().parents[1] / 'stage_prod_restore.py')
stage = importlib.util.module_from_spec(STAGE_SPEC)
STAGE_SPEC.loader.exec_module(stage)
ROOT = Path(__file__).resolve().parents[3]


def populate(sandbox):
    for schema, module in (('core', 'core'), ('agent', 'agent')):
        role = f'theseus_{sandbox.stand}_{schema}'
        sandbox.sql(f'CREATE SCHEMA {schema} AUTHORIZATION {role};')
        files = sorted((ROOT / module / 'src/main/resources/db/migration' / schema).glob('V*__*.sql'),
                       key=lambda path: int(path.name.split('__')[0][1:]))
        if not files:
            raise AssertionError('Нет миграций ' + schema)
        for path in files:
            sandbox.sql(f'SET ROLE {role}; SET search_path TO {schema};\n' + path.read_text())
        # История — тестовая фикстура. Применение миграций самим Flyway здесь не проверяется.
        sandbox.sql(f'SET ROLE {role}; CREATE TABLE {schema}.flyway_schema_history '
                    '(version text, success boolean); '
                    f"INSERT INTO {schema}.flyway_schema_history VALUES ('fixture', true);")
    sandbox.sql(f"SET ROLE theseus_{sandbox.stand}_core; SET search_path TO core; "
                "INSERT INTO users (telegram_chat_id, role, status, name, gender, timezone, created_at, updated_at) "
                "VALUES (12345, 'USER', 'ACTIVE', 'Проверка', 'UNSPECIFIED', 'Asia/Yekaterinburg', now(), now()); "
                "INSERT INTO reminders (user_id, text, timezone, start_local, status, next_fire_at, created_at, updated_at) "
                "VALUES (1, 'Контрольный текст восстановления', 'Asia/Yekaterinburg', '2030-01-01 09:00', "
                "'ACTIVE', '2030-01-01 04:00Z', now(), now());")
    sandbox.sql(f"SET ROLE theseus_{sandbox.stand}_agent; SET search_path TO agent; "
                "INSERT INTO incoming_events (id, user_id, chat_id, payload_encrypted, created_at) "
                "VALUES ('restore-event', 1, 12345, 'fixture-ciphertext', now());")


class RestoreIntegrationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temporary = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.temporary.cleanup)
        cls.dump = Path(cls.temporary.name) / 'test.dump'
        with m.Sandbox('test') as source:
            populate(source)
            with cls.dump.open('xb') as stream:
                source.docker('exec', source.name, 'pg_dump', '-U', 'postgres', '-Fc',
                              'theseus_restore', output=stream)

    def test_roundtrip_preserves_rows_constraints_sequences_and_privileges(self):
        with m.Sandbox('test') as target:
            target.restore(self.dump)
            counts = target.inspect()
            self.assertEqual(1, counts['core.users'])
            self.assertEqual(1, counts['core.reminders'])
            self.assertEqual(1, counts['agent.incoming_events'])
            self.assertEqual('t', target.sql("SELECT text='Контрольный текст восстановления' "
                                            "AND user_id=1 AND timezone='Asia/Yekaterinburg' FROM core.reminders;"))
            self.assertEqual('t', target.sql("SELECT payload_encrypted='fixture-ciphertext' AND user_id=1 "
                                            "FROM agent.incoming_events;"))
            self.assertEqual('2', target.sql("SET ROLE theseus_test_core; SET search_path TO core; "
                                            "INSERT INTO users (telegram_chat_id, role, status, gender, "
                                            "created_at, updated_at) VALUES (45678, 'USER', 'ONBOARDING', "
                                            "'UNSPECIFIED', now(), now()) RETURNING id;"))
            with self.assertRaises(m.RestoreError):
                target.sql('SET ROLE theseus_test_agent; SELECT * FROM core.users;')
            with self.assertRaises(m.RestoreError):
                target.sql('SET ROLE theseus_test_core; SELECT * FROM agent.incoming_events;')
            with self.assertRaises(m.RestoreError):
                target.sql("INSERT INTO core.reminders (user_id, text, timezone, start_local, status, "
                           "created_at, updated_at) VALUES (999, 'FK', 'UTC', now(), 'ACTIVE', now(), now());")

    def test_wrong_stand_corrupt_dump_and_bad_grants_fail(self):
        with m.Sandbox('prod') as target:
            with self.assertRaises(m.RestoreError):
                target.restore(self.dump)
        corrupt = self.dump.with_name('corrupt.dump')
        corrupt.write_bytes(self.dump.read_bytes()[:-128])
        with m.Sandbox('test') as target:
            with self.assertRaises(m.RestoreError):
                target.restore(corrupt)
            self.assertEqual('', target.sql("SELECT nspname FROM pg_namespace WHERE nspname IN ('core','agent');"))
        with m.Sandbox('test') as target:
            target.restore(self.dump)
            target.sql('GRANT USAGE ON SCHEMA core TO theseus_test_agent;')
            with self.assertRaises(m.RestoreError):
                target.inspect()

    def test_prod_stage_restores_only_to_closed_candidate(self):
        candidate = 'theseus_prod_restore_20261219000000_aaaaaaaa'
        with m.Sandbox('prod') as target:
            target.sql('CREATE DATABASE theseus_prod;', 'postgres')
            populate(target)
            dump = target.docker('exec', target.name, 'pg_dump', '-U', 'postgres', '-Fc', 'theseus_restore')
            # Адаптируем только окружение VPS: имя своего контейнера, права и выделенную блокировку.
            with tempfile.TemporaryDirectory() as temporary:
                lock = Path(temporary) / 'deploy.lock'
                lock.touch()
                remote = (stage.REMOTE_STAGE
                          .replace('$(id -u)', '0')
                          .replace('/opt/theseus/deploy.lock', shlex.quote(str(lock)))
                          .replace('flock -n -x 9', 'true')
                          .replace('>/dev/null 2>&1', '>/dev/null')  # Диагностика только фиктивного дампа.
                          .replace('/usr/bin/docker --host unix:///var/run/docker.sock exec -i theseus-postgres',
                                   'docker exec -i ' + shlex.quote(target.name)))
                result = subprocess.run(['bash', '-c', remote, 'stage-prod-restore', candidate],
                                        input=dump, capture_output=True, timeout=30)
                self.assertEqual(0, result.returncode, result.stderr.decode())
                self.assertEqual('1', target.sql('SELECT count(*) FROM core.reminders;', candidate))
                self.assertEqual('t', target.sql(
                    "SELECT NOT has_database_privilege('theseus_prod_agent', current_database(), 'CONNECT') "
                    "AND NOT has_database_privilege('theseus_prod_core', current_database(), 'CONNECT');", candidate))
                self.assertEqual('t', target.sql("SELECT to_regnamespace('core') IS NULL;", 'theseus_prod'))
                repeated = subprocess.run(['bash', '-c', remote, 'stage-prod-restore', candidate],
                                          input=dump, capture_output=True, timeout=30)
                self.assertNotEqual(0, repeated.returncode)
                self.assertEqual('1', target.sql('SELECT count(*) FROM core.reminders;', candidate))

    def test_confirmed_test_switch_and_rollback_preserve_both_databases(self):
        candidate = 'theseus_test_restore_20261219000000_aaaaaaaa'
        with m.Sandbox('test') as target, tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / 'deploy.lock').touch()
            (root / 'docker-compose.yml').touch()
            (root / 'test').mkdir()
            (root / 'test' / 'image.env').touch()
            (root / 'test' / 'stand.env').touch()
            (root / 'backups' / 'test').mkdir(parents=True)
            for name in ('theseus_test', candidate, 'theseus_prod'):
                target.sql(f'CREATE DATABASE {name};', 'postgres')
            for name in ('theseus_test', candidate):
                with self.dump.open('rb') as stream:
                    target.docker('exec', '-i', target.name, 'pg_restore', '--exit-on-error', '-U', 'postgres', '-d', name,
                                  source=stream)
            target.sql("UPDATE core.reminders SET text='До переключения';", 'theseus_test')

            # SQL выполняется настоящим PostgreSQL; Compose, образы и health подменены.
            docker_stub = root / 'docker'
            docker_stub.write_text(f"""#!/usr/bin/env python3
import os
import sys
args = sys.argv[1:]
if args[:1] == ['exec'] and 'theseus-postgres' in args:
    args[args.index('theseus-postgres')] = {target.name!r}
    os.execvp('docker', ['docker', *args])
if args[-2:] == ['config', '--images']:
    print('fixture/core@sha256:' + 'a' * 64)
    print('fixture/agent@sha256:' + 'b' * 64)
if args[:1] == ['inspect']:
    print('healthy' if 'Health.Status' in args[2] else 'true')
""")
            docker_stub.chmod(0o700)
            switch_script = ((ROOT / 'deploy/backup/restore_switch.sh').read_text()
                             .replace('root=/opt/theseus', 'root=' + shlex.quote(str(root)))
                             .replace('$(id -u)', '0')
                             .replace('flock -nx 9', 'true')
                             .replace('/usr/bin/docker --host unix:///var/run/docker.sock',
                                      shlex.quote(str(docker_stub))))

            def execute(action, response=''):
                return subprocess.run(['bash', '-c', switch_script, 'restore-switch', action, 'test', candidate,
                                       '20261219T075232Z'], input=response, text=True, capture_output=True, timeout=30)

            sealed = execute('seal')
            self.assertEqual(0, sealed.returncode, sealed.stderr)
            cancelled = execute('switch', 'нет\n')
            self.assertNotEqual(0, cancelled.returncode)
            self.assertEqual('До переключения', target.sql('SELECT text FROM core.reminders;', 'theseus_test'))
            switched = execute('switch', 'SWITCH test\n')
            self.assertEqual(0, switched.returncode, switched.stderr)
            self.assertEqual('Контрольный текст восстановления', target.sql('SELECT text FROM core.reminders;', 'theseus_test'))
            self.assertEqual('t', target.sql(
                "SELECT has_database_privilege('theseus_test_agent', current_database(), 'CONNECT');", 'theseus_test'))
            target.sql("UPDATE core.reminders SET text='После переключения';", 'theseus_test')
            rolled_back = execute('rollback', 'ROLLBACK test\n')
            self.assertEqual(0, rolled_back.returncode, rolled_back.stderr)
            self.assertEqual('До переключения', target.sql('SELECT text FROM core.reminders;', 'theseus_test'))
            self.assertEqual('t', target.sql("SELECT NOT datallowconn FROM pg_database "
                                            "WHERE datname='theseus_test_returned_20261219000000_aaaaaaaa';", 'postgres'))
            self.assertEqual('t', target.sql("SELECT to_regnamespace('core') IS NULL;", 'theseus_prod'))


if __name__ == '__main__':
    unittest.main()
