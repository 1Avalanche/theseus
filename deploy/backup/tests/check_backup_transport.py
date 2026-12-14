"""Ubuntu: настоящие age/rclone и локальный WebDAV; pg_dump заменён потоком фикстуры."""

import base64
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
import os
from pathlib import Path
import subprocess
import tempfile
import threading
import time
import unittest
from urllib.parse import quote, unquote, urlparse
from xml.sax.saxutils import escape

SPEC = importlib.util.spec_from_file_location('backup', Path(__file__).resolve().parents[1] / 'backup.py')
m = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(m)


class WebDAVHandler(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def path_name(self, raw=None):
        path = unquote(urlparse(self.path if raw is None else raw).path).rstrip('/') or '/'
        if '..' in path.split('/'):
            raise ValueError('Недопустимый путь фикстуры')
        return path

    def reply(self, status, data=b''):
        self.send_response(status)
        self.send_header('Content-Length', str(len(data)))
        self.end_headers()
        if self.command != 'HEAD':
            self.wfile.write(data)

    def authorized(self):
        valid = 'Basic ' + base64.b64encode(b'test-user:test-pass').decode()
        if self.headers.get('Authorization') != valid:
            self.reply(401)
            return False
        return True

    def do_MKCOL(self):
        if self.authorized():
            self.server.directories.add(self.path_name())
            self.reply(201)

    def do_PUT(self):
        if self.authorized():
            self.server.files[self.path_name()] = self.rfile.read(int(self.headers['Content-Length']))
            self.reply(201)

    def do_MOVE(self):
        if self.authorized():
            source = self.path_name()
            self.server.files[self.path_name(self.headers['Destination'])] = self.server.files.pop(source)
            self.reply(201)

    def do_GET(self):
        if not self.authorized():
            return
        data = self.server.files.get(self.path_name())
        if data is None:
            self.reply(404)
        else:
            self.reply(200, b'corrupt' if self.server.corrupt else data)

    do_HEAD = do_GET

    def do_DELETE(self):
        if self.authorized():
            self.server.deleted.append(self.path_name())
            self.server.files.pop(self.path_name(), None)
            self.reply(204)

    def do_PROPFIND(self):
        if not self.authorized():
            return
        self.rfile.read(int(self.headers.get('Content-Length', '0')))
        path = self.path_name()
        all_names = self.server.directories | set(self.server.files)
        if path not in all_names:
            self.reply(404)
            return
        names = [path]
        if self.headers.get('Depth') == '1':
            prefix = path.rstrip('/') + '/'
            names += sorted(name for name in all_names if name != path and name.startswith(prefix)
                            and '/' not in name[len(prefix):])
        responses = []
        for name in names:
            directory = name in self.server.directories
            href = quote(name + ('/' if directory and name != '/' else ''))
            kind = '<d:collection/>' if directory else ''
            size = len(self.server.files.get(name, b''))
            responses.append(f'<d:response><d:href>{escape(href)}</d:href><d:propstat><d:prop>'
                             f'<d:resourcetype>{kind}</d:resourcetype><d:getcontentlength>{size}</d:getcontentlength>'
                             '<d:getlastmodified>Tue, 14 Nov 2023 00:00:00 GMT</d:getlastmodified>'
                             '</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>')
        self.reply(207, ('<?xml version="1.0"?><d:multistatus xmlns:d="DAV:">' +
                         ''.join(responses) + '</d:multistatus>').encode())


class BackupTransportTest(unittest.TestCase):
    def test_real_age_and_rclone_roundtrip_rotation_and_corruption(self):
        os.umask(0o077)
        root = Path('/opt/theseus')
        (root / 'deploy.lock').touch()
        (root / 'backups/nightly/prod').mkdir(parents=True, exist_ok=True)
        server = ThreadingHTTPServer(('127.0.0.1', 0), WebDAVHandler)
        server.files, server.deleted = {}, []
        server.directories = {'/'}
        server.corrupt = False
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            password = subprocess.check_output(['/usr/bin/rclone', 'obscure', 'test-pass']).decode().strip()
            env = {'THESEUS_BACKUP_WEBDAV_USER': 'test-user', 'THESEUS_BACKUP_WEBDAV_PASSWORD': password}
            job = m.Backup(root, env)
            job.remote_env['RCLONE_CONFIG_THESEUS_BACKUP_URL'] = f'http://127.0.0.1:{server.server_port}'
            with tempfile.TemporaryDirectory() as temporary:
                key = Path(temporary) / 'identity.txt'
                subprocess.run(['/usr/bin/age-keygen', '-o', str(key)], check=True,
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                public = subprocess.check_output(['/usr/bin/age-keygen', '-y', str(key)])
                job.recipient.write_bytes(public)
                for number in range(35):
                    name = f'nightly-prod-20231114T000000Z-{number:032x}.dump.age'
                    for suffix in ('', '.sha256'):
                        server.files['/theseus-backups/prod/' + name + suffix] = b'old'
                        (job.directory / (name + suffix)).write_bytes(b'old')
                archive = job.run()
                encrypted = server.files['/theseus-backups/prod/' + archive]
                self.assertNotIn(b'private-data', encrypted)
                local = Path(temporary) / 'from-cloud.age'
                local.write_bytes(encrypted)
                clear = subprocess.check_output(['/usr/bin/age', '-d', '-i', str(key), str(local)])
                self.assertEqual(b'PGDMP-transport-fixture-private-data\n', clear)
                names = [path.split('/')[-1] for path in server.files]
                self.assertEqual(30, len(m.completed_archives(names, 'prod', time.time())))
                self.assertEqual(7, len(m.completed_archives((p.name for p in job.directory.iterdir()), 'prod', time.time())))
                last_success = (job.directory / 'last-success').read_bytes()
                server.deleted.clear()
                server.corrupt = True
                with self.assertRaisesRegex(m.BackupError, 'SHA-256'):
                    job.run()
                self.assertEqual(last_success, (job.directory / 'last-success').read_bytes())
                self.assertEqual([], server.deleted)
        finally:
            server.shutdown()
            server.server_close()
            thread.join()


if __name__ == '__main__':
    unittest.main()
