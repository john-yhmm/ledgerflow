#!/usr/bin/env bash
# Runs the database migrations as ledgerflow_owner. The application never does this: see ADR 0010.
set -euo pipefail
. "$(dirname "$0")/common.sh"

require_java_25
require_application_stopped
load_env
# Through the environment, so that the password is not visible in the process list.
export FLYWAY_URL="$LEDGERFLOW_DB_URL" FLYWAY_USER=ledgerflow_owner FLYWAY_PASSWORD="$LEDGERFLOW_OWNER_PASSWORD"
cd "$ROOT/backend"
./mvnw -B -q flyway:migrate
./mvnw -B flyway:info | grep '^|' || true
