#!/usr/bin/env bash
# Plays one payment with a difficult provider against the running application, and checks the result.
# Start the application first, in another terminal: ./scripts/run-app.sh
set -euo pipefail
. "$(dirname "$0")/common.sh"
cd "$ROOT"

curl -fs http://127.0.0.1:8080/actuator/health >/dev/null || fail "The application is not running. Start ./scripts/run-app.sh first."

merchant_log=$(mktemp)
./scripts/simulator.sh receive >"$merchant_log" 2>&1 &
merchant=$!
trap 'kill "$merchant" 2>/dev/null || true; rm -f "$merchant_log"' EXIT
for _ in $(seq 1 50); do grep -q '^listening' "$merchant_log" && break; sleep 0.2; done
grep -q '^listening' "$merchant_log" || fail "The simulated merchant did not start: $(cat "$merchant_log")"

held_funds() { ./scripts/api.sh GET /api/v1/ledger/trial-balance | jq '.accounts[] | select(.code == "2100") | .balanceMinor'; }

payment="pay_demo_$(date +%s)"
captured_at=$(date -u +%Y-%m-%dT%H:%M:%SZ)
before=$(held_funds)

echo "== Register an expected payment of THB 1,000.00"
id=$(./scripts/api.sh POST /api/v1/payments \
  "{\"provider\": \"simpay\", \"providerPaymentId\": \"$payment\", \"orderReference\": \"order-demo\", \"amountMinor\": 100000, \"currency\": \"THB\"}" | jq -r .id)
echo "registered $id"

echo "== The provider sends the capture three times at once, again under another id, and 'authorized' last"
./scripts/simulator.sh send captured "$payment" 100000 --at="$captured_at" --times=3
./scripts/simulator.sh send captured "$payment" 100000 --at="$captured_at"
./scripts/simulator.sh send authorized "$payment"
echo "== Somebody changes a webhook after signing, and somebody sends an old one again (both must get 401)"
for trick in --tamper --age=3600; do
  if ./scripts/simulator.sh send captured "$payment" 100000 --at="$captured_at" "$trick"; then
    fail "The application accepted a webhook with $trick."
  fi
done

for _ in $(seq 1 50); do grep -q "$id" "$merchant_log" && break; sleep 0.2; done
sleep 2 # time for anything that should not happen

status=$(./scripts/api.sh GET "/api/v1/payments/$id" | jq -r .status)
added=$(($(held_funds) - before))
notifications=$(grep -c "$id" "$merchant_log" || true)

echo "== Result"
echo "payment:           $status"
echo "added to account 2100: $added satang"
echo "notifications:     $notifications"
grep "$id" "$merchant_log" || true

[ "$status" = CAPTURED ] && [ "$added" = 100000 ] && [ "$notifications" = 1 ] || fail "Expected CAPTURED, 100000 and 1."
echo "OK: five deliveries, one capture, one entry, one notification"
