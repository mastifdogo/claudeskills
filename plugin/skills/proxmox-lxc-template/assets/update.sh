#!/bin/sh
# Root updater: installs the application's newest GitHub release. Installed as
# /usr/local/sbin/myapp-update and started by myapp-update.service, which
# myapp-update.timer starts every night and myapp-update.path starts as soon
# as the application asks (it writes $CONFIG_DIR/run-now). It exits at once
# unless a check was asked for, or automatic updates are on and the last
# automatic check is more than 20 hours old. Otherwise it:
#
#   1. finds the latest release's tag: through GitHub's API with the
#      read-only token saved on the Updates page, which a private repository
#      needs; without one, through github.com's own redirect (no API call, so
#      GitHub's 60-an-hour API limit doesn't apply);
#   2. if it is newer than the installed version: downloads the release and
#      SHA256SUMS into a root-only cache, checks the checksum and the contents;
#   3. runs the backup, keeps a copy of the installed program, runs the
#      release's own deploy/install.sh and restarts the service;
#   4. checks the service answers; if not, puts the copy back and restarts;
#   5. writes what happened to $STATUS_DIR/status.json for the app to show.
#
# The application runs unprivileged and only ever *asks*: it writes request
# files into CONFIG_DIR, which it owns. This script reads nothing else the
# app wrote, takes the repository from a root-owned file, and validates every
# value. See references/updates.md. POSIX sh: needs curl, sha256sum, tar, and
# python3 to read the API's JSON when a token is saved (an app without python3
# uses its own runtime there, e.g. node -e).
set -eu

APP=myapp
# Root-owned: where releases come from (set by the installer, never by the app).
REPO_FILE=/etc/$APP/update-repo          # one line: owner/name
# Root 0600: a read-only GitHub token (Contents: read on this repository
# only), needed once the repository is private. The app hands one over by
# writing $CONFIG_DIR/github-token; this script moves it here.
TOKEN_FILE=/etc/$APP/github-token
CONFIG_DIR=/var/lib/$APP/update-config   # owned by $APP: run-now, auto
STATUS_DIR=/var/lib/$APP/update-status   # root:$APP 0750: status.json
CACHE_DIR=/var/cache/$APP-update         # root 0700: downloads, previous copy
LIB=/usr/local/lib/$APP                  # what install.sh installs (with a VERSION file)
BIN=/usr/local/bin/$APP
HEALTH_URL=http://127.0.0.1:8080/health  # answers 200 when the app works
ARCH=$(dpkg --print-architecture 2>/dev/null || echo amd64)
# Optional: a backup before installing. Leave empty for none.
BACKUP_UNIT=""                           # e.g. $APP-backup.service
MAX_BYTES=$((300 * 1024 * 1024))
# Where github.com and its API are. Only the updater's own test changes these.
GITHUB=${MYAPP_UPDATE_GITHUB:-https://github.com}
API=${MYAPP_UPDATE_API:-https://api.github.com}

log() { echo "$APP-update: $*"; }
now() { date -u +%Y-%m-%dT%H:%M:%SZ; }
json_str() { printf '"%s"' "$(printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g' | tr -d '\000-\037')"; }
STARTED=$(now)
status() { # state message [installed]
	tmp=$(mktemp "$STATUS_DIR/.status.XXXXXX")
	printf '{"state":%s,"message":%s,"current":%s,"latest":%s,"installed":%s,"started_at":%s,"finished_at":%s,"token":%s}\n' \
		"$(json_str "$1")" "$(json_str "${TOKEN_NOTE:-}$2")" "$(json_str "$CURRENT")" "$(json_str "${LATEST:-}")" \
		"$(json_str "${3:-}")" "$(json_str "$STARTED")" "$(json_str "$(case $1 in running) ;; *) now ;; esac)")" \
		"$(json_str "$([ -s "$TOKEN_FILE" ] && echo saved || echo none)")" >"$tmp"
	chmod 0640 "$tmp" && chgrp "$APP" "$tmp" && mv "$tmp" "$STATUS_DIR/status.json"
	log "$2"
}

