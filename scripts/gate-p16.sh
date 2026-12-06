#!/usr/bin/env bash
# P16 gate: CA share link (C20) + gap hints (C21). NO LLM spend: the month packs are seeded as rows
# (scripts/p16/seed-packs.sql) with their PDFs written into the gate data dir (scripts/p16/make_docs.py).
#   1. unit tests + UI build (SKIP_UNIT=1 skips the gradle/node tests but still builds the UI)
#   2. boot the jar on a fresh local Postgres (port 8799, ACCOUNT0_PUBLIC_URL=http://127.0.0.1:3799), seed, place files
#   3. gate_p16.py main: hints, expected docs, share links (public view/ZIP/document, access log, revoke, 404/410)
#   4. expiry: restart on the same DB/data dir with ACCOUNT0_CLOCK_OFFSET_DAYS=2 -> the 1-day link is 410, 30-day still 200
#   5. refusal: the offset with an https ACCOUNT0_PUBLIC_URL must stop startup with the AppClock message
#   6. UI: next start on 3799 (.next-gate) -> node scripts/ui_p16.mjs
# Usage: ./scripts/gate-p16.sh     KEEP_DB=1 keeps the gate DB; GATE_PORT moves the backend. Never binds 8710/3710.
source "$(dirname "$0")/lib.sh"
UI_PORT=3799
REFUSE_PORT=$((GATE_PORT - 1))
NEXT_PID=""
case "$GATE_PORT $REFUSE_PORT" in *8710*|*3710*) fail "GATE_PORT $GATE_PORT collides with a running dev server";; esac

# Local single-tenant mode (no sign-in), whatever .env says; share URLs point at the gate UI.
unset ACCOUNT0_ZER0_ISSUER ACCOUNT0_ZER0_TENANT ACCOUNT0_INBOX0_MCP_URL ACCOUNT0_INBOX0_MCP_TOKEN ACCOUNT0_MCP_TOKEN ACCOUNT0_CLOCK_OFFSET_DAYS
export ACCOUNT0_PUBLIC_URL="http://127.0.0.1:$UI_PORT"
JAR="$ROOT/backend/build/libs/account0-0.1.0.jar"

echo "== 1. unit tests + UI build"
if [ "${SKIP_UNIT:-}" = "1" ]; then
  echo "SKIPPED: ./gradlew test + npm test (SKIP_UNIT=1)"
  (cd "$ROOT/frontend" && npx next build >/tmp/account0-next-build.log 2>&1) || { tail -30 /tmp/account0-next-build.log; fail "frontend build"; }
  pass "frontend gate build"
else
  run_unit_tests
fi
[ -d "$ROOT/frontend/.next-gate" ] || fail "frontend/.next-gate missing (gate UI build)"

echo "== 2. boot on a fresh local Postgres + seed"
# No LLM call is expected from the booted app: an empty key makes any accidental call fail instead of spending.
export ACCOUNT0_LLM_API_KEY="" ACCOUNT0_ANTHROPIC_API_KEY=""
boot_backend
cleanup() {
  if [ -n "$NEXT_PID" ]; then kill "$NEXT_PID" 2>/dev/null || true; fi
  pkill -f "next start -p $UI_PORT" 2>/dev/null || true
  kill "$APP_PID" 2>/dev/null || true
  if [ -n "${REFUSE_PID:-}" ]; then kill "$REFUSE_PID" 2>/dev/null || true; fi
}
trap cleanup EXIT
TOKENS="$GATE_DATA/p16-tokens.json"

gate_psql -f "$ROOT/scripts/p16/seed-packs.sql" >"$GATE_DATA/seed.log" 2>&1 || { tail -20 "$GATE_DATA/seed.log"; fail "seed-packs.sql"; }
gate_psql -c "SELECT d.id, d.stored_path, d.filename, COALESCE(i.counterparty_name,''), COALESCE(i.invoice_no,''), COALESCE(i.invoice_date,'')
              FROM document d LEFT JOIN invoice i ON i.document_id=d.id AND i.tenant_id=d.tenant_id
              WHERE d.tenant_id=1 AND d.stored_path LIKE 'p16-doc-%' ORDER BY d.id" \
  | python3 "$ROOT/scripts/p16/make_docs.py" "$GATE_DATA/documents" >"$GATE_DATA/doc-updates.sql" || fail "writing the seeded PDFs"
gate_psql -f "$GATE_DATA/doc-updates.sql" >/dev/null || fail "storing sha256/size of the seeded PDFs"
items="$(gate_psql -c "SELECT period || ':' || count(*) FROM gst_pack_item WHERE tenant_id=1 AND status='INCLUDED' GROUP BY period ORDER BY period" | tr '\n' ' ')"
[ "$items" = "2026-08:2 2026-09:2 2026-10:6 2026-11:8 " ] || fail "seeded pack rows per month: $items"
pass "seeded tenant 1 'Acme Analytics Pvt Ltd': INCLUDED rows $items+ PDFs in $GATE_DATA/documents"

echo "== 3. hints, expected documents, share links"
python3 "$ROOT/scripts/gate_p16.py" main "$BASE" "$ACCOUNT0_PUBLIC_URL" "$TOKENS" || { tail -40 "$GATE_DATA/app.log"; fail "P16 hints/share flow"; }

