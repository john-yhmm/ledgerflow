#!/usr/bin/env bash
# Runs once, as superuser, when the PostgreSQL data directory is created.
# Used by compose.yaml and by the tests, so both have the same roles and limits.
set -euo pipefail

: "${LEDGERFLOW_OWNER_PASSWORD:?must be set}"
: "${LEDGERFLOW_APP_PASSWORD:?must be set}"

psql --no-psqlrc --set=ON_ERROR_STOP=1 --username="$POSTGRES_USER" --dbname="$POSTGRES_DB" <<'SQL'
\getenv owner_password LEDGERFLOW_OWNER_PASSWORD
\getenv app_password LEDGERFLOW_APP_PASSWORD

-- Owns the tables and runs migrations. Never used by the application.
CREATE ROLE ledgerflow_owner LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD :'owner_password';

-- The application. Migrations grant it what it needs, table by table.
CREATE ROLE ledgerflow_app LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD :'app_password';

-- PostgreSQL has no limits by default. Without them, a frozen worker would keep its row locks forever.
ALTER ROLE ledgerflow_app SET lock_timeout = '3s';
ALTER ROLE ledgerflow_app SET transaction_timeout = '15s';
ALTER ROLE ledgerflow_app SET idle_in_transaction_session_timeout = '10s';

-- By default every role may connect and create temporary tables.
REVOKE ALL ON DATABASE :"DBNAME" FROM PUBLIC;
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT CONNECT, CREATE ON DATABASE :"DBNAME" TO ledgerflow_owner;
GRANT CONNECT ON DATABASE :"DBNAME" TO ledgerflow_app;
SQL
