#!/usr/bin/env bash
# account0 hosted deploy: Cloud Run service `account0` (project ai-agent-boilerplate0, us-central1) on the EXISTING
# Cloud SQL instance ai-agent-db (database `account0`, user `account0_app`) and bucket gs://account0-documents.
#
#   deploy/deploy.sh                 DRY RUN (default): prints every command, executes nothing
#   deploy/deploy.sh --apply         runs them
#   deploy/deploy.sh --step deploy   only one step (repeatable): deploy | verify
#
# Default steps: deploy verify. Everything else (service account, secrets containers, database + user, bucket, domain
# mapping, invoker allUsers, GitHub WIF) is Terraform (infra repo gcp/ai-agent-boilerplate0/product_account0.tf).
# Secrets live in Secret Manager (SECRET_ENV below: env name <- secret name, mounted with --set-secrets; only secrets
# with an enabled version are mounted; the required ones must have one). Secret VALUES are never read or printed by this script.
# Plain settings are written to a private temporary --env-vars-file (names printed, never the file); defaults below
# can be overridden from this process's environment (GitHub Actions fills them from repository variables).
set -euo pipefail

PROJECT="${PROJECT:-ai-agent-boilerplate0}"
REGION="${REGION:-us-central1}"
SERVICE="${SERVICE:-account0}"
SA="${SA:-account0-run@ai-agent-boilerplate0.iam.gserviceaccount.com}"   # reads only its own secrets + the bucket
DB_HOST="${DB_HOST:-10.110.112.7}"                                       # ai-agent-db private IP (direct VPC egress)
SERVICE_URL="${SERVICE_URL:-https://account0.smalltech.in}"              # the public domain; no run.app URL
VERSION="${ACCOUNT0_VERSION:-$(git rev-parse --short HEAD 2>/dev/null || echo dev)}"  # GET /health shows it

cd "$(dirname "$0")/.."

APPLY=0
STEPS=()
while [ $# -gt 0 ]; do
  case "$1" in
    --apply) APPLY=1 ;;
    --step) shift; STEPS+=("${1:?--step needs a name}") ;;
    -h|--help) sed -n '2,14p' "$0"; exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
  shift
