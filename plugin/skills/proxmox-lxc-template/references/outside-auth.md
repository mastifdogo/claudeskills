# Outside access through the VPS: the app checks Pocket ID itself

Some containers are also reached from the internet: a public VPS runs Caddy
with forward-auth (oauth2-proxy signing in with Pocket ID) and sends the
request home through a WireGuard tunnel to one **gateway** container, which
NATs it onto the LAN. To the app, every such request comes from the
gateway's LAN address.

Caddy on the VPS already refuses anyone not signed in. The app checks again,
so that a forgotten `import protect`, a broken Caddyfile or a VPS taken over
without Pocket ID's signing key still gets nowhere:

> **From the gateway's address: only with a valid Pocket ID ID token.
> From anywhere else on the LAN: exactly as before (local passwords).**

A header such as `X-Auth-Request-User` proves nothing (anything that reaches
the app can send it). A token signed by Pocket ID does.

## What the app checks

On every request whose client address is `GATEWAY_IP`:

1. `Authorization: Bearer <token>` is there, else **401**.
2. The signature verifies against Pocket ID's keys (JWKS, cached an hour,
   refetched for an unknown key ID); algorithms RS256, ES256 or EdDSA only.
3. `iss` is the Pocket ID address, `aud` is the VPS oauth2-proxy's client ID,
   `exp` not passed (30 s leeway), `sub` and `iat` present. Any failure: **401**.
4. `groups` contains this app's group: else **403**.
5. Pocket ID unreachable while fetching keys: **503**, never let through.

Then the request goes on to the app's normal handling, its own login
included: Pocket ID is the outer lock, the local password stays the inner one.
Put the checked user (`sub`, email, name) on the request for logs.

Copy `assets/outside-auth.mjs` (Node, `jose`) or `assets/outside_auth.py`
(Python, PyJWT) and call it **first** in the request handler, before
static files, the login page and the API, so no path is left out. The
health check Proxmox or the updater uses goes through it too; they come from
127.0.0.1, not the gateway.

## The client address

The container's own Caddy (section 9) sits in front of the app and replaces
any `X-Forwarded-For` a client sends with the real address. So, as
`references/https.md` already says, the app takes the **last**
`X-Forwarded-For` entry, and only when the connection itself comes from
127.0.0.1. Never trust the header from anywhere else, or anyone on the LAN
could claim to be anything.

## Settings: a file, changed only from the host

`/etc/<app>/outside-auth.conf`, `root:<app>`, mode 0640:

```
GATEWAY_IP=192.168.1.40
ISSUER=https://id.example.com
AUDIENCE=<oauth2-proxy client ID in Pocket ID>
GROUP=<app>
# JWKS_URL=...   only if Pocket ID's jwks_uri isn't ISSUER/.well-known/jwks.json:
#   curl -s https://id.example.com/.well-known/openid-configuration | jq -r .jwks_uri
```

Set from the Proxmox host, not a web page, so a stolen web session can't
turn the check off:

```bash
pct exec <ctid> -- sh -c 'install -m 0640 -o root -g <app> /dev/stdin /etc/<app>/outside-auth.conf && systemctl restart <app>' < outside-auth.conf
```

- **No file**: the container isn't published; nothing is checked. Write it
  **before** adding the app to the VPS's Caddyfile.
- **A setting missing or wrong**: the app refuses to start (fail closed).
- Settings shows the state read-only: "Outside access: checked through
  Pocket ID (gateway 192.168.1.40, group ledger)" or "not published".
- The firstboot script doesn't write it, and backups and the updater keep it.

## What the VPS side has to do

- oauth2-proxy with `--set-authorization-header=true` and scope
  `openid email profile groups`, so the ID token with `groups` is sent along;
  `--cookie-refresh` shorter than Pocket ID's ID token lifetime, so the app
  doesn't start refusing someone still signed in.
- Caddy's `forward_auth` copies it: `copy_headers Authorization` (plus
  `X-Auth-Request-User X-Auth-Request-Email` if wanted).
- Caddy reaches the container over HTTPS and trusts the container's own root:
  copy its `/ca.crt` to the VPS and use
  `reverse_proxy https://<container-ip> { transport http { tls_trust_pool file /etc/caddy/roots/<app>.crt } }`.
  Never `tls_insecure_skip_verify`.
- The gateway container has a fixed LAN address, and it NATs only the VPS's
  tunnel address onto the LAN.

## Testing it

From the gateway container (its address is `GATEWAY_IP`):

```bash
curl --cacert root.crt -i https://<app-ip>/                       # 401
curl --cacert root.crt -i -H 'Authorization: Bearer x.y.z' https://<app-ip>/   # 401
curl --cacert root.crt -i -H 'X-Forwarded-For: 10.0.0.9' https://<app-ip>/    # still 401: Caddy replaced the header
```

From another LAN machine: the normal login page, no token asked for. Through
the VPS, signed in with a user in the group: the app; a user not in the
group: 403. Stop Pocket ID briefly: 503 for new keys, never the app.
In the app's tests, sign tokens with a key pair made in the test and a local
JWKS server, and cover: no token, bad signature, wrong issuer, wrong
audience, expired, no group, good token, request from another address.
