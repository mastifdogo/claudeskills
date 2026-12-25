---
name: proxmox-lxc-template
description: Build a ready-to-run Proxmox LXC container template (a Debian rootfs .tar.zst with an application, its database and first-boot setup pre-installed), publish it from GitHub Actions, have containers update themselves from GitHub releases, and get a container made from it running, with Ledger's release process and Ledger's web look so every such container works and looks alike. Use when asked to package an app or service as a Proxmox container or CT template, build or fix an LXC template or its build script, set up first-boot provisioning, HTTPS with a certificate authority per container (Caddy), or an updater that installs new releases inside the container, back it up to a NAS (a folder the Proxmox host mounts and passes in at /backup, or an NFS export), make a container reached from the internet through a VPS and WireGuard gateway check the Pocket ID token on that traffic itself, push or tag a release of such an app, style its web pages, or debug a container made from such a template (can't log in on the console, service won't start, Tailscale or bind mounts not working, not reachable on the network, NFS backups refused).
---

# Proxmox LXC templates

A **template** is a root filesystem archive (`<distro>-<version>-<app>_<ver>_<arch>.tar.zst`)
that Proxmox unpacks into a new container. A good one starts a working
application the first time the container boots, with nothing secret baked in.

This skill is the method that produced a working template for a Node.js +
PostgreSQL app, including the mistakes that only showed up on a real Proxmox
host. Those are in `references/pitfalls.md`: **read it before writing or
changing a build script**, and again when a container misbehaves.

## What you produce

| File | What it is |
|---|---|
| `deploy/lxc-template/build-lxc-template.sh` | Builds the template with `mmdebstrap` (start from `scripts/build-lxc-template.sh`) |
| `deploy/lxc-template/<app>-firstboot.sh` + `.service` | Runs once in each new container: database, secrets, first login (`assets/firstboot.*`) |
| `deploy/<app>.service` | The application's systemd unit (`assets/app.service`), listening on 127.0.0.1 only |
| `deploy/<app>-tls` + `caddy-<app>.conf` + `caddy-install.sh` | HTTPS: Caddy 2.11.9 in front with a certificate authority made in each container (`assets/tls.sh`, `assets/caddy.conf`, `assets/caddy-install.sh`; `references/https.md`) |
| `.github/workflows/release.yml` | Tests, publishes a GitHub Release, rebuilds the template into the fixed `lxc-template` release when the middle number goes up (`assets/release.yml`) |
| `.github/workflows/ci.yml` | Builds and checks the template on every push, publishing nothing (`assets/ci.yml`) |
| `deploy/<app>-update` + `.service`, `.timer`, `.path` | If it updates itself: the root updater that installs new GitHub releases, from a private repository too with a read-only token saved on the Updates page (`assets/update.*`) |
| `deploy/pve-template.sh` | For the Proxmox host: downloads the template from a private repository with a token, puts the token into a new container before its first start, and passes the backup folder in at /backup (`assets/pve-template.sh`, `references/proxmox.md`) |
| `deploy/<app>-backup.service` + `.timer` | If it backs up: one command run by the page, the timer and the updater (`assets/backup.*`); the backup folder the host passes in at /backup (`assets/backup_folder.py`, `assets/backup-folder.mjs`), else NFS without a mount (`assets/nfs-client.ts`, or `assets/nfs_client.py` for a Python app) |
| `static/app.css`, `static/shell.js`, its pages | Ledger's look: the frame with its full-width window, Settings' tabs, the choose-your-password and Updates pages (`assets/ui/`); optional Wallhaven wallpapers (`references/wallpapers.md`) |
| `lib/outside-auth.mjs` (or `outside_auth.py`) | If it's reached from outside through the VPS: the app's own check of the Pocket ID token on traffic from the WireGuard gateway (`assets/outside-auth.mjs`, `assets/outside_auth.py`; `references/outside-auth.md`) |
| `<app> mcp-connection` | If the app has an API Claude may read: a read-only token (or with `--drafts`, one that may also create drafts) and the home lab MCP server's connection file (the `mcp-connection-file` skill) |
| docs | How to create a container from it, in the user's words (`references/proxmox.md` has the commands) |