done
[ ${#STEPS[@]} -eq 0 ] && STEPS=(deploy verify)

if [ "$APPLY" -eq 1 ]; then echo "# MODE: APPLY (executing)"; else echo "# MODE: DRY RUN (nothing is executed; pass --apply to run)"; fi
echo "# project=$PROJECT region=$REGION service=$SERVICE runtime-sa=$SA url=$SERVICE_URL"

run() { echo "\$ $*"; if [ "$APPLY" -eq 1 ]; then eval "$*"; fi; }
note() { echo "# $*"; }

# env name -> Secret Manager secret
SECRET_ENV=(
  "ACCOUNT0_DB_PASSWORD=account0-db-password"
  "ACCOUNT0_LLM_API_KEY=account0-llm-api-key"
  "ACCOUNT0_SECRET_KEY=account0-secret-key"
  "ACCOUNT0_ZER0_CLIENT_SECRET=account0-zer0-client-secret"
  "ACCOUNT0_MCP_TOKEN=account0-mcp-token"
  "ACCOUNT0_INBOX0_MCP_TOKEN=inbox0-mcp-token-account0"   # container owned by inbox0; account0-run has accessor
)
REQUIRED_SECRETS=(account0-db-password account0-llm-api-key account0-secret-key)
# Plain env (non-secret). Each NAME=default may be overridden by an environment variable of the same name.
DEFAULT_ENV=(
  "ACCOUNT0_LLM_BASE_URL=https://api.router0.smalltech.in/v1"
  "ACCOUNT0_LLM_MODEL=claude-sonnet-5-5"
  "ACCOUNT0_LLM_CHEAP_MODEL=claude-haiku-5-5"
  "ACCOUNT0_ZER0_ISSUER=https://zer0.smalltech.in"
  "ACCOUNT0_ZER0_CLIENT_ID=account0"
  "ACCOUNT0_ZER0_DEFAULT_TENANT=smalltech"
  "ACCOUNT0_INBOX0_MCP_URL=https://inbox0.smalltech.in/mcp"
  "ACCOUNT0_DOCUMENTS_BUCKET=account0-documents"
  "ACCOUNT0_TIMEZONE=Asia/Kolkata"
)
# Optional plain env: passed only when set in this process's environment.
OPTIONAL_ENV=(ACCOUNT0_ZER0_TENANT ACCOUNT0_LLM_MAX_PDF_PAGES ACCOUNT0_COLLECT_MAX_DOCS ACCOUNT0_COLLECT_CONCURRENCY)
# Fixed by the hosting contract (not overridable here).
FIXED_ENV=(
  "ACCOUNT0_DB_HOST=$DB_HOST"
  "ACCOUNT0_DB_PORT=5432"
  "ACCOUNT0_DB_NAME=account0"
  "ACCOUNT0_DB_USER=account0_app"
  "ACCOUNT0_DB_SSLMODE=require"
  "ACCOUNT0_PUBLIC_URL=$SERVICE_URL"
  "ACCOUNT0_UI_URL=$SERVICE_URL"
  "ACCOUNT0_DATA_DIR=/tmp/account0"
  "ACCOUNT0_INBOX_DIR=/tmp/account0/inbox"
  "ACCOUNT0_VERSION=$VERSION"
)

ENVFILE="<env-file>"
SECRETS_FLAG="<secrets>"
# A secret is ready when it has an ENABLED version (metadata only: `gcloud secrets versions list`, never a value);
# an empty Terraform container would break `gcloud run deploy --set-secrets ...:latest`. When listing versions is
# denied, fall back to `gcloud secrets describe` (existence only).
secret_ready() {
  local out
  if out="$(gcloud secrets versions list "$1" --project "$PROJECT" --filter='state=ENABLED' --limit 1 --format='value(name)' 2>/dev/null)"; then
    [ -n "$out" ]
  else
    gcloud secrets describe "$1" --project "$PROJECT" >/dev/null 2>&1
  fi
}

# --set-secrets for every ready secret (secret_ready above); names only are printed.
# Missing required secrets: error with --apply; a warning in a dry run (the plan is still printed).
make_secrets_flag() {
  local pairs=() missing=() found=() e v s
  for e in "${SECRET_ENV[@]}"; do
    v="${e%%=*}"; s="${e#*=}"
    if secret_ready "$s"; then
      pairs+=("$v=$s:latest"); found+=("$s")
    else
      note "secret $s not found or has no enabled version: $v is not mounted"
    fi
  done
  for s in "${REQUIRED_SECRETS[@]}"; do
    [[ " ${found[*]:-} " == *" $s "* ]] || missing+=("$s")
  done
  if [ ${#missing[@]} -gt 0 ]; then
    if [ "$APPLY" -eq 1 ]; then echo "ERROR: create (and set a version for) these Secret Manager secrets first: ${missing[*]}" >&2; exit 1; fi
    note "WARNING: required secrets missing: ${missing[*]} (--apply would stop here)"
  fi
  if [ ${#pairs[@]} -gt 0 ]; then SECRETS_FLAG="$(IFS=,; echo "${pairs[*]}")"; fi
  note "secrets (names only): ${SECRETS_FLAG}"
}

make_env_file() {
  ENVFILE="$(mktemp)"; chmod 600 "$ENVFILE"; trap 'rm -f "$ENVFILE"' EXIT
  OPTIONAL_NAMES="${OPTIONAL_ENV[*]}" python3 -I - "$ENVFILE" "${#DEFAULT_ENV[@]}" "${DEFAULT_ENV[@]}" "${FIXED_ENV[@]}" <<'PY'
import json, os, sys
out, ndefaults, pairs = sys.argv[1], int(sys.argv[2]), sys.argv[3:]
env = {}
for pair in pairs[:ndefaults]:            # defaults, overridable from the environment
    k, v = pair.split("=", 1)
    env[k] = os.environ.get(k) or v
for k in os.environ.get("OPTIONAL_NAMES", "").split():
    if os.environ.get(k):
        env[k] = os.environ[k]
for pair in pairs[ndefaults:]:            # fixed by the hosting contract
    k, v = pair.split("=", 1)
    env[k] = v
json.dump(env, open(out, "w"), indent=1)  # JSON is valid YAML for --env-vars-file
print("# env vars (names only): " + " ".join(sorted(env)))
PY
}

step_deploy() {
  note "step: deploy (Cloud Build from ./Dockerfile into Artifact Registry repo cloud-run-source-deploy, then Cloud Run)"
  for f in .gcloudignore .dockerignore; do
    if [ -f "$f" ] && grep -qxF '.env' "$f" && grep -qxF '.env.*' "$f" && grep -qxF '/data/' "$f" \
       && grep -qxF '*.db' "$f" && grep -qxF '*.db-shm' "$f" && grep -qxF '*.db-wal' "$f"; then
      note "ok: $f excludes .env, .env.*, /data/ and *.db / *.db-shm / *.db-wal"
    else
      echo "ERROR: $f does not exclude .env / .env.* / /data/ / *.db / *.db-shm / *.db-wal; refusing to continue" >&2; exit 1
    fi
  done
  make_secrets_flag
  make_env_file
  note "one container: Next.js on \$PORT 8080 -> Spring Boot on 127.0.0.1:8710 (deploy/start.sh); request-based billing (org policy custom.denyInstanceBilling)"
  note "and max one instance (in-process extraction/collection workers, in-memory sign-in state)"
  note "Direct VPC egress to the private Cloud SQL IP $DB_HOST: --network/--subnet default, private-ranges-only"
  run "gcloud run deploy $SERVICE --project $PROJECT --region $REGION --source . \\
    --service-account $SA \\
    --allow-unauthenticated --no-default-url --port 8080 \\
    --min-instances 0 --max-instances 1 --cpu-throttling --cpu 1 --memory 2Gi --timeout 900 --cpu-boost \\
    --network default --subnet default --vpc-egress private-ranges-only \\
    --startup-probe 'httpGet.path=/health,httpGet.port=8080,initialDelaySeconds=10,periodSeconds=10,timeoutSeconds=5,failureThreshold=20' \\
    --env-vars-file \"$ENVFILE\" --set-secrets \"$SECRETS_FLAG\""
}

step_verify() {
  note "step: verify (read-only)"
  run "curl -fsS -m 60 $SERVICE_URL/health"
  run "bash scripts/smoke-hosted.sh $SERVICE_URL"
}

for s in "${STEPS[@]}"; do
  case "$s" in
    deploy) step_deploy ;;
    verify) step_verify ;;
    *) echo "unknown step: $s" >&2; exit 2 ;;
  esac
done
note "Zer0 OIDC client 'account0' redirect URI (register in production Zer0): $SERVICE_URL/auth/zer0/callback"
note "Zer0 MCP agent: account0|$SERVICE_URL/mcp"
note "done"
