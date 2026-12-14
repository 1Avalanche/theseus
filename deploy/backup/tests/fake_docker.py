#!/usr/bin/python3
"""Тестовый источник потока для Ubuntu-контейнера без Docker socket."""

import sys

if sys.argv[1:] != ['exec', 'theseus-postgres', 'pg_dump', '--no-password', '-U', 'postgres', '-Fc', 'theseus_prod']:
    sys.exit(1)
sys.stdout.buffer.write(b'PGDMP-transport-fixture-private-data\n')
