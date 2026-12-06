#!/usr/bin/env bash
# P15 gate (account0): Postgres + document store + container.
#   1. ./gradlew compileJava + ./gradlew test (unit tests on local Postgres, db account0_test)
#   2. boot the jar on a FRESH local Postgres database (account0_gate_<rand>) -> V1..V17 applied, /health UP, db=postgres
#   3. the P12 month-pack flow (gate_p12.py) against that Postgres-backed app with the REAL router0 key from .env
#      (about 10 LLM calls, a few cents; the key is never printed)
#   4. ./gradlew test --tests '*GcsStore*' (GcsStore against a fake GCS HTTP server)
#   5. docker build . (SKIPPED when docker is not installed)
#   6. if HOSTED_URL is set: ./scripts/smoke-hosted.sh "$HOSTED_URL"
# Usage: ./scripts/gate-p15.sh      SKIP_UNIT=1 skips step 1's full test run (compile still runs); KEEP_DB=1 keeps the gate DB;
#        GATE_PORT (default 8799) moves the gate backend. Never binds 8710/3710/8090/8001/3000.
source "$(dirname "$0")/lib.sh"
case "$GATE_PORT" in 8710|3710|8090|8001|3000) fail "GATE_PORT $GATE_PORT collides with a running dev server";; esac
# Unit tests and the P12 flow run in local single-tenant mode (no sign-in): ignore any Zer0 / inbox0 / MCP settings from .env.
unset ACCOUNT0_ZER0_ISSUER ACCOUNT0_ZER0_TENANT ACCOUNT0_INBOX0_MCP_URL ACCOUNT0_INBOX0_MCP_TOKEN ACCOUNT0_MCP_TOKEN ACCOUNT0_PUBLIC_URL

echo "== 1. compile + unit tests (local Postgres)"
(cd "$ROOT/backend" && ./gradlew -q compileJava) || fail "compileJava"; pass "compileJava"
if [ "${SKIP_UNIT:-}" = "1" ]; then echo "SKIPPED: ./gradlew test (SKIP_UNIT=1)"
else (cd "$ROOT/backend" && ./gradlew test -q) || fail "./gradlew test"; pass "./gradlew test (Postgres)"; fi

echo "== 2. boot on a fresh local Postgres database"
[ -n "${ACCOUNT0_LLM_API_KEY:-}" ] || fail "ACCOUNT0_LLM_API_KEY is empty: put your router0 key (r0-sk-...) in $ROOT/.env"
boot_backend
versions="$(gate_psql -c "SELECT string_agg(version, ',' ORDER BY installed_rank) FROM flyway_schema_history WHERE success AND version IS NOT NULL")"
[ "$versions" = "1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17" ] || fail "flyway_schema_history versions: $versions"
pass "migrations V1..V17 applied on Postgres ($GATE_DB)"
HEALTH="$(curl -sf "$BASE/health")" || fail "/health"
[ "$(echo "$HEALTH" | jqr 'd["status"]')" = "UP" ] || fail "/health not UP: $HEALTH"
[ "$(echo "$HEALTH" | jqr 'd["db"]')" = "postgres" ] || fail "/health db is not postgres: $HEALTH"
[ "$(echo "$HEALTH" | jqr 'd["schemaVersion"]')" = "17" ] || fail "/health schemaVersion is not 17: $HEALTH"
pass "/health UP, db=postgres, schemaVersion=17"

echo "== 3. P12 month-pack flow on Postgres (real router0)"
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
python3 "$ROOT/scripts/gate_p12.py" "$BASE" "$ROOT/fixtures/gst-pack" || { tail -40 "$GATE_DATA/app.log"; fail "P12 month pack flow on Postgres"; }
items="$(gate_psql -c "SELECT COUNT(*) FROM gst_pack_item")"
[ "${items:-0}" -gt 0 ] || fail "no gst_pack_item rows in $GATE_DB after the P12 flow"
pass "P12 flow on Postgres ($items pack rows in $GATE_DB)"
kill "$APP_PID" 2>/dev/null || true

echo "== 4. GcsStore test (fake GCS HTTP server)"
compgen -G "$ROOT/backend/src/test/java/com/account0/documents/GcsStore*Test.java" >/dev/null || fail "no GcsStore test found under backend/src/test/java/com/account0/documents"
(cd "$ROOT/backend" && ./gradlew test -q --tests '*GcsStore*') || fail "GcsStore test"; pass "GcsStore test"

echo "== 5. docker build"
if command -v docker >/dev/null 2>&1; then
  (cd "$ROOT" && docker build -t account0:gate-p15 .) || fail "docker build"; pass "docker build ."
else
  echo "SKIPPED: docker not installed"
fi

echo "== 6. hosted smoke"
if [ -n "${HOSTED_URL:-}" ]; then
  [ -x "$ROOT/scripts/smoke-hosted.sh" ] || fail "scripts/smoke-hosted.sh missing or not executable"
  "$ROOT/scripts/smoke-hosted.sh" "$HOSTED_URL" || fail "hosted smoke $HOSTED_URL"; pass "hosted smoke $HOSTED_URL"
else
  echo "SKIPPED: hosted smoke (set HOSTED_URL=https://account0.smalltech.in after the deploy workflow ran)"
fi

echo "GATE P15 GREEN"