Copy the files from this skill into the application's repository and adapt
them: they are starting points with `APP`/`app` placeholders, not a tool to
call. Keep the repository's own conventions where it has them.

## 1. Find out what the container must hold

Ask, or read from the repository, before writing anything:

- **What runs**: the program and how it starts (one long-running service? a
  timer?), the port it listens on, the user it should run as. It is reached
  only over HTTPS, through Caddy (section 9); list every client that is not
  a browser (a phone app, another server), since each must trust the
  container's certificate.
- **What it needs installed**: runtime (ship it inside the release rather
  than using the distribution's, so the version is yours), database, other
  packages. Every package is asked for explicitly: see pitfall 1.
- **What must be unique per container**: database passwords, app secrets,
  the first admin login, SSH host keys. None of these go in the image.
- **Where data lives**: inside the container, or on a host directory
  bind-mounted in (then fix the service user's UID so the host can `chown`
  for it: see `references/proxmox.md`).
- **How big**: memory and disk. Tune the database for it (a 512 MB container
  needs PostgreSQL's defaults turned down) and cap the service
  (`MemoryMax=`).
- **How it is set up**: prefer the application's own web page for
  everything except the first password, so the console is needed once, to
  read it (pitfall 15). First boot generates the admin password into a
  root-only file; the first sign-in makes the admin choose their own (4
  characters or more). The Proxmox console is text only.
- **Where backups go**: the NAS. The Proxmox host mounts one share from it
  and passes a folder into each container at `/backup`; the app writes
  ordinary files there. An NFS export the app reaches itself is the
  fallback while servers move. See section 7 and `references/backups.md`.
- **How it updates**: nothing, or an updater inside the container that
  installs new GitHub releases. A template is used for months, so a service
  people rely on should update itself: see section 5 and
  `references/updates.md`.

Use the current Debian stable unless told otherwise. Don't add Ubuntu or a
second suite "for flexibility": each one is another thing to test.

## 2. The build script

Start from `scripts/build-lxc-template.sh`. It:

1. checks it is root and has `mmdebstrap` and `zstd`;
2. stages the application's release (a tarball or a build directory);
3. runs `mmdebstrap --variant=apt` with an explicit package list and
   `signed-by` sources, so it builds the same on a Debian or an Ubuntu host;
4. in a customize hook: installs extra package sources (e.g. a newer
   PostgreSQL) and the app, enables its units, **asserts that what the
   container needs is really there**, and strips everything that must be
   unique or is just bulk;
5. writes `dist/<distro>-<version>-<app>_<ver>_<arch>.tar.zst`.

Rules that came from real failures:

- **`--variant=apt` installs almost nothing.** List `systemd-sysv`, `dbus`,
  `login`, the network tools Proxmox expects, `ca-certificates` and anything
  the app shells out to. Then *assert* the important ones exist in the image
  (`[ -x "$root/usr/bin/login" ] || fail`). A missing package builds fine
  and fails only on someone's server.
- **Nothing unique in the image**: remove SSH host keys, empty
  `/etc/machine-id`, remove `/etc/hostname`, drop the database cluster the
  package created, write no passwords.
- **The app is installed by its own installer**, the same one a manual
  install uses, run inside the image with `chroot`. One install path to keep
  right.
- **Fail loudly**: `set -euo pipefail`, and every "did X install" is a check
  that stops the build.
- **Check from inside the image.** A path through an absolute symlink
  resolves on the build machine when tested from outside (pitfall 13); the
  script's `need` uses `chroot`. Make the installer's own links relative.
- **Run it once in the image** (`SMOKE_TEST`): the application doing its
  real job as the service user, before the image is packed.
- **Pin what the installer downloads** with a SHA-256, and set
  `INSTALL_NEEDS_NETWORK=1` for that step (pitfall 17).

Run `python3 scripts/check-template.py dist/<file>.tar.zst --require usr/bin/<your-binary>`
after every build. It lists what is wrong with an image (no login program,
host keys left in, a machine-id, no init, world-readable secrets) without
needing a Proxmox host.

## 3. First boot

`assets/firstboot.sh` runs once, before the app, from a oneshot unit with
`ConditionPathExists=!<state file>`; the app's unit gets a drop-in with
`Requires=` and `After=` on it (`assets/after-firstboot.conf`). It:

- generates SSH host keys if Proxmox didn't;
- creates the database cluster, roles and a random password, written to the
  app's environment file (mode 0640, root and the app's group);
- creates the first login with a **generated password**, written to a
  root-only file named in `/etc/motd`, and marked "must change": the first
  sign-in asks the admin to choose their own, which needs only 4 characters
  (`assets/ui/choose-password.html`). Don't let the first visitor to the web
  page choose the admin password instead: until someone does, anyone who can
  reach the container could take the account. Never ship a known password;
- checks the data directory is writable by the service user and says so
  plainly if not (the usual bind-mount ownership mistake);
- runs `<app>-tls setup` (section 9): the certificate's names, the
  Caddyfile and the container's own certificate authority, never made in the
  image;
- replaces `/etc/motd` with where things are: the https URL, `/ca.crt` and
  the root's SHA-256 fingerprint, login, logs, users, and writes
  `/etc/issue` so the console shows the same above the login prompt;
- writes the state file last, so a failed run is retried at the next boot.
  The state file is on the container's own disk, never in a data directory
  that may be a mount (pitfall 14).

It must be safe to run twice and must work without systemd (so it can be
tested in a chroot: `pg_ctlcluster` instead of `systemctl start`).

## 4. Publish from GitHub Actions, and push a release

`assets/release.yml` is Ledger's release workflow, made generic. Releasing
the same way everywhere is the point: read `references/releasing.md` for the
steps (version number, push, run, watch, check) before the first release.
It runs by hand with a tag as input, on a pushed tag, or on a pushed
`release/vX.Y.Z` branch (the way for Claude to release by itself) and:

- runs the tests, builds the release tarball, a tarball of the web pages
  alone and `UPDATE.json`, and publishes them with `SHA256SUMS` as a GitHub
  Release. A tag with a suffix (`v1.2.3-rc.1`) is a pre-release; a re-run
  replaces the assets instead of failing.
- **rebuilds the template only when the middle (or first) number goes up**,
  or when asked, and publishes it into one fixed release, `lxc-template`,
  under a name without a version (`debian-13-<app>_amd64.tar.zst`), marked
  never-latest. Its link never changes; a container made from it installs
  the newest release on first boot through the updater (section 5). An app
  without an updater must rebuild the template on every release instead.
- **notices a release that changes only the web pages** (nothing outside
  `WEB_ONLY_PATHS` since the release before): it keeps the earlier server
  version in `UPDATE.json` and runs only the pages' tests, and the updater
  swaps the pages without a backup or restart. Such a release raises only
  the last number.

Points that matter:

- Install `mmdebstrap` and the **target suite's** `debian-archive-keyring`
  from deb.debian.org (checksummed), not from the runner's Ubuntu mirrors:
  the runner's keyring doesn't know a new Debian release's keys.
- Run the app's tests against the same database version the template ships,
  and install matching client tools if the tests call them.
- **Build the template on every push too** (`assets/ci.yml`), and release
  only a green commit. Otherwise the release is the first real build, and a
  failed one can't be fixed by re-running it (pitfall 16).
- Push the work branch, then `main`; ask the user which version (offer the
  likely next numbers); run the workflow on `main` with that tag:
  `gh api -X POST repos/OWNER/REPO/actions/workflows/release.yml/dispatches -f ref=main -f 'inputs[tag]=vX.Y.Z'`.
  From a Claude cloud session, which can push branches but not tags and may
  not start workflows, push a release branch instead and the workflow does
  the rest: `git push origin origin/main:refs/heads/release/vX.Y.Z`
  (`release-template/vX.Y.Z` to rebuild the template too).
- After running it, **check the run finished and the release has the
  assets** (and the `lxc-template` release, if it was rebuilt). A green
  build is not a booted container: say which of the two you checked.

## 5. Updating from GitHub

Read `references/updates.md` before writing an updater. In short: the app,
running unprivileged, only writes request files (`run-now`, and `auto`
holding `on`) into a directory it owns. A root oneshot, started by a `.path`
unit when `run-now` appears and by a nightly timer, finds the latest release
through `https://github.com/<repo>/releases/latest` (a redirect, so no API
rate limit), downloads it and `SHA256SUMS` into a root-only cache, checks
the checksum, backs up, keeps a copy of the installed program, runs the
release's own `deploy/install.sh`, restarts the service and rolls back if it
doesn't answer its health URL. It writes `status.json` for the app to show.
The repository comes from a root-owned file, never from the app.

- Start from `assets/update.sh` and its three units; the application's
  installer installs them and the directories, and enables the timer and the
  path unit. Add them to the build script's `UNITS` and `REQUIRE`.
- First boot writes `run-now` (`assets/firstboot.sh` does when the update
  directory exists), so a new container from an old template catches up.
- Automatic updates are off until switched on in the app, and run at most
  once a day.
- Test it against the repository's real releases as the reference
  describes (scratch paths, fake `systemctl`, a stopped health server for
  the rollback), and say which cases you ran.
- **Private repositories work too.** The Updates page takes a read-only
  fine-grained token (Contents: Read-only, that repository only) and hands
  it over as a request file; the updater keeps it in
  `/etc/<app>/github-token` (root, 0600), and with it uses GitHub's API for
  the release and its assets, sending the token to the API host only, never
  on a command line or into a message. Without one it uses the redirect as
  before. New containers get the token from the host before their first
  start (`deploy/pve-template.sh token <ctid>`). Read "A private
  repository" in `references/updates.md`.

## 6. The web pages: Ledger's look

Every container's application looks like Ledger, so they feel like one
family. Read `references/ui-style.md` and copy `assets/ui/`: `app.css`
(Ledger's stylesheet, as the global stylesheet), `shell.js`, `theme.js`
(optional dark mode: System, Light or Dark, chosen by the visitor),
and the three example pages: the frame with a sidebar (whose foot is always
Settings, Updates, Theme, Log out), shown with the Updates page, the same
frame on Settings' Appearance tab, and the
page that makes the admin choose their own password at the first sign-in
(the generated one comes from first boot).

Draw each page as Ledger does: **one window filling all the space beside
the sidebar** (no centred column), with a title bar holding the section's
name and a Close button, and the page scrolling under it. On a record or
sub-page the title is a link back to the section's list, so pages carry no
back links and no `h1` repeating the title. **Settings is one window with a
row of tabs** (`nav.tabs`), each tab its own page, Updates among them. The
markup, the rules and the dashboard (`bare`) and full-bleed (`flush`)
variants are in `references/ui-style.md`. Use its classes and
colour variables; add no CSS framework, and no literal colours. Look at each
page at desktop and phone width, light and dark.

If the user wants wallpapers behind the pages, read
`references/wallpapers.md`: the admin finds them on Wallhaven (its public
API, no key, safe-for-work only), the server downloads them
(`assets/wallhaven.mjs`), and each visitor picks one on Settings
(`assets/ui/wallpaper.js`), with the windows partly see-through.

## 7. Backups to a NAS

Read `references/backups.md` before writing a backup. In short: one command
(`<app> backup run`) makes a folder per run (the dump, written under a
temporary name and renamed when complete), puts it in the backup folder (or
the NFS export), removes ones older than the days the admin set, and records
the outcome for the page. The page, `assets/backup.timer` and the updater all
run it.

- **The backup folder first.** The Proxmox host mounts one NFS share from
  the NAS (Datacenter → Storage → NFS, at `/mnt/pve/<id>`) and passes a
  folder from it into the container at `/backup`
  (`sh pve-template.sh backup <ctid> <folder>`: adds or replaces the
  mount point). **The container's uids never reach the NAS**: a bindfs mount
  on the host shows the folder as the app's user inside and writes as the
  host's root outside, so the NAS lets in only Proxmox (Maproot, never
  Mapall) and a breakout has no rights on the share. The same for any other
  NAS folder: `pve-template.sh share <ctid> <folder> <path>`. While
  `/backup` is mounted, backups go there as ordinary files and the NFS
  settings are not used; a `/backup` that isn't a mount point is never
  written to. Python: `assets/backup_folder.py` (same calls as
  `nfs_client.py`'s backup flow); Node: `assets/backup-folder.mjs`
  (`folderClient()` answers the NFS client's calls on a folder). Units that
  back up get `ReadWritePaths=-/backup`. The page shows a **Backup folder**
  card (folder inside it, days to keep, Test) in place of the NFS fields.
  Write `docs/backup-folder.md` for the user, with the sections in the
  reference.
- **The NFS export is the fallback**, for a container with no backup folder:
  the app connects itself, since an unprivileged container can't mount
  NFS: `assets/nfs-client.ts`, an NFSv4.2 client with no dependencies, or
  for a Python app `assets/nfs_client.py`, the same client in Python, which
  also does the backup run, list and fetch. No SMB, no cloud drive: an
  off-site copy is the NAS's job.
- For NFS, give every unit that runs a backup `CAP_NET_BIND_SERVICE` and
  nothing else, so it connects from a reserved port and the NAS can keep
  "Allow non-root mount" off (`assets/backup.service`, and the commented
  lines in `assets/app.service`).
- Only admins of the whole server choose the NFS export.
- On NFS "permission denied", say whose folder it is against the uid/gid
  sent (the Python client does this; in TypeScript append `accessHint`):
  the fix is Mapall on the export or matching ids, not root.
- Test against `assets/fake-nfs-server.ts` (Python: `assets/fake_nfs.py` with
  `assets/test_nfs_client.py`), as root and as an ordinary user.
- Tell the user the NAS steps and the security points in the reference: a
  dataset and NAS user of its own, one allowed address, and ZFS snapshots,
  since the app can delete its own backups.

## 8. Getting it running, and when it doesn't

`references/proxmox.md` has the host-side steps: downloading into
`/var/lib/vz/template/cache`, creating the container (unprivileged, nesting
on), bind mounts and their ownership, the root password, `pct enter`, and
extras such as Tailscale that need a device passed in.

When a container made from the template misbehaves, don't guess from the
symptom. Open the image and look:

```sh
python3 scripts/check-template.py <template>.tar.zst --list | grep -E 'bin/login|ssh_host|machine-id'
```

Then find the symptom in `references/pitfalls.md`. Give the user two things:
the one-time fix for the container they already have (through
`pct enter <ctid>` on the host, which needs no login), and the fix in the
build so new containers are right.

## 9. HTTPS

Every container is reached only over HTTPS, as DMS is. Read
`references/https.md`. In short: Caddy 2.11.9 (the Caddy project's `.deb`, pinned by
checksum in `assets/caddy-install.sh`; not Debian's 2.6.2) listens on 80 and 443 and
passes requests to the app on `127.0.0.1`; `tls internal` certificates come
from a certificate authority Caddy creates in each container at first boot
(never in the image, never in a backup); port 80 serves only the public root
at `/ca.crt` and redirects everything else; HSTS for 30 days.

- Copy `assets/tls.sh` as `/usr/local/sbin/<app>-tls`, `assets/caddy.conf`
  as `caddy.service.d/<app>.conf` and `assets/caddy-install.sh` as
  `deploy/caddy-install.sh` (the installer and the build run it; never `caddy`
  from apt); add `caddy.service` to the enabled units.
- HTTP/1.1 and HTTP/2 only (`protocols h1 h2`, in `tls.sh`): with HTTP/3 on,
  anything holding UDP 443 stops Caddy from starting at all.
- First boot runs `<app>-tls setup` and puts the https address, `/ca.crt`
  and the root's fingerprint in `/etc/motd` and `/etc/issue`.
- The installer brings an install from before HTTPS over on a running
  system (installs Caddy, `setup`, restarts Caddy and the app); the build
  asserts no CA or key is in the image.
- The app trusts `X-Forwarded-For` only from 127.0.0.1, sets `Secure`
  cookies behind `X-Forwarded-Proto: https`, and shows the fingerprint and
  `/ca.crt` on its Settings. Every non-browser client trusts the root (or a
  root the user confirmed); none switches checking off.

## 10. Outside access through the VPS

If the container will be published to the internet (a public VPS with
Caddy and Pocket ID, a WireGuard tunnel to a gateway container on the LAN),
the app checks Pocket ID itself as well. Read `references/outside-auth.md`.
In short: a request whose client address is the gateway's is let in only
with a valid Pocket ID ID token in `Authorization: Bearer` (signature
against Pocket ID's keys, issuer, audience, expiry, this app's group; 401,
403, or 503 if Pocket ID can't be reached, never let through). Every other
LAN address works as before, local passwords included.

- Copy `assets/outside-auth.mjs` (Node, `jose`) or `assets/outside_auth.py`
  (Python, PyJWT) and call it first in the request handler, before static
  files, login and the API.
- The client address is the last `X-Forwarded-For` entry, and only when the
  connection comes from 127.0.0.1 (the container's own Caddy).
- Its settings are `/etc/<app>/outside-auth.conf`, written from the Proxmox
  host only (`pct exec`), never from a web page. No file: not published,
  nothing checked. A bad file: the app doesn't start. Settings shows the
  state read-only.
- Tests sign tokens with a key pair made in the test and a local JWKS
  server, and cover every refusal and a good token.

## 11. What "done" means

- The build script ran (in CI if not locally) and `check-template.py` passes.
- If it updates itself: the updater was run against real releases (install,
  up to date, rollback, bad checksum), and the first boot asks for an update.
- You have said plainly what was tested and what wasn't. You can rarely boot
  the template on a real Proxmox host yourself; if nobody has, say so, and
  list what to look at on the first boot: the console login, `systemctl
  status <app>-firstboot <app>`, the web page.
- If it backs up: a backup was run to the backup folder (a temporary
  folder with `BACKUP_DIR` and `BACKUP_DIR_MOUNT_CHECK=0` in tests, or a
  real `/backup`; say which) and to an NFS export (real or the fake server),
  a `/backup` that isn't a mount point was refused, old ones were removed,
  and one was restored.
- Its pages use `assets/ui/`: each in the full-width window with its title
  bar, Settings as a row of tabs, and they were looked at in light and
  dark, desktop and phone.
- A release was pushed as `references/releasing.md` says, and the release
  (and template release) checked for its assets.
- It answers only over HTTPS: http redirects, `/ca.crt` downloads and its
  fingerprint matches the console's, the app's own port is closed to the
  network, and every client besides browsers still connects (say which you
  tried).
- The docs tell someone who has never seen the repository how to get from
  the release page to a logged-in application, including trusting the root
  certificate on each device.
- If it's reached from outside: from the gateway's address it answers 401
  without a token and with a forged `X-Forwarded-For`, 403 for a user not in
  its group, and the app through the VPS for one who is; from the rest of
  the LAN nothing changed.
