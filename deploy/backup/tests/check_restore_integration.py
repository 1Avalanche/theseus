"""Отдельная проверка с настоящим PostgreSQL; не входит в быстрый unittest discover."""

import importlib.util
from pathlib import Path
import tempfile
import unittest

SPEC = importlib.util.spec_from_file_location('restore_check', Path(__file__).resolve().parents[1] / 'restore_check.py')
m = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(m)
ROOT = Path(__file__).resolve().parents[3]


def populate(sandbox):
    for schema, module in (('core', 'core'), ('agent', 'agent')):
        role = 'theseus_test_' + schema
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
    sandbox.sql("SET ROLE theseus_test_core; SET search_path TO core; "
                "INSERT INTO users (telegram_chat_id, role, status, name, gender, timezone, created_at, updated_at) "
                "VALUES (12345, 'USER', 'ACTIVE', 'Проверка', 'UNSPECIFIED', 'Asia/Yekaterinburg', now(), now()); "
                "INSERT INTO reminders (user_id, text, timezone, start_local, status, next_fire_at, created_at, updated_at) "
                "VALUES (1, 'Контрольный текст восстановления', 'Asia/Yekaterinburg', '2030-01-01 09:00', "
                "'ACTIVE', '2030-01-01 04:00Z', now(), now());")
    sandbox.sql("SET ROLE theseus_test_agent; SET search_path TO agent; "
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


if __name__ == '__main__':
    unittest.main()
