#!/usr/bin/env bash
# P14 gate stack: REAL local Zer0 (built from ../zer0) + FAKE inbox0 MCP server + account0 backend, on gate-only ports
# (Zer0 8094, fake inbox0 8097, account0 8796; UI 3796 is started by gate-p14.sh). Never touches the user's dev servers
# (8710/3710, 8090, 8001/3000) or gate-p12 (8799/3799), and never reads ../zer0/.env (Zer0 runs from a temp cwd with a
# clean environment).
#
# Sourced by scripts/gate-p14.sh (functions p14_start / p14_stop), or run directly for manual poking:
#   ./scripts/p14/start-stack.sh          # starts everything, prints the URLs, Ctrl-C stops and drops zer0_p14
# Knobs: P14_SKIP_ZER0_BUILD=1 (reuse ../zer0/target/zer0-*.jar), P14_SKIP_ACCOUNT0_BUILD=1 (reuse the bootJar),
#        P14_PG_HOST (127.0.0.1), P14_PG_PORT (5432), P14_FAKE_PAGE_SIZE (100).
# State (keys, secrets, logs, PIDs) lives in $P14_DIR (mktemp, mode 700); secrets are never printed.

P14_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
P14_ZER0_REPO="${P14_ZER0_REPO:-$(cd "$P14_ROOT/../zer0" 2>/dev/null && pwd)}"
P14_ZER0_PORT=8094
P14_INBOX0_PORT=8097
P14_ACCOUNT0_PORT=8796
P14_UI_PORT=3796
P14_ZER0_URL="http://127.0.0.1:$P14_ZER0_PORT"
P14_INBOX0_URL="http://127.0.0.1:$P14_INBOX0_PORT"
P14_ACCOUNT0_URL="http://127.0.0.1:$P14_ACCOUNT0_PORT"
P14_UI_URL="http://127.0.0.1:$P14_UI_PORT"
P14_DB=zer0_p14
P14_PG_HOST="${P14_PG_HOST:-127.0.0.1}"
P14_PG_PORT="${P14_PG_PORT:-5432}"
P14_KID=p14-gate
P14_PIDS=()

p14_log() { echo "[p14] $*"; }
p14_die() { echo "FAIL: $*" >&2; return 1; }

p14_port_free() {
  ! (exec 3<>"/dev/tcp/127.0.0.1/$1") 2>/dev/null
}

p14_wait_http() { # url seconds logfile label
  local i
  for i in $(seq 1 "$2"); do curl -sf -o /dev/null "$1" && return 0; sleep 1; done
  tail -60 "$3" >&2 || true
  p14_die "$4 did not come up at $1 within $2 s"
}

p14_psql() { psql -X -q -v ON_ERROR_STOP=1 -h "$P14_PG_HOST" -p "$P14_PG_PORT" -d "$P14_DB" "$@"; }

p14_secrets() {
  P14_DIR="${P14_DIR:-$(mktemp -d "${TMPDIR:-/tmp}/account0-p14.XXXXXX")}"
  chmod 700 "$P14_DIR"
  mkdir -p "$P14_DIR/zer0-cwd" "$P14_DIR/account0-data/inbox"
  openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$P14_DIR/zer0-signing.pem" 2>/dev/null \
    || p14_die "openssl genpkey" || return 1
  chmod 600 "$P14_DIR/zer0-signing.pem"
  umask 077
  cat > "$P14_DIR/secrets.env" <<EOF
P14_OIDC_SECRET_ACCOUNT0=$(openssl rand -hex 32)
P14_OIDC_SECRET_INBOX0=$(openssl rand -hex 32)
P14_ACCOUNT0_MCP_TOKEN=$(openssl rand -hex 32)
P14_INBOX0_TOKEN_ACCOUNT0=$(openssl rand -hex 32)
P14_INBOX0_TOKEN_ZER0=$(openssl rand -hex 32)
EOF
  umask 022
  # shellcheck disable=SC1091
  source "$P14_DIR/secrets.env"
}

