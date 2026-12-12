#!/usr/bin/env bash
# 개인 사용 릴리스의 매일 백업(docs/11-personal-release.md 8절).
# DB 덤프와 삭제 기록(journal)을 한 묶음으로 BACKUP_DIR에 두고 7일치만 남긴다.
# 서버의 cron에 매일 04:30으로 건다. 예:
#   30 4 * * * cd /srv/lottery-service && scripts/personal/backup.sh >> /var/log/lottery-backup.log 2>&1
set -euo pipefail

cd "$(dirname "$0")/../.."
ENV_FILE="${ENV_FILE:-.env.personal}"
COMPOSE=(docker compose --env-file "$ENV_FILE" -f docker-compose.personal.yml)
# 비밀번호에 셸 특수문자가 있어도 깨지지 않게 env 파일을 셸로 읽지 않는다. DB 값은 컨테이너 안의 환경 변수를 쓴다.
env_value() {
  local v
  v="$(sed -n "s/^$1=//p" "$ENV_FILE" | tail -n 1)"
  v="${v%\"}"; v="${v#\"}"; v="${v%\'}"; v="${v#\'}"
  printf '%s' "$v"
}
BACKUP_DIR="${BACKUP_DIR:-$(env_value BACKUP_DIR)}"
: "${BACKUP_DIR:?BACKUP_DIR is required}"
KEEP_DAYS="${KEEP_DAYS:-$(env_value KEEP_DAYS)}"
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

# 로그인 세션 행은 덤프에 넣지 않는다(백업 파일로 세션 쿠키를 만들 수 없게). 복원은 세션을 모두 지우므로 쓰이지 않는다. 테이블 구조는 남긴다.
"${COMPOSE[@]}" exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysqldump \
  --single-transaction --routines --triggers --no-tablespaces \
  --ignore-table="$MYSQL_DATABASE.SPRING_SESSION_ATTRIBUTES" \
  --ignore-table="$MYSQL_DATABASE.SPRING_SESSION" \
  -u"$MYSQL_USER" "$MYSQL_DATABASE"' > "$work/db.sql"
"${COMPOSE[@]}" exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysqldump \
  --no-data --no-tablespaces -u"$MYSQL_USER" "$MYSQL_DATABASE" \
  SPRING_SESSION SPRING_SESSION_ATTRIBUTES' >> "$work/db.sql"
# 앱이 내려가 있어도 백업되게 삭제 기록 볼륨은 일회용 컨테이너로 읽는다.
"${COMPOSE[@]}" run --rm --no-deps -T --entrypoint sh app -c 'cd /data/journal && tar -cf - .' \
  > "$work/journal.tar"

tar -C "$work" -czf "$BACKUP_DIR/lottery-$stamp.tar.gz.part" db.sql journal.tar
mv "$BACKUP_DIR/lottery-$stamp.tar.gz.part" "$BACKUP_DIR/lottery-$stamp.tar.gz"
find "$BACKUP_DIR" -maxdepth 1 -name 'lottery-*.tar.gz' -mtime +"$((KEEP_DAYS - 1))" -delete
echo "backup written: $BACKUP_DIR/lottery-$stamp.tar.gz"
