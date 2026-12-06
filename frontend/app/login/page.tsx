"use client";
import { Suspense } from "react";
import { useSearchParams } from "next/navigation";
import { useMe } from "@/lib/useMe";
import { safeReturnTo, zer0LoginHref } from "@/lib/auth";

export default function LoginPage() {
  return (
    <Suspense fallback={<p className="muted">Loading…</p>}>
      <Login />
    </Suspense>
  );
}

function Login() {
  const params = useSearchParams();
  const returnTo = safeReturnTo(params.get("return_to"));
  const error = params.get("error");
  const me = useMe();

  return (
    <>
      <h1>Sign in</h1>
      <div className="card login-card" data-testid="login-card">
        {error && <div className="err login-error" data-testid="login-error">Sign-in failed: {error}</div>}

        {me === undefined && <p className="muted" data-testid="login-loading">Checking sign-in…</p>}

        {me === null && (
          <>
            <p className="err" data-testid="login-unreachable">Could not reach the Account0 server to check sign-in.</p>
            <a className="btn" data-testid="sign-in-google" href={zer0LoginHref(returnTo)}>Sign in with Google</a>
          </>
        )}

        {me && !me.zer0 && (
          <div data-testid="login-local">
            <p>Sign-in is not configured: Account0 runs in local mode (one company, no login). Set <code>ACCOUNT0_ZER0_ISSUER</code> to sign in with Google via Zer0.</p>
            <a className="btn secondary" href="/">Go to the dashboard</a>
          </div>
        )}

        {me && me.zer0 && me.signedIn && (
          <div data-testid="login-signed-in">
            <p>You are signed in as <b>{me.name || me.email}</b>{me.tenant ? <> ({me.tenant})</> : null}.</p>
            <a className="btn" href={returnTo}>Continue</a>
          </div>
        )}

        {me && me.zer0 && !me.signedIn && (
          <>
            <p>Account0 uses your Zer0 account. You will sign in with Google and come back here.</p>
            <a className="btn" data-testid="sign-in-google" href={zer0LoginHref(returnTo)}>Sign in with Google</a>
          </>
        )}
      </div>
    </>
  );
}