p14_build() {
  [ -n "$P14_ZER0_REPO" ] && [ -x "$P14_ZER0_REPO/mvnw" ] || { p14_die "../zer0 not found next to account0"; return 1; }
  ls "$P14_ZER0_REPO"/src/main/resources/db/migration/V7__*.sql >/dev/null 2>&1 \
    || { p14_die "zer0 has no V7 migration (agent links / token exchange) yet"; return 1; }
  if [ "${P14_SKIP_ZER0_BUILD:-}" != "1" ]; then
    # Built from a private copy of pom/mvnw/src (never ../zer0/target, never ../zer0/.env), so a zer0 build or test
    # running in that tree at the same time is not disturbed.
    p14_log "building zer0 jar (./mvnw -q -DskipTests package on a copy of $P14_ZER0_REPO)"
    mkdir -p "$P14_DIR/zer0-src"
    cp -R "$P14_ZER0_REPO/pom.xml" "$P14_ZER0_REPO/mvnw" "$P14_ZER0_REPO/.mvn" "$P14_ZER0_REPO/src" "$P14_DIR/zer0-src/"
    (cd "$P14_DIR/zer0-src" && ./mvnw -q -DskipTests package) > "$P14_DIR/zer0-build.log" 2>&1 \
      || { tail -40 "$P14_DIR/zer0-build.log" >&2; p14_die "zer0 build"; return 1; }
    P14_ZER0_JAR="$(ls -t "$P14_DIR"/zer0-src/target/zer0-*.jar 2>/dev/null | grep -v -e '-plain' -e '\.original' | head -1)"
  else
    P14_ZER0_JAR="$(ls -t "$P14_ZER0_REPO"/target/zer0-*.jar 2>/dev/null | grep -v -e '-plain' -e '\.original' | head -1)"
  fi
  [ -f "$P14_ZER0_JAR" ] || { p14_die "no zer0 jar built"; return 1; }
  if [ "${P14_SKIP_ACCOUNT0_BUILD:-}" != "1" ]; then
    p14_log "building account0 bootJar"
    (cd "$P14_ROOT/backend" && ./gradlew -q bootJar) > "$P14_DIR/account0-build.log" 2>&1 \
      || { tail -40 "$P14_DIR/account0-build.log" >&2; p14_die "account0 bootJar"; return 1; }
  fi
  P14_ACCOUNT0_JAR="$P14_ROOT/backend/build/libs/account0-0.1.0.jar"
  [ -f "$P14_ACCOUNT0_JAR" ] || { p14_die "no account0 jar"; return 1; }
}

