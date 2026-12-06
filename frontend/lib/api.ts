import { authUrl, currentPath, LOCAL_ME, loginPageHref, parseMe, shouldRedirectToLogin } from "./auth";
import type { Me } from "./auth";

/** Shows an error toast (rendered by ToastHost in the layout). No-op outside the browser. */
export function toast(message: string, kind: "error" | "info" = "error") {
  if (typeof window !== "undefined") window.dispatchEvent(new CustomEvent("a0-toast", { detail: { message, kind } }));
}

/** Error thrown by api(): message is the server's plain {error} text; status is the HTTP status (0 = unreachable). */
export class ApiError extends Error {
  constructor(message: string, public status: number) { super(message); }
}

/** In Zer0 mode a 401 means the session is missing/expired: go to /login and come back here afterwards. */
function redirectToLogin(): boolean {
  if (typeof window === "undefined") return false;
  const here = currentPath(window.location);
  window.location.assign(loginPageHref(here));
  return true;
}

export type ApiOptions = { quiet?: boolean };

/** fetch + JSON with plain-text errors. Toasts errors unless quiet; on 401 redirects to /login (Zer0 mode). */
export async function api<T = any>(path: string, init?: RequestInit, opts: ApiOptions = {}): Promise<T> {
  let res: Response;
  try { res = await fetch(path, { cache: "no-store", ...init }); }
  catch {
    const m = "Cannot reach the Account0 server — is it running?";
    if (!opts.quiet) toast(m);
    throw new ApiError(m, 0);
  }
  const text = await res.text();
  let body: any = null;
  try { body = text ? JSON.parse(text) : null; } catch { body = { error: text }; }
  if (!res.ok) {
    const m = body?.error || `${res.status} ${res.statusText}`;
    if (typeof window !== "undefined" && shouldRedirectToLogin(res.status, window.location.pathname) && redirectToLogin()) {
      throw new ApiError(m, res.status);
    }
    if (!opts.quiet) toast(m);
    throw new ApiError(m, res.status);
  }
  return body as T;
}

export const jsonBody = (method: string, data: unknown): RequestInit => ({
  method,
  headers: { "content-type": "application/json" },
  body: JSON.stringify(data),
});

let mePromise: Promise<Me | null> | null = null;

/**
 * GET /api/auth/me, shared by the header and the pages (one request per page load).
 * Resolves null when the server cannot be reached; a 404 (backend without Zer0 support) is treated as local mode.
 */
export function loadMe(force = false): Promise<Me | null> {
  if (typeof window === "undefined") return Promise.resolve(null);
  if (!mePromise || force) {
    mePromise = fetch(authUrl.me(), { cache: "no-store" })
      .then(async (r) => {
        if (r.status === 404) return LOCAL_ME;
        if (!r.ok) return null;
        return parseMe(await r.json());
      })
      .catch(() => null);
  }
  return mePromise;
}
