# On the Proxmox host

Commands run in the **node's** shell (Datacenter → the node → Shell), not
inside a container. `<ctid>` is the container's number.

## Get the template onto the host

A public repository:

```sh
cd /var/lib/vz/template/cache
wget https://github.com/<owner>/<repo>/releases/download/<tag>/<template>.tar.zst
sha256sum <template>.tar.zst      # compare with SHA256SUMS on the release
```

Or in the GUI: the storage → CT Templates → Download from URL (paste the URL
and the SHA-256) or Upload. It then appears when creating a container.

A private repository has no public link: the download goes through GitHub's
API with a token (fine-grained, that one repository, **Contents:
Read-only**; the same token the container will keep). The repository ships
`deploy/pve-template.sh` (`assets/pve-template.sh`, with `REPO` and `APP`
filled in), fetched with the same token:

```sh
read -rs GITHUB_TOKEN && export GITHUB_TOKEN     # paste the token, then Enter
curl -fsSL -H "Authorization: Bearer $GITHUB_TOKEN" -H "Accept: application/vnd.github.raw" \
  -o pve-template.sh https://api.github.com/repos/<owner>/<repo>/contents/deploy/pve-template.sh
sh pve-template.sh download        # into /var/lib/vz/template/cache, checked against SHA256SUMS
```

The script finds the `lxc-template` release's assets through the API, downloads
`debian-13-<app>_amd64.tar.zst` and `SHA256SUMS` by asset id (token in a
header file, never on a command line), checks the checksum and moves the
template into place. It needs only curl and perl's JSON::PP, which every
Proxmox host has. GUI downloads can't send a token.

## Create the container

GUI: Create CT → pick the template → **Unprivileged: yes** → set a root
password (this is the console password; the template has none) → after
creating, Options → Features → **Nesting: on**.

Shell:

```sh
pct create <ctid> local:vztmpl/<template>.tar.zst \
  --hostname <name> --unprivileged 1 --features nesting=1 \
  --cores 1 --memory 512 --swap 256 --rootfs local-lvm:8 \
  --net0 name=eth0,bridge=vmbr0,ip=dhcp --timezone host --password
sh pve-template.sh token <ctid>    # a private repository: the token, before the first start
sh pve-template.sh backup <ctid> /mnt/pve/nas/<app>   # the backup folder, at /backup
pct start <ctid>
```

`pve-template.sh backup` passes a folder from the NAS share the host has
mounted (Datacenter → Storage → NFS, ID `nas`) into the container at
`/backup`. The container's uids never reach the NAS: a bindfs mount on the
host (service `nas-share-<ctid>-backup`) shows the folder as the app's user
inside and writes as the host's root. It checks both, and says what to
change on the NAS if the host itself can't write. Backups then go
there as ordinary files (`references/backups.md`).

`pve-template.sh token <ctid>` writes `/etc/<app>/github-token` (0600, owned
by the container's root) into the stopped container's filesystem with `pct
mount`, so first boot's update check can read the private repository; on a
running container it uses `pct exec`. Without it the container starts
anyway, and its Updates page asks for a token.

### Time zone

A container is on UTC until Proxmox is told otherwise; nothing in the template
can know the right zone. `--timezone host` copies the host's, `--timezone
America/Winnipeg` names one, and `pve-template.sh token` sets `host` on a new
container that has none. Proxmox applies it at every start, so for a container
that exists: `pct set <ctid> --timezone host && pct reboot <ctid>`. The zone's
rules come from the container's own `tzdata` (keep it in the package list, and
up to date: `apt install --only-upgrade tzdata`).

In the application: store times in UTC, show them in the container's zone
(Python `astimezone()`, Node's local `Date` methods) or the browser's, and take
"today" from local time. `toISOString().slice(0, 10)` and the first ten
characters of a stored time are UTC dates: in the evening in Canada they are
already tomorrow.

## Data on the host (bind mount)

```sh
sh pve-template.sh share <ctid> /mnt/pve/<share>/<dir> /app/data
```

Do this before the first start, so first boot finds the directory writable.
On the NAS, only Proxmox's root needs letting in (Maproot to the folder's
owner). Proxmox's own `idmap=` mount option can't do this: the kernel doesn't
support it on NFS. A folder on the host's own disk can be passed in the same
way. Never put a database on the NAS.

## Getting in

| | |
|---|---|
| `pct enter <ctid>` | A root shell in the container. Needs no password and no login program: the way in when the console or SSH doesn't work. |
| Console tab | Username `root`, the password from Create CT. |
| `pct exec <ctid> -- journalctl -u <app>-firstboot` | First-boot progress without entering. |
| `pct set <ctid> -memory 1024` | More memory, applied at once. |

SSH as root with a password is refused by Debian's default configuration;
use a key (Create CT takes one) or `pct enter`.

## First things to check after the first start

```sh
pct exec <ctid> -- systemctl status <app>-firstboot <app> --no-pager
pct exec <ctid> -- hostname -I
```

Then open `http://<address>:<port>/` and log in with what the release notes
and `/etc/motd` say.

## The container can't be reached on the network

Find out first whether it is the template or this one container, before
changing the build:

```sh
pct exec <ctid> -- ip -br addr     # eth0 should be UP and carry the address
pct config <ctid> | grep ^net      # a static ip= needs gw= too
```

| What you see | What to do |
|---|---|
| `eth0` is `DOWN` but has its address | The container's own state, not the image. `pct exec <ctid> -- ip link set eth0 up` for now; `pct stop <ctid>; pct start <ctid>` and look again. |
| No `gw=` in `net0` | The LAN works, the internet doesn't (updates, Tailscale login). `pct set <ctid> -net0 name=eth0,bridge=vmbr0,ip=<address>/24,gw=<router>`, keeping the `hwaddr=` it already has. |
| The browser says "refused", not "timed out" | Something at that address answered: a wrong port, or another device has the address. Not a network fault. |
| Still unsure | Create a second container from the same template with a free address. If that one is reachable at once, the template is fine: fix or recreate the first container, leave the build alone. |

Only when a fresh container fails too is it the image: then read
`systemctl status networking ifupdown-pre` and
`cat /etc/network/interfaces` inside it (Proxmox writes that file at each
start, and needs `ifupdown` and `iproute2` in the image to act on it).

## Changes that are per-container, not in the template

Device passthrough (Tailscale's `/dev/net/tun`: pitfall 10), extra mounts,
memory and CPU, the network. Document them; a template can't carry them.