# --- Was anything asked for? ---------------------------------------------------
# A request file is deleted before acting on it: a failing update must not be
# started again and again by the .path unit.
manual=no
if [ -e "$CONFIG_DIR/run-now" ]; then rm -f "$CONFIG_DIR/run-now"; manual=yes; fi
# A GitHub token saved on the Updates page (or "clear" to remove it): moved
# into the root-only TOKEN_FILE, which the app can't read back. Only a regular
# file is read, and only a string that looks like a token is kept. Saving one
# counts as "Check now", which tries it.
TOKEN_NOTE=""
req=$CONFIG_DIR/github-token
if [ -e "$req" ] || [ -L "$req" ]; then
	t=""
	[ -f "$req" ] && [ ! -L "$req" ] && t=$(head -c 300 "$req" | tr -d ' \t\r\n')
	rm -f "$req"
	manual=yes
	if [ "$t" = clear ]; then
		rm -f "$TOKEN_FILE"
		TOKEN_NOTE="GitHub token removed. "
	elif printf '%s' "$t" | grep -Eqx '[A-Za-z0-9_]{20,255}'; then
		(umask 077 && printf '%s\n' "$t" >"$TOKEN_FILE.tmp") && chmod 0600 "$TOKEN_FILE.tmp" && mv "$TOKEN_FILE.tmp" "$TOKEN_FILE"
		TOKEN_NOTE="GitHub token saved. "
	else
		TOKEN_NOTE="That GitHub token was not saved: it doesn't look like one. "
	fi
	unset t
fi
auto=no
# "auto" holds "on" when the app's "update automatically" switch is on. Only the
# exact word counts: anything else the app might have written means off.
[ "$(head -c 8 "$CONFIG_DIR/auto" 2>/dev/null || true)" = "on" ] && auto=yes
# One automatic check a day, however often the unit is started.
stamp=$STATUS_DIR/.last-automatic
due=no
if [ "$auto" = yes ] && { [ ! -e "$stamp" ] || [ -n "$(find "$stamp" -mmin +1200 2>/dev/null)" ]; }; then due=yes; fi
if [ "$manual" = no ] && [ "$due" = no ]; then exit 0; fi
[ "$due" = yes ] && touch "$stamp"

CURRENT=$(cat "$LIB/VERSION" 2>/dev/null || echo unknown)
LATEST=""
mkdir -p "$CACHE_DIR" && chmod 0700 "$CACHE_DIR"
work=""
fail() {
	[ -n "$work" ] && rm -rf "$work"
	status error "Update failed: $*"
	exit 1
}
# The token goes in a header file in the root-only cache, never on curl's
# command line (where ps would show it), and only to GitHub's API host: curl
# drops it when the API redirects a download to another host.
TOKEN=$(head -n1 "$TOKEN_FILE" 2>/dev/null | tr -d ' \t\r' || true)
printf '%s' "$TOKEN" | grep -Eqx '[A-Za-z0-9_]{20,255}' || TOKEN=""
AUTH=$CACHE_DIR/.auth
rm -f "$AUTH"
trap 'rm -f "$AUTH"' EXIT
[ -n "$TOKEN" ] && (umask 077 && printf 'Authorization: Bearer %s\n' "$TOKEN" >"$AUTH")
RELEASE_JSON=$CACHE_DIR/release.json
# release.json's tag, or the API id of one of its assets by name.
rel_field() {
	python3 -I -c 'import json, sys
r = json.load(open(sys.argv[1]))
if sys.argv[2] == "tag": print(r.get("tag_name") or "")
else: print(next((str(a["id"]) for a in r.get("assets") or [] if a.get("name") == sys.argv[3] and isinstance(a.get("id"), int)), ""))' "$RELEASE_JSON" "$@"
}

repo=$(head -n1 "$REPO_FILE" 2>/dev/null || true)
echo "$repo" | grep -Eq '^[A-Za-z0-9_.-]{1,100}/[A-Za-z0-9_.-]{1,100}$' || fail "no valid repository in $REPO_FILE"
status running "Checking GitHub for a new release of $repo…"

# --- 1. The latest release ------------------------------------------------------
# Both ways skip drafts and pre-releases, as an updater should.
if [ -n "$TOKEN" ]; then
	# With a token: the API (a private repository has no public pages).
	code=$(curl -sS -o "$RELEASE_JSON" -w '%{http_code}' --max-time 30 -H @"$AUTH" \
		-H 'Accept: application/vnd.github+json' -H 'X-GitHub-Api-Version: 2022-11-28' \
		"$API/repos/$repo/releases/latest") || fail "GitHub could not be reached"
	case $code in
	200) ;;
	401) fail "GitHub refused the saved token (it may have expired or been deleted): save a new one on the Updates page" ;;
	403 | 429) fail "GitHub refused the request ($code): the token may lack Contents read access to $repo, or the hourly limit is used up" ;;
	404) fail "$repo has no published release, or the saved token can't read it (it needs Contents: read on $repo)" ;;
	*) fail "GitHub answered $code" ;;
	esac
	LATEST=$(rel_field tag 2>/dev/null) || LATEST=""
	loc=$LATEST