echo "== 4. expiry: restart with ACCOUNT0_CLOCK_OFFSET_DAYS=2 (same DB, same data dir)"
kill "$APP_PID" 2>/dev/null || true
for _ in $(seq 1 30); do kill -0 "$APP_PID" 2>/dev/null || break; sleep 1; done
kill -0 "$APP_PID" 2>/dev/null && fail "backend did not stop"
for _ in $(seq 1 15); do curl -sf "$BASE/health" >/dev/null 2>&1 || break; sleep 1; done
ACCOUNT0_CLOCK_OFFSET_DAYS=2 ACCOUNT0_PORT=$GATE_PORT ACCOUNT0_DATA_DIR="$GATE_DATA" ACCOUNT0_INBOX_DIR="$GATE_DATA/inbox" \
  java --enable-native-access=ALL-UNNAMED -jar "$JAR" > "$GATE_DATA/app-offset.log" 2>&1 &
APP_PID=$!
for _ in $(seq 1 60); do curl -sf "$BASE/health" >/dev/null 2>&1 && break; sleep 1; done
curl -sf "$BASE/health" >/dev/null || { tail -40 "$GATE_DATA/app-offset.log"; fail "backend did not restart with ACCOUNT0_CLOCK_OFFSET_DAYS=2"; }
pass "backend restarted with ACCOUNT0_CLOCK_OFFSET_DAYS=2 on $GATE_DB"
python3 "$ROOT/scripts/gate_p16.py" expiry "$BASE" "$TOKENS" || { tail -40 "$GATE_DATA/app-offset.log"; fail "P16 expiry"; }

echo "== 5. refusal: clock offset + https public URL"
REFUSE_LOG="$GATE_DATA/app-refused.log"
ACCOUNT0_CLOCK_OFFSET_DAYS=2 ACCOUNT0_PUBLIC_URL="https://example.test" ACCOUNT0_PORT=$REFUSE_PORT ACCOUNT0_DATA_DIR="$GATE_DATA" \
  ACCOUNT0_INBOX_DIR="$GATE_DATA/inbox" java --enable-native-access=ALL-UNNAMED -jar "$JAR" > "$REFUSE_LOG" 2>&1 &
REFUSE_PID=$!
exited=""
for _ in $(seq 1 90); do
  if ! kill -0 "$REFUSE_PID" 2>/dev/null; then exited=1; break; fi
  if curl -sf "http://127.0.0.1:$REFUSE_PORT/health" >/dev/null 2>&1; then break; fi
  sleep 1
done
if [ -z "$exited" ]; then
  kill "$REFUSE_PID" 2>/dev/null || true; tail -20 "$REFUSE_LOG"
  fail "startup with ACCOUNT0_CLOCK_OFFSET_DAYS=2 and ACCOUNT0_PUBLIC_URL=https://example.test was NOT refused"
fi
set +e; wait "$REFUSE_PID"; rc=$?; set -e
REFUSE_PID=""
[ "$rc" -ne 0 ] || { tail -20 "$REFUSE_LOG"; fail "refused startup exited with status 0"; }
grep -qF "ACCOUNT0_CLOCK_OFFSET_DAYS is a test-only setting and is refused when ACCOUNT0_PUBLIC_URL is https" "$REFUSE_LOG" \
  || { tail -30 "$REFUSE_LOG"; fail "refusal message missing from the startup log"; }
pass "startup refused (exit $rc) with the AppClock message when the offset meets an https public URL"
curl -sf "$BASE/health" >/dev/null || fail "gate backend went down during the refusal check"

echo "== 6. browser: /ca/<token> and the owner panels"
pkill -f "next start -p $UI_PORT" 2>/dev/null || true
(cd "$ROOT/frontend" && exec npx next start -p "$UI_PORT" -H 127.0.0.1 >"$GATE_DATA/next.log" 2>&1) &
NEXT_PID=$!
for _ in $(seq 1 40); do curl -sf "http://127.0.0.1:$UI_PORT/health" >/dev/null 2>&1 && break; sleep 1; done
curl -sf "http://127.0.0.1:$UI_PORT/health" >/dev/null || { tail -20 "$GATE_DATA/next.log"; fail "next start on $UI_PORT did not come up"; }
pass "UI (next start) up on $UI_PORT, proxying to the gate backend"
GATE_DATA="$GATE_DATA" node "$ROOT/scripts/ui_p16.mjs" "http://127.0.0.1:$UI_PORT" "$ROOT" "$TOKENS" || fail "browser check of /ca and /gst-pack"
kill "$NEXT_PID" 2>/dev/null || true; pkill -f "next start -p $UI_PORT" 2>/dev/null || true; NEXT_PID=""

echo "== 7. no LLM spend, nothing extracted"
calls="$(gate_psql -c "SELECT count(*) FROM llm_call")"
[ "$calls" = "0" ] || fail "llm_call rows: $calls (the P16 gate must not call the LLM)"
queued="$(gate_psql -c "SELECT count(*) FROM document WHERE tenant_id=1 AND status <> 'NEEDS_REVIEW'")"
[ "$queued" = "0" ] || fail "seeded documents changed status ($queued not NEEDS_REVIEW)"
pass "0 LLM calls; seeded documents untouched"

echo "GATE P16 GREEN"
