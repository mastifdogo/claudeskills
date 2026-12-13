# Backups to a NAS, from an unprivileged container

How Ledger backs up its database to a NAS, written so any app in such a
container can do the same. Ledger's own code is the reference:
`backend/src/backup.ts` (the backup run, SMB, folder and Google Drive) and
`backend/src/nfs.ts` (the NFS client, copied here as `assets/nfs-client.ts`).

## The shape

- **One command does a backup**: `myapp backup run`. The app's "Back up now"
  button, a systemd timer (`assets/backup.timer` → `assets/backup.service`)
  and the updater, before it installs a release, all run that same code.
- **Each run is one folder**, named with its date, time and UTC offset
  (`myapp-2026-11-11_02-30-00-0600`): the database dump (`pg_dump -Fc`), and
  anything else worth having beside it (CSV copies, uploaded files). Write it
  under a temporary name (`.myapp-….tmp`) and rename it when complete, so a
  half-written backup never looks like a good one.
- **Old backups are removed by the time in their name** after the number of
  days the user chose; never by file dates, which a copy can change.
- **Settings and the last run's outcome** live in a state directory
  (`/var/lib/myapp/backup`, mode 0700, owned by the service user), outside
  the database, so passwords and tokens are not inside the dumps.
- **The page shows** the last run (ok / warning / error, per destination),
  the newest backups at each destination, a **Test** button per destination,
  and **Back up now**. A failed scheduled backup also goes on the dashboard.
- **Restoring** lists the backups at each destination, fetches one into the
  state directory, checks it (`pg_restore --list`), then restores it.

## Why the container can't just mount the share

An unprivileged container can't mount NFS or SMB: the kernel refuses mounts
of network filesystems from inside a user namespace. So there are two ways,
and Ledger offers both (plus Google Drive as the off-site copy):

| | The app connects itself | The host mounts, the container gets a folder |
|---|---|---|
| Set up on | the NAS and the app's page | the NAS, the Proxmox host (`pct set … -mpN`) and the app |
| Moves with the container | yes | no (redo on the new host) |
| NAS sees | the container's IP address | the host's IP address |
| How | SMB: `smbclient` (password in a 0600 file); NFS: `assets/nfs-client.ts` | any filesystem the host can mount |

## SMB: `smbclient`, no mount

Ledger runs `smbclient //server/share -A <auth file> -s <own smb.conf> -m SMB3 -c "<commands>"`:

- The password goes in a file only the service user can read, deleted after
  each run; never on the command line.
