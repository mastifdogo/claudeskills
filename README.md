# Claude skills

Skills for [Claude](https://claude.ai). Each folder under `plugin/skills/`
is one skill; the `*-skill.zip` files here are the same folders, ready to
upload. `plugin/` is the whole set as one plugin (`.claude-plugin/plugin.json`),
listed by this repository's marketplace (`.claude-plugin/marketplace.json`).

| Skill | What it is for |
|---|---|
| [`proxmox-lxc-template`](plugin/skills/proxmox-lxc-template/) | Package an application as a ready-to-run Proxmox LXC container template: the build script, first-boot setup, HTTPS through Caddy with a certificate authority made in each container (as DMS does), publishing from GitHub Actions, updating itself from GitHub releases (private repositories too, with a read-only token per container), backups to a NAS (a folder the Proxmox host mounts and passes in at /backup, or an NFS export), a Pocket ID check on traffic from the VPS gateway, and fixing a container that misbehaves. Releases the way Ledger does (the template rebuilt into one fixed release when the middle number goes up, pages-only releases), and gives the app Ledger's web look so every container looks alike. Written from getting a real one running, mistakes included. |
| [`ledger-module`](plugin/skills/ledger-module/) | Build, change, check and release modules for [Ledger](https://github.com/mastifdogo/Bookeeping), the self-hosted bookkeeping app. |
| [`ledger-ui`](plugin/skills/ledger-ui/) | Small changes to Ledger's own web pages (layout, wording, a toggle, a column) with as little reading as possible: a map of which file is which page, the house style, and two scripts that serve a scratch Ledger and screenshot pages. Such a change ships as a pages-only release, with no restart. |
| [`quickbooks-to-ledger`](plugin/skills/quickbooks-to-ledger/) | Turn QuickBooks exports into a Ledger database dump that can be restored in Ledger. |
| [`dms-api`](plugin/skills/dms-api/) | Build a program that talks to [DMS](https://github.com/mastifdogo/DMS), the self-hosted document archive: search, read, upload and edit documents, ask questions, and fetch Claude-written summary pages over its JSON API. Carries the API reference and a small Python client with no dependencies. |
| [`mcp-connection-file`](plugin/skills/mcp-connection-file/) | Connect a home-lab container's app to the MCP server (mastifdogo/mcp-server), the bridge that carries each app's own tools to Claude: the app's `mcp-connection` command, its token, and the `mcp-connection/1` file that describes its tools. Read tools, plus draft tools (create an invoice, quote or estimate as a draft, never change anything) behind `--drafts` and the MCP server's `allow_writes`. Used with `proxmox-lxc-template`. |

## Install

**Claude (claude.ai, desktop and mobile apps):** Settings → Capabilities:
turn on code execution, then under **Skills** upload the skill's zip. Menu
names may differ slightly between app versions.

**Claude Code, kept up to date:** this repository is a plugin marketplace
(`.claude-plugin/marketplace.json`) with all the skills in one plugin
(`plugin/`):

```
/plugin marketplace add mastifdogo/claudeskills
/plugin install claudeskills@mastifdogo-skills
```

Then in `/plugin` → Marketplaces → `mastifdogo-skills`, turn on
auto-update, and every push to `main` reaches Claude Code by itself. (Or
update by hand: `/plugin marketplace update mastifdogo-skills`.) A new
skill goes in `plugin/skills/<name>/`, its folder named like its `name`.

**claude.ai, kept up to date:** in the plugins settings, *Add marketplace*
`mastifdogo/claudeskills` with *Sync automatically* on.

**Claude Code, by hand:** copy the skill's folder (from `plugin/skills/`) into `.claude/skills/` in a
repository, or `~/.claude/skills/` for every project.

## proxmox-lxc-template

```
plugin/skills/proxmox-lxc-template/
  SKILL.md                      what Claude follows
  references/pitfalls.md        what went wrong on a real server, and the fixes
  references/proxmox.md         the host-side commands (a private repository's template too)
  references/updates.md         updating from GitHub inside the container (root updater, rollback,
                                a private repository with a read-only token per container)
  references/releasing.md       pushing a release: version number, run the workflow, check it
  references/ui-style.md        Ledger's look for the app's pages: frame, classes, rules
  references/backups.md         backups to a NAS: the folder the Proxmox host passes in at
                                /backup, or else an NFS export without a mount; the NAS
                                set-up, and the security points
  references/outside-auth.md    a container reached from the internet through the VPS
                                checks the Pocket ID token on the gateway's traffic
  references/https.md           HTTPS as DMS does it: Caddy on 80/443, the app on 127.0.0.1,
                                a certificate authority made at first boot, /ca.crt, names
  scripts/build-lxc-template.sh starting point for a template build (mmdebstrap)
  scripts/check-template.py     looks inside a finished template for those mistakes
  assets/                       first-boot script and units, an app unit, tls.sh and Caddy's
                                drop-in (HTTPS), the updater and
                                its units, pve-template.sh (the host: a private template, the token, the backup
                                folder), backup units, the backup folder (Python and Node), the
                                Pocket ID check (outside-auth.mjs, outside_auth.py), an NFSv4.2 client and a fake NFS
                                server for its tests (TypeScript, and the same in Python), release and CI workflows, PostgreSQL
                                source and small-container settings
  assets/ui/                    Ledger's stylesheet (app.css), the sidebar script, optional dark
                                mode (theme.js: System, Light, Dark), and example
                                Updates, Settings (tabs) and choose-your-password pages,
                                each in Ledger's full-width window with a title bar
```

`check-template.py` works on any template, whoever built it:

```sh
python3 proxmox-lxc-template/scripts/check-template.py debian-13-myapp_v1.2.3_amd64.tar.zst
```

## Changing a skill

Edit its folder, run `sh make-zip.sh`, commit both. The QuickBooks skill is
also kept in [ledger-import](https://github.com/mastifdogo/ledger-import);
copy changes across so they don't drift. The DMS skill is also kept
in [DMS](https://github.com/mastifdogo/DMS) under `skills/dms-api/`,
where a test keeps its API reference identical to the app's own; change it
there first and copy it here.
