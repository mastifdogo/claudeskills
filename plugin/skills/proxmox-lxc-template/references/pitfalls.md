# Pitfalls, each one met for real

Each entry: what you see, why, the fix for a container that already exists,
and the fix in the build.

## 1. The console goes back to `login:` without asking for a password

**Why.** The image has no `/usr/bin/login`. Up to Debian 12 the `login`
package was installed in every system; from Debian 13 it has to be asked
for, and `mmdebstrap --variant=apt` installs only apt and what it depends
on. `agetty` prints the prompt, tries to run `login`, fails, and starts
again. No username or password works. The application itself is unaffected,
which is why this ships unnoticed.

**Existing container.** On the Proxmox host: `pct enter <ctid>` (needs no
login), then `apt update && apt install -y login`, then `passwd` if no root
password was set when the container was created.

**Build.** Add `login` to the package list and assert it:
`[ -x "$root/usr/bin/login" ] || { echo "no login program" >&2; exit 1; }`.

**General lesson.** Moving to a newer distribution release changes what is
installed by default. List every package the container needs, and assert the
ones a person will notice are missing only when it is too late: `login`,
`systemd` as init (`/sbin/init`), `ca-certificates`, the network tools,
`openssh-server` if SSH is promised.

## 2. `root` is refused over SSH, or has no password at all

**Why.** The template sets no root password (it must not). Proxmox sets the
one typed in "Create CT"; if that field was left empty there is none. And
Debian's `sshd` refuses root password logins by default.

**Fix.** `pct enter <ctid>` then `passwd`. Document that the root password
is the one from "Create CT", and that the application's own login is a
different thing. Don't enable root password SSH in the image.

## 3. The service fails with `status=226/NAMESPACE`, or Debian 13 behaves oddly

**Why.** systemd sandboxing (`ProtectSystem=`, `PrivateTmp=`, …) and newer
systemd itself need the container's **nesting** feature in an unprivileged
container.

**Fix.** `pct set <ctid> --features nesting=1` and restart the container.
Say "enable nesting" in the create instructions and set it in any script
that creates the container.

## 4. The app can't write to its bind-mounted data directory

**Why.** In an unprivileged container, UID *n* inside is UID 100000+*n* on
the host. A host directory owned by root or by a NAS user isn't writable by
the service user.

**Fix.** Give the service user a fixed UID in the image (e.g. 990), and
pass the directory in with `pve-template.sh share <ctid> <host dir> <path>`
(bindfs: the app's user inside, the host's root on the NAS). Not a `chown` to
100990 or Mapall: both let a container's uid in on the NAS. Have first boot test the directory and print a clear warning.

## 5. Building on an Ubuntu machine fails to verify Debian packages (or a new Debian release's)

**Why.** apt on Ubuntu doesn't trust Debian's archive keys, and an older
`debian-archive-keyring` doesn't know a newer release's keys.

