# Updates from GitHub, inside the container

A container made from the template keeps running the version it was built
with unless something updates it. This is the method that works for an
application that runs unprivileged (pitfall 18), taken from Ledger, which
updates itself this way in production. The starting files are
`assets/update.sh` (the root updater, POSIX sh) and `assets/update.service`,
`update.timer`, `update.path`. Replace `myapp` and the paths, as with the
other assets.

## The shape

```
 app (user myapp)                         root
 ─────────────────                        ─────────────────────────────────────
 writes /var/lib/myapp/update-config/     myapp-update.path  ── run-now appears ─┐
          run-now   ("Check now")         myapp-update.timer ── every night ─────┤
          auto      ("on" = automatic)                                           ▼
                                          myapp-update.service → /usr/local/sbin/myapp-update
 reads  /var/lib/myapp/update-status/       reads /etc/myapp/update-repo (root's)
          status.json                       downloads, checks, installs, restarts,
                                            rolls back, writes status.json
```

Three directories keep the privileges apart, created by the application's
installer:

| Directory | Owner, mode | Holds |
|---|---|---|
| `/var/lib/myapp/update-config` | `myapp:myapp 0750` | what the app asks for: `run-now`, `auto`, `github-token` |
| `/var/lib/myapp/update-status` | `root:myapp 0750` | `status.json`, written by the updater, read by the app |
| `/var/cache/myapp-update` | `root:root 0700` | downloads and the previous version, for rolling back |

and two root-owned files: `/etc/myapp/update-repo` (`owner/name`), written
by the installer from a variable such as `MYAPP_UPDATE_REPO`, so a fork can
update from itself; and `/etc/myapp/github-token` (`root:root 0600`), a
read-only GitHub token for a private repository, which only the updater
writes (see "A private repository" below).

## Rules, each for a reason

- **The app only asks; it never names what to install.** It writes empty
  request files. The repository comes from the root-owned file and the
  version from GitHub. Anything the service user writes is something an
  attacker who got into the app can write: the updater accepts the word `on`
  in `auto` and the existence of `run-now`, nothing else. If the app may
  change the repository (after a rename), accept the new name only when
  GitHub's API says it has the same repository `id` as the installed one.
- **Delete a request before acting on it.** A `.path` unit restarts the
  service while the file exists; an update that fails would otherwise be
  retried in a loop.
- **Find the latest release without the API, unless there is a token.**
  `https://github.com/<repo>/releases/latest` redirects to
  `/releases/tag/<tag>`, skipping drafts and pre-releases, and assets come
  from `/releases/download/<tag>/<name>`. Neither counts against the API's 60
  requests an hour per address (pitfall 9). A private repository answers
  404 there: with a token saved, use the API for everything (next section).
- **Check the tag against a strict pattern** (`^v\d+\.\d+\.\d+(-[0-9A-Za-z.]+)?$`)
  before it goes into a path or a URL, and the repository against
  `^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$`.
- **Verify, then unpack.** Download `SHA256SUMS` and the release tarball
  (with a size cap) into the root-only cache, compare the checksum, unpack
  with `--no-same-owner`, and check the files you are about to run are there.
  The release workflow already publishes `SHA256SUMS` (`assets/release.yml`).
- **Install with the release's own installer** (`deploy/install.sh`), the
  same one the template build and a manual install use. One install path.
- **Back up first, keep a copy, check it started, roll back if not.** Back up
  the database (if the app has one) and stop if the backup fails: nothing
  installed is better than an upgrade with no way back. Copy the installed
  program aside, install, restart, then poll the app's health URL for about a
  minute. If it doesn't answer, put the copy back and restart. Database
  migrations must therefore be safe to run under the old version too, or the
  backup is the way back: say which in the release notes.
- **Tell the app what happened.** Write `status.json` atomically (temp file,
  `chmod 0640`, `chgrp myapp`, `mv`) at each step: state `running`, `ok` or
  `error`, a sentence a person can read, the versions. The app shows it on
  its Updates page and offers "Check now". A failed update leaves the old
  version running and says why; it is not a reason to page anyone.
- **Automatic updates are off by default**, switched on in the app, and
  happen once a day at most: the timer starts the service every night (and
  five minutes after boot, with `Persistent=true` catching a night the
  container was off), and the updater runs only if the last automatic check
  is older than 20 hours. The updater decides, so the timer stays simple.
- **First boot catches up.** A template is built once and used for months.
  Have `firstboot.sh` write `run-now` at its end (after the app's directories
  exist): the new container then installs the newest release on its first
  start, whatever the template shipped. Say so in the release notes, and
  that it needs the container to reach github.com.
- **Reboots are separate.** If the app offers "Reboot now" or a reboot after
  updating, that is another request file the same root service handles
  (`reboot-now`), never something the app does.

## A private repository: a read-only token per container

Once the repository is private, github.com's pages and download links
answer 404 to the container, and only GitHub's API, with a token, serves the
releases. Every container keeps its own token. DMS, Ledger, the wiki,
Devotion and the print server all do this; `assets/update.sh` has it.

- **The token**: fine-grained, *Only select repositories* → the app's own
  repository, *Repository permissions* → **Contents: Read-only**, nothing
  else (github.com → Settings → Developer settings → Fine-grained tokens).
  One per repository, so a container's token reads nothing else.
