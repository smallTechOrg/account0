#!/usr/bin/env bash
# Container entrypoint (Dockerfile): runs the account0 backend and the Next.js server in one Cloud Run container.
#   1. JVM (Spring Boot) on 127.0.0.1:$ACCOUNT0_PORT (8710) — application.yml binds 127.0.0.1 only.
#   2. Waits until the backend's /health is UP (migrations applied, DB reachable), at most $BACKEND_WAIT_SECONDS.
#   3. Next.js standalone server on 0.0.0.0:$PORT (8080). Cloud Run's startup probe hits $PORT, so the revision only
#      becomes ready once the backend is up.
# SIGTERM/SIGINT are forwarded to both; if either process exits, the other is stopped and the container exits.
set -uo pipefail

PORT="${PORT:-8080}"
ACCOUNT0_PORT="${ACCOUNT0_PORT:-8710}"
BACKEND_WAIT_SECONDS="${BACKEND_WAIT_SECONDS:-240}"
APP_DIR="${APP_DIR:-/app}"
export ACCOUNT0_PORT
mkdir -p "${ACCOUNT0_DATA_DIR:-/tmp/account0}" "${ACCOUNT0_INBOX_DIR:-/tmp/account0/inbox}"

JAVA_PID=""
NODE_PID=""
STOPPING=0

stop_all() {
  STOPPING=1
  for p in "$NODE_PID" "$JAVA_PID"; do
    [ -n "$p" ] && kill -TERM "$p" 2>/dev/null
  done
}
on_signal() { echo "start.sh: $1 received, stopping backend and frontend"; stop_all; }
trap 'on_signal SIGTERM' TERM
trap 'on_signal SIGINT' INT

echo "start.sh: backend on 127.0.0.1:$ACCOUNT0_PORT"
java --enable-native-access=ALL-UNNAMED -jar "$APP_DIR/account0.jar" &
JAVA_PID=$!

# Wait for /health ok (node's fetch: no curl needed in the runtime image).
deadline=$(( $(date +%s) + BACKEND_WAIT_SECONDS ))
until node -e '
  fetch(process.argv[1], { signal: AbortSignal.timeout(3000) })
    .then(r => r.ok ? r.json() : null)
    .then(b => process.exit(b && (b.status === "ok" || b.status === "UP") ? 0 : 1))
    .catch(() => process.exit(1));' "http://127.0.0.1:$ACCOUNT0_PORT/health"; do
  if [ "$STOPPING" -eq 1 ]; then wait "$JAVA_PID" 2>/dev/null; exit 0; fi
  if ! kill -0 "$JAVA_PID" 2>/dev/null; then
    wait "$JAVA_PID"; code=$?
    echo "start.sh: backend exited ($code) before it was healthy" >&2
    [ "$code" -eq 0 ] && code=1
    exit "$code"
  fi
  if [ "$(date +%s)" -ge "$deadline" ]; then
    echo "start.sh: backend not healthy after ${BACKEND_WAIT_SECONDS}s; giving up" >&2
    stop_all; wait "$JAVA_PID" 2>/dev/null; exit 1
  fi
  sleep 1
done
echo "start.sh: backend healthy; frontend on 0.0.0.0:$PORT"

cd "$APP_DIR/frontend"
HOSTNAME=0.0.0.0 PORT="$PORT" node server.js &
NODE_PID=$!

# Exit as soon as either process dies (or a signal arrives), then stop the other one.
code=0
while :; do
  wait -n "$JAVA_PID" "$NODE_PID"; code=$?
  if [ "$STOPPING" -eq 1 ]; then code=0; break; fi
  if ! kill -0 "$JAVA_PID" 2>/dev/null || ! kill -0 "$NODE_PID" 2>/dev/null; then
    echo "start.sh: a process exited ($code); stopping the other" >&2
    [ "$code" -eq 0 ] && code=1
    break
  fi
done
stop_all
wait "$JAVA_PID" 2>/dev/null
wait "$NODE_PID" 2>/dev/null
exit "$code"
