#!/usr/bin/python3
"""Ночной зашифрованный дамп; секреты — из backup.env, установка — docs/backup.md."""

import contextlib
import datetime
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import signal
import stat
import subprocess
import sys
import tempfile
import time
import uuid

ROOT = Path('/opt/theseus')
LOCAL_KEEP = 7
REMOTE_KEEP = 30


class BackupError(Exception):
    """Безопасная причина отказа без секретов и содержимого PostgreSQL."""


def require(condition, message):
    if not condition:
        raise BackupError(message)


def trusted(path, secret=False):
    path = Path(path)
    require(path.is_absolute(), 'Нужен абсолютный путь')
    for part in reversed((path,) + tuple(path.parents)):
        info = part.lstat()
        require(not stat.S_ISLNK(info.st_mode) and info.st_uid == 0 and not info.st_mode & 0o022,
                'Небезопасный защищённый путь')
        require(stat.S_ISREG(info.st_mode) or stat.S_ISDIR(info.st_mode), 'Недопустимый тип пути')
    if secret:
        require(not path.stat().st_mode & 0o077, 'Закрытый файл или каталог доступен другим')
    return path


@contextlib.contextmanager
def lock(path, create=False):
    trusted(path.parent, secret=True)
    flags = os.O_RDWR | os.O_NOFOLLOW | (os.O_CREAT if create else 0)
    fd = os.open(path, flags, 0o600)
    try:
        trusted(path, secret=True)
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise BackupError('Общая блокировка занята; требуется повтор') from None
        yield
    finally:
        os.close(fd)


def checksum(path):
    digest = hashlib.sha256()
    with Path(path).open('rb') as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(chunk)
    return digest.hexdigest()


def atomic_write(path, text):
    trusted(path.parent, secret=True)
    if path.exists() or path.is_symlink():
        trusted(path, secret=True)
    fd, temporary = tempfile.mkstemp(prefix='.backup-', dir=path.parent)
    try:
        with os.fdopen(fd, 'w') as stream:
            stream.write(text)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, path)
        directory = os.open(path.parent, os.O_RDONLY)
        try:
            os.fsync(directory)
        finally:
            os.close(directory)
    finally:
        Path(temporary).unlink(missing_ok=True)


def command(args, *, output=subprocess.PIPE, env=None, timeout=600):
    try:
        result = subprocess.run(args, stdin=subprocess.DEVNULL, stdout=output, stderr=subprocess.DEVNULL,
                                env=env, timeout=timeout, check=False)
    except (OSError, subprocess.TimeoutExpired):
        raise BackupError('Команда недоступна или превышен таймаут') from None
    require(result.returncode == 0, 'Команда бэкапа завершилась ошибкой')
    return result.stdout


def clean_environment():
    return {'PATH': '/usr/bin:/bin', 'LANG': 'C.UTF-8'}


def encrypted_dump(path, recipient, stand):
    """Проверяет оба процесса: успех age не скрывает ошибку pg_dump."""
    processes = []
    try:
        with path.open('xb') as output:
            os.chmod(path, 0o600)
            dump = subprocess.Popen(['/usr/bin/docker', 'exec', 'theseus-postgres', 'pg_dump',
                                     '--no-password', '-U', 'postgres', '-Fc', 'theseus_' + stand],
                                    stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                    stderr=subprocess.DEVNULL, env=clean_environment())
            processes.append(dump)
            try:
                encrypt = subprocess.Popen(['/usr/bin/age', '-R', str(recipient)], stdin=dump.stdout,
                                           stdout=output, stderr=subprocess.DEVNULL, env=clean_environment())
                processes.append(encrypt)
            finally:
                dump.stdout.close()
            require(encrypt.wait(timeout=300) == 0, 'Ошибка шифрования дампа')
            require(dump.wait(timeout=10) == 0, 'Ошибка pg_dump')
            output.flush()
            os.fsync(output.fileno())
        require(path.stat().st_size > 0, 'Пустой зашифрованный дамп')
    except (OSError, subprocess.TimeoutExpired):
        raise BackupError('Ошибка или таймаут создания дампа') from None
    finally:
        for process in reversed(processes):
            if process.poll() is None:
                process.kill()
            process.wait()


def archive_pattern(stand):
    return re.compile(r'nightly-' + stand + r'-(\d{8}T\d{6}Z)-[0-9a-f]{32}\.dump\.age')


def completed_archives(names, stand, now):
    """Ротация касается только собственных завершённых пар; чужие файлы не удаляются."""
    names = set(names)
    completed = []
    for name in names:
        match = archive_pattern(stand).fullmatch(name)
        if not match or name + '.sha256' not in names:
            continue
        try:
            stamp = datetime.datetime.strptime(match[1], '%Y%m%dT%H%M%SZ').replace(
                tzinfo=datetime.timezone.utc).timestamp()
        except ValueError:
            continue
        if stamp <= now + 60:
            completed.append(name)
    return sorted(completed, reverse=True)


def obsolete(names, current, keep):
    require(current in names and keep > 0, 'Текущая копия отсутствует в списке завершённых')
    ordered = [current] + [name for name in names if name != current]
    return ordered[keep:]


