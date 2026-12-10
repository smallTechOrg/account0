#!/usr/bin/env bash
# Read-only smoke test of a hosted account0 (P15 gate): scripts/smoke-hosted.sh <base-url>
#   e.g. scripts/smoke-hosted.sh https://account0.smalltech.in
# Checks: /health ok with db=postgres; POST /mcp without a bearer -> 401; /auth/zer0/login -> 302 whose Location
# starts with the production Zer0 issuer (ZER0_ISSUER, default https://zer0.smalltech.in). Exits non-zero on failure.
# Sends no credentials and changes nothing (the login request only creates short-lived in-memory sign-in state).
set -euo pipefail

BASE="${1:?usage: scripts/smoke-hosted.sh <base-url>}"
BASE="${BASE%/}"
ZER0_ISSUER="${ZER0_ISSUER:-https://zer0.smalltech.in}"
ZER0_ISSUER="${ZER0_ISSUER%/}"
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
failures=0

pass() { echo "PASS: $*"; }
fail() { echo "FAIL: $*" >&2; failures=$((failures + 1)); }

# 1. /health ok with db=postgres
code="$(curl -sS -m 60 -o "$TMP/health" -w '%{http_code}' "$BASE/health" || echo 000)"
if [ "$code" = 200 ] && python3 -I -c '
import json, sys
d = json.load(open(sys.argv[1]))
sys.exit(0 if d.get("status") == "ok" and d.get("version") and d.get("db") == "postgres" else 1)' "$TMP/health" 2>/dev/null; then
  pass "/health ok, db=postgres ($(python3 -I -c 'import json,sys; d=json.load(open(sys.argv[1])); print("version=%s schemaVersion=%s" % (d.get("version"), d.get("schemaVersion")))' "$TMP/health"))"
else
  fail "/health -> HTTP $code: $(head -c 300 "$TMP/health" 2>/dev/null)"
fi

# 2. POST /mcp without a bearer -> 401
code="$(curl -sS -m 60 -o "$TMP/mcp" -w '%{http_code}' -X POST -H 'Content-Type: application/json' \
  --data '{"jsonrpc":"2.0","id":1,"method":"tools/list"}' "$BASE/mcp" || echo 000)"
if [ "$code" = 401 ]; then pass "POST /mcp without bearer -> 401"; else fail "POST /mcp without bearer -> HTTP $code (want 401)"; fi

# 3. /auth/zer0/login -> 302 to the production Zer0 issuer (do not follow the redirect)
code="$(curl -sS -m 60 -o /dev/null -D "$TMP/login" -w '%{http_code}' "$BASE/auth/zer0/login" || echo 000)"
location="$(tr -d '\r' < "$TMP/login" | awk 'tolower($1) == "location:" { print $2 }' | tail -1)"
if [ "$code" = 302 ] && [[ "$location" == "$ZER0_ISSUER/"* ]]; then
  pass "/auth/zer0/login -> 302 to $ZER0_ISSUER (${location%%\?*})"
else
  fail "/auth/zer0/login -> HTTP $code, Location '${location%%\?*}' (want 302 to $ZER0_ISSUER/...)"
fi

if [ "$failures" -gt 0 ]; then echo "smoke-hosted: $failures check(s) failed for $BASE" >&2; exit 1; fi
echo "smoke-hosted: all checks passed for $BASE"
