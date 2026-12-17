#!/usr/bin/env bash
# Runs the simulator with the two webhook secrets from .env, and nothing else from it.
# Try: ./scripts/simulator.sh help
set -euo pipefail
. "$(dirname "$0")/common.sh"

require_java_25
load_env
# Not "env -i NAME=value": that would show the secrets in the process list for a moment.
unset POSTGRES_PASSWORD LEDGERFLOW_OWNER_PASSWORD LEDGERFLOW_APP_PASSWORD LEDGERFLOW_OPERATOR_PASSWORD LEDGERFLOW_DB_URL
exec "$(java_command)" "$ROOT/simulator/ProviderSimulator.java" "$@"
