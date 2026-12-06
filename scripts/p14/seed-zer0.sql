-- P14 gate seed for the local Zer0 (database zer0_p14), applied by start-stack.sh after Flyway (V1..V7) ran.
-- Tenant acme, person u_gate (gate@acme.test) as owner with account0 admin + inbox0 viewer, and the agent link
-- account0 -> inbox0 with scope inbox0:invoices.read (enabled). The OIDC clients account0 and inbox0 come from
-- ZER0_OIDC_CLIENTS / ZER0_OIDC_SECRET_* at Zer0's start. Idempotent.
BEGIN;

INSERT INTO tenant (slug, name, google_domain) VALUES ('acme', 'Acme Analytics', NULL)
ON CONFLICT (slug) DO NOTHING;

INSERT INTO app_user (id, google_sub, email, name, last_login_at)
VALUES ('u_gate', 'gate-google-sub-p14', 'gate@acme.test', 'Gate Person', now())
ON CONFLICT (id) DO NOTHING;

-- owner (the trigger sets tenant.had_owner, so roles decide for acme)
INSERT INTO membership (tenant, user_id, tenant_role) VALUES ('acme', 'u_gate', 'owner')
ON CONFLICT (tenant, user_id) DO UPDATE SET tenant_role = EXCLUDED.tenant_role;

INSERT INTO agent_role (tenant, user_id, agent, role) VALUES
    ('acme', 'u_gate', 'account0', 'admin'),
    ('acme', 'u_gate', 'inbox0', 'viewer')
ON CONFLICT (tenant, user_id, agent) DO UPDATE SET role = EXCLUDED.role;

-- v1.1 (V7__agent_links.sql)
INSERT INTO agent_link (tenant, source_agent, target_agent, scopes, enabled, created_by, created_at, updated_by, updated_at)
VALUES ('acme', 'account0', 'inbox0', 'inbox0:invoices.read', true, 'u_gate', now(), 'u_gate', now())
ON CONFLICT (tenant, source_agent, target_agent)
    DO UPDATE SET scopes = EXCLUDED.scopes, enabled = true, updated_by = EXCLUDED.updated_by, updated_at = now();

COMMIT;
