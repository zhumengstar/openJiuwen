#!/usr/bin/env bash
# Initialize MySQL schema from sql/init_bond_all.sql
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

if [ -f "$ROOT/.env" ]; then
  set -a
  # shellcheck disable=SC1091
  . "$ROOT/.env"
  set +a
fi

DB_HOST="${DB_HOST:-127.0.0.1}"
DB_PORT="${DB_PORT:-3306}"
DB_USER="${DB_USER:?DB_USER missing in .env}"
DB_PASSWORD="${DB_PASSWORD:-}"
: "${DB_NAME:=__YOUR_DB_NAME__}"

export MYSQL_PWD="$DB_PASSWORD"
echo "==> init db (utf8mb4) user=$DB_USER host=$DB_HOST db=$DB_NAME"
mysql --default-character-set=utf8mb4 -u "$DB_USER" -h "$DB_HOST" -P "$DB_PORT" < "$ROOT/sql/init_bond_all.sql"
mysql --default-character-set=utf8mb4 -u "$DB_USER" -h "$DB_HOST" -P "$DB_PORT" "$DB_NAME" \
  -e "SELECT COUNT(*) AS room_cnt FROM bond_room WHERE status=1; SELECT room_id, room_name FROM bond_room ORDER BY room_id LIMIT 3;"
unset MYSQL_PWD
echo "==> done"
