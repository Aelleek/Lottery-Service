#!/usr/bin/env bash
# 개인 사용 릴리스의 매일 백업(docs/11-personal-release.md 8절).
# DB 덤프와 삭제 기록(journal)을 한 묶음으로 BACKUP_DIR에 두고 7일치만 남긴다.
# 서버의 cron에 매일 04:30으로 건다. 예:
#   30 4 * * * cd /srv/lottery-service && scripts/personal/backup.sh >> /var/log/lottery-backup.log 2>&1
set -euo pipefail

cd "$(dirname "$0")/../.."
ENV_FILE="${ENV_FILE:-.env.personal}"
COMPOSE=(docker compose --env-file "$ENV_FILE" -f docker-compose.personal.yml)
# shellcheck disable=SC1090
set -a; source "$ENV_FILE"; set +a
: "${BACKUP_DIR:?BACKUP_DIR is required}"
KEEP_DAYS="${KEEP_DAYS:-7}"
if ! [[ "$KEEP_DAYS" =~ ^[1-9][0-9]*$ ]]; then
  echo "KEEP_DAYS must be a positive integer" >&2
  exit 1
fi

stamp="$(TZ=Asia/Seoul date +%Y%m%d-%H%M%S)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
umask 077
mkdir -p "$BACKUP_DIR"

"${COMPOSE[@]}" exec -T -e MYSQL_PWD="$MYSQL_PASSWORD" mysql \
  mysqldump --single-transaction --routines --triggers --no-tablespaces \
  -u"$MYSQL_USER" "$MYSQL_DATABASE" > "$work/db.sql"
"${COMPOSE[@]}" exec -T app sh -c 'cd /data/journal && tar -cf - .' > "$work/journal.tar"

tar -C "$work" -czf "$BACKUP_DIR/lottery-$stamp.tar.gz.part" db.sql journal.tar
mv "$BACKUP_DIR/lottery-$stamp.tar.gz.part" "$BACKUP_DIR/lottery-$stamp.tar.gz"
find "$BACKUP_DIR" -maxdepth 1 -name 'lottery-*.tar.gz' -mtime +"$((KEEP_DAYS - 1))" -delete
echo "backup written: $BACKUP_DIR/lottery-$stamp.tar.gz"
