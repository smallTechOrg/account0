# Shared helpers for gate scripts. Boots the real backend jar on a FRESH local Postgres database (account0_gate_<rand>,
# created with createdb, dropped when the gate exits unless KEEP_DB=1) and a fresh temp data dir (fresh migration check).
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
GATE_PORT="${GATE_PORT:-8799}"
BASE="http://127.0.0.1:$GATE_PORT"
# Gate builds go to a separate dist dir and proxy to the gate backend, so a running ./run.sh UI (port 3710) is never disturbed.
export ACCOUNT0_DIST_DIR=.next-gate
export ACCOUNT0_BACKEND_URL="$BASE"
if [ -f "$ROOT/.env" ]; then set -a; source "$ROOT/.env"; set +a; fi

# Gates (unit tests + booted app) always run on the LOCAL Postgres, whatever .env says about the hosted database.
# Override with GATE_DB_HOST / GATE_DB_PORT / GATE_DB_USER / GATE_DB_PASSWORD.
export ACCOUNT0_DB_HOST="${GATE_DB_HOST:-127.0.0.1}"
export ACCOUNT0_DB_PORT="${GATE_DB_PORT:-5432}"
export ACCOUNT0_DB_USER="${GATE_DB_USER:-${USER:-postgres}}"
export ACCOUNT0_DB_PASSWORD="${GATE_DB_PASSWORD:-}"
export ACCOUNT0_DB_SSLMODE=disable
export PGPASSWORD="$ACCOUNT0_DB_PASSWORD"
# and on the local document folder (the gate data dir), never the hosted bucket
unset ACCOUNT0_DOCUMENTS_BUCKET
GATE_DB=""
gate_psql() { psql -h "$ACCOUNT0_DB_HOST" -p "$ACCOUNT0_DB_PORT" -U "$ACCOUNT0_DB_USER" -d "$GATE_DB" -v ON_ERROR_STOP=1 -tA "$@"; }

pass() { echo "PASS: $*"; }
fail() { echo "FAIL: $*" >&2; exit 1; }
assert_contains() { echo "$1" | grep -q -- "$2" || fail "expected '$2' in: ${1:0:600}"; pass "contains $2"; }
jqr() { python3 -c "import sys,json; d=json.load(sys.stdin); print(eval(sys.argv[1]))" "$1"; }

run_unit_tests() {
  (cd "$ROOT/backend" && ./gradlew test -q) || fail "backend tests"; pass "backend tests"
  (cd "$ROOT/frontend" && npm test --silent >/dev/null) || fail "frontend tests"; pass "frontend tests"
  (cd "$ROOT/frontend" && npx next build >/tmp/account0-next-build.log 2>&1) || { tail -30 /tmp/account0-next-build.log; fail "frontend build"; }; pass "frontend build"
}

# Creates the fresh gate database and exports ACCOUNT0_DB_NAME for the booted app. A watcher drops it once this gate
# process has exited (works whatever EXIT trap the gate script sets); KEEP_DB=1 keeps it for inspection.
create_gate_db() {
  command -v createdb >/dev/null || fail "createdb not found: install PostgreSQL client tools (brew install postgresql@14)"
  GATE_DB="account0_gate_$(date +%s)_$RANDOM"
  createdb -h "$ACCOUNT0_DB_HOST" -p "$ACCOUNT0_DB_PORT" -U "$ACCOUNT0_DB_USER" "$GATE_DB" || fail "createdb $GATE_DB on $ACCOUNT0_DB_HOST:$ACCOUNT0_DB_PORT"
  export ACCOUNT0_DB_NAME="$GATE_DB"
  if [ "${KEEP_DB:-}" = "1" ]; then
    echo "NOTE: KEEP_DB=1 - gate database $GATE_DB is kept (dropdb $GATE_DB when done)"
  else
    local owner=$$
    ( trap '' HUP INT TERM
      while kill -0 "$owner" 2>/dev/null; do sleep 1; done
      sleep 1
      dropdb --if-exists --force -h "$ACCOUNT0_DB_HOST" -p "$ACCOUNT0_DB_PORT" -U "$ACCOUNT0_DB_USER" "$GATE_DB" ) >/dev/null 2>&1 &
    disown $! 2>/dev/null || true
  fi
  pass "fresh Postgres database $GATE_DB on $ACCOUNT0_DB_HOST:$ACCOUNT0_DB_PORT"
}

boot_backend() {
  (cd "$ROOT/backend" && ./gradlew -q bootJar) || fail "bootJar"
  [ -n "$GATE_DB" ] || create_gate_db
  GATE_DATA="$(mktemp -d)"
  ACCOUNT0_PORT=$GATE_PORT ACCOUNT0_DATA_DIR="$GATE_DATA" ACCOUNT0_INBOX_DIR="$GATE_DATA/inbox" \
    java --enable-native-access=ALL-UNNAMED -jar "$ROOT/backend/build/libs/account0-0.1.0.jar" > "$GATE_DATA/app.log" 2>&1 &
  APP_PID=$!
  trap 'kill $APP_PID 2>/dev/null || true' EXIT
  for i in $(seq 1 60); do curl -sf "$BASE/health" >/dev/null 2>&1 && break; sleep 1; done
  curl -sf "$BASE/health" >/dev/null || { tail -40 "$GATE_DATA/app.log"; fail "backend did not boot"; }
  pass "backend booted on fresh Postgres database $GATE_DB (data dir $GATE_DATA)"
}

# Every gate gets its own fresh database up front, so nothing a gate starts (boot_backend, p14/start-stack.sh, ...)
# can fall back to the developer's real "account0" database.
create_gate_db
