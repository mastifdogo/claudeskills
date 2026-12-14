# HTTPS: Caddy in front, a certificate authority per container

Every container is reached only over HTTPS, the way DMS does it
(mastifdogo/DMS, `docs/https.md` there is the user-facing version of this).
Caddy (the Caddy project's own package, 2.11.9, not Debian's 2.6.2) listens on ports 80 and 443 and passes requests to the
app, which listens on `127.0.0.1` and nowhere else. The certificate comes
from a certificate authority (CA) that Caddy creates **in the container, the
first time it is set up there**. No two containers share one; the template
holds none. Nothing outside the network is involved: no Let's Encrypt, no
domain, no port open to the internet.

The price is one step per device: each browser, phone or program that opens
the app trusts the container's root certificate once, after comparing its
fingerprint with the one on the console.

## The parts

| File | Installed as | Does |
|---|---|---|
| `assets/tls.sh` | `/usr/local/sbin/<app>-tls` | Writes `/etc/caddy/<app>/Caddyfile` from `TLS_NAMES`, has Caddy check it (which creates the CA the first time), copies the public root to `/etc/caddy/<app>/root.crt`, moves the app to 127.0.0.1, reloads Caddy |
| `assets/caddy.conf` | `/etc/systemd/system/caddy.service.d/<app>.conf` | The package's `caddy.service`, pointed at that Caddyfile, after first boot and the app, with `<app>-tls sync` before every start |
| `assets/caddy-install.sh` | `deploy/caddy-install.sh`, installed as `/usr/local/share/<app>/caddy-install.sh` | Installs Caddy from its GitHub release `.deb`, pinned by version and SHA-256 (amd64 and arm64); does nothing when that version or newer is there. Its unit gives the `caddy` user `CAP_NET_BIND_SERVICE` for 80 and 443. Not `caddy` from Debian's package list |

Set `TLS_APP`, `TLS_APP_ADDR_KEY` (the env variable holding the app's
listen address, e.g. `HTTP_ADDR=127.0.0.1:8080`, or `PORT` with `TLS_APP_HOST_KEY=HOST` for an app that keeps host and port apart) and `TLS_APP_PORT` at the top of
`tls.sh` when copying it; everything else follows from the app's name. A
Python app may port it (DMS has `dms/tls.py`), keeping the same behaviour.

## What the Caddyfile does

- `local_certs`, `skip_install_trust`, `tls internal`: certificates from
  Caddy's own CA; Caddy never touches the system's trust store.
- `default_sni <first hostname>`: a client that sends no name gets a
  certificate it can check.
- **Port 80 serves one thing, `/ca.crt`** (the public root, as
  `<app>-root.crt`), so a new device can fetch it before it trusts anything.
  Every other http address is redirected (308) to https.
- On 443: `Strict-Transport-Security: max-age=2592000` (30 days, no
  `includeSubDomains`, no `preload`), `/ca.crt` again, and everything else to
  `127.0.0.1:<port>` with 600-second timeouts. Add
  `TLS_MAX_BODY_MB=<n>` to the env file when the app takes large uploads.
- Caddy sets `X-Forwarded-Proto: https` and **replaces** any
  `X-Forwarded-For` a client sent with the client's real address.

## The names

A certificate is only valid for the names it lists, kept in `TLS_NAMES`
(comma-separated) in the app's env file. First boot lists the hostname,
`<hostname>.lan` and every IPv4 address; hostnames first. At every start of
Caddy, `sync` adds an address the container has now and the list lacks (a
new DHCP lease, a Tailscale `100.x` address); old ones stay until removed.
By hand: `<app>-tls names | add-name NAME | remove-name NAME`. A refused
configuration changes nothing. IPv6 addresses are refused; use a hostname.

Optional, as DMS does: let the app's Settings ask for a name to be added.
The app writes `add NAME` lines into a request file in a directory it owns;
a `.path` unit runs a root oneshot that checks every line again and calls
`<app>-tls add-name`. Never let the app write the Caddyfile or run Caddy.

## The app

- Listens on `127.0.0.1:<port>` only. `<app>-tls setup` sets this in the
  env file; the installer restarts the app.
- Takes the client's address from the **last** `X-Forwarded-For` entry, and
  only when the connection comes from 127.0.0.1 or ::1. Otherwise login
  limits and logs see every visitor as 127.0.0.1.
