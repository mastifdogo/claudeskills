"""Copied into a Python app as outside_auth.py. Needs PyJWT with crypto
(``pip install "pyjwt[crypto]"``, Debian: python3-jwt python3-cryptography;
PyJWT 2.7 or newer: the print server runs it on Debian's).

The same check as assets/outside-auth.mjs; see references/outside-auth.md.
Requests through the WireGuard gateway (the public VPS) must carry a Pocket ID
ID token: signature, issuer, audience, expiry and this app's group. Settings in
/etc/myapp/outside-auth.conf (root:myapp 0640), changed only from the
Proxmox host. No file: nothing is checked. A bad file: load() raises and the
app must not start.
"""

from __future__ import annotations

import ipaddress
import re
from dataclasses import dataclass

import jwt
from jwt import PyJWKClient

CONF = "/etc/myapp/outside-auth.conf"
LOOPBACK = {"127.0.0.1", "::1", "::ffff:127.0.0.1"}


@dataclass
class OutsideAuth:
    gateway_ip: str
    issuer: str
    audience: str
    group: str
    jwks: PyJWKClient


def load(path: str = CONF) -> OutsideAuth | None:
    try:
        text = open(path, encoding="utf-8").read()
    except FileNotFoundError:
        return None
    c: dict[str, str] = {}
    for line in text.splitlines():
        m = re.match(r"^\s*([A-Z_]+)\s*=\s*(.*?)\s*$", line)
        if m:
            c[m.group(1)] = m.group(2)
    for k in ("GATEWAY_IP", "ISSUER", "AUDIENCE", "GROUP"):
        if not c.get(k):
            raise ValueError(f"{path}: {k} is missing")
    ipaddress.ip_address(c["GATEWAY_IP"])
    issuer = c["ISSUER"].rstrip("/")
    if not issuer.startswith("https://"):
        raise ValueError(f"{path}: ISSUER must be https")
    jwks = PyJWKClient(c.get("JWKS_URL") or f"{issuer}/.well-known/jwks.json",
                       cache_keys=True, lifespan=3600, timeout=10)
    return OutsideAuth(c["GATEWAY_IP"], issuer, c["AUDIENCE"], c["GROUP"], jwks)


def client_ip(remote_addr: str, headers) -> str:
    """The socket's address, or behind the container's Caddy the last X-Forwarded-For entry."""
    if remote_addr in LOOPBACK:
        xff = [p.strip() for p in (headers.get("X-Forwarded-For") or "").split(",") if p.strip()]
        if xff:
            return xff[-1].removeprefix("::ffff:")
    return remote_addr.removeprefix("::ffff:")


def check(cfg: OutsideAuth | None, remote_addr: str, headers):
    """None: carry on. {'user': {...}}: came through the gateway, token good.
    (status, message): answer with that instead."""
    if cfg is None or client_ip(remote_addr, headers) != cfg.gateway_ip:
        return None
    m = re.match(r"^Bearer\s+(\S+)$", headers.get("Authorization") or "", re.I)
    if not m:
        return 401, "Sign-in through Pocket ID required"
    token = m.group(1)
    try:
        key = cfg.jwks.get_signing_key_from_jwt(token)
    except jwt.PyJWKClientError as exc:
        # Pocket ID's keys couldn't be fetched (refused, timed out: PyJWKClientConnectionError
        # from PyJWT 2.8, "Fail to fetch data" before it) or weren't a key set: never let through.
        text = str(exc)
        if (type(exc).__name__ == "PyJWKClientConnectionError" or text.startswith("Fail to fetch data")
                or text.startswith("The JWKS endpoint")):
            return 503, "Cannot reach Pocket ID to check the sign-in"
        return 401, "Pocket ID sign-in is not valid"
    except jwt.PyJWTError:
        return 401, "Pocket ID sign-in is not valid"
    try:
        # The issuer is checked here rather than by PyJWT, which takes only one
        # before 2.9 (Debian 12 and Ubuntu 24.04 have older ones).
        claims = jwt.decode(
            token, key.key,
            algorithms=["RS256", "ES256", "EdDSA"],
            audience=cfg.audience,
            leeway=30,
            options={"require": ["sub", "exp", "iat", "iss"]},
        )
    except jwt.PyJWTError:
        return 401, "Pocket ID sign-in is not valid"
    if claims.get("iss") not in (cfg.issuer, cfg.issuer + "/"):
        return 401, "Pocket ID sign-in is not valid"
    groups = claims.get("groups") if isinstance(claims.get("groups"), list) else []
    if cfg.group not in groups:
        return 403, "Not in this app's Pocket ID group"
    return {"user": {"sub": claims["sub"], "email": claims.get("email"),
                     "name": claims.get("name") or claims.get("preferred_username")}}