- Give smbclient its own small `smb.conf` with its lock, state, cache and
  private directories in the backup state directory: the sandboxed service
  can't write anywhere else. With `RestrictAddressFamilies=AF_UNIX AF_INET
  AF_INET6` it can't list network interfaces (netlink), so set
  `interfaces = 127.0.0.1/8` and `name resolve order = host wins bcast`, or
  it stops with "Could not determine network interfaces".
- Map `NT_STATUS_*` codes to plain words (wrong password, no such share,
  can't reach the server, disk full).
- File names become part of smbclient's commands: refuse names with quotes,
  semicolons or backslashes rather than quoting them.
- Install `smbclient` in the template (`PACKAGES` and `REQUIRE`).

## NFS: the app's own NFSv4.2 client, no mount

`assets/nfs-client.ts` is a dependency-free NFSv4.2 client (TypeScript with
erasable syntax only; Node 22.18+ runs it as is). One TCP connection to port
2049 (no portmapper or mountd), a session, then COMPOUND calls: `mkdirp`,
`upload` (overlapping WRITEs, then COMMIT), `readdir`, `download`,
`removeTree`, `rename`, `freeBytes`. `withNfs(target, fn)` connects, runs
`fn` and always ends the session.

The settings are: server, export path (`/mnt/tank/backups`), a folder inside
it, and the uid/gid to send (AUTH_SYS: there is no password).

**Reserved port.** NFS servers only take connections from ports below 1024
unless "Allow non-root mount" (`insecure`) is on, and that setting applies to
every export on the NAS. So the client connects from a port in 665–1023 (as
the kernel's client does), trying another while one is taken. That needs
`CAP_NET_BIND_SERVICE`, and only that, in every unit that runs a backup:

```ini
CapabilityBoundingSet=CAP_NET_BIND_SERVICE
AmbientCapabilities=CAP_NET_BIND_SERVICE
```

It works with `User=` and `NoNewPrivileges=yes`, and in an unprivileged
container (the container has its own network). Without the capability the
client falls back to an ordinary port; have the Test button say so, since
the NAS will then refuse it unless non-root mounts are allowed. The client
remembers per process whether reserved ports work.

**Test it** against `assets/fake-nfs-server.ts`: a small NFSv4.2 server over
a local directory, with `secure: true` to refuse ordinary ports and
`minor: 1` to play a server without 4.2. Set `NFS_PORT=<its port>` for the
client. Run the tests both as root and as an ordinary user, so both the
reserved-port path and the fallback run. Ledger's tests are in
`backend/test/nfs.test.ts`.

**A Python app** uses `assets/nfs_client.py` instead: the same client
ported to one file, standard library only (Python 3.11+), with
`assets/fake_nfs.py` and `assets/test_nfs_client.py` for its tests. Vendor
the client into the app's package and the other two into its tests. It
blocks, so call it from async code with `asyncio.to_thread`. Its errors are
`NfsError`, worded for a person. It also carries the backup flow, so the app
only says which files to send:

- `check_target(server, export, directory, uid, gid, keep_days)` checks the
  Settings form and returns `(target, {field: problem})`.
- `test_target(t, app="MyApp")` is the **Test** button. It writes and deletes
  a probe file, reports free space, and warns when no reserved port was
  available.
- `save_backup(t, backup_folder_name("myapp"), [(local_path, "rel/path"), …])`
  does a run: it writes `.<folder>.tmp`, renames it, and removes folders
  older than `keep_days`.
- `list_backups(t)` lists the backups on the share and `fetch_backup(t,
  name, dest)` copies one back for a restore. `list_backups` raises when
  the NAS can't be reached; show that rather than an empty list.

Its test settings are `NFS_CLIENT_PORT` (the fake server's port) and
`NFS_CLIENT_RESERVED_PORT=0`. DMS, the wiki and the print server use it.

**When the files to back up belong to root** (the print server's
`/etc/cups`), the backup runs in a root oneshot, never in the web app. The
page saves the settings and writes a `run-now` request, the same way it asks
for an update (`references/updates.md`). Root needs no capability for the
reserved port.

**Only admins of the whole server choose an NFS export** (and a folder on the
server): with no password, whoever picks the export and the uid can reach
anything else on it, e.g. another organization's backups.

**Permission denied** (NFS4ERR_ACCESS) means the connection, port and
session all worked; the uid/gid the app sends can't write to the folder.
`test_target` and `save_backup` then read the folder's owner, group and mode
and add them to the message, with the fix: e.g. "/mnt/Storage/Backups/Wiki
belongs to 3000:3000 (mode 755) and Wiki writes as uid 990, gid 990. On the
NAS, set the export's Mapall User and Mapall Group to 3000 and 3000 …". In
TypeScript, catch `NfsError` with `status === 13` and append
`await accessHint(c, target, directory, "MyApp")`. A folder owned by root
can't be fixed with Mapall to root: give the dataset an ordinary owner. The
fake servers' `read_only` / `readOnly` set of folders plays this.

What was tested: Ledger's client against this fake server, and the
capability set-up with `setpriv` (EACCES without it, port 900 with it).
Against TrueNAS (the Wiki, in an unprivileged container): the connection
from a reserved port and the session worked; the backup was refused with
permission denied, because uid 990 didn't own the dataset. On a new NAS,
ask for the Test button's message.

## The host mounts it instead

On the NAS, share the dataset with the **Proxmox host's** IP address. On the
host (or Datacenter → Storage → Add → NFS / SMB/CIFS, which mounts under
`/mnt/pve/<id>`):

```sh
mkdir -p /mnt/nas-myapp
echo '192.168.1.20:/mnt/tank/myapp-backups /mnt/nas-myapp nfs4 defaults,_netdev 0 0' >> /etc/fstab
mount /mnt/nas-myapp
chown 100990:100990 /mnt/nas-myapp      # 100000 + the service user's UID; or Mapall on the NAS
pct set <ctid> -mp1 /mnt/nas-myapp,mp=/mnt/backups
pct reboot <ctid>
```

Use the next free `mpN` (`mp0` is usually the data directory). In the app,
the folder is `/mnt/backups`; the units have `ReadWritePaths=-/mnt` for it,
and the app accepts only paths under the roots it allows (Ledger:
`/app/csv_data` and `/mnt`). Check the folder exists and is writable before
a backup, and if its parent is missing say "is the share mounted into the
container?".

## Setting up the NAS (TrueNAS)

1. A dataset of its own for the backups.
2. NFS: **System → Services → NFS**, enable NFSv4 (it serves 4.2). Leave
   **Allow non-root mount** off. SMB: a share and a NAS user of its own.
3. The share: **Networks/Hosts** = the one address that needs it (the
   container's, or the host's when the host mounts it). **Mapall
   User/Group** = a NAS user of its own that owns only this dataset, with
   write permission on it (Datasets → Permissions → Edit). Without Mapall
   the app's uid/gid (990 by default) must own the folder instead.
4. **Data Protection → Periodic Snapshot Tasks** on the dataset, e.g. daily,
   kept 30 days.
5. Press **Test** in the app.

Tell the user these steps on the app's page (a `<details>` under the NFS
settings) and in its docs, and map the app's errors to them: "not permitted"
→ reserved port or allowed hosts; "permission denied" → owner or Mapall (the
message names the folder's owner and the uid sent); "no export" → path or allowed hosts; "doesn't offer NFS
4.2" → turn on NFSv4; "refused the connection" → service off or firewall.

## Security, to tell the user

- **NFS has no password.** The NAS trusts the IP address and the claimed
  uid. Limit the share to one address; use Mapall to a dedicated user so a
  compromise stays inside one dataset.
- **NFS (`sec=sys`) and SMB without encryption are readable on the wire**,
  and the dump holds everything. Keep the NAS on a trusted network or VLAN,
  or reach it over WireGuard/Tailscale.
- **The app can delete its backups** (it removes old ones), so a
  compromised app can too. ZFS snapshots on the NAS can't be touched over
  NFS or SMB: they are the real protection. Add an off-site copy (Google
  Drive) as well.
- **Don't turn on "Allow non-root mount"** to make it work: it lets any
  program on any allowed machine reach every export as any uid. Give the
  service `CAP_NET_BIND_SERVICE` instead.
- **Don't use no_root_squash / Maproot = root** for the host mount: root on
  the host would then own the share. Use Mapall or `chown 100990:100990`.
