#!/usr/bin/env bash
# Calls the operator API of the running application.
#   ./scripts/api.sh GET /api/v1/ledger/trial-balance
#   ./scripts/api.sh POST /api/v1/payments '{"provider": "simpay", ...}'
set -euo pipefail
. "$(dirname "$0")/common.sh"

[ $# -ge 2 ] || { echo "usage: $0 METHOD PATH [JSON]" >&2; exit 64; }
# Without this, a "path" such as @other.example/ would send the password to another host.
case "$2" in /*) ;; *) fail "PATH must start with /" ;; esac
load_env
arguments=(--noproxy '*' --silent --show-error --fail-with-body --max-time 10 --request "$1")
[ $# -lt 3 ] || arguments+=(--header "Content-Type: application/json" --data "$3")
# The password goes through a pipe, so that it is not visible in the process list.
printf 'user = "operator:%s"\n' "$LEDGERFLOW_OPERATOR_PASSWORD" |
  curl --config - "${arguments[@]}" "http://127.0.0.1:8080$2"
