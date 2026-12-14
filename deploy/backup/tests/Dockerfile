# Проверка age/rclone из Ubuntu 22.04; Docker хоста и внешние облака недоступны.
FROM ubuntu:22.04
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
    python3 age rclone systemd ca-certificates && rm -rf /var/lib/apt/lists/*
COPY deploy/backup /source/backup
COPY deploy/backup/tests/fake_docker.py /usr/bin/docker
RUN chmod 755 /usr/bin/docker && mkdir -p /opt/theseus/backup && \
    cp /source/backup/backup.py /opt/theseus/backup/backup.py && \
    chmod 700 /opt/theseus && touch /opt/theseus/backup.env
CMD ["sh", "-c", "systemd-analyze verify /source/backup/theseus-backup.service /source/backup/theseus-backup.timer && python3 -m unittest discover -s /source/backup/tests -v && python3 /source/backup/tests/check_backup_transport.py -v"]