p14_start_zer0() {
  dropdb --if-exists -h "$P14_PG_HOST" -p "$P14_PG_PORT" "$P14_DB" 2>/dev/null || true
  createdb -h "$P14_PG_HOST" -p "$P14_PG_PORT" "$P14_DB" || { p14_die "createdb $P14_DB (local Postgres on $P14_PG_HOST:$P14_PG_PORT, user $USER)"; return 1; }
  P14_DB_CREATED=1
  # Clean environment + temp cwd: zer0/.env (optional:file:.env) is not loaded, no ZER0_* leaks in from the shell.
  (cd "$P14_DIR/zer0-cwd" && exec env -i PATH="$PATH" HOME="$HOME" USER="$USER" LANG="${LANG:-en_US.UTF-8}" \
      ${JAVA_HOME:+JAVA_HOME="$JAVA_HOME"} \
      ZER0_PORT="$P14_ZER0_PORT" \
      ZER0_PUBLIC_URL="$P14_ZER0_URL" \
      ZER0_DATABASE_URL="jdbc:postgresql://$P14_PG_HOST:$P14_PG_PORT/$P14_DB" \
      ZER0_DATABASE_USER="$USER" \
      ZER0_SIGNING_KEY="$(cat "$P14_DIR/zer0-signing.pem")" \
      ZER0_SIGNING_KEY_ID="$P14_KID" \
      ZER0_DEFAULT_TENANT=acme \
      ZER0_OIDC_CLIENTS="account0=$P14_UI_URL/auth/zer0/callback;inbox0=$P14_INBOX0_URL/auth/zer0/callback" \
      ZER0_OIDC_SECRET_ACCOUNT0="$P14_OIDC_SECRET_ACCOUNT0" \
      ZER0_OIDC_SECRET_INBOX0="$P14_OIDC_SECRET_INBOX0" \
      ZER0_AGENT_LINK_SCOPES="inbox0=inbox0:invoices.read" \
      ZER0_MCP_SERVERS="account0=$P14_ACCOUNT0_URL/mcp,inbox0=$P14_INBOX0_URL/mcp" \
      ZER0_MCP_TOKEN_ACCOUNT0="$P14_ACCOUNT0_MCP_TOKEN" \
      ZER0_MCP_TOKEN_INBOX0="$P14_INBOX0_TOKEN_ZER0" \
      ZER0_MONTHLY_BUDGET_USD=0 \
      java -jar "$P14_ZER0_JAR") > "$P14_DIR/zer0.log" 2>&1 &
  P14_ZER0_PID=$!
  P14_PIDS+=("$P14_ZER0_PID")
  echo "$P14_ZER0_PID" >> "$P14_DIR/pids"
  p14_wait_http "$P14_ZER0_URL/health" 90 "$P14_DIR/zer0.log" "Zer0" || return 1
  curl -sf "$P14_ZER0_URL/.well-known/openid-configuration" | grep -q token-exchange \
    || p14_log "WARNING: Zer0 discovery does not list the token-exchange grant yet"
  p14_psql -f "$P14_ROOT/scripts/p14/seed-zer0.sql" > "$P14_DIR/seed.log" 2>&1 \
    || { cat "$P14_DIR/seed.log" >&2; p14_die "seed-zer0.sql"; return 1; }
  p14_log "Zer0 up on $P14_ZER0_URL (db $P14_DB seeded: tenant acme, u_gate, agent link account0->inbox0)"
}

p14_start_inbox0() {
  (exec env FAKE_INBOX0_ZER0_ISSUER="$P14_ZER0_URL" \
      FAKE_INBOX0_TOKEN_ACCOUNT0="$P14_INBOX0_TOKEN_ACCOUNT0" \
      FAKE_INBOX0_TOKEN_ZER0="$P14_INBOX0_TOKEN_ZER0" \
      FAKE_INBOX0_TENANTS=acme FAKE_INBOX0_USERS="acme:u_gate" \
      FAKE_INBOX0_GMAIL_DIR="$P14_ROOT/fixtures/gst-pack/gmail" \
      FAKE_INBOX0_PAGE_SIZE="${P14_FAKE_PAGE_SIZE:-100}" \
      node "$P14_ROOT/scripts/p14/fake_inbox0.mjs" "$P14_INBOX0_PORT") > "$P14_DIR/inbox0.log" 2>&1 &
  P14_INBOX0_PID=$!
  P14_PIDS+=("$P14_INBOX0_PID")
  echo "$P14_INBOX0_PID" >> "$P14_DIR/pids"
  p14_wait_http "$P14_INBOX0_URL/health" 20 "$P14_DIR/inbox0.log" "fake inbox0" || return 1
  p14_log "fake inbox0 up on $P14_INBOX0_URL"
}

