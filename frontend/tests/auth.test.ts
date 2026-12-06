import { test } from "node:test";
import assert from "node:assert/strict";
import { safeReturnTo, zer0LoginHref, loginPageHref, currentPath, shouldRedirectToLogin, roleLabel, parseMe, LOCAL_ME } from "../lib/auth.ts";

test("safeReturnTo keeps same-origin paths", () => {
  assert.equal(safeReturnTo("/gst-pack?period=2026-11"), "/gst-pack?period=2026-11");
  assert.equal(safeReturnTo("/"), "/");
  assert.equal(safeReturnTo("/review/12#x"), "/review/12#x");
});

test("safeReturnTo rejects open redirects and junk", () => {
  for (const bad of [
    null, undefined, "", "gst-pack", "//evil.example", "/\\evil.example", "\\\\evil", "https://evil.example/x",
    "javascript:alert(1)", " /gst-pack", "/ok\nSet-Cookie:x", "/a\u0000b", "//", "/\t/evil.example",
  ]) {
    assert.equal(safeReturnTo(bad as string | null | undefined), "/", `rejects ${JSON.stringify(bad)}`);
  }
});

test("safeReturnTo never returns to the login page itself (no loops)", () => {
  assert.equal(safeReturnTo("/login"), "/");
  assert.equal(safeReturnTo("/login?error=x"), "/");
  assert.equal(safeReturnTo("/loginhelp"), "/loginhelp");
  assert.equal(safeReturnTo("/auth/zer0/callback?code=1"), "/");
});

test("login hrefs encode the sanitised return path", () => {
  assert.equal(zer0LoginHref("/gst-pack?period=2026-11"), "/auth/zer0/login?return_to=%2Fgst-pack%3Fperiod%3D2026-11");
  assert.equal(zer0LoginHref("//evil.example"), "/auth/zer0/login?return_to=%2F");
  assert.equal(loginPageHref("/gst-pack"), "/login?return_to=%2Fgst-pack");
  assert.equal(loginPageHref("/"), "/login");
});

test("currentPath joins pathname + search", () => {
  assert.equal(currentPath({ pathname: "/gst-pack", search: "?period=2026-11" }), "/gst-pack?period=2026-11");
  assert.equal(currentPath({ pathname: "/", search: "" }), "/");
});

test("401 redirects to login except on the login page", () => {
  assert.equal(shouldRedirectToLogin(401, "/gst-pack"), true);
  assert.equal(shouldRedirectToLogin(401, "/login"), false);
  assert.equal(shouldRedirectToLogin(403, "/gst-pack"), false);
  assert.equal(shouldRedirectToLogin(200, "/gst-pack"), false);
});

test("parseMe tolerates partial payloads and rejects junk", () => {
  assert.equal(parseMe(null), null);
  assert.equal(parseMe("x"), null);
  assert.equal(parseMe({ signedIn: true }), null, "zer0 flag is required");
  const m = parseMe({ zer0: true, signedIn: true, name: "A", email: "a@x", tenant: "acme", role: "EDITOR", canCollect: true, collectReason: null });
  assert.equal(m?.role, "editor");
  const local = parseMe({ zer0: false, signedIn: false, role: "admin", canCollect: false, collectReason: "Collect month needs Zer0 sign-in (ACCOUNT0_ZER0_ISSUER is not set)" });
  assert.equal(local?.zer0, false);
  assert.equal(local?.name, null);
  assert.equal(LOCAL_ME.zer0, false);
});

test("role labels", () => {
  assert.equal(roleLabel("viewer"), "Viewer");
  assert.equal(roleLabel("admin"), "Admin");
  assert.equal(roleLabel(null), "");
});
