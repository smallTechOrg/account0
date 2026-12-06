#!/usr/bin/env python3
"""Mints an X-Zer0-Identity JWT exactly like Zer0 does for a Slack tool call (zer0 spec/identity.md section A;
IdentityTokens.forAgentCall): RS256, header {alg, kid, typ: JWT}, claims iss, aud, sub, email, name, tenant, roles,
typ "zer0-identity", linked true, iat, exp = iat + 300, jti. Optional v1.1 claims act/scope for delegated identities.
Signed with the gate's Zer0 key through `openssl dgst -sha256 -sign` (python3 here has no crypto modules).

Usage (prints only the token):
  python3 mint_identity.py --key zer0.pem --kid p14-gate --iss http://127.0.0.1:8094 --aud account0 \
      --sub u_gate --email gate@acme.test --name "Gate Person" --tenant acme --roles editor [--slack-user-id U1]
      [--act account0 --scope inbox0:invoices.read] [--ttl 300] [--iat-offset -600] [--typ zer0-identity] [--linked false]
  python3 mint_identity.py jwks --key zer0.pem --kid p14-gate      # prints the public JWKS (for fake issuers in tests)
"""
import argparse, base64, json, os, re, subprocess, sys, time


def b64u(b: bytes) -> str:
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()


def sign(key: str, data: bytes) -> bytes:
    p = subprocess.run(["openssl", "dgst", "-sha256", "-sign", key], input=data, capture_output=True)
    if p.returncode != 0:
        sys.exit("openssl signing failed: " + p.stderr.decode(errors="replace")[:300])
    return p.stdout


def mint(a) -> str:
    now = int(time.time()) + a.iat_offset
    claims = {"iss": a.iss, "aud": a.aud, "sub": a.sub}
    if a.email:
        claims["email"] = a.email
    claims.update({"tenant": a.tenant, "roles": [r for r in a.roles.split(",") if r] if a.roles else [], "typ": a.typ})
    if a.typ == "":
        del claims["typ"]
    claims.update({"iat": now, "exp": now + a.ttl, "jti": b64u(os.urandom(16)), "linked": a.linked == "true"})
    if a.name:
        claims["name"] = a.name
    if a.slack_user_id:
        claims["slack_user_id"] = a.slack_user_id
    if a.act:
        claims["act"] = {"sub": a.act}
    if a.scope:
        claims["scope"] = a.scope
    header = {"kid": a.kid, "typ": "JWT", "alg": "RS256"}
    signing_input = (b64u(json.dumps(header, separators=(",", ":")).encode()) + "." +
                     b64u(json.dumps(claims, separators=(",", ":")).encode())).encode()
    return signing_input.decode() + "." + b64u(sign(a.key, signing_input))


def jwks(key: str, kid: str) -> dict:
    p = subprocess.run(["openssl", "rsa", "-in", key, "-noout", "-text"], capture_output=True, text=True)
    if p.returncode != 0:
        sys.exit("openssl rsa failed")
    txt = p.stdout
    m = re.search(r"modulus:\s*\n((?:\s+[0-9a-f:]+\n)+)", txt)
    e = re.search(r"publicExponent:\s*(\d+)", txt)
    n = bytes.fromhex(re.sub(r"[\s:]", "", m.group(1))).lstrip(b"\x00")
    ev = int(e.group(1))
    return {"keys": [{"kty": "RSA", "use": "sig", "alg": "RS256", "kid": kid, "n": b64u(n),
                      "e": b64u(ev.to_bytes((ev.bit_length() + 7) // 8, "big"))}]}


def main():
    argv = sys.argv[1:]
    if argv[:1] == ["jwks"]:
        ap = argparse.ArgumentParser()
        ap.add_argument("--key", required=True)
        ap.add_argument("--kid", required=True)
        a = ap.parse_args(argv[1:])
        print(json.dumps(jwks(a.key, a.kid)))
        return
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--key", required=True, help="PKCS#8 PEM private key (the gate's ZER0_SIGNING_KEY)")
    ap.add_argument("--kid", required=True)
    ap.add_argument("--iss", required=True)
    ap.add_argument("--aud", required=True)
    ap.add_argument("--sub", required=True)
    ap.add_argument("--email", default="")
    ap.add_argument("--name", default="")
    ap.add_argument("--tenant", required=True)
    ap.add_argument("--roles", default="viewer", help="comma list, e.g. editor")
    ap.add_argument("--slack-user-id", default="")
    ap.add_argument("--act", default="", help="v1.1 actor (act.sub), e.g. account0")
    ap.add_argument("--scope", default="", help="v1.1 scope, e.g. inbox0:invoices.read")
    ap.add_argument("--ttl", type=int, default=300)
    ap.add_argument("--iat-offset", type=int, default=0, help="seconds added to now for iat (negative = in the past)")
    ap.add_argument("--typ", default="zer0-identity", help="'' leaves typ out")
    ap.add_argument("--linked", default="true", choices=["true", "false"])
    print(mint(ap.parse_args(argv)))


if __name__ == "__main__":
    main()