else
	# Without: github.com answers /releases/latest with a redirect to
	# /releases/tag/<tag>. A private repository answers 404 instead.
	head=$(curl -fsSI --max-time 30 "$GITHUB/$repo/releases/latest") ||
		fail "GitHub could not be reached, or $repo does not exist or is private (a private repository needs a read-only GitHub token, saved on the Updates page)"
	loc=$(printf '%s\n' "$head" | tr -d '\r' | sed -n 's/^[Ll]ocation: //p' | tail -n1)
	LATEST=${loc##*/tag/}
fi
echo "$LATEST" | grep -Eq '^v[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.]+)?$' || fail "$repo has no published release (got '${loc:-nothing}')"

newer() { [ "$1" != "$2" ] && [ "$(printf '%s\n%s\n' "${2#v}" "${1#v}" | sort -V | tail -n1)" = "${1#v}" ]; }
if ! newer "$LATEST" "$CURRENT"; then status ok "Up to date ($CURRENT)."; exit 0; fi

# --- 2. Download and check ------------------------------------------------------
name="$APP-$LATEST-linux-$ARCH.tar.gz"
base="$GITHUB/$repo/releases/download/$LATEST"
work="$CACHE_DIR/$LATEST"
rm -rf "$work" && mkdir -m 0700 "$work"
status running "Downloading $LATEST…"
get() { # asset-name file
	if [ -n "$TOKEN" ]; then
		id=$(rel_field asset "$1" 2>/dev/null) || id=""
		[ -n "$id" ] || return 1
		curl -fsSL --max-time 600 --max-filesize "$MAX_BYTES" -H @"$AUTH" -H 'Accept: application/octet-stream' \
			-o "$2" "$API/repos/$repo/releases/assets/$id"
	else
		curl -fsSL --max-time 600 --max-filesize "$MAX_BYTES" -o "$2" "$base/$1"
	fi
}
get SHA256SUMS "$work/SHA256SUMS" || fail "could not download SHA256SUMS of $LATEST"
get "$name" "$work/$name" || fail "could not download $name"
want=$(awk -v f="$name" '$2 == f || $2 == "*"f { print $1 }' "$work/SHA256SUMS")
got=$(sha256sum "$work/$name" | cut -d' ' -f1)
[ -n "$want" ] && [ "$want" = "$got" ] || fail "checksum mismatch for $name"
tar -xzf "$work/$name" -C "$work" --no-same-owner || fail "could not unpack $name"
dir="$work/$APP-$LATEST-linux-$ARCH"
for f in deploy/install.sh; do [ -e "$dir/$f" ] || fail "the release is missing $f"; done

# --- 3. Back up, keep a copy, install, restart ----------------------------------
if [ -n "$BACKUP_UNIT" ]; then
	status running "Backing up before installing $LATEST…"
	systemctl start "$BACKUP_UNIT" || fail "the backup failed, so nothing was installed (journalctl -u $BACKUP_UNIT)"
fi
rm -rf "$CACHE_DIR/previous-lib" "$CACHE_DIR/previous-bin"
cp -a "$LIB" "$CACHE_DIR/previous-lib"
[ -e "$BIN" ] && cp -a "$BIN" "$CACHE_DIR/previous-bin"

status running "Installing $LATEST…"
healthy() {
	i=0
	while [ $i -lt 30 ]; do
		sleep 2
		curl -fs --max-time 3 -o /dev/null "$HEALTH_URL" && return 0
		i=$((i + 1))
	done
	return 1
}
rollback() {
	rm -rf "$LIB.failed" && mv "$LIB" "$LIB.failed"
	cp -a "$CACHE_DIR/previous-lib" "$LIB"
	[ -e "$CACHE_DIR/previous-bin" ] && cp -a "$CACHE_DIR/previous-bin" "$BIN"
	rm -rf "$LIB.failed"
	systemctl daemon-reload
	systemctl restart "$APP.service" || true
}
if ! (cd "$dir" && sh deploy/install.sh); then
	rollback
	fail "the installer of $LATEST failed; $CURRENT was put back"
fi
systemctl daemon-reload
systemctl restart "$APP.service" || true

# --- 4. Did it start? ------------------------------------------------------------
if ! healthy; then
	rollback
	fail "$LATEST did not start correctly; $CURRENT was put back"
fi
rm -rf "$work"
work=""
status ok "Installed $LATEST (was $CURRENT)." "$LATEST"
