#!/usr/bin/env bash
# Builds the application and runs it on http://127.0.0.1:8080 until you stop it with Ctrl+C.
set -euo pipefail
. "$(dirname "$0")/common.sh"

require_java_25
(cd "$ROOT/backend" && ./mvnw -B -q -DskipTests package)
load_env
# The application must not hold passwords that could change the ledger's protection.
unset POSTGRES_PASSWORD LEDGERFLOW_OWNER_PASSWORD
exec "$(java_command)" -jar "$JAR"
