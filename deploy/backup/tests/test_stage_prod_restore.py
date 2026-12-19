import contextlib
from hashlib import sha256
import importlib.util
import io
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

SPEC = importlib.util.spec_from_file_location('stage_prod_restore', Path(__file__).resolve().parents[1] / 'stage_prod_restore.py')
m = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(m)


class StageProdRestoreTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        name = 'nightly-prod-20261218T220005Z-' + 'a' * 32 + '.dump.age'
        self.archive = Path(temporary.name) / name
        self.archive.write_bytes(b'archive fixture')
        self.identity = self.archive.with_name('identity.agekey')
        self.identity.touch()
        self.receipt = self.archive.with_name(name + '.sha256')
        self.checksum = sha256(self.archive.read_bytes()).hexdigest()
        self.receipt.write_text(f'{self.checksum}  {name}\n')

    def run_main(self, *args):
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            return m.main([str(self.archive), *args])

    def test_check_only_stays_local(self):
        with patch.object(m, 'stage') as stage:
            self.assertEqual(self.run_main('--check-only'), 0)
            stage.assert_not_called()

    def test_folder_requires_exactly_one_complete_prod_pair(self):
        folder = self.archive.parent
        self.assertEqual(self.archive, m.select_archive(folder))
        extra = self.archive.with_name(self.archive.name.replace('a' * 32, 'b' * 32))
        extra.touch()
        self.assertEqual(self.archive, m.select_archive(folder))
        extra.with_name(extra.name + '.sha256').touch()
        with self.assertRaises(m.StageError):
            m.select_archive(folder)

    def test_bad_hash_or_swapped_receipt_stops_before_ssh(self):
        for line in (f"{'0' * 64}  {self.archive.name}", f'{self.checksum}  another.dump.age'):
            with self.subTest(line=line), patch.object(m, 'stage') as stage:
                self.receipt.write_text(line + '\n')
                self.assertEqual(self.run_main('--vps', 'root@vps', '--identity', str(self.identity)), 1)
                stage.assert_not_called()

    def test_test_archive_cannot_target_prod(self):
        self.archive = self.archive.rename(self.archive.with_name(self.archive.name.replace('-prod-', '-test-')))
        with patch.object(m, 'stage') as stage:
            self.assertEqual(self.run_main('--vps', 'root@vps', '--identity', str(self.identity)), 1)
            stage.assert_not_called()

    def test_candidate_has_fresh_prod_only_name_and_archive_stream_is_rewound(self):
        def verify(stream, identity, host, candidate, stand, control_path):
            self.assertEqual(stream.read(), b'archive fixture')
            self.assertEqual(identity, self.identity)
            self.assertEqual(host, 'root@vps')
            self.assertEqual(stand, 'prod')
            self.assertEqual(control_path.name, 'ssh')
            self.assertRegex(candidate, r'^theseus_prod_restore_[0-9]{14}_[0-9a-f]{8}$')

        with patch.object(m, 'stage', side_effect=verify) as stage, patch.object(m, 'run_operation') as operation:
            self.assertEqual(self.run_main('--vps', 'root@vps', '--identity', str(self.identity)), 0)
            stage.assert_called_once()
            operation.assert_called_once_with('root@vps', 'seal', 'prod', stage.call_args.args[3], '20261218T220005Z',
                                              control_path=stage.call_args.kwargs['control_path'])

    def test_test_drill_requires_test_and_seals_before_switch(self):
        self.archive = self.archive.rename(self.archive.with_name(self.archive.name.replace('nightly-prod', 'drill-test')))
        receipt = self.archive.with_name(self.archive.name + '.sha256')
        receipt.write_text(f'{self.checksum}  {self.archive.name}\n')
        with patch.object(m, 'stage') as stage, patch.object(m, 'run_operation') as operation:
            self.assertEqual(self.run_main('--stand', 'test', '--vps', 'root@vps', '--identity',
                                           str(self.identity), '--switch-after-stage'), 0)
            candidate = stage.call_args.args[3]
            self.assertRegex(candidate, r'^theseus_test_restore_[0-9]{14}_[0-9a-f]{8}$')
            self.assertEqual(operation.call_args_list[0].args, ('root@vps', 'seal', 'test', candidate, '20261218T220005Z'))
            self.assertEqual(operation.call_args_list[1].args, ('root@vps', 'switch', 'test', candidate))
            self.assertEqual(operation.call_args_list[1].kwargs, operation.call_args_list[0].kwargs)

    def test_failed_stream_never_seals_or_switches(self):
        with patch.object(m, 'stage', side_effect=m.StageError('Ошибка')), patch.object(m, 'run_operation') as operation:
            self.assertEqual(self.run_main('--stand', 'prod', '--vps', 'root@vps', '--identity',
                                           str(self.identity), '--switch-after-stage'), 1)
            operation.assert_not_called()

    def test_cross_stand_switch_stops_before_ssh(self):
        with patch.object(m, 'run_operation') as operation, contextlib.redirect_stderr(io.StringIO()):
            with self.assertRaises(SystemExit):
                m.main(['--vps', 'root@vps', '--stand', 'prod', '--switch', 'theseus_test_restore_20261219000000_aaaaaaaa'])
            operation.assert_not_called()

    def test_failure_in_age_or_ssh_marks_candidate_unusable(self):
        for age, ssh in ((1, 0), (0, 1)):
            with (self.subTest(age=age, ssh=ssh), self.archive.open('rb') as stream,
                  patch.object(m.subprocess, 'Popen') as popen, patch.object(m.subprocess, 'run') as command):
                decoder = popen.return_value.__enter__.return_value
                decoder.wait.return_value = age
                command.return_value.returncode = ssh
                with self.assertRaises(m.StageError):
                    m.stage(stream, self.identity, 'root@vps', 'theseus_prod_restore_20261219000000_aaaaaaaa')
                args = command.call_args.args[0]
                self.assertNotIn(str(self.identity), args)
                self.assertIn('StrictHostKeyChecking=yes', args)
                self.assertEqual('never', command.call_args.kwargs['env']['SSH_ASKPASS_REQUIRE'])
