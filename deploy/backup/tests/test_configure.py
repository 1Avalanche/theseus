import importlib.util
from pathlib import Path
import unittest

SPEC = importlib.util.spec_from_file_location('configure', Path(__file__).resolve().parents[1] / 'configure.py')
m = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(m)

FIXTURE = '''[theseus-yandex]
type = webdav
url = https://webdav.yandex.ru
vendor = other
user = test-user
pass = test-obscured-password
'''


class ConfigureTest(unittest.TestCase):
    def test_existing_webdav_credentials_render_as_host_environment(self):
        rendered = m.render(FIXTURE, 'theseus-yandex')
        self.assertIn('THESEUS_BACKUP_STAND=prod\n', rendered)
        self.assertIn('THESEUS_BACKUP_WEBDAV_PASSWORD="test-obscured-password"\n', rendered)
        self.assertNotIn('[theseus-yandex]', rendered)

    def test_foreign_service_bearer_missing_and_control_characters_rejected(self):
        for value in (FIXTURE.replace('webdav.yandex.ru', 'example.com'),
                      FIXTURE.replace('type = webdav', 'type = yandex'),
                      FIXTURE.replace('vendor = other', 'vendor = nextcloud'),
                      FIXTURE + 'bearer_token = token\n', FIXTURE.replace('pass = test-obscured-password', 'pass ='),
                      FIXTURE.replace('test-user', 'test\x00user')):
            with self.subTest(value=value):
                with self.assertRaises(m.backup.BackupError):
                    m.render(value, 'theseus-yandex')
        with self.assertRaises(m.backup.BackupError):
            m.render(FIXTURE, 'missing')

    def test_systemd_quotes_escaped_and_percent_is_not_interpolated(self):
        value = FIXTURE.replace('test-user', 'test%"user\\name')
        self.assertIn('USER="test%\\"user\\\\name"', m.render(value, 'theseus-yandex'))


if __name__ == '__main__':
    unittest.main()