**Fix.** Write sources with `[signed-by=/usr/share/keyrings/debian-archive-keyring.gpg]`,
check that file exists before starting, and in CI install the keyring
package **from the suite being built** (download the `.deb` from
deb.debian.org, verify its SHA256 from that suite's `Packages` file). Install
the keyring package in the image too, so the same path works inside.

## 6. The distribution's database is too old (or too new to trust yet)

**Why.** Debian 12 ships PostgreSQL 15, Debian 13 ships 17; the project's
own repository (apt.postgresql.org) has every supported version for both.

**Fix.** Add that repository in the customize hook (key downloaded and
checked to be a key, `signed-by`, the suite's codename + `-pgdg`), install
`postgresql-<N>` explicitly, and assert the binary is there. The image needs
`/etc/resolv.conf` for that step only: copy the host's in and remove it
again. Run the tests against the same major version (a `services:` container
in CI) and put matching client tools on the runner if tests call `pg_dump`.

Moving existing servers to a newer major version is a separate, risky job:
back up first, keep the old cluster, `pg_upgradecluster`, check the app
answers, put the old cluster back if it doesn't, and let the admin opt out.
A dump made by a newer `pg_dump` can't be restored by an older server.

## 7. Every container has the same secrets, or the same SSH host keys

**Why.** They were created while building the image.

**Fix.** In the customize hook: `rm -f /etc/ssh/ssh_host_*`, empty
`/etc/machine-id`, remove `/var/lib/dbus/machine-id` and `/etc/hostname`,
and `pg_dropcluster` the cluster the package made. Create all of them at
first boot. `check-template.py` fails an image that still has them.

## 8. The app starts before first boot finished

**Why.** Nothing orders the two units.

**Fix.** A drop-in for the app's unit: `Requires=<app>-firstboot.service`
and `After=` it. The first-boot unit has `ConditionPathExists=!<state file>`;
a unit skipped by its condition still satisfies `Requires=` on later boots.
Write the state file as the very last step.

## 9. "GitHub answered 403" from the container's updater

**Why.** Unauthenticated GitHub API requests are limited to 60 an hour per
address. An updater that checks the app and several plugins, plus a person
pressing "check now", uses that up. The 403 clears within the hour.

**Fix.** Read the `x-ratelimit-remaining` and `x-ratelimit-reset` headers and
say so in the error, with the time to try again. Take the token saved on
the Updates page (`references/updates.md`, "A private repository"; 5,000
an hour, and the only way to read a private repository), or one from the
environment file, send it only to GitHub's API host, and document it. Don't ask GitHub more often than needed; a source
archive URL on the API host counts too.

## 10. Tailscale (or anything needing a device) won't start in the container

**Why.** `tailscaled` needs `/dev/net/tun`, which an unprivileged container
doesn't have.

**Fix (host).** Add to `/etc/pve/lxc/<ctid>.conf`, then `pct reboot <ctid>`:

```
lxc.cgroup2.devices.allow: c 10:200 rwm
lxc.mount.entry: /dev/net/tun dev/net/tun none bind,create=file
```

Then `systemctl enable --now tailscaled && tailscale up` inside. This is
per-container configuration; it can't go in a template.

## 11. A program that only listens on 127.0.0.1 can't be reached from the app

**Why.** Bridges and helpers (a mail bridge, a local model server) often
bind to localhost only, so they must run in the same container as the app,
and they count toward its memory.

**Fix.** Install them in the same container and raise its memory
(`pct set <ctid> -memory 1024`). If such a helper uses a certificate it made
itself, the app needs an explicit "accept this server's own certificate"
setting rather than turning verification off everywhere.

## 12. A build succeeds but the template is broken

**Why.** Package installs inside a chroot can fail quietly, and nothing
looked at the result.

**Fix.** After every install step, check the file it should have produced
and stop if it isn't there. Run `check-template.py` on the finished archive.
State in the hand-off whether anyone has booted the template.

Run the application for real inside the image before it is packed: in the
customize hook, `chroot` in as the service user and make it do its job once
(start and print its version, open its database library, produce one output
file). That is the same binary, user and libraries the container will have,
and it catches a missing shared library or a wrong path that no file check
does. The build script's `SMOKE_TEST` is for this.

## 13. The build says a file is missing from the image, but the installer put it there

**Why.** The path goes through a symlink with an absolute target, such as
`/opt/myapp/current -> /opt/myapp/releases/v1.2.3`. A check made from
outside the image (`[ -e "$root/opt/myapp/current/bin/myapp" ]`) follows
that link on the *build machine*, where the target doesn't exist. Inside a
running container it would have been fine.

**Fix.** Check from inside (`chroot "$root" test -e /opt/…`, which the build
script's `need` does), and make links the installer creates relative
(`ln -sfn "releases/$version" /opt/myapp/current`) so they mean the same
thing from anywhere. `check-template.py --require` follows links inside the
archive, and notes links that point at a build directory.

## 14. A new container skips first-boot setup, or the app starts unconfigured

**Why.** The "already set up" state file was inside the data directory, and
the data directory is a mount from the host that an earlier container
already used. The new container finds the file and never runs its own setup.

**Existing container.** `pct exec <ctid> -- rm <state file>` and restart
it; first boot then runs.

**Build.** Keep the state file on the container's own disk
(`/etc/<app>/provisioned`), never under the data directory. The same goes
for anything else that belongs to one container rather than to the data.

## 15. "I don't want to set it up on the command line"

**Why.** A container's Console tab in Proxmox is a text terminal; nothing
graphical can be shown there. Setup that needs the console (reading a
generated password out of a file, editing an environment file) is the part
people get stuck on.

**Fix.** Put all setup in the application's own web page, and make the
console's only job to say where that page is:

- The one exception is the first password. First boot generates it into a
  root-only file and `/etc/motd` says where (`pct exec <ctid> -- cat
  /root/<app>-admin-password` on the host reads it without logging in). The
  first sign-in then asks the admin to choose their own (stored hashed; 4
  characters or more), and the generated one stops working. A page that lets
  the first visitor choose the admin password needs no console, but until
  someone uses it anyone who can reach the container can take the account:
  don't.
- Keys, tokens and other settings are saved from that page into the
  application's database, not typed into `/etc/<app>/<app>.env`. The one
  exception is the GitHub token for a private repository: the page hands it
  to the root updater, which keeps it in `/etc/<app>/github-token` (root,
  0600), where the app can't read it back.
- `/etc/issue` shows the address above the login prompt:
  `http://\4:8080/` (agetty replaces `\4` with the container's IPv4
  address each time it draws the prompt).
- One way back in from the host for a forgotten password, documented:
  `pct exec <ctid> -- <app> reset-admin-password`, after which the page
  asks for a new one. If that command runs as root, have it switch to the
  service user first (`runuser -u <app> --`), or it leaves root-owned
  files in the data directory that the service can't write.

## 16. A release tag was pushed and the release failed; re-running it fails again

**Why.** The template is first built for real by the release workflow, so
the tag was the first time anyone found out it doesn't build. A tag points
at one commit: re-running the workflow builds the same broken commit.

**Fix.** Build the template on every push as well (`assets/ci.yml`: the
release tarball, the template and `check-template.py`, nothing published),
and tag only a commit whose CI is green. After a failed release, publish
the fix under a new tag; don't move the old one unless the owner asks.

## 17. The installer downloads something, and the build can't check it

**Why.** A voice model, a runtime or a prebuilt binary fetched while the
image is built. Two things go wrong: the chroot has no `/etc/resolv.conf`,
so the download fails; or it succeeds with no checksum, and the image
contains whatever the server sent that day.

**Fix.** Set `INSTALL_NEEDS_NETWORK=1` (name resolution for that step only).
Pin a SHA-256 for every download and stop on a mismatch. If the checksum
can't be found beforehand, have the first CI build print it, then pin that
value and remove the printing. A size check is not a checksum.

## 18. The application should update itself, but it runs unprivileged

**Why.** The service user can't (and shouldn't) replace root-owned code or
restart its own unit.

**Fix.** The application only *asks*. It writes an empty request file
(`run-now`) in a directory it owns; a `.path` unit
(`PathExists=<that file>`) starts a root oneshot that:

1. deletes the request file first (a failing update must not be started
   over and over);
2. finds the latest release of the repository named in a root-owned file,
   never one the service wrote, checks the tag against a strict pattern,
   downloads it and verifies it against the release's `SHA256SUMS`;
3. backs up, keeps a copy of the installed program, runs the release's own
   installer (the one path again), restarts the service, and puts the copy
   back if the service doesn't answer.

The whole method, with a working updater and its units, is in
`references/updates.md` and `assets/update.*`. Find the latest release
through github.com's redirect rather than the API, so pitfall 9 doesn't
apply to it.

## 19. Backups to the NAS: the export can't be mounted, or NFS is refused

**Why.** An unprivileged container can't mount NFS (the kernel
refuses network filesystems in a user namespace), so `mount` fails however
it's set up. An app that speaks NFS itself is then refused by the NAS
because it connects from an ordinary port: NFS servers want one below 1024
unless "Allow non-root mount" (`insecure`) is on, and the service user may
not open one.

**Fix.** Don't make the container privileged and don't turn on "Allow
non-root mount" (it opens every export on the NAS). Have the app connect
itself from a reserved port, with `CAP_NET_BIND_SERVICE` (and no other
capability) in its units, as `references/backups.md` describes.

**"permission denied (check the export's owner or Mapall user)"** comes
after the connection worked: the uid/gid the app sends (990 by default)
doesn't own the folder or can't write to it. On TrueNAS set the export's
Mapall User and Group (Shares → NFS → edit → Advanced Options) to the
dataset's owner, or set the app's uid/gid to the owner's; a root-owned
dataset needs an ordinary owner first. The clients' message names the
folder's owner and mode.

## 20. "Your connection is not private", or a client refuses the container

**Why.** The container answers only over HTTPS, with a certificate from a
certificate authority made in that container (`references/https.md`). A
device or program that hasn't been told to trust its root warns or refuses.
After the container is rebuilt from the template the root is a new one, and
a browser that visited the old one refuses outright for 30 days (HSTS).
`curl` failing on `https://<ip>/` while `https://<name>/` works means the
address isn't one of the certificate's names.

**Fix.** On the device: download `http://<name>/ca.crt`, compare its SHA-256
with the console's (`<app>-tls fingerprint`), install it as a trusted root.
For a program: give it the file (`NODE_EXTRA_CA_CERTS`, `--cacert`,
`cafile=`), never a "don't verify" switch. For a missing name:
`<app>-tls add-name NAME`. Android apps ignore user-installed roots unless
their network security config allows them. `bind: permission denied` from
Caddy is nesting: see the end of `references/https.md`.

## 21. "Connection refused" on 443, and Caddy restarting over and over

**Symptom.** Port 80 may answer or not, 443 refuses, and `journalctl -u caddy`
repeats `listen udp :443: bind: address already in use` with a climbing
restart counter.

**Cause.** HTTP/3 needs UDP 443 as well as TCP 443. When anything else in the
container holds UDP 443, Caddy gives up on every port, not just HTTP/3.

**Fix.** The Caddyfile's global options carry `servers { protocols h1 h2 }`
(`assets/tls.sh` writes it), so Caddy never asks for UDP. On an app from
before that: update it (`<app>-tls sync` runs before every Caddy start and
rewrites the Caddyfile), then `systemctl restart caddy`. `ss -ulpn 'sport = :443'`
shows what holds the port.

**TCP 443 or 80 held too (`listen tcp :443: bind: address already in use`).**
Something else answers on that port, very often `tailscaled`: a
`tailscale serve` or `funnel` set up before the app had HTTPS listens on the
container's Tailscale address. Caddy covers that address itself (it is one of
the certificate's names once `<app>-tls sync` sees it), so the serve is no
longer needed: `tailscale serve status`, then `tailscale serve reset` and
`systemctl restart caddy`. `assets/tls.sh` warns about any such holder,
naming it, in `journalctl -u caddy` (sync runs before every start) and in the
installer's output (setup). `ss -ltnp 'sport = :443'` shows it by hand.
