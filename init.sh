#!/usr/bin/env bash
# Prepares a checkout: tools, secrets, database, build, and one start of the application to prove it works.
# Safe to run again. It never changes a value that is already in .env.
set -euo pipefail
. "$(dirname "$0")/scripts/common.sh"
cd "$ROOT"

echo "== Tools"
for tool in git docker jq curl openssl python3; do
  command -v "$tool" >/dev/null || fail "$tool is not installed."
done
require_java_25
require_docker
echo "ok"

echo "== Secrets (.env)"
[ -f .env ] || (umask 077 && : >.env)
add_if_missing() {
  if ! grep -q "^$1=" .env; then
    printf '%s=%s\n' "$1" "$2" >>.env
    echo "added $1"
  fi
}
random_secret() { openssl rand -hex 24; }
add_if_missing POSTGRES_PASSWORD "$(random_secret)"
add_if_missing LEDGERFLOW_OWNER_PASSWORD "$(random_secret)"
add_if_missing LEDGERFLOW_APP_PASSWORD "$(random_secret)"
add_if_missing LEDGERFLOW_OPERATOR_PASSWORD "$(random_secret)"
add_if_missing LEDGERFLOW_SIMPAY_WEBHOOK_SECRETS "whsec_$(openssl rand -base64 32)"
add_if_missing LEDGERFLOW_MERCHANT_WEBHOOK_SECRET "whsec_$(openssl rand -base64 32)"
add_if_missing LEDGERFLOW_MERCHANT_URL "http://127.0.0.1:8090/notifications"
add_if_missing LEDGERFLOW_DB_URL "jdbc:postgresql://127.0.0.1:55432/ledgerflow"
git check-ignore -q .env || fail ".env is not ignored by git. Stop and fix .gitignore."
echo "ok"

echo "== PostgreSQL"
docker compose up --detach --wait

echo "== Migrations"
./scripts/migrate.sh

echo "== Start the application once"
if curl -s -o /dev/null http://127.0.0.1:8080/; then
  fail "Something already answers on 127.0.0.1:8080. Stop it and run ./init.sh again."
fi
log=$(mktemp)
./scripts/run-app.sh >"$log" 2>&1 &
app=$!
trap 'kill "$app" 2>/dev/null || true' EXIT
for _ in $(seq 1 90); do
  kill -0 "$app" 2>/dev/null || break
  if curl -fs http://127.0.0.1:8080/actuator/health 2>/dev/null | jq -e '.status == "UP"' >/dev/null 2>&1; then
    kill "$app"
    wait "$app" 2>/dev/null || true
    trap - EXIT
    rm -f "$log"
    echo "healthy"
    echo
    echo "Ready. Next:"
    echo "  ./scripts/run-app.sh       run the application"
    echo "  ./scripts/demo.sh          play a difficult payment against it"
    echo "  ./scripts/verify.sh full   run all checks"
    exit 0
  fi
  sleep 1
done
tail -n 40 "$log" >&2
fail "The application did not become healthy. Full log: $log"
