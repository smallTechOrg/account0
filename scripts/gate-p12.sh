#!/usr/bin/env bash
# P12 gate: GST month pack via manual upload. REAL router0 extraction (about 10 calls, a few cents) — the key comes
# from .env and is never printed. Usage: ./scripts/gate-p12.sh   (SKIP_UNIT=1 skips gradle/node tests but still builds the UI)
source "$(dirname "$0")/lib.sh"
UI_PORT=3799
NEXT_PID=""

[ "${SKIP_UNIT:-}" = "1" ] || run_unit_tests

# --- router0 key + model (presence-checked only; never echoed)
[ -n "${ACCOUNT0_LLM_API_KEY:-}" ] || fail "ACCOUNT0_LLM_API_KEY is empty: put your router0 key (r0-sk-...) in $ROOT/.env"
LLM_BASE="${ACCOUNT0_LLM_BASE_URL:-https://api.router0.smalltech.in/v1}"
LLM_MODEL="${ACCOUNT0_LLM_MODEL:-claude-sonnet-5-5}"
MODELS_JSON="$(curl -sf -H "Authorization: Bearer $ACCOUNT0_LLM_API_KEY" "${LLM_BASE%/}/models")" || fail "router0 GET /models failed (check ACCOUNT0_LLM_BASE_URL / key)"
printf '%s' "$MODELS_JSON" | WANT="$LLM_MODEL" python3 -c '
import json, os, sys
d = json.load(sys.stdin)
lst = d.get("data") if isinstance(d, dict) else d
ids = [m.get("id") if isinstance(m, dict) else m for m in (lst or [])]
sys.exit(0 if os.environ["WANT"] in ids else 1)' || fail "router0 /models does not list ACCOUNT0_LLM_MODEL ($LLM_MODEL)"
unset MODELS_JSON
pass "router0 /models lists $LLM_MODEL"

boot_backend
cleanup() {
  if [ -n "$NEXT_PID" ]; then kill "$NEXT_PID" 2>/dev/null || true; fi
  pkill -f "next start -p $UI_PORT" 2>/dev/null || true
  kill "$APP_PID" 2>/dev/null || true
}
trap cleanup EXIT

python3 "$ROOT/scripts/gate_p12.py" "$BASE" "$ROOT/fixtures/gst-pack" || { tail -40 "$GATE_DATA/app.log"; fail "P12 month pack flow"; }

# --- browser check against the gate UI build (.next-gate, proxies /api to this backend)
if [ "${SKIP_UNIT:-}" = "1" ]; then
  (cd "$ROOT/frontend" && npx next build >"$GATE_DATA/next-build.log" 2>&1) || { tail -30 "$GATE_DATA/next-build.log"; fail "frontend build for gate"; }
  pass "frontend gate build"
fi
[ -d "$ROOT/frontend/.next-gate" ] || fail "frontend/.next-gate missing (gate UI build)"
pkill -f "next start -p $UI_PORT" 2>/dev/null || true
(cd "$ROOT/frontend" && exec npx next start -p "$UI_PORT" -H 127.0.0.1 >"$GATE_DATA/next.log" 2>&1) &
NEXT_PID=$!
for i in $(seq 1 40); do curl -sf "http://127.0.0.1:$UI_PORT/health" >/dev/null 2>&1 && break; sleep 1; done
curl -sf "http://127.0.0.1:$UI_PORT/health" >/dev/null || { tail -20 "$GATE_DATA/next.log"; fail "next start on $UI_PORT did not come up"; }
pass "UI (next start) up on $UI_PORT, proxying to the gate backend"
GATE_DATA="$GATE_DATA" node "$ROOT/scripts/ui_p12.mjs" "http://127.0.0.1:$UI_PORT" "$ROOT" || fail "browser check of /gst-pack"
kill "$NEXT_PID" 2>/dev/null || true; pkill -f "next start -p $UI_PORT" 2>/dev/null || true; NEXT_PID=""

# (the LLM spend of this run was printed by gate_p12.py: "LLM spend this gate: $X (N calls)"; the UI check spends nothing)
echo "GATE P12 GREEN"
