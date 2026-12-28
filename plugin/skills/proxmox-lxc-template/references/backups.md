# Backups to a NAS, from an unprivileged container

How Ledger backs up its database to a NAS, written so any app in such a
container can do the same. Ledger's own code is the reference:
`backend/src/backup.ts` (the backup run and the backup folder) and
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
- **The page shows** where backups go (the backup folder, or the NFS
  settings), the last run (ok / warning / error), the newest backups, a
  **Test** button and **Back up now**. With neither it says plainly that
  backups are off. A failed scheduled backup also goes on the dashboard.
- **Restoring** lists the backups, fetches one into the
  state directory, checks it (`pg_restore --list`), then restores it.

## Where backups go: the backup folder from the Proxmox host

The Proxmox host mounts **one** NFS share from the NAS (Datacenter → Storage
→ Add → NFS; it appears at `/mnt/pve/<id>`), and passes a folder from it into
each container at **`/backup`** as a mount point
(`sh <app>-pve.sh backup <ctid> /mnt/pve/nas/<app>-server`). The container never
talks to the NAS: to the app, `/backup` is an ordinary folder, so it needs
no NFS client, no capability and no setting beyond the days to keep. The same share holds every server's folder. Ledger,
DMS, the wiki, the devotion server and the print server all do this (DMS's
documents come in the same way, at `/data`).

```
NAS (NFS export)  ──NFS──▶  Proxmox host            ──passed in──▶  container
  tank/backups               /mnt/pve/nas/<app>-server                  /backup
```

- **Only a mount point counts.** An empty `/backup` on the container's own
  disk would be lost with the container, so the app never writes to a
  `/backup` that isn't a mount point (its device differs from `/`'s), and
  says so. `BACKUP_DIR` and `BACKUP_DIR_MOUNT_CHECK=0` exist for tests only.
- **While it is mounted it is used**, and the NFS export settings are not
  (they come back if the mount is removed). The page shows a **Backup
  folder** card instead of the NFS fields: the path, **Keep for (days)**, **Test**, the list and Download or
  Restore.
- **Backups go straight into it.** The host already chose a folder for this
  one server, so the app makes no folder of its own in it and offers no
  setting for one. The NFS export's folder setting is kept, but not used.
- **The same rules as on NFS**: one folder per run, written as `.<name>.tmp`
  and renamed when complete; old ones removed by the time in their name;
  never fall back to writing anywhere else when the NAS is away.
  A `/backup` that is there but can't be opened (ENOTCONN when the host's
  mount stopped, EACCES, EIO) still counts as the backup folder: only "no
  such folder" and "not a mount point" mean the NFS export is used.
- **The container's uids never reach the NAS.** The host runs a bindfs mount
  per folder (`/run/nas-share/<ctid>-backup`, a systemd service): inside, the
  files belong to the app's user; on the NAS, the host's root wrote them.
  The NAS then needs one user let in, Proxmox: **Maproot** to the
  dataset's owner, and Mapall empty. Never `chown` to 100990 or use Mapall
  for this: every container's app is uid 990, so on the host they are all
  100990, and a process that broke out of one could read every app's
  folder. `/run/nas-share` is 0700 root for the same reason. (Proxmox's `idmap=` mount
  option does not work on NFS.)
- **Permission denied** in the app: say to run `pve-template.sh backup`
  again on the host. `assets/backup_folder.py` and `assets/backup-folder.mjs`
  word it this way.
- **The host's side** is `sh pve-template.sh backup <ctid> <host-folder>`
  (`assets/pve-template.sh`): it checks the folder exists (and says how to
  add the NFS storage if not), notes when it isn't on NFS, checks the host can write there, installs bindfs,
  sets up the service, checks that a write by the app's user arrives as the
  host's, and adds the mount point or replaces an older one. `share <ctid>
  <host-folder> <path>` does the same at any other path. Set `BACKUP_UID` and
  `APP_USER` in the copy. Then `pct reboot <ctid>`.
- **The units**: every unit that backs up (the app, `<app>-backup.service`)
  gets `ReadWritePaths=-/backup` (the `-`: no error when there is none).
- **Mount points are left out of vzdump**, so Proxmox's own backups of the
  container don't copy the NAS into itself.

**The code.** Python: vendor `assets/backup_folder.py` beside
`nfs_client.py`. `mounted()` is the folder or None; `test(root, dir)`,
`save_backup(root, dir, folder, items, keep_days)`, `list_backups` and
`fetch_backup` match the NFS client's backup flow, so the app branches once
on where backups go. Node: `assets/backup-folder.mjs`: `backupFolder()` is
the folder or null, and `folderClient(root)` answers the NFS client's calls
(mkdirp, walk, readdir, lookup, upload, download, remove, removeTree,
rename, freeBytes) with paths for file handles, so code written for
`withNfs()` runs on it unchanged; append `folderHint(err)` to errors.
Ledger's TypeScript is `backupFolder()` in `backend/src/backup.ts`.

**Test it** with a temporary folder as `BACKUP_DIR` and
`BACKUP_DIR_MOUNT_CHECK=0`: a run with nothing set goes there; the list,
fetch or restore work; old ones go; the folder-inside-it form keeps the
saved NFS settings; and with the mount check on, a plain folder is refused.

**`docs/backup-folder.md`** for the user, titled "Passing the backup folder
in", with these sections: the short version (`mkdir`, `backup`, `pct reboot`);
what you need; 1. on the NAS, one share for all servers (a user for Proxmox,
Maproot to it, Mapall empty, limited to the Proxmox host's address, snapshots);
2. on the Proxmox host, mount the share (the NFS storage, ID `nas`); 3. get the
script, saved as `<app>-pve.sh`; 4. make the folder `<app>-server` from the
host and pass it in (the new folder has the right owner from the start, so
nobody runs `chown` on their NAS); 5. check it (`findmnt /backup`, a write as
the app's user, Test, Back up now); moving an existing container; how it
behaves; restore; troubleshooting (permission denied, no mount, won't start,
read-only, stale file handle, a dataset inside the share); moving or removing
it. The README shows the three commands and links to it.
Copy the print server's or the wiki's and change the names.

## The fallback: an NFS export the app connects to itself

For a container with no backup folder (one from before it, or a host without
the NAS mounted), the app can still reach an NFS export with its own
NFSv4.2 client. An unprivileged container can't mount NFS (the kernel
refuses network filesystems inside a user namespace), and the client needs
no mount. Keep it until every server has moved to the backup folder; offer
nothing else: no SMB share, no cloud drive. An off-site copy is the NAS's
job (TrueNAS Cloud Sync or replication of the backup dataset), not the
app's.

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

## Setting up the NAS (TrueNAS)

1. A dataset of its own for the backups.
2. NFS: **System → Services → NFS**, enable NFSv4 (it serves 4.2). Leave
   **Allow non-root mount** off.
3. The share: **Networks/Hosts** = the container's address, and no
   other. **Mapall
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
- **NFS (`sec=sys`) is readable on the wire**,
  and the dump holds everything. Keep the NAS on a trusted network or VLAN,
  or reach it over WireGuard/Tailscale.
- **The app can delete its backups** (it removes old ones), so a
  compromised app can too. ZFS snapshots on the NAS can't be touched over
  NFS: they are the real protection. Add an off-site copy from the NAS
  (Cloud Sync or replication) as well.
- **Don't turn on "Allow non-root mount"** to make it work: it lets any
  program on any allowed machine reach every export as any uid. Give the
  service `CAP_NET_BIND_SERVICE` instead.
- **Don't use no_root_squash / Maproot = root**: whoever claims root would
  then own the share. Use Mapall to a dedicated user.
