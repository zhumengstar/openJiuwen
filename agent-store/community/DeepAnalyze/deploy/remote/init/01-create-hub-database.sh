#!/bin/bash
set -euo pipefail

# PostgreSQL init scripts run only when the data directory is first created.
# The installer's doctor command checks existing installations separately.
psql -v ON_ERROR_STOP=1 \
  --username "$POSTGRES_USER" \
  --dbname "$POSTGRES_DB" \
  --set=hub_database="$HUB_PG_DATABASE" \
  --set=hub_user="$HUB_PG_USER" \
  --set=hub_password="$HUB_PG_PASSWORD" <<'SQL'
SELECT format('CREATE ROLE %I LOGIN PASSWORD %L', :'hub_user', :'hub_password')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'hub_user')
\gexec

ALTER ROLE :"hub_user" WITH LOGIN PASSWORD :'hub_password';

SELECT format('CREATE DATABASE %I OWNER %I', :'hub_database', :'hub_user')
WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = :'hub_database')
\gexec

ALTER DATABASE :"hub_database" OWNER TO :"hub_user";
SQL
