// Copied into the app as lib/outside-auth.mjs. Needs `jose` (npm install jose).
//
// Requests that reach the container through the WireGuard gateway (the
// public VPS) must carry a Pocket ID ID token that the app checks itself:
// signature against Pocket ID's keys, issuer, audience, expiry, and the user
// in this app's group. Everything else on the LAN works as before.
// See references/outside-auth.md.
//
// Settings live in /etc/myapp/outside-auth.conf (root:myapp 0640), changed
// only from the Proxmox host, never from a web page:
//   GATEWAY_IP=192.168.1.40
//   ISSUER=https://id.example.com
//   AUDIENCE=<client ID of the VPS's oauth2-proxy in Pocket ID>
//   GROUP=myapp
//   JWKS_URL=https://id.example.com/.well-known/jwks.json   (optional; jwks_uri from ISSUER/.well-known/openid-configuration)
//
// No file: the container isn't published, nothing is checked. A file with a
// missing or bad setting: loadOutsideAuth() throws and the app doesn't start.

import { readFileSync } from 'node:fs';
import { isIP } from 'node:net';
import { createRemoteJWKSet, jwtVerify } from 'jose';

export const OUTSIDE_AUTH_CONF = '/etc/myapp/outside-auth.conf';
const LOOPBACK = new Set(['127.0.0.1', '::1', '::ffff:127.0.0.1']);

export function loadOutsideAuth(path = OUTSIDE_AUTH_CONF) {
  let text;
  try { text = readFileSync(path, 'utf8'); } catch (e) {
    if (e.code === 'ENOENT') return null;
    throw e;
  }
  const c = {};
  for (const line of text.split('\n')) {
    const m = line.match(/^\s*([A-Z_]+)\s*=\s*(.*?)\s*$/);
    if (m) c[m[1]] = m[2];
  }
  for (const k of ['GATEWAY_IP', 'ISSUER', 'AUDIENCE', 'GROUP']) {
    if (!c[k]) throw new Error(`${path}: ${k} is missing`);
  }
  if (!isIP(c.GATEWAY_IP)) throw new Error(`${path}: GATEWAY_IP is not an IP address`);
  const issuer = c.ISSUER.replace(/\/+$/, '');
  if (!issuer.startsWith('https://')) throw new Error(`${path}: ISSUER must be https`);
  const jwks = createRemoteJWKSet(new URL(c.JWKS_URL || `${issuer}/.well-known/jwks.json`), {
    cacheMaxAge: 60 * 60 * 1000,   // keys cached an hour; refetched at once for an unknown key ID
    timeoutDuration: 10_000,
  });
  return { gatewayIp: c.GATEWAY_IP, issuer, audience: c.AUDIENCE, group: c.GROUP, jwks };
}

// The client's address: the socket's, or behind the container's own Caddy
// (which replaces any X-Forwarded-For a client sends) the last entry.
export function clientIp(req) {
  const remote = req.socket.remoteAddress || '';
  if (LOOPBACK.has(remote)) {
    const xff = String(req.headers['x-forwarded-for'] || '').split(',').map(s => s.trim()).filter(Boolean);
    if (xff.length) return xff[xff.length - 1].replace(/^::ffff:/, '');
  }
  return remote.replace(/^::ffff:/, '');
}

// Resolves to null when the request may go on (attach nothing), to
// { user } when it came through the gateway with a good token, or to
// { status, message } to answer with instead.
export async function checkOutside(cfg, req) {
  if (!cfg || clientIp(req) !== cfg.gatewayIp) return null;
  const m = String(req.headers.authorization || '').match(/^Bearer\s+(\S+)$/i);
  if (!m) return { status: 401, message: 'Sign-in through Pocket ID required' };
  let claims;
  try {
    ({ payload: claims } = await jwtVerify(m[1], cfg.jwks, {
      issuer: [cfg.issuer, `${cfg.issuer}/`],
      audience: cfg.audience,
      algorithms: ['RS256', 'ES256', 'EdDSA'],
      clockTolerance: 30,
      requiredClaims: ['sub', 'exp', 'iat'],
    }));
  } catch (e) {
    if (e.code === 'ERR_JWKS_TIMEOUT' || e.cause?.code === 'ECONNREFUSED' || e.code === 'ENOTFOUND') {
      return { status: 503, message: 'Cannot reach Pocket ID to check the sign-in' };
    }
    return { status: 401, message: 'Pocket ID sign-in is not valid' };
  }
  const groups = Array.isArray(claims.groups) ? claims.groups : [];
  if (!groups.includes(cfg.group)) return { status: 403, message: 'Not in this app\'s Pocket ID group' };
  return { user: { sub: claims.sub, email: claims.email, name: claims.name || claims.preferred_username } };
}

// For a plain node:http server: call first in the request handler.
//   const outside = loadOutsideAuth();            // at startup
//   if (await refuseOutside(outside, req, res)) return;
export async function refuseOutside(cfg, req, res) {
  const r = await checkOutside(cfg, req);
  if (!r) return false;
  if (r.user) { req.outsideUser = r.user; return false; }
  res.writeHead(r.status, {
    'content-type': 'text/plain; charset=utf-8',
    'cache-control': 'no-store',
    ...(r.status === 401 ? { 'www-authenticate': 'Bearer' } : {}),
  });
  res.end(r.message + '\n');
  return true;
}
