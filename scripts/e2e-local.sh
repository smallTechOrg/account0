#!/usr/bin/env bash
# Wires the REAL local Zer0 + inbox0 + account0 together for the P14 end-to-end run (Google sign-in via Zer0, Collect
# month through inbox0). Secrets are random, local-only (openssl rand -hex 32) and written into the three .env files
# BY NAME; values are never printed.
#
#   ./scripts/e2e-local.sh wire           add the missing P14 settings to ../zer0/.env, ../inbox0/.env and ./.env
#   ./scripts/e2e-local.sh check          which required names are present / missing / empty (never values)
#   ./scripts/e2e-local.sh grant <email>  in the local Zer0 db: <email> gets account0 editor + inbox0 viewer in
#                                         smalltech and the agent link account0 -> inbox0 (inbox0:invoices.read) is on
#   ./scripts/e2e-local.sh help           run commands for each app and the click path
#
# Rules of `wire` (idempotent): each .env is backed up once to .env.bak-p14 (an existing backup is kept); a name is
# only ADDED when absent or empty — an existing value is never changed, except that missing `account0=…` / `inbox0=…`
# entries are appended to ZER0_MCP_SERVERS (comma-separated) and ZER0_OIDC_CLIENTS (semicolon-separated), keeping
# every existing entry. Paired secrets (same value on both sides) reuse whichever side already has a value.
# Overrides for testing: E2E_ZER0_ENV, E2E_INBOX0_ENV, E2E_ACCOUNT0_ENV (paths), E2E_TENANT (smalltech).
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export E2E_ZER0_ENV="${E2E_ZER0_ENV:-$ROOT/../zer0/.env}"
export E2E_INBOX0_ENV="${E2E_INBOX0_ENV:-$ROOT/../inbox0/.env}"
export E2E_ACCOUNT0_ENV="${E2E_ACCOUNT0_ENV:-$ROOT/.env}"
export E2E_TENANT="${E2E_TENANT:-smalltech}"

usage() { sed -n '2,20p' "$0" | sed 's/^# \{0,1\}//'; }

