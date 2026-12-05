#!/usr/bin/env bash
# 백업 묶음 하나로 DB와 삭제 기록을 되돌리고, 삭제 기록을 다시 적용한다(docs/11-personal-release.md 8절, 07 4절).
#   scripts/personal/restore.sh /srv/lottery-backup/lottery-20261206-043000.tar.gz
# 앱을 멈추고 DB를 비운 뒤 덤프를 넣고, 복원 명령(--lottery.restore.replay-journal=true)이 끝나면 앱을 다시 띄운다.
# 삭제 기록은 덮어쓰지 않는다. 백업 뒤에 생긴 탈퇴 기록을 잃지 않게, 지금 기록에 백업의 기록 중 없는 줄만 더한다.
# 복원 명령의 종료 코드가 0이 아니면 앱을 띄우지 않고 멈춘다.
set -euo pipefail

archive="${1:?usage: restore.sh <backup.tar.gz>}"
archive="$(cd "$(dirname "$archive")" && pwd)/$(basename "$archive")"
cd "$(dirname "$0")/../.."
ENV_FILE="${ENV_FILE:-.env.personal}"
COMPOSE=(docker compose --env-file "$ENV_FILE" -f docker-compose.personal.yml)
# shellcheck disable=SC1090
set -a; source "$ENV_FILE"; set +a

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
tar -C "$work" -xzf "$archive" db.sql journal.tar

"${COMPOSE[@]}" stop app
"${COMPOSE[@]}" exec -T -e MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql mysql -uroot -e \
  "DROP DATABASE IF EXISTS \`$MYSQL_DATABASE\`; CREATE DATABASE \`$MYSQL_DATABASE\`; GRANT ALL ON \`$MYSQL_DATABASE\`.* TO '$MYSQL_USER'@'%';"
"${COMPOSE[@]}" exec -T -e MYSQL_PWD="$MYSQL_PASSWORD" mysql \
  mysql -u"$MYSQL_USER" "$MYSQL_DATABASE" < "$work/db.sql"
"${COMPOSE[@]}" run --rm --no-deps -T --entrypoint sh app -c '
  set -e
  old="$(mktemp -d)"
  tar -xf - -C "$old"
  touch /data/journal/journal.jsonl
  if [ -f "$old/journal.jsonl" ]; then
    awk "!seen[\$0]++" /data/journal/journal.jsonl "$old/journal.jsonl" > /data/journal/journal.merged
    mv /data/journal/journal.merged /data/journal/journal.jsonl
  fi
  rm -rf "$old"' < "$work/journal.tar"

"${COMPOSE[@]}" run --rm --no-deps app --lottery.restore.replay-journal=true
"${COMPOSE[@]}" up -d app
echo "restored from $archive"
