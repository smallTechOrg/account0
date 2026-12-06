#!/usr/bin/env bash
# Starts Account0: backend (Spring Boot, http://127.0.0.1:8710) + frontend (Next.js, http://127.0.0.1:3710).
# Usage: ./run.sh            (dev mode)
#        ./run.sh backend    (backend only)
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
cd "$ROOT"
if [ -f .env ]; then set -a; source ./.env; set +a; fi
mkdir -p data/inbox data/documents

# P15: local Postgres (defaults: 127.0.0.1:5432, database account0, your OS user, no SSL). Created when missing;
# Flyway migrates it when the backend starts.
export ACCOUNT0_DB_HOST="${ACCOUNT0_DB_HOST:-127.0.0.1}" ACCOUNT0_DB_PORT="${ACCOUNT0_DB_PORT:-5432}"
export ACCOUNT0_DB_NAME="${ACCOUNT0_DB_NAME:-account0}" ACCOUNT0_DB_USER="${ACCOUNT0_DB_USER:-${USER:-postgres}}"
export ACCOUNT0_DB_SSLMODE="${ACCOUNT0_DB_SSLMODE:-disable}"
if [ -n "${ACCOUNT0_DB_PASSWORD:-}" ]; then export PGPASSWORD="$ACCOUNT0_DB_PASSWORD"; fi
command -v psql >/dev/null || { echo "psql/createdb not found: install PostgreSQL (brew install postgresql@14) and start it" >&2; exit 1; }
if ! psql -h "$ACCOUNT0_DB_HOST" -p "$ACCOUNT0_DB_PORT" -U "$ACCOUNT0_DB_USER" -d "$ACCOUNT0_DB_NAME" -tAc 'SELECT 1' >/dev/null 2>&1; then
  createdb -h "$ACCOUNT0_DB_HOST" -p "$ACCOUNT0_DB_PORT" -U "$ACCOUNT0_DB_USER" "$ACCOUNT0_DB_NAME" \
    || { echo "Cannot reach or create database $ACCOUNT0_DB_NAME on $ACCOUNT0_DB_HOST:$ACCOUNT0_DB_PORT - is Postgres running?" >&2; exit 1; }
  echo "Created Postgres database $ACCOUNT0_DB_NAME (to copy your old data/account0.db: see README › Run)"
fi

pids=()
cleanup() { for p in "${pids[@]:-}"; do kill "$p" 2>/dev/null || true; done; }
trap cleanup EXIT INT TERM

(cd backend && ./gradlew -q bootJar && exec java --enable-native-access=ALL-UNNAMED -jar build/libs/account0-0.1.0.jar) &
pids+=($!)

if [ "${1:-}" != "backend" ]; then
  (cd frontend && { [ -d node_modules ] || npm install --no-audit --no-fund; } && exec npx next dev -p 3710 -H 127.0.0.1) &
  pids+=($!)
  echo "Account0: UI http://127.0.0.1:3710  API http://127.0.0.1:8710  (Ctrl-C to stop)"
fi
wait