- **Saved on the Updates page, kept by root.** The page has a *GitHub token*
  field (password type) with *Save token* and *Remove*. The app checks it
  looks like a token (`^[A-Za-z0-9_]{20,255}$`, which fits `github_pat_…` and
  `ghp_…`), writes it, or the word `clear`, to `update-config/github-token`
  (mode 0600, created fresh, never through a link), and never keeps it. The
  `.path` unit watches that file too. The updater, before anything else,
  takes it: reads it only if it is a regular file and not a link (an
  attacker in the app could point it at a root-only file), deletes it,
  checks it again, and writes `/etc/<app>/github-token` (umask 077, temp
  file, `mv`), or removes that file for `clear`. Saving counts as *Check
  now*, so the token is tried at once, and every message of that run
  starts with "GitHub token saved." (or removed, or "was not saved: it
  doesn't look like one"). An app whose page runs as root (the print server)
  still hands it over the same way.
- **The page never sees it again.** status.json gains `"token": "saved"` or
  `"none"`, which the page shows ("A token is saved." and *Remove*), and
  "Handing the token to the updater…" while the request file is still there.
- **Only to the API, never on a command line.** With a token, the updater
  asks `GET https://api.github.com/repos/<repo>/releases/latest` (or
  `/releases/tags/<tag>` for a version named by hand), takes the tag and
  each asset's `id` from the JSON, and downloads
  `/repos/<repo>/releases/assets/<id>` with `Accept: application/octet-stream`.
  GitHub answers that with a redirect to a signed address on another host,
  which must get no token. curl drops a custom `Authorization` header on a
  redirect to another host; give it as `-H @<file>` from a 0600 file in the
  root-only cache (removed by a `trap … EXIT`), never as an argument, which
  `ps` shows. Python's urllib keeps headers across redirects: use
  `req.add_unredirected_header("Authorization", …)`. Node's fetch: fetch the
  API with `redirect: "manual"` and follow `Location` without the header.
  The JSON needs a parser: `python3 -I -c` where the container has Python,
  else the app's own runtime (Devotion uses its release's `node`).
- **Say what to do.** Without a token, github.com's 404 becomes "…does not
  exist or is private (a private repository needs a read-only GitHub token,
  saved on the Updates page)". With one: 401 → "GitHub refused the saved
  token (expired or deleted?): save a new one on the Updates page"; 404 →
  "no published release, or the token can't read it (it needs Contents:
  read)". Never put the token in a message or in status.json.
- **Without a token nothing changes**: public repositories keep the redirect
  path and its missing rate limit.
- **Keep it out of backups.** A backup that copies `/etc/<app>` leaves
  `github-token` out (and a restore never writes it).
- **New containers**: the host puts the token in before the first start
  (`references/proxmox.md`, `assets/pve-template.sh token <ctid>`), so first
  boot's `run-now` installs the newest release from the private repository.
  Without it, first boot's check fails and the Updates page says to save a
  token; nothing else breaks.
- **Test it**: give the updater's test a stand-in API (`MYAPP_UPDATE_API`)
  that answers only one good token (401 for another, 404 without, as for a
  private repository), lists assets with ids, and redirects asset downloads
  to `http://localhost:<port>/…` while the API is `127.0.0.1` (another host,
  so you can check no token arrives there). Check: no token and private →
  says to save one; a saved token → kept 0600 and installs through the API;
  junk or a symlinked request → not kept; a refused token → says so;
  `clear` → removed; the token appears in no output or status. A proxy in
  front of the real api.github.com may swap credentials, so test refusals
  against the stand-in, not GitHub.

## Wiring it into the template

1. The application's installer installs `update.sh` as
   `/usr/local/sbin/myapp-update` (0755), the three units, the directories
   above and `/etc/myapp/update-repo`, and enables `myapp-update.timer` and
   `myapp-update.path`. It never creates or overwrites
   `/etc/myapp/github-token`.
2. The build script adds them to `UNITS` (so they are checked as enabled)
   and `REQUIRE=(... usr/local/sbin/myapp-update)`.
3. The installed program records its version in `$LIB/VERSION`, which the
   updater compares (and the app can show).
4. The app: a page that writes `run-now`, `auto` and `github-token`, and
   reads `status.json`. The app's process needs no new privileges.
5. Ship `assets/pve-template.sh` as `deploy/pve-template.sh` with `REPO` and
   `APP` filled in, for the Proxmox host.

## Testing it without a Proxmox host

The updater can be run against a real repository's releases from a scratch
directory: copy it, point its paths at the scratch directory, put fake
`systemctl` and `chgrp` scripts first in `PATH`, replace the install step
with copying the release's `VERSION`, and serve the health URL with
`python3 -m http.server`. Then check, in order: no request means it does
nothing; `run-now` installs the newest release and deletes the request; a
second run says up to date; with the health server stopped it rolls back;
an altered download fails the checksum; `auto` with any word but `on` does
nothing; an invalid repository is refused. Say which of these you ran.

## Optional: pages-only releases

Ledger also ships releases that change only the web pages: its release
carries an `UPDATE.json` naming the server version the pages go with and a
small archive of them, and when the installed server is that version the
updater swaps the pages without a backup or restart. Worth it only when
web-only releases are frequent; otherwise every release is a full update.

`assets/release.yml` already publishes both (`<app>-web-<tag>.tar.gz` and
`UPDATE.json`) beside the full tarball. `assets/update.sh` ignores them and
always does a full update, which stays correct, since every release has the
full tarball. To take the short path, have the updater read `UPDATE.json`
first: when its `server` equals the installed server version, check the web
tarball against `SHA256SUMS`, unpack it beside the current pages, swap them
in with one `mv`, and write the new version, without backup or restart.
Ledger's own updater (`backend/src/updater.ts` in mastifdogo/Bookeeping)
does this.
