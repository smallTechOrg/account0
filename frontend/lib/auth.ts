// Zer0 sign-in (C18): types and pure helpers. No React/JSX here — imported by node:test.

export type Role = "viewer" | "editor" | "admin";

/** GET /api/auth/me */
export type Me = {
  zer0: boolean;
  signedIn: boolean;
  name: string | null;
  email: string | null;
  tenant: string | null;
  role: Role | null;
  canCollect: boolean;
  collectReason: string | null;
};

/** Assumed when /api/auth/me cannot be read (older backend): local single-tenant mode, no sign-in UI. */
export const LOCAL_ME: Me = {
  zer0: false, signedIn: false, name: null, email: null, tenant: null, role: "admin", canCollect: false,
  collectReason: "Collect month needs Zer0 sign-in (ACCOUNT0_ZER0_ISSUER is not set)",
};

const str = (v: unknown): string | null => (typeof v === "string" && v.trim() ? v : null);

export function parseMe(raw: unknown): Me | null {
  if (!raw || typeof raw !== "object") return null;
  const o = raw as Record<string, unknown>;
  if (typeof o.zer0 !== "boolean") return null;
  const role = str(o.role)?.toLowerCase();
  return {
    zer0: o.zer0,
    signedIn: o.signedIn === true,
    name: str(o.name),
    email: str(o.email),
    tenant: str(o.tenant),
    role: role === "viewer" || role === "editor" || role === "admin" ? role : null,
    canCollect: o.canCollect === true,
    collectReason: str(o.collectReason),
  };
}

export function roleLabel(role: Role | null | undefined): string {
  return role ? role.charAt(0).toUpperCase() + role.slice(1) : "";
}

/**
 * A return_to value is accepted only as a same-origin path: starts with "/", not "//" or "/\" (protocol-relative),
 * no control characters or whitespace, and not the login/callback pages themselves. Anything else becomes "/".
 */
export function safeReturnTo(raw: string | null | undefined): string {
  if (typeof raw !== "string" || raw.length === 0 || raw.length > 2000) return "/";
  if (!raw.startsWith("/") || raw.startsWith("//") || raw.startsWith("/\\")) return "/";
  // eslint-disable-next-line no-control-regex
  if (/[\u0000-\u001f\u007f\s\\]/.test(raw)) return "/";
  const pathOnly = raw.split(/[?#]/, 1)[0];
  if (pathOnly === "/login" || pathOnly.startsWith("/login/") || pathOnly.startsWith("/auth/")) return "/";
  return raw;
}

/** Starts Zer0 sign-in through the backend (proxied by the Next rewrite). */
export function zer0LoginHref(returnTo: string | null | undefined): string {
  return `/auth/zer0/login?return_to=${encodeURIComponent(safeReturnTo(returnTo))}`;
}

/** The account0 login page, remembering where to come back to. */
export function loginPageHref(returnTo: string | null | undefined): string {
  const r = safeReturnTo(returnTo);
  return r === "/" ? "/login" : `/login?return_to=${encodeURIComponent(r)}`;
}

export function currentPath(loc: { pathname: string; search: string }): string {
  return `${loc.pathname}${loc.search || ""}`;
}

/** Only Zer0 mode answers 401 (local mode never does), so a 401 always means "sign in". */
export function shouldRedirectToLogin(status: number, pathname: string): boolean {
  return status === 401 && !(pathname === "/login" || pathname.startsWith("/login/"));
}

export const authUrl = {
  me: () => "/api/auth/me",
  logout: () => "/api/auth/logout",
};
