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
| `/var/lib/myapp/update-config` | `myapp:myapp 0750` | what the app asks for: `run-now`, `auto` |
| `/var/lib/myapp/update-status` | `root:myapp 0750` | `status.json`, written by the updater, read by the app |
| `/var/cache/myapp-update` | `root:root 0700` | downloads and the previous version, for rolling back |

and one root-owned file, `/etc/myapp/update-repo` (`owner/name`), written
by the installer from a variable such as `MYAPP_UPDATE_REPO`, so a fork can
update from itself.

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
- **Find the latest release without the API.**
  `https://github.com/<repo>/releases/latest` redirects to
  `/releases/tag/<tag>`, skipping drafts and pre-releases, and assets come
  from `/releases/download/<tag>/<name>`. Neither counts against the API's 60
  requests an hour per address (pitfall 9). Use the API only for what needs
  it (a repository's id, a list of releases), with an optional token.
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

## Wiring it into the template

1. The application's installer installs `update.sh` as
   `/usr/local/sbin/myapp-update` (0755), the three units, the directories
   above and `/etc/myapp/update-repo`, and enables `myapp-update.timer` and
   `myapp-update.path`.
2. The build script adds them to `UNITS` (so they are checked as enabled)
   and `REQUIRE=(... usr/local/sbin/myapp-update)`.
3. The installed program records its version in `$LIB/VERSION`, which the
   updater compares (and the app can show).
4. The app: a page that writes `run-now` and `auto`, and reads
   `status.json`. The app's process needs no new privileges.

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
