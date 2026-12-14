#!/usr/bin/python3
"""Переносит проверенные WebDAV-реквизиты rclone в новый закрытый env-файл без вывода секретов."""

import argparse
import configparser
import importlib.util
import os
from pathlib import Path
import sys

SPEC = importlib.util.spec_from_file_location('backup', Path(__file__).with_name('backup.py'))
backup = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(backup)


def render(text, remote):
    config = configparser.ConfigParser(interpolation=None)
    config.read_string(text)
    backup.require(remote in config, 'Не найден WebDAV remote')
    values = config[remote]
    backup.require(values.get('type') == 'webdav' and
                   values.get('url', '').rstrip('/') == 'https://webdav.yandex.ru' and
                   values.get('vendor', 'other') == 'other' and not values.get('bearer_token'),
                   'Нужен проверенный WebDAV Яндекс.Диска с паролем приложения')
    result = ['THESEUS_BACKUP_STAND=prod']
    for source, target in (('user', 'USER'), ('pass', 'PASSWORD')):
        value = values.get(source, '')
        backup.require(value and not any(ord(char) < 32 or ord(char) == 127 for char in value),
                       'Некорректные реквизиты WebDAV')
        escaped = value.replace('\\', '\\\\').replace('"', '\\"')
        result.append(f'THESEUS_BACKUP_WEBDAV_{target}="{escaped}"')
    return '\n'.join(result) + '\n'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--rclone-config', type=Path, default=Path('/root/.config/rclone/rclone.conf'))
    parser.add_argument('--remote', default='theseus-yandex')
    parser.add_argument('--output', type=Path, default=Path('/root/theseus-backup.env'))
    args = parser.parse_args()
    created = False
    try:
        os.umask(0o077)
        backup.trusted(args.rclone_config, secret=True)
        backup.trusted(args.output.parent, secret=True)
        contents = render(args.rclone_config.read_text(), args.remote)
        with args.output.open('x') as stream:
            created = True
            stream.write(contents)
            stream.flush()
            os.fsync(stream.fileno())
        print('Создан закрытый env-файл; реквизиты не выводятся.')
        return 0
    except (backup.BackupError, OSError, ValueError, configparser.Error):
        if created:
            args.output.unlink(missing_ok=True)
        print('Env-файл не создан: проверь защищённые пути, remote и отсутствие выходного файла.', file=sys.stderr)
        return 1


if __name__ == '__main__':
    sys.exit(main())