help_text() {
  cat <<EOF
P14 end-to-end run on your machine (real Zer0 + inbox0 + account0)

0. Once:   ./scripts/e2e-local.sh wire && ./scripts/e2e-local.sh check
           Zer0 needs a Google OAuth client (Web application) in ../zer0/.env: ZER0_GOOGLE_CLIENT_ID and
           ZER0_GOOGLE_CLIENT_SECRET, authorised redirect URI http://localhost:8090/auth/google/callback; set
           ZER0_BOOTSTRAP_OWNERS=<your Google email> so your first sign-in owns smalltech.
           inbox0 needs its Google client (AGENT_GOOGLE_CLIENT_ID/SECRET) for "Connect another mailbox" and its
           router0 key (AGENT_LLM_API_KEY); account0 needs ACCOUNT0_LLM_API_KEY.
1. Zer0    (port 8090):   cd ../zer0 && ./mvnw spring-boot:run
           Postgres database "zer0" on localhost (createdb zer0, or ZER0_AUTO_CREATE_DATABASE=true).
           Open http://localhost:8090/login and sign in with Google once.
2. Roles:  ./scripts/e2e-local.sh grant <your email>
           (or by hand: http://localhost:8090/admin/t/$E2E_TENANT -> account0 editor + inbox0 viewer;
            http://localhost:8090/admin/t/$E2E_TENANT/agent-links -> Add/Enable account0 -> inbox0, tick "inbox0:invoices.read")
3. inbox0  backend (port 8001):  cd ../inbox0 && uv run python -m src
           dashboard (port 3000): cd ../inbox0 && pnpm --dir frontend dev
           Open http://localhost:3000 -> Sign in with Google (goes through Zer0) -> Mailboxes ->
           Connect another mailbox (for invoices) -> tools@smalltech.in, then admin@smalltech.in.
           Optional: Invoice finder -> November 2026 -> Find invoices (metadata only, no documents).
4. account0 (API 8710, UI 3710): restart it so it reads the new .env (stop the running ./run.sh first), then
           cd $ROOT && ./run.sh
5. Click path: http://127.0.0.1:3710 -> Sign in with Google -> GST pack -> November 2026 -> Collect month ->
           watch "Mailboxes 2/2 · Emails … · Fetched … · Invoices …" tick up -> rows show "Gmail · tools@smalltech.in"
           with a link that opens the email. Collect month again: "Already collected N", nothing fetched.
6. Refusal: Zer0 agent-links page -> Disable account0 -> inbox0 -> Collect month in account0 shows
           "account0 is not allowed to call inbox0 in $E2E_TENANT. Ask a Zer0 admin to enable the agent link."
7. Slack (needs Zer0 reachable by Slack): "@Zer0 collect November invoices" -> Confirm.
Undo the env changes: the originals are in each .env.bak-p14.
EOF
}

run_py() {
python3 - "$@" <<'PY'
import os, re, shutil, stat, subprocess, sys, tempfile

ZER0, INBOX0, ACCOUNT0 = os.environ["E2E_ZER0_ENV"], os.environ["E2E_INBOX0_ENV"], os.environ["E2E_ACCOUNT0_ENV"]
TENANT = os.environ["E2E_TENANT"]
LABEL = {ZER0: "zer0", INBOX0: "inbox0", ACCOUNT0: "account0"}
LINE = re.compile(r"^\s*(?:export\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*=(.*)$")


class Env:
    def __init__(self, path):
        self.path = path
        self.lines = []
        if os.path.exists(path):
            with open(path, encoding="utf-8") as f:
                self.lines = f.read().splitlines()
        self.changed = []

    def _find(self, name):
        idx = None
        for i, l in enumerate(self.lines):
            m = LINE.match(l)
            if m and m.group(1) == name:
                idx = i
        return idx

    def get(self, name):
        i = self._find(name)
        if i is None:
            return None
        v = LINE.match(self.lines[i]).group(2).strip()
        if len(v) >= 2 and v[0] == v[-1] and v[0] in "\"'":
            v = v[1:-1]
        return v

    def put(self, name, value):
        """Sets name=value: replaces an existing line in place (only called for absent/empty values or list appends)."""
        i = self._find(name)
        if i is None:
            self.lines.append(f"{name}={value}")
        else:
            old = LINE.match(self.lines[i]).group(2).strip()
            q = old[0] if len(old) >= 2 and old[0] == old[-1] and old[0] in "\"'" else ""
            self.lines[i] = f"{name}={q}{value}{q}"
        self.changed.append(name)

    def add_if_absent(self, name, value):
        if self.get(name):
            return False
        self.put(name, value)
        return True

    def save(self):
        if not self.changed:
            return
        d = os.path.dirname(os.path.abspath(self.path))
        os.makedirs(d, exist_ok=True)
        if os.path.exists(self.path):
            bak = self.path + ".bak-p14"
            if not os.path.exists(bak):
                shutil.copy2(self.path, bak)
                os.chmod(bak, 0o600)
            mode = stat.S_IMODE(os.stat(self.path).st_mode)
        else:
            mode = 0o600
        fd, tmp = tempfile.mkstemp(dir=d, prefix=".env.p14.")
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            f.write("\n".join(self.lines) + "\n")  # always ends with a newline
        os.chmod(tmp, mode)
        os.replace(tmp, self.path)


def rand():
    return subprocess.run(["openssl", "rand", "-hex", "32"], check=True, capture_output=True, text=True).stdout.strip()


def entries(value, sep):
    out = []
    for e in (value or "").split(sep):
        e = e.strip()
        if e:
            out.append((e.split("=", 1)[0].strip(), e))
    return out


def append_entries(env, name, sep, wanted):
    cur = env.get(name) or ""
    have = [n for n, _ in entries(cur, sep)]
    add = [f"{n}={v}" for n, v in wanted if n not in have]
    if add:
        parts = [e for _, e in entries(cur, sep)] + add
        env.put(name, sep.join(parts))
    return add


def report(env, name, added):
    print(f"  {LABEL[env.path]:8} {name}: {'added' if added else 'kept (already set)'}")


def public(env, name, default):
    return (env.get(name) or default).rstrip("/")


def wire():
    z, i, a = Env(ZER0), Env(INBOX0), Env(ACCOUNT0)
    print("wire: writing names only, values are never printed")
    pairs = [((z, "ZER0_OIDC_SECRET_ACCOUNT0"), (a, "ACCOUNT0_ZER0_CLIENT_SECRET")),
             ((z, "ZER0_OIDC_SECRET_INBOX0"), (i, "AGENT_ZER0_CLIENT_SECRET")),
             ((z, "ZER0_MCP_TOKEN_ACCOUNT0"), (a, "ACCOUNT0_MCP_TOKEN")),
             ((z, "ZER0_MCP_TOKEN_INBOX0"), (i, "AGENT_MCP_TOKEN_ZER0")),
             ((a, "ACCOUNT0_INBOX0_MCP_TOKEN"), (i, "AGENT_MCP_TOKEN_ACCOUNT0"))]
    for (e1, n1), (e2, n2) in pairs:
        v1, v2 = e1.get(n1), e2.get(n2)
        if v1 and v2:
            if v1 != v2:
                print(f"  WARNING: {n1} ({LABEL[e1.path]}) and {n2} ({LABEL[e2.path]}) differ — left unchanged; make them equal by hand")
            report(e1, n1, False); report(e2, n2, False)
            continue
        v = v1 or v2 or rand()
        report(e1, n1, e1.add_if_absent(n1, v))
        report(e2, n2, e2.add_if_absent(n2, v))
    a_ui = public(a, "ACCOUNT0_PUBLIC_URL", "http://127.0.0.1:3710")
    i_ui = public(i, "AGENT_PUBLIC_URL", "http://localhost:3000")
    added = append_entries(z, "ZER0_OIDC_CLIENTS", ";", [("account0", a_ui + "/auth/zer0/callback"), ("inbox0", i_ui + "/auth/zer0/callback")])
    print(f"  zer0     ZER0_OIDC_CLIENTS: {'appended ' + ', '.join(e.split('=')[0] for e in added) if added else 'kept (account0 and inbox0 present)'}")
    added = append_entries(z, "ZER0_MCP_SERVERS", ",", [("account0", "http://127.0.0.1:8710/mcp"), ("inbox0", "http://127.0.0.1:8001/mcp")])
    print(f"  zer0     ZER0_MCP_SERVERS: {'appended ' + ', '.join(e.split('=')[0] for e in added) if added else 'kept (account0 and inbox0 present)'}")
    issuer = public(z, "ZER0_PUBLIC_URL", "http://localhost:8090")
    plain = [(z, "ZER0_AGENT_LINK_SCOPES", "inbox0=inbox0:invoices.read"),
             (a, "ACCOUNT0_ZER0_ISSUER", issuer), (a, "ACCOUNT0_ZER0_CLIENT_ID", "account0"),
             (a, "ACCOUNT0_ZER0_DEFAULT_TENANT", TENANT), (a, "ACCOUNT0_PUBLIC_URL", "http://127.0.0.1:3710"),
             (a, "ACCOUNT0_INBOX0_MCP_URL", "http://127.0.0.1:8001/mcp"),
             (i, "AGENT_ZER0_ISSUER", issuer), (i, "AGENT_ZER0_CLIENT_ID", "inbox0"),
             (i, "AGENT_ZER0_TENANT", TENANT), (i, "AGENT_ZER0_TENANTS", TENANT),
             (i, "AGENT_PUBLIC_URL", "http://localhost:3000")]
    for env, name, value in plain:
        report(env, name, env.add_if_absent(name, value))
    report(i, "AGENT_SECRET_KEY", i.add_if_absent("AGENT_SECRET_KEY", rand()))
    for env in (z, i, a):
        env.save()
        print(f"saved {LABEL[env.path]} env ({env.path}): {len(env.changed)} name(s) added/extended"
              + (f", backup {env.path}.bak-p14" if env.changed and os.path.exists(env.path + '.bak-p14') else ""))
    print("next: ./scripts/e2e-local.sh check   (then ./scripts/e2e-local.sh help)")


PLACEHOLDER = re.compile(r"^(x+|.*xxxxxxxx.*|changeme|<.*>)$", re.I)


def check():
    z, i, a = Env(ZER0), Env(INBOX0), Env(ACCOUNT0)
    req = {
        z: ["ZER0_GOOGLE_CLIENT_ID", "ZER0_GOOGLE_CLIENT_SECRET", "ZER0_OIDC_CLIENTS", "ZER0_OIDC_SECRET_ACCOUNT0",
            "ZER0_OIDC_SECRET_INBOX0", "ZER0_MCP_SERVERS", "ZER0_MCP_TOKEN_ACCOUNT0", "ZER0_MCP_TOKEN_INBOX0",
            "ZER0_AGENT_LINK_SCOPES"],
        i: ["AGENT_SECRET_KEY", "AGENT_LLM_API_KEY", "AGENT_GOOGLE_CLIENT_ID", "AGENT_GOOGLE_CLIENT_SECRET", "AGENT_PUBLIC_URL",
            "AGENT_ZER0_ISSUER", "AGENT_ZER0_CLIENT_ID", "AGENT_ZER0_CLIENT_SECRET", "AGENT_ZER0_TENANT", "AGENT_ZER0_TENANTS",
            "AGENT_MCP_TOKEN_ZER0", "AGENT_MCP_TOKEN_ACCOUNT0"],
        a: ["ACCOUNT0_LLM_API_KEY", "ACCOUNT0_PUBLIC_URL", "ACCOUNT0_ZER0_ISSUER", "ACCOUNT0_ZER0_CLIENT_ID",
            "ACCOUNT0_ZER0_CLIENT_SECRET", "ACCOUNT0_ZER0_DEFAULT_TENANT", "ACCOUNT0_MCP_TOKEN", "ACCOUNT0_INBOX0_MCP_URL",
            "ACCOUNT0_INBOX0_MCP_TOKEN"],
    }
    optional = {z: ["ZER0_PUBLIC_URL", "ZER0_BOOTSTRAP_OWNERS", "ZER0_SIGNING_KEY"], i: ["AGENT_GMAIL_FAKE_DIR"], a: ["ACCOUNT0_ZER0_TENANT"]}
    missing = 0
    for env, names in req.items():
        print(f"{LABEL[env.path]} ({env.path}{'' if os.path.exists(env.path) else ' — FILE MISSING'}):")
        for n in names:
            v = env.get(n)
            st = "MISSING" if v is None else "EMPTY" if v == "" else "PLACEHOLDER" if PLACEHOLDER.match(v) else "present"
            missing += st != "present"
            extra = ""
            if n in ("ZER0_OIDC_CLIENTS", "ZER0_MCP_SERVERS") and v:
                names_ = [x for x, _ in entries(v, ";" if n == "ZER0_OIDC_CLIENTS" else ",")]
                extra = " (entries: " + ", ".join(names_) + ")"
                for need in ("account0", "inbox0"):
                    if need not in names_:
                        extra += f" — no {need} entry"
                        missing += 1
            print(f"  {n}: {st}{extra}")
        for n in optional.get(env, []):
            v = env.get(n)
            print(f"  {n} (optional): {'set' if v else 'not set'}")
    print("pairs (same value on both sides):")
    for (e1, n1), (e2, n2) in [((z, "ZER0_OIDC_SECRET_ACCOUNT0"), (a, "ACCOUNT0_ZER0_CLIENT_SECRET")),
                               ((z, "ZER0_OIDC_SECRET_INBOX0"), (i, "AGENT_ZER0_CLIENT_SECRET")),
                               ((z, "ZER0_MCP_TOKEN_ACCOUNT0"), (a, "ACCOUNT0_MCP_TOKEN")),
                               ((z, "ZER0_MCP_TOKEN_INBOX0"), (i, "AGENT_MCP_TOKEN_ZER0")),
                               ((a, "ACCOUNT0_INBOX0_MCP_TOKEN"), (i, "AGENT_MCP_TOKEN_ACCOUNT0"))]:
        v1, v2 = e1.get(n1), e2.get(n2)
        st = "match" if v1 and v1 == v2 else "DIFFERENT" if v1 and v2 else "incomplete"
        missing += st != "match"
        print(f"  {n1} = {n2}: {st}")
    issuer = (z.get("ZER0_PUBLIC_URL") or "http://localhost:8090").rstrip("/")
    for env, n in ((a, "ACCOUNT0_ZER0_ISSUER"), (i, "AGENT_ZER0_ISSUER")):
        v = (env.get(n) or "").rstrip("/")
        if v and v != issuer:
            print(f"  WARNING: {n} is {v} but Zer0's issuer (ZER0_PUBLIC_URL) is {issuer}")
            missing += 1
    oc = dict(entries(z.get("ZER0_OIDC_CLIENTS"), ";"))
    for name, env, var, dflt in (("account0", a, "ACCOUNT0_PUBLIC_URL", "http://127.0.0.1:3710"), ("inbox0", i, "AGENT_PUBLIC_URL", "http://localhost:3000")):
        want = (env.get(var) or dflt).rstrip("/") + "/auth/zer0/callback"
        if name in oc and want not in oc[name].split("=", 1)[1].split():
            print(f"  WARNING: ZER0_OIDC_CLIENTS {name} does not list {want} (from {var})")
            missing += 1
    print("OK: everything P14 needs is set" if missing == 0 else f"{missing} item(s) to fix (see above)")
    return 0 if missing == 0 else 1


def grant(email):
    if not re.fullmatch(r"[^@\s']+@[^@\s']+", email or ""):
        sys.exit("usage: e2e-local.sh grant <email>")
    z = Env(ZER0)
    url = z.get("ZER0_DATABASE_URL") or "jdbc:postgresql://localhost:5432/zer0"
    m = re.match(r"jdbc:postgresql://([^:/?]+)(?::(\d+))?/([^?]+)", url)
    if not m:
        sys.exit("cannot read ZER0_DATABASE_URL (expected jdbc:postgresql://host:port/db)")
    host, port, db = m.group(1), m.group(2) or "5432", m.group(3)
    env = dict(os.environ)
    if z.get("ZER0_DATABASE_PASSWORD"):
        env["PGPASSWORD"] = z.get("ZER0_DATABASE_PASSWORD")
    user = z.get("ZER0_DATABASE_USER") or os.environ.get("USER", "")
    base = ["psql", "-X", "-q", "-At", "-v", "ON_ERROR_STOP=1", "-h", host, "-p", port, "-U", user, "-d", db,
            "-v", f"email={email}", "-v", f"tenant={TENANT}"]
    def run(sql):
        p = subprocess.run(base, input=sql, capture_output=True, text=True, env=env)
        if p.returncode != 0:
            sys.exit("psql failed: " + p.stderr.strip()[:400])
        return p.stdout.strip()
    uid = run("SELECT id FROM app_user WHERE lower(email) = lower(:'email');")
    if not uid:
        sys.exit(f"{email} has never signed in to this Zer0 (db {db} on {host}:{port}). Open http://localhost:8090/login, sign in once, then run grant again.")
    if not run("SELECT 1 FROM tenant WHERE slug = :'tenant';"):
        sys.exit(f"tenant {TENANT} does not exist in Zer0")
    out = run("""
BEGIN;
INSERT INTO membership (tenant, user_id, tenant_role)
  SELECT :'tenant', id, 'member' FROM app_user WHERE lower(email) = lower(:'email')
  ON CONFLICT (tenant, user_id) DO NOTHING;
INSERT INTO agent_role (tenant, user_id, agent, role)
  SELECT :'tenant', id, 'account0', 'editor' FROM app_user WHERE lower(email) = lower(:'email')
  ON CONFLICT (tenant, user_id, agent) DO UPDATE SET role = CASE WHEN agent_role.role = 'viewer' THEN 'editor' ELSE agent_role.role END;
INSERT INTO agent_role (tenant, user_id, agent, role)
  SELECT :'tenant', id, 'inbox0', 'viewer' FROM app_user WHERE lower(email) = lower(:'email')
  ON CONFLICT (tenant, user_id, agent) DO NOTHING;
INSERT INTO agent_link (tenant, source_agent, target_agent, scopes, enabled, created_by, updated_by)
  SELECT :'tenant', 'account0', 'inbox0', 'inbox0:invoices.read', true, id, id FROM app_user WHERE lower(email) = lower(:'email')
  ON CONFLICT (tenant, source_agent, target_agent) DO UPDATE SET enabled = true,
    scopes = CASE WHEN ' ' || agent_link.scopes || ' ' LIKE '% inbox0:invoices.read %' THEN agent_link.scopes
                  ELSE trim(agent_link.scopes || ' inbox0:invoices.read') END,
    updated_by = EXCLUDED.updated_by, updated_at = now();
COMMIT;
SELECT m.tenant_role || ' | ' || string_agg(r.agent || '=' || r.role, ', ' ORDER BY r.agent)
  FROM membership m JOIN app_user u ON u.id = m.user_id LEFT JOIN agent_role r ON r.tenant = m.tenant AND r.user_id = m.user_id
  WHERE m.tenant = :'tenant' AND lower(u.email) = lower(:'email') GROUP BY m.tenant_role;
SELECT source_agent || ' -> ' || target_agent || ' [' || scopes || '] enabled=' || enabled FROM agent_link
  WHERE tenant = :'tenant' AND source_agent = 'account0' AND target_agent = 'inbox0';
""")
    print(f"granted in {TENANT}: " + out.replace("\n", "\n  "))


cmd = sys.argv[1]
if cmd == "wire":
    wire()
elif cmd == "check":
    sys.exit(check())
elif cmd == "grant":
    grant(sys.argv[2] if len(sys.argv) > 2 else "")
PY
}

case "${1:-help}" in
  wire) run_py wire ;;
  check) run_py check ;;
  grant) run_py grant "${2:-}" ;;
  help|-h|--help) help_text ;;
  *) usage; exit 2 ;;
esac
