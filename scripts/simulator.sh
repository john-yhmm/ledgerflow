#!/usr/bin/env bash
# Runs the simulator with the two webhook secrets from .env, and nothing else from it.
# Try: ./scripts/simulator.sh help
set -euo pipefail
. "$(dirname "$0")/common.sh"

require_java_25
load_env
exec env -i PATH="$PATH" \
  LEDGERFLOW_SIMPAY_WEBHOOK_SECRETS="$LEDGERFLOW_SIMPAY_WEBHOOK_SECRETS" \
  LEDGERFLOW_MERCHANT_WEBHOOK_SECRET="$LEDGERFLOW_MERCHANT_WEBHOOK_SECRET" \
  "$(java_command)" "$ROOT/simulator/ProviderSimulator.java" "$@"