- Marks session cookies `Secure` when `X-Forwarded-Proto` is `https`.
- Its own health URL (the updater's) stays plain `http://127.0.0.1:<port>`:
  it is checked from inside the container, past Caddy.
- Shows the root's SHA-256 fingerprint and a link to `/ca.crt` on its
  Settings or status page, for setting up the next device. That page is
  proof only once the connection is trusted; the console is the real
  source.
- **Clients the app has besides browsers** (a phone app, another server)
  must trust the container's root, never switch the check off. A program
  takes the file (`NODE_EXTRA_CA_CERTS`, `curl --cacert`, Python
  `ssl.create_default_context(cafile=...)`, or a root pasted into its
  settings, as Ledger does for DMS). An Android app trusts only system CAs
  unless its `network_security_config.xml` allows `<certificates
  src="user"/>`, so either allow that or let the app fetch `/ca.crt`, show
  the fingerprint, and pin that root once the user confirms it.

## First boot, the template and the installer

- **Never in the image.** Running Caddy, even `caddy validate`, creates a
  CA. The build must not run `<app>-tls` or Caddy, and must fail if the
  image holds `/var/lib/caddy/.local`, `/var/lib/caddy/.config`,
  `/root/.local/share/caddy`, or any `*.key`, `root.crt` or
  `intermediate.crt` under `/var/lib/caddy`, `/root` or `/etc/caddy`.
  The build runs `deploy/caddy-install.sh` with the network on before the
  installer, and asserts `caddy-install.sh --check` afterwards.
  Assert the `caddy` user exists and that `caddy.service` grants
  `CAP_NET_BIND_SERVICE`. Add `caddy.service` to the units the build enables.
- **First boot** runs `<app>-tls setup` before the app starts, checks that
  `/var/lib/caddy/.local/share/caddy/pki/authorities/local/root.crt` exists,
  and writes the fingerprint into `/etc/motd` and `/etc/issue`:

  ```
    Web:        https://<first name>/
    Root cert:  http://<first name>/ca.crt   install it once on every device,
                after comparing its SHA-256 fingerprint with this one:
                3B:9F:…:A1
    Names:      <app>-tls names | add-name NAME | remove-name NAME
  ```

  `/etc/issue` can use agetty's `\4` for the address
  (`https://\4/`, `http://\4/ca.crt`).
- **The installer** (also what the updater runs) installs `tls.sh` and the
  drop-in, and on a running system (`/run/systemd/system` exists, so never
  while the image is built) brings an install from before HTTPS over:
  `sh deploy/caddy-install.sh` (before changing anything else, so a failure
  leaves the old version running; with a Caddy already there, a failed
  download only warns), installs it as `/usr/local/share/<app>/caddy-install.sh`, `<app>-tls setup`,
  `systemctl daemon-reload`, `enable` and `restart caddy`, and rewrites the
  motd. `setup` is idempotent: on an install that already has HTTPS it
  changes nothing.
- The old `http://<address>:<port>/` stops answering after the update:
  say so in the release notes, with the new address and the `/ca.crt` step.

## What renews, and backups

| | Lifetime | Renewed |
|---|---|---|
| Root | 10 years | never |
| Intermediate | 7 days | by Caddy |
| Site certificate | 12 hours | by Caddy |

The container's clock must be right. **The CA's key is never in a backup**:
the NFS backups hold the app's data only; `/var/lib/caddy` is never copied
to the NAS. A rebuilt container therefore has a new root that every device
trusts again (and HSTS makes browsers refuse until then). DMS's
`docs/https.md` has how to carry a CA from one container to its
replacement with `pct exec ... tar`, and the per-device steps (Windows,
macOS, Linux, iPhone, Android) to copy into the app's docs.

## If Caddy can't open 80 and 443

The Caddyfile turns HTTP/3 off (`servers { protocols h1 h2 }` in the global
options). HTTP/3 needs UDP 443 as well, and when anything else in the
container holds that port Caddy does not start at all: every client gets
"connection refused" on 443. `journalctl -u caddy` showed
`listen udp :443: bind: address already in use`. Keep it off.

`listen tcp :443: bind: address already in use` is another program on the
TCP port, most often `tailscale serve` on the Tailscale address (pitfall 21).
`tls.sh` names the holder in Caddy's journal and the installer's output; the
fix is to stop that program, never to bind Caddy to fewer addresses.


`journalctl -u caddy` says `bind: permission denied`: the container needs
nesting (`pct set <ctid> --features nesting=1`, reboot). If it has it, allow
low ports for everyone in the container:
`echo 'net.ipv4.ip_unprivileged_port_start=0' > /etc/sysctl.d/90-<app>-ports.conf`
then `sysctl --system && systemctl restart caddy`.

To move to a newer Caddy, change `CADDY_VERSION` and both SHA-256 sums in
`caddy-install.sh` (from `caddy_<version>_checksums.txt` on the release, or
`sha256sum` of the downloaded `.deb`s) in every app, and release.

## Checking it

With Caddy and a stand-in for the app on `127.0.0.1:<port>`:

```sh
curl -s -o /dev/null -w '%{http_code} %{redirect_url}\n' http://<name>/x     # 308 https://<name>/x
curl -s http://<name>/ca.crt -o root.crt && openssl x509 -in root.crt -noout -fingerprint -sha256
curl --cacert root.crt -H 'X-Forwarded-For: 6.6.6.6' https://<name>/       # the app sees the real address
```

and `<app>-tls fingerprint` matches. Say which of these ran against a real
container and which only outside Proxmox.
