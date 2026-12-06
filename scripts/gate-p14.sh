#!/usr/bin/env bash
# P14 gate: Zer0 sign-in + token exchange + agent links, account0 MCP collect_month and the session "Collect month",
# against a REAL local Zer0 (built from ../zer0, db zer0_p14, gate signing key), a FAKE inbox0 MCP server
# (scripts/p14/fake_inbox0.mjs over fixtures/gst-pack/gmail; inbox0's own P13 server is wired later by
# scripts/e2e-local.sh) and account0 on a fresh data dir with the REAL router0 key from .env (about 6 Sonnet
# extractions, a few cents). Ports: Zer0 8094, fake inbox0 8097, account0 8796, UI 3796.
# Usage: ./scripts/gate-p14.sh     SKIP_UNIT=1 skips gradle/node tests (the UI is still built); SKIP_UI=1 skips the browser check.
GATE_PORT=8796
source "$(dirname "$0")/lib.sh"
source "$ROOT/scripts/p14/start-stack.sh"
NEXT_PID=""

cleanup() {
  if [ -n "$NEXT_PID" ]; then kill "$NEXT_PID" 2>/dev/null || true; fi
  pkill -f "next start -p $P14_UI_PORT" 2>/dev/null || true
  p14_stop
}
trap cleanup EXIT
trap 'exit 130' INT TERM

[ "${SKIP_UNIT:-}" = "1" ] || run_unit_tests

[ -n "${ACCOUNT0_LLM_API_KEY:-}" ] || fail "ACCOUNT0_LLM_API_KEY is empty: put your router0 key (r0-sk-...) in $ROOT/.env"
pass "router0 key present (not printed)"

python3 "$ROOT/scripts/p14/selftest_fake_inbox0.py" > /tmp/account0-p14-fake-selftest.log 2>&1 \
  || { tail -20 /tmp/account0-p14-fake-selftest.log; fail "fake inbox0 self-test"; }
pass "fake inbox0 self-test ($(grep -c '^PASS' /tmp/account0-p14-fake-selftest.log) checks)"

p14_start || fail "P14 stack did not start (logs in ${P14_DIR:-?})"
pass "stack up: Zer0 $P14_ZER0_URL, fake inbox0 $P14_INBOX0_URL, account0 $P14_ACCOUNT0_URL"

python3 "$ROOT/scripts/gate_p14.py" flow || { tail -40 "$P14_DIR/account0.log"; tail -15 "$P14_DIR/zer0.log"; fail "P14 collect flow"; }

if [ "${SKIP_UI:-}" != "1" ]; then
  if [ "${SKIP_UNIT:-}" = "1" ]; then
    (cd "$ROOT/frontend" && npx next build >"$P14_DIR/next-build.log" 2>&1) || { tail -30 "$P14_DIR/next-build.log"; fail "frontend build for gate"; }
    pass "frontend gate build (.next-gate -> $ACCOUNT0_BACKEND_URL)"
  fi
  [ -d "$ROOT/frontend/.next-gate" ] || fail "frontend/.next-gate missing (gate UI build)"
  (cd "$ROOT/frontend" && exec node node_modules/next/dist/bin/next start -p "$P14_UI_PORT" -H 127.0.0.1 >"$P14_DIR/next.log" 2>&1) &
  NEXT_PID=$!
  for i in $(seq 1 40); do curl -sf "$P14_UI_URL/health" >/dev/null 2>&1 && break; sleep 1; done
  curl -sf "$P14_UI_URL/health" >/dev/null || { tail -20 "$P14_DIR/next.log"; fail "next start on $P14_UI_PORT did not come up"; }
  pass "UI (next start) up on $P14_UI_PORT, proxying to the gate backend"
  node "$ROOT/scripts/ui_p14.mjs" "$P14_UI_URL" "$ROOT" "$P14_DIR" || fail "browser check of the Collect month panel"
  kill "$NEXT_PID" 2>/dev/null || true; pkill -f "next start -p $P14_UI_PORT" 2>/dev/null || true; NEXT_PID=""
fi

python3 "$ROOT/scripts/gate_p14.py" link || { tail -30 "$P14_DIR/account0.log"; tail -15 "$P14_DIR/zer0.log"; fail "P14 agent-link check"; }

# (the LLM spend was printed by gate_p14.py: "LLM spend this gate: $X (N calls)")
echo "GATE P14 GREEN"
