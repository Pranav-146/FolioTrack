#!/usr/bin/env bash
# Manual concurrency check: 20 BUY orders for the same user, sent in parallel, must never overspend.
#
# LOCAL DEV DB ONLY. This registers a throwaway user and places real orders for it.
# Never point it at a shared or production environment. Not run in CI.
#
# Prerequisites: the stack is running (docker compose up -d --build), bash (Git Bash on Windows), curl.
# Usage:         scripts/concurrency-check.sh [SYMBOL]   (default: KO; BASE_URL env overrides the API)
#
# The order size is chosen from the user's live cash so only 14 of the 20 orders can be paid for.
# Expected result: every request returns 201, exactly 14 orders are FILLED and 6 REJECTED, final cash is
# start - 14 x order cost (never negative), the holding grows by 14 x quantity, 20 new orders and
# 14 new transactions. Without the row lock on the user, parallel orders could read the same balance
# and overspend.
#
# Second part (idempotency): 10 copies of ONE more order, all with the same Idempotency-Key, sent in
# parallel, like a client retrying a request that timed out. Expected: all 10 get the same 201 body, and
# exactly one new order (and at most one transaction) exists. Without the key lookup under the user lock,
# the copies would race to insert and the losers would get a 409.
set -euo pipefail

BASE_URL="${BASE_URL:-http://localhost:8080}"
SYMBOL="${1:-KO}"
ORDERS=20
AFFORDABLE=14

# Seeded users have no password and can't log in, so each run registers its own throwaway user
# (100000.00 starting cash) and sends its token on every call.
EMAIL="concurrency-check-$(date +%s)-$RANDOM@example.com"
TOKEN=$(curl -sf -X POST -H 'Content-Type: application/json' \
  -d "{\"name\":\"Concurrency check\",\"email\":\"$EMAIL\",\"password\":\"concurrency-check-password\"}" \
  "$BASE_URL/api/auth/register" | grep -o '"accessToken":"[^"]*"' | cut -d'"' -f4)
if [[ -z "$TOKEN" ]]; then
  echo "Could not register a test user at $BASE_URL/api/auth/register" >&2
  exit 1
fi
AUTH="Authorization: Bearer $TOKEN"

# Money arrives as JSON numbers with 2 decimals (NUMERIC(15,2)); bash only does integers, so work in cents.
to_cents() { local v="${1/./}"; echo $((10#$v)); }
fmt() { printf '%d.%02d' $(($1 / 100)) $(($1 % 100)); }

cash_cents() {
  to_cents "$(curl -sf -H "$AUTH" "$BASE_URL/api/me/portfolio" | grep -o '"cashBalance":[0-9.]*' | cut -d: -f2)"
}
holding_qty() {
  local q
  q=$(curl -sf -H "$AUTH" "$BASE_URL/api/me/portfolio" \
      | grep -o "\"symbol\":\"$SYMBOL\"[^}]*" | grep -o '"quantity":[0-9]*' | cut -d: -f2 || true)
  echo "${q:-0}"
}
total_elements() {
  curl -sf -H "$AUTH" "$BASE_URL/api/me/$1?size=1" | grep -o '"totalElements":[0-9]*' | cut -d: -f2
}

price=$(to_cents "$(curl -sf -H "$AUTH" "$BASE_URL/api/instruments" \
  | grep -o "\"symbol\":\"$SYMBOL\"[^}]*" | grep -o '"currentPrice":[0-9.]*' | cut -d: -f2)")
start_cash=$(cash_cents)
start_qty=$(holding_qty)
start_orders=$(total_elements orders)
start_txns=$(total_elements transactions)

qty=$((start_cash / (price * AFFORDABLE)))
if ((qty < 1)); then
  echo "Test user has too little cash ($(fmt "$start_cash")) for this check; pass a cheaper SYMBOL." >&2
  exit 1
fi
cost=$((price * qty))
expected_filled=$((start_cash / cost))
((expected_filled > ORDERS)) && expected_filled=$ORDERS

echo "Test user: cash $(fmt "$start_cash"), $SYMBOL at $(fmt "$price")"
echo "Sending $ORDERS parallel BUY $qty $SYMBOL orders ($(fmt "$cost") each)..."

out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
for i in $(seq 1 "$ORDERS"); do
  # A distinct key per order: these are 20 different orders, not retries of one
  curl -s -o "$out/$i.json" -w '%{http_code}' -X POST -H "$AUTH" -H 'Content-Type: application/json' \
    -H "Idempotency-Key: concurrency-check-$$-$i" -d "{\"symbol\":\"$SYMBOL\",\"side\":\"BUY\",\"quantity\":$qty}" \
    "$BASE_URL/api/me/orders" > "$out/$i.code" &
done
wait

# Count files, not lines: curl's -w output has no trailing newline, so concatenating them would merge lines
created=$(grep -lx 201 "$out"/*.code | wc -l || true)
filled=$(cat "$out"/*.json | grep -o '"status":"FILLED"' | wc -l)
rejected=$(cat "$out"/*.json | grep -o '"status":"REJECTED"' | wc -l)
end_cash=$(cash_cents)
end_qty=$(holding_qty)
new_orders=$(($(total_elements orders) - start_orders))
new_txns=$(($(total_elements transactions) - start_txns))

failures=0
check() {
  if [[ "$2" == "$3" ]]; then echo "  ok   $1: $2"; else echo "  FAIL $1: got $2, expected $3"; failures=$((failures + 1)); fi
}
echo "Results:"
check "HTTP 201 responses" "$created" "$ORDERS"
check "FILLED orders" "$filled" "$expected_filled"
check "REJECTED orders" "$rejected" "$((ORDERS - expected_filled))"
check "final cash" "$(fmt "$end_cash")" "$(fmt $((start_cash - expected_filled * cost)))"
check "cash is not negative" "$((end_cash >= 0))" "1"
check "$SYMBOL holding quantity" "$end_qty" "$((start_qty + expected_filled * qty))"
check "new order rows" "$new_orders" "$ORDERS"
check "new transaction rows (one per fill)" "$new_txns" "$expected_filled"

echo "Sending 10 parallel copies of SELL 1 $SYMBOL with ONE Idempotency-Key..."
KEY="concurrency-check-retry-$$-$RANDOM"
before_orders=$(total_elements orders)
before_txns=$(total_elements transactions)
mkdir "$out/same"
for i in $(seq 1 10); do
  curl -s -o "$out/same/$i.json" -w '%{http_code}' -X POST -H "$AUTH" -H 'Content-Type: application/json' \
    -H "Idempotency-Key: $KEY" -d "{\"symbol\":\"$SYMBOL\",\"side\":\"SELL\",\"quantity\":1}" \
    "$BASE_URL/api/me/orders" > "$out/same/$i.code" &
done
wait
check "same-key HTTP 201 responses" "$(grep -lx 201 "$out"/same/*.code | wc -l || true)" "10"
check "same-key distinct response bodies" "$(cat "$out"/same/*.json | sort -u | wc -l)" "1"
check "same-key new order rows" "$(($(total_elements orders) - before_orders))" "1"
check "same-key new transaction rows" "$(($(total_elements transactions) - before_txns))" "1"

if ((failures > 0)); then
  echo "FAIL: $failures check(s) failed"
  exit 1
fi
echo "PASS: $filled filled, $rejected rejected, no overspend; 10 same-key retries made 1 order"
