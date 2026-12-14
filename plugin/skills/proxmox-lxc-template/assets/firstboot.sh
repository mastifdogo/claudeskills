#!/bin/sh
# First boot of a container made from the template. Installed as
# /usr/local/sbin/myapp-firstboot and run once by myapp-firstboot.service,
# before myapp.service. It gives every container its own:
#   - SSH host keys (if Proxmox didn't make them)
#   - database cluster, roles and password (written to /etc/myapp/myapp.env)
#   - first login
# Safe to run again: it stops at once if the state file exists, and each step
# checks before it acts. Works without systemd, so it can be tried in a chroot.
set -eu

APP=myapp
# Never inside DATA_DIR: a data directory mounted from the host outlives the
# container, and a new container would find the file and skip its own setup
# (pitfall 14).
STATE=/etc/$APP/provisioned
ENV_FILE=/etc/$APP/$APP.env
DATA_DIR=/app/data
ADMIN_USER=admin
# Leave empty: a password is generated for each container (see below) and the
# admin is told where it is. The application MUST force a change at the first
# sign-in (assets/ui/choose-password.html; the new one needs 4 characters).
# Never set a known password here: it would be the same in every container.
FIRST_PASSWORD=""

log() { echo "$APP-firstboot: $*"; }
[ -f "$STATE" ] && { log "already provisioned"; exit 0; }

if command -v ssh-keygen >/dev/null 2>&1 && ! ls /etc/ssh/ssh_host_*_key >/dev/null 2>&1; then
	log "generating SSH host keys"
	ssh-keygen -A
fi

# --- PostgreSQL: one cluster per container (the template ships none) -----------
ver=$(find /usr/lib/postgresql -mindepth 1 -maxdepth 1 -printf '%f\n' 2>/dev/null | sort -V | tail -n1)
if [ -n "$ver" ]; then
	if [ ! -d "/etc/postgresql/$ver/main" ]; then
		log "creating PostgreSQL $ver cluster"
		pg_createcluster --locale C.UTF-8 "$ver" main >/dev/null
	fi
	# Settings sized for this container, if the application ships them.
	[ -f "/usr/local/share/$APP/postgresql.conf" ] && install -m 0644 "/usr/local/share/$APP/postgresql.conf" "/etc/postgresql/$ver/main/conf.d/$APP.conf"
	if [ -d /run/systemd/system ]; then systemctl start "postgresql@$ver-main"; else pg_ctlcluster "$ver" main start; fi
	for _ in $(seq 1 30); do pg_isready -q && break; sleep 1; done
	pg_isready -q || { log "PostgreSQL did not start"; exit 1; }

	if ! grep -q '^DATABASE_URL=' "$ENV_FILE" 2>/dev/null; then
		log "creating the database"
		db_pw=$(head -c 24 /dev/urandom | base64 | tr -d '/+=' | cut -c1-28)
		runuser -u postgres -- psql -qv ON_ERROR_STOP=1 <<SQL
CREATE ROLE $APP LOGIN PASSWORD '$db_pw';
CREATE DATABASE $APP OWNER $APP;
SQL
		install -d -m 0750 -g "$APP" "$(dirname "$ENV_FILE")"
		(umask 027 && printf 'DATABASE_URL=postgres://%s:%s@127.0.0.1:5432/%s\n' "$APP" "$db_pw" "$APP" >>"$ENV_FILE")
		chgrp "$APP" "$ENV_FILE"
	fi
fi

# --- First login ---------------------------------------------------------------
# A generated password in a root-only file, changed at the first sign-in. Don't
# replace this with a web page where the first visitor chooses the admin
# password: until someone does, anyone on the network could (pitfall 15).
if [ -z "$FIRST_PASSWORD" ]; then
	FIRST_PASSWORD=$(head -c 12 /dev/urandom | base64 | tr -d '/+=' | cut -c1-14)
	(umask 077 && printf '%s\n' "$FIRST_PASSWORD" >"/root/$APP-admin-password")
	login_note="$ADMIN_USER / the password in /root/$APP-admin-password"
else
	login_note="$ADMIN_USER / $FIRST_PASSWORD the first time; you then choose your own"
fi
# Replace with the application's own way of creating a user, e.g.:
#   myapp-user add "$ADMIN_USER" --password-stdin --must-change
log "creating login user $ADMIN_USER"

# --- The data directory (often a bind mount from the host) ---------------------
if ! runuser -u "$APP" -- sh -c "touch $DATA_DIR/.write-test && rm $DATA_DIR/.write-test" 2>/dev/null; then
	log "WARNING: $DATA_DIR is not writable by the $APP user (UID $(id -u "$APP"))."
	log "         On the Proxmox host: chown $((100000 + $(id -u "$APP"))):$((100000 + $(id -g "$APP"))) <the mounted directory>"
fi

# --- HTTPS (references/https.md) ---------------------------------------------
# The certificate's names, the Caddyfile and Caddy's certificate authority:
# made here, in this container, never in the image. Caddy starts after this.
$APP-tls setup || { log "could not set up HTTPS"; exit 1; }
[ -s /var/lib/caddy/.local/share/caddy/pki/authorities/local/root.crt ] || { log "Caddy did not create its certificate authority"; exit 1; }
web=$($APP-tls url)
first=$($APP-tls names | head -n1)
fingerprint=$($APP-tls fingerprint)

# Above the console's login prompt, so nobody has to log in to find the web
# page and the fingerprint to check the root certificate against. agetty
# replaces \4 with the container's IPv4 address each time the prompt is drawn.
cat >/etc/issue <<ISSUE
Debian GNU/Linux \\n \\l

  $APP: open https://\\4/ in a web browser
  Its root certificate: http://\\4/ca.crt   SHA-256:
  $fingerprint

ISSUE

cat >/etc/motd <<MOTD

  $APP
  Web:       $web
  Root cert: http://$first/ca.crt   install it once on every device,
             after comparing its SHA-256 fingerprint with this one:
             $fingerprint
  Names:     $APP-tls names | add-name NAME | remove-name NAME
  Login:     $login_note
  Logs:    journalctl -u $APP -f
  Data:    $DATA_DIR

MOTD

# The template may be months old: with the updater (references/updates.md),
# ask it to install the newest release now. myapp-update.path starts it as
# soon as the file appears; it waits for the network and tells the app how it
# went. Delete this if the application doesn't update itself.
UPDATE_DIR=/var/lib/$APP/update-config
if [ -d "$UPDATE_DIR" ]; then
	log "asking the updater to install the newest release"
	runuser -u "$APP" -- touch "$UPDATE_DIR/run-now" || true
fi

# Last, so a run that failed part-way is tried again at the next boot.
mkdir -p "$(dirname "$STATE")"
date -u +%Y-%m-%dT%H:%M:%SZ >"$STATE"
log "done"