class Backup:
    def __init__(self, root, env, runner=command, dumper=encrypted_dump):
        self.root = Path(root)
        self.stand = env.get('THESEUS_BACKUP_STAND', 'prod')
        require(self.stand in ('prod', 'test'), 'Неизвестный стенд')
        user = env.get('THESEUS_BACKUP_WEBDAV_USER', '')
        password = env.get('THESEUS_BACKUP_WEBDAV_PASSWORD', '')
        require(user and password and user != 'TODO' and password != 'TODO', 'Не заданы реквизиты WebDAV')
        self.remote = 'theseus_backup:theseus-backups/' + self.stand
        self.directory = self.root / 'backups' / 'nightly' / self.stand
        self.recipient = self.root / 'backup' / 'recipient.txt'
        self.runner = runner
        self.dumper = dumper
        self.remote_env = dict(clean_environment(), RCLONE_CONFIG_THESEUS_BACKUP_TYPE='webdav',
                               RCLONE_CONFIG_THESEUS_BACKUP_URL='https://webdav.yandex.ru',
                               RCLONE_CONFIG_THESEUS_BACKUP_VENDOR='other',
                               RCLONE_CONFIG_THESEUS_BACKUP_USER=user,
                               RCLONE_CONFIG_THESEUS_BACKUP_PASS=password)

    def rclone(self, *args, output=subprocess.PIPE):
        # Пароль отсутствует в argv и не передаётся docker/age.
        return self.runner(['/usr/bin/rclone', '--config', '/dev/null', '--contimeout', '30s',
                            '--timeout', '2m', '--retries', '2', '--low-level-retries', '3',
                            *args], env=self.remote_env, output=output)

    def remote_path(self, name):
        require('/' not in name and name not in ('', '.', '..'), 'Некорректное имя архива')
        return self.remote + '/' + name

    def run(self, now=None):
        now = time.time() if now is None else now
        trusted(self.directory, secret=True)
        trusted(self.recipient, secret=True)
        stamp = datetime.datetime.fromtimestamp(now, datetime.timezone.utc).strftime('%Y%m%dT%H%M%SZ')
        name = f'nightly-{self.stand}-{stamp}-{uuid.uuid4().hex}.dump.age'
        target = self.directory / name
        with tempfile.TemporaryDirectory(prefix='.pending-', dir=self.directory) as pending:
            pending = Path(pending)
            # Сеть работает вне deploy.lock: монитор и деплой продолжают работу.
            with lock(self.root / 'deploy.lock'):
                self.dumper(pending / 'dump.age', self.recipient, self.stand)
            os.replace(pending / 'dump.age', target)
            digest = checksum(target)
            marker = name + '.sha256'
            atomic_write(self.directory / marker, digest + '  ' + name + '\n')
            staging = self.remote_path(name + '.uploading')
            self.rclone('mkdir', self.remote)
            self.rclone('copyto', str(target), staging)
            self.rclone('moveto', staging, self.remote_path(name))
            # Полное обратное скачивание, а не только проверка размера WebDAV.
            with (pending / 'download.age').open('xb') as output:
                self.rclone('cat', self.remote_path(name), output=output)
            require(checksum(pending / 'download.age') == digest, 'SHA-256 облачной копии не совпал')
            self.rclone('copyto', str(self.directory / marker), self.remote_path(marker))
            entries = json.loads(self.rclone('lsjson', self.remote, '--files-only'))
            require(isinstance(entries, list), 'Неожиданный список облачных файлов')
            names = []
            for entry in entries:
                require(isinstance(entry, dict) and isinstance(entry.get('Name'), str),
                        'Некорректная запись облачного списка')
                if not entry.get('IsDir', True) and entry.get('Size', 0) > 0:
                    names.append(entry['Name'])
            for old in obsolete(completed_archives(names, self.stand, now), name, REMOTE_KEEP):
                # Сначала квитанция: прерванная очистка оставит неподтверждённый архив.
                self.rclone('deletefile', self.remote_path(old + '.sha256'))
                self.rclone('deletefile', self.remote_path(old))
            local = completed_archives((p.name for p in self.directory.iterdir()), self.stand, now)
            for old in obsolete(local, name, LOCAL_KEEP):
                trusted(self.directory / (old + '.sha256'), secret=True).unlink()
                trusted(self.directory / old, secret=True).unlink()
        # Монитор получает отметку после проверки, ротации и удаления временных файлов.
        atomic_write(self.directory / 'last-success', str(int(time.time())) + '\n')
        return name


def main():
    os.umask(0o077)
    signal.signal(signal.SIGTERM, interrupted)
    try:
        trusted(ROOT, secret=True)
        trusted(ROOT / 'backup.env', secret=True)
        with lock(ROOT / 'backup.lock', create=True):
            name = Backup(ROOT, os.environ).run()
        print('Бэкап проверен: ' + name, flush=True)
    except (BackupError, OSError, ValueError, TypeError):
        print('Бэкап не завершён; отметка успеха не обновлена. Проверь конфигурацию, БД и WebDAV.',
              file=sys.stderr, flush=True)
        return 1
    return 0


def interrupted(*_):
    raise BackupError('Работа прервана')


if __name__ == '__main__':
    sys.exit(main())
