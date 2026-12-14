import hashlib
import importlib.util
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

SPEC = importlib.util.spec_from_file_location('restore_check', Path(__file__).resolve().parents[1] / 'restore_check.py')
m = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(m)


class RestoreCheckTest(unittest.TestCase):
    def test_invalid_stand_and_image_never_start_container(self):
        for stand, image in (('other', 'postgres:17-alpine'), ('test', 'bad/image'),
                             ('test', 'postgres:16-alpine')):
            with self.assertRaises(m.RestoreError):
                m.Sandbox(stand, image)

    def test_dump_checksum_checked_before_start(self):
        with tempfile.TemporaryDirectory() as directory:
            dump = Path(directory) / 'data.dump'
            dump.write_bytes(b'not a real dump')
            with patch.object(m, 'Sandbox') as sandbox:
                with self.assertRaises(m.RestoreError):
                    m.verify(dump, 'test', expected_sha256='0' * 64)
                sandbox.assert_not_called()

    def test_empty_and_absent_dump_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            dump = Path(directory) / 'empty.dump'
            for exists in (False, True):
                if exists:
                    dump.touch()
                with self.assertRaises(m.RestoreError):
                    m.verify(dump, 'test')

    def test_pg_error_does_not_disclose_data(self):
        result = subprocess.CompletedProcess(['psql'], 1, b'private stdout', b'private stderr')
        with patch.object(m.subprocess, 'run', return_value=result):
            with self.assertRaises(m.RestoreError) as error:
                m.run(['psql'])
        self.assertNotIn('private', str(error.exception))

    def test_failure_removes_only_generated_container_without_host_mounts(self):
        calls = []

        def runner(args, **kwargs):
            calls.append(args)
            if 'psql' in args:
                raise m.RestoreError('setup failed')
            return b''

        sandbox = m.Sandbox('test', runner=runner)
        with self.assertRaises(m.RestoreError):
            with sandbox:
                self.fail('setup should fail')
        self.assertEqual(['docker', 'rm', '--force', '--volumes', sandbox.name], calls[-1])
        self.assertIn('--network=none', calls[0])
        self.assertIn('--pull=never', calls[0])
        self.assertFalse(any(arg in ('-v', '--volume', '--mount', '-p', '--publish') for arg in calls[0]))
        self.assertTrue(sandbox.name.startswith('theseus-restore-check-'))

    def test_missing_schema_and_foreign_owner_fail(self):
        sandbox = m.Sandbox('test')
        for response in ('', 'agent:theseus_prod_agent\ncore:theseus_prod_core'):
            with patch.object(sandbox, 'sql', return_value=response):
                with self.assertRaises(m.RestoreError):
                    sandbox.inspect()

    def test_privilege_and_migration_failures_rejected(self):
        sandbox = m.Sandbox('test')
        schemas = 'agent:theseus_test_agent\ncore:theseus_test_core'
        present = [schemas] + ['t'] * 7
        for responses in (present + ['f'], present + ['t', '1'], present + ['t', '0', 'f']):
            with patch.object(sandbox, 'sql', side_effect=responses):
                with self.assertRaises(m.RestoreError):
                    sandbox.inspect()

    def test_missing_application_table_rejected(self):
        sandbox = m.Sandbox('test')
        with patch.object(sandbox, 'sql', side_effect=['agent:theseus_test_agent\ncore:theseus_test_core', 'f']):
            with self.assertRaises(m.RestoreError):
                sandbox.inspect()

    def test_failed_docker_start_also_attempts_cleanup(self):
        calls = []

        def runner(args, **kwargs):
            calls.append(args)
            if args[1] == 'run':
                raise m.RestoreError('timeout')
            return b''

        sandbox = m.Sandbox('test', runner=runner)
        with self.assertRaises(m.RestoreError):
            with sandbox:
                self.fail('setup should fail')
        self.assertEqual(['docker', 'rm', '--force', '--volumes', sandbox.name], calls[-1])

    def test_success_reports_checksum_and_counts(self):
        with tempfile.TemporaryDirectory() as directory:
            dump = Path(directory) / 'data.dump'
            dump.write_bytes(b'dump')
            with patch.object(m, 'Sandbox') as sandbox:
                sandbox.return_value.__enter__.return_value.inspect.return_value = {'core.users': 2}
                result = m.verify(dump, 'test')
        self.assertEqual(hashlib.sha256(b'dump').hexdigest(), result['dump_sha256'])
        self.assertEqual({'core.users': 2}, result['rows'])


if __name__ == '__main__':
    unittest.main()
