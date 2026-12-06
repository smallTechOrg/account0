"use client";
import { useEffect, useState } from "react";
import { usePathname } from "next/navigation";
import { useMe } from "./useMe";
import { toast } from "./api";
import { authUrl, currentPath, loginPageHref, roleLabel } from "./auth";

/**
 * Signed-in header in the side nav (C18). Zer0 mode signed in: name/email, tenant, role and Sign out.
 * Zer0 mode signed out: a Sign in link. Local mode (or me unreadable): nothing.
 */
export function AccountMenu() {
  const me = useMe();
  const pathname = usePathname();
  const [here, setHere] = useState("/");
  const [busy, setBusy] = useState(false);
  useEffect(() => { setHere(currentPath(window.location)); }, [pathname]);

  if (!me || !me.zer0) return null;
  if (!me.signedIn) {
    if (pathname === "/login") return null;
    return (
      <div className="acct" data-testid="account-menu">
        <a className="acct-signin" data-testid="sign-in-link" href={loginPageHref(here)}>Sign in</a>
      </div>
    );
  }

  const signOut = async () => {
    setBusy(true);
    try {
      const r = await fetch(authUrl.logout(), { method: "POST", cache: "no-store" });
      if (!r.ok && r.status !== 401) throw new Error(`${r.status}`);
      window.location.assign("/login");
    } catch {
      toast("Could not sign out — is the Account0 server running?");
      setBusy(false);
    }
  };

  return (
    <div className="acct" data-testid="account-menu">
      <div className="acct-name" data-testid="account-name">{me.name || me.email || "Signed in"}</div>
      {me.name && me.email && <div className="acct-small" data-testid="account-email">{me.email}</div>}
      <div className="acct-small">
        {me.tenant && <span data-testid="account-tenant">{me.tenant}</span>}
        {me.tenant && me.role && " · "}
        {me.role && <span data-testid="account-role">{roleLabel(me.role)}</span>}
      </div>
      <button className="acct-signout" data-testid="sign-out" disabled={busy} onClick={signOut}>{busy ? "Signing out…" : "Sign out"}</button>
    </div>
  );
}
