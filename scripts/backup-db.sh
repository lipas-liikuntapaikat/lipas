#!/bin/bash
set -euo pipefail
# Meant to be run nightly (infra/systemd/lipas-backup-db.timer). A full dump
# of the LIPAS database (pg_dump -Fc) into $BACKUP_DIR, readable by root
# only. Dumps older than $KEEP_DAYS days are deleted, and only after a dump
# has succeeded, so the newest always stays.
#
# Restore one like infra/host/migrate-import.sh restores the moved database:
# into a fresh database volume, with pg_restore.
BACKUP_DIR=${BACKUP_DIR:-/data/backups}
KEEP_DAYS=${KEEP_DAYS:-14}

cd /var/lipas
set -a
source .env.sh
set +a
umask 077
mkdir -p "$BACKUP_DIR"

name="lipas-$(date +%Y%m%d-%H%M).dump"
# Under another name until complete: a failed or cut dump never looks
# like a backup.
tmp="$BACKUP_DIR/.$name.partial"
trap 'rm -f "$tmp"' EXIT
docker compose exec -T postgres pg_dump -U "$DB_SUPERUSER" -d "$DB_NAME" -Fc > "$tmp"
mv "$tmp" "$BACKUP_DIR/$name"
echo "dumped $(du -h "$BACKUP_DIR/$name" | cut -f1) to $BACKUP_DIR/$name"

find "$BACKUP_DIR" -maxdepth 1 -name 'lipas-*.dump' -mtime +"$((KEEP_DAYS - 1))" -print -delete |
  sed 's/^/deleted /'