p14_start_account0() {
  (exec env ACCOUNT0_PORT="$P14_ACCOUNT0_PORT" \
      ACCOUNT0_DATA_DIR="$P14_DIR/account0-data" ACCOUNT0_INBOX_DIR="$P14_DIR/account0-data/inbox" \
      ACCOUNT0_PUBLIC_URL="$P14_UI_URL" \
      ACCOUNT0_ZER0_ISSUER="$P14_ZER0_URL" \
      ACCOUNT0_ZER0_CLIENT_ID=account0 \
      ACCOUNT0_ZER0_CLIENT_SECRET="$P14_OIDC_SECRET_ACCOUNT0" \
      ACCOUNT0_ZER0_TENANT=acme \
      ACCOUNT0_ZER0_DEFAULT_TENANT=acme \
      ACCOUNT0_MCP_TOKEN="$P14_ACCOUNT0_MCP_TOKEN" \
      ACCOUNT0_INBOX0_MCP_URL="$P14_INBOX0_URL/mcp" \
      ACCOUNT0_INBOX0_MCP_TOKEN="$P14_INBOX0_TOKEN_ACCOUNT0" \
      java --enable-native-access=ALL-UNNAMED -jar "$P14_ACCOUNT0_JAR") > "$P14_DIR/account0.log" 2>&1 &
  P14_ACCOUNT0_PID=$!
  P14_PIDS+=("$P14_ACCOUNT0_PID")
  echo "$P14_ACCOUNT0_PID" >> "$P14_DIR/pids"
  p14_wait_http "$P14_ACCOUNT0_URL/health" 90 "$P14_DIR/account0.log" "account0 backend" || return 1
  p14_log "account0 backend up on $P14_ACCOUNT0_URL (fresh data dir $P14_DIR/account0-data)"
}

p14_start() {
  local p
  for p in $P14_ZER0_PORT $P14_INBOX0_PORT $P14_ACCOUNT0_PORT; do
    p14_port_free "$p" || { p14_die "port $p is already in use (another gate-p14 run?) — not touching it"; return 1; }
  done
  command -v psql >/dev/null && command -v createdb >/dev/null || { p14_die "psql/createdb not found (local Postgres needed)"; return 1; }
  p14_secrets || return 1
  p14_build || return 1
  p14_start_zer0 || return 1
  p14_start_inbox0 || return 1
  p14_start_account0 || return 1
  export P14_DIR P14_ZER0_URL P14_INBOX0_URL P14_ACCOUNT0_URL P14_UI_URL P14_DB P14_PG_HOST P14_PG_PORT P14_KID
}

# Kills ONLY the processes this script started (PIDs recorded at start) and drops zer0_p14.
p14_stop() {
  local p
  for p in "${P14_PIDS[@]:-}"; do
    [ -n "$p" ] && kill "$p" 2>/dev/null || true
  done
  for p in "${P14_PIDS[@]:-}"; do
    [ -n "$p" ] || continue
    for _ in 1 2 3 4 5 6 7 8 9 10; do kill -0 "$p" 2>/dev/null || break; sleep 0.5; done
    kill -9 "$p" 2>/dev/null || true
  done
  P14_PIDS=()
  if [ "${P14_DB_CREATED:-}" = "1" ]; then
    dropdb --if-exists -h "$P14_PG_HOST" -p "$P14_PG_PORT" "$P14_DB" 2>/dev/null || true
    P14_DB_CREATED=""
  fi
  if [ -n "${P14_DIR:-}" ] && [ -f "$P14_DIR/secrets.env" ]; then
    rm -f "$P14_DIR/secrets.env" "$P14_DIR/zer0-signing.pem"
  fi
  if [ -n "${P14_DIR:-}" ] && [ -d "$P14_DIR/zer0-src" ]; then rm -rf "$P14_DIR/zer0-src"; fi
}

if [ "${BASH_SOURCE[0]}" = "$0" ]; then
  set -uo pipefail
  if [ -f "$P14_ROOT/.env" ]; then set -a; source "$P14_ROOT/.env"; set +a; fi
  trap p14_stop EXIT
  trap 'exit 130' INT TERM
  p14_start || exit 1
  echo "P14 stack up. Zer0 $P14_ZER0_URL · fake inbox0 $P14_INBOX0_URL (stats /_fake/stats) · account0 $P14_ACCOUNT0_URL"
  echo "State + logs: $P14_DIR (secrets.env holds the generated tokens; deleted on stop). Ctrl-C stops everything."
  wait
fi
