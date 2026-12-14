import contextlib
import datetime
import importlib.util
import io
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import Mock, patch

SPEC = importlib.util.spec_from_file_location('backup', Path(__file__).resolve().parents[1] / 'backup.py')
m = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(m)


def name(number, stand='prod'):
    return f'nightly-{stand}-20231114T000000Z-{number:032x}.dump.age'


class WebDAV:
    def __init__(self):
        self.files = {}
        self.calls = []
        self.fail = None
        self.corrupt = False

    def __call__(self, args, *, env, output):
        verbs = {'mkdir', 'copyto', 'moveto', 'cat', 'lsjson', 'deletefile'}
        index = next(i for i, value in enumerate(args) if value in verbs)
        operation, *values = args[index:]
        self.calls.append((operation, values, args, env))
        if self.fail == operation or (self.fail == 'marker' and operation == 'copyto' and values[-1].endswith('.sha256')):
            raise m.BackupError('Сбой тестового WebDAV')
        if operation == 'copyto':
            self.files[values[1]] = Path(values[0]).read_bytes()
        elif operation == 'moveto':
            self.files[values[1]] = self.files.pop(values[0])
        elif operation == 'cat':
            output.write(b'corrupt' if self.corrupt else self.files[values[0]])
        elif operation == 'lsjson':
            prefix = values[0] + '/'
            return json.dumps([{'Name': key[len(prefix):], 'IsDir': False, 'Size': len(value)}
                               for key, value in self.files.items() if key.startswith(prefix)]).encode()
        elif operation == 'deletefile':
            del self.files[values[0]]
        return b''


class BackupTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.patch = patch.object(m, 'trusted', side_effect=lambda path, secret=False: Path(path))
        self.patch.start()
        self.addCleanup(self.patch.stop)
        (self.root / 'deploy.lock').touch()
        self.webdav = WebDAV()
        self.env = {'THESEUS_BACKUP_WEBDAV_USER': 'test-user', 'THESEUS_BACKUP_WEBDAV_PASSWORD': 'secret-test-pass'}
        self.dumper = Mock(side_effect=lambda path, *_: path.write_bytes(b'age encrypted fixture'))
        self.backup = m.Backup(self.root, self.env, runner=self.webdav, dumper=self.dumper)
        self.backup.directory.mkdir(parents=True)
        self.backup.recipient.parent.mkdir()
        self.backup.recipient.write_text('public-test-key')
        self.success = self.backup.directory / 'last-success'
        self.success.write_text('123\n')

    def run_backup(self):
        return self.backup.run(now=1700000000)

    def seed(self, count):
        for number in range(count):
            archive = name(number)
            for suffix in ('', '.sha256'):
                (self.backup.directory / (archive + suffix)).write_bytes(b'old')
                self.webdav.files[self.backup.remote_path(archive + suffix)] = b'old'

    def test_roundtrip_precedes_rotation_and_success_and_does_not_hold_deploy_lock(self):
        self.seed(35)
        self.webdav.files[self.backup.remote_path('personal.txt')] = b'untouched'
        (self.backup.directory / 'pre-deploy-keep.dump').write_bytes(b'untouched')
        original = self.webdav.__call__

        def unlocked(*args, **kwargs):
            with m.lock(self.root / 'deploy.lock'):
                return original(*args, **kwargs)

        self.backup.runner = unlocked
        archive = self.run_backup()
        local = m.completed_archives((p.name for p in self.backup.directory.iterdir()), 'prod', 1700000000)
        remote = m.completed_archives((key.split('/')[-1] for key in self.webdav.files), 'prod', 1700000000)
        self.assertEqual(7, len(local))
        self.assertEqual(30, len(remote))
        self.assertIn(archive, local)
        self.assertIn(archive, remote)
        operations = [call[0] for call in self.webdav.calls]
        self.assertLess(operations.index('cat'), operations.index('deletefile'))
        self.assertNotEqual('123\n', self.success.read_text())
        self.assertTrue((self.backup.directory / 'pre-deploy-keep.dump').exists())
        self.assertIn(self.backup.remote_path('personal.txt'), self.webdav.files)
        self.assertFalse(any(path.name.startswith('.pending-') for path in self.backup.directory.iterdir()))

    def test_failures_preserve_freshness_and_old_copies(self):
        for failure in ('mkdir', 'copyto', 'moveto', 'cat', 'marker', 'lsjson', 'deletefile'):
            with self.subTest(failure=failure):
                self.seed(35)
                self.webdav.fail = failure
                self.webdav.calls.clear()
                with self.assertRaises(m.BackupError):
                    self.run_backup()
                self.assertEqual('123\n', self.success.read_text())
                self.assertTrue((self.backup.directory / name(0)).exists())
                if failure != 'deletefile':
                    self.assertFalse(any(call[0] == 'deletefile' for call in self.webdav.calls))

    def test_corrupt_download_never_publishes_completion_marker_or_rotates(self):
        self.seed(35)
        self.webdav.corrupt = True
        with self.assertRaisesRegex(m.BackupError, 'SHA-256'):
            self.run_backup()
        self.assertEqual('123\n', self.success.read_text())
        self.assertFalse(any(call[0] == 'deletefile' for call in self.webdav.calls))
        self.assertFalse(any(call[0] == 'copyto' and call[1][-1].endswith('.sha256') for call in self.webdav.calls))

    def test_dump_failure_never_uploads_or_leaves_partial_file(self):
        def fail(path, *_):
            path.write_bytes(b'partial')
            raise m.BackupError('pg_dump')
        self.backup.dumper = fail
        with self.assertRaises(m.BackupError):
            self.run_backup()
        self.assertEqual([], self.webdav.calls)
        self.assertEqual(['last-success'], [path.name for path in self.backup.directory.iterdir()])

    def test_secrets_only_in_rclone_environment(self):
        self.run_backup()
        for _, _, args, env in self.webdav.calls:
            self.assertNotIn('secret-test-pass', ' '.join(args))
            self.assertEqual('secret-test-pass', env['RCLONE_CONFIG_THESEUS_BACKUP_PASS'])
        self.assertFalse(any('RCLONE' in key for key in m.clean_environment()))

    def test_no_current_copy_in_listing_stops_pruning(self):
        with self.assertRaises(m.BackupError):
            m.obsolete([name(1)], name(2), 7)

    def test_rotation_ignores_foreign_partial_invalid_and_future_names(self):
        invalid = name(1).replace('20231114', '20231314')
        future = name(2).replace('20231114', '20301114')
        values = [name(0), name(0) + '.sha256', name(3), invalid, invalid + '.sha256',
                  future, future + '.sha256', '../' + name(0), 'pre-deploy.dump']
        self.assertEqual([name(0)], m.completed_archives(values, 'prod', 1700000000))
        self.assertEqual([], m.completed_archives(values, 'test', 1700000000))

    def test_current_copy_is_retained_even_with_equal_timestamp(self):
        self.assertNotIn(name(0), m.obsolete([name(2), name(1), name(0)], name(0), 1))

    def test_existing_lock_is_not_recreated_and_contention_rejected(self):
        path = self.root / 'deploy.lock'
        inode = path.stat().st_ino
        with m.lock(path):
            with self.assertRaises(m.BackupError):
                with m.lock(path):
                    self.fail('Получена занятая блокировка')
        self.assertEqual(inode, path.stat().st_ino)
        absent = self.root / 'absent.lock'
        with self.assertRaises(OSError):
            with m.lock(absent):
                self.fail('Создан отсутствующий deploy.lock')
        self.assertFalse(absent.exists())

    def test_missing_credentials_and_wrong_stand_fail_before_commands(self):
        for env in ({}, dict(self.env, THESEUS_BACKUP_STAND='other')):
            with self.assertRaises(m.BackupError):
                m.Backup(self.root, env, runner=self.webdav)

    def test_successful_age_does_not_hide_pg_dump_failure(self):
        dump = Mock(stdout=Mock(), wait=Mock(return_value=1), poll=Mock(return_value=1))
        encrypt = Mock(wait=Mock(return_value=0), poll=Mock(return_value=0))
        with patch.object(m.subprocess, 'Popen', side_effect=[dump, encrypt]):
            with self.assertRaisesRegex(m.BackupError, 'pg_dump'):
                m.encrypted_dump(self.root / 'failed.age', self.backup.recipient, 'prod')
        dump.stdout.close.assert_called_once()

    def test_timeout_kills_both_pipeline_processes(self):
        dump = Mock(stdout=Mock(), poll=Mock(return_value=None))
        encrypt = Mock(poll=Mock(return_value=None))
        encrypt.wait.side_effect = [subprocess.TimeoutExpired('age', 300), 0]
        with patch.object(m.subprocess, 'Popen', side_effect=[dump, encrypt]):
            with self.assertRaises(m.BackupError):
                m.encrypted_dump(self.root / 'timeout.age', self.backup.recipient, 'prod')
        dump.kill.assert_called_once()
        encrypt.kill.assert_called_once()


if __name__ == '__main__':
    unittest.main()
