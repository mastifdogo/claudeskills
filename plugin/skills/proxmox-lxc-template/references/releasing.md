# Pushing a release

How Ledger (mastifdogo/Bookeeping) is released, step by step, with the
workflow in `assets/release.yml`. Use the same steps for any application
packaged with this skill, so all of them release the same way.

## The version number

`vMAJOR.MINOR.PATCH`, chosen by the user, never guessed:

- a **feature** raises the middle number (`v0.28.3 → v0.29.0`);
- a **fix** raises the last number (`v0.28.3 → v0.28.4`);
- a release that changes **only the web pages** raises only the last number,
  whatever it adds: it ships as a pages-only update;
- a suffix (`v0.29.0-rc.1`) makes a pre-release, which the updater ignores.

The middle number also decides the template: raising it rebuilds the CT
template, a fix doesn't. A fix that changes the image itself (the build
script, its packages, the database's major version) ticks
**Rebuild the LXC template** instead of raising the middle number.

Find the current one:

```sh
git ls-remote --tags --refs origin 'v*' | sed 's|.*refs/tags/||' | sort -V | tail -1
```

Ask with a selectable question that offers the likely next numbers, e.g.
`v0.28.4 (fix)` and `v0.29.0 (feature)`.

## The steps

1. **Tests pass, then push**: the work branch first, then `main`. Never
   force-push; if `main` moved, merge it in and push again.
   ```sh
   git push -u origin <work-branch>
   git checkout main && git pull origin main && git merge --no-edit <work-branch>
   git push origin main
   ```
2. **Wait for CI on that commit** (`assets/ci.yml` builds the template on
   every push). Tag only a green commit: a release must not be the first
   time the template is built (pitfall 16).
3. **Run the Release workflow on `main` with the tag.** Don't push a tag by
   hand; the workflow creates it on `main`'s latest commit:
   ```sh
   gh api -X POST repos/OWNER/REPO/actions/workflows/release.yml/dispatches \
     -f ref=main -f 'inputs[tag]=v0.28.4'
   # a fix that changes the image:   -F 'inputs[template]=true'
   ```
   (`gh workflow run release.yml -f tag=v0.28.4` does the same where `gh`'s
   GraphQL commands work. Or Actions → Release → Run workflow.)
   **Where you can't do either** (a Claude cloud session can push branches,
   but not tags, and may not be allowed to start a workflow): push a release
   branch instead. The workflow runs on it, takes the tag from its name,
   refuses a commit that is not on `main`, creates the tag and the release,
   and deletes the branch when it is done:
   ```sh
   git fetch origin main
   git push origin origin/main:refs/heads/release/v0.28.4
   # a release that must rebuild the template:
   # git push origin origin/main:refs/heads/release-template/v0.28.4
   ```
   If the run fails: fix, push to `main`, wait for CI, and push the same
   branch name again. Don't try other ways around a refused tag push or
   dispatch; this branch is the agreed one.
4. **Watch the run** until it finishes:
   ```sh
   gh api 'repos/OWNER/REPO/actions/workflows/release.yml/runs?per_page=1' \
     --jq '.workflow_runs[0] | {id, status, conclusion, html_url}'
   ```
   Its log says what it decided: `Rebuild the LXC template: true|false` and
   `Pages only: true|false; server version: vX.Y.Z`. If a pages-only release
   says `Pages only: false`, something outside the pages changed: find out
   what before going on. If it fails, read the failed step's log
   (`gh api repos/OWNER/REPO/actions/runs/<id>/jobs`), fix, push, and run it
   again with the same tag: a re-run replaces the assets, it doesn't
   duplicate the release.
5. **Check the release published**, with its assets:
   ```sh
   gh api repos/OWNER/REPO/releases/tags/v0.28.4 \
     --jq '{name, draft, prerelease, assets: [.assets[].name]}'
   ```
   Expect `<app>-<tag>-linux-amd64.tar.gz`, `<app>-web-<tag>.tar.gz`,
   `UPDATE.json` and `SHA256SUMS`. When the template was rebuilt, also check
   `releases/tags/lxc-template` has a fresh `debian-13-<app>_amd64.tar.zst`
   and that `releases/latest` still points at the version tag, not at
   `lxc-template`.
6. **Say what was checked**: the run went green and the assets are there.
   That is not a booted container; say so if nobody booted one.

## What the workflow decides on its own

| Question | How | Result |
|---|---|---|
| Rebuild the template? | middle or first number above the newest earlier `vX.Y.Z`, or asked | builds it, checks it with `check-template.py`, renames it to the fixed name, uploads it to the `lxc-template` release (`--latest=false`) |
| Pages only? | `git diff` since the release before changes nothing outside `WEB_ONLY_PATHS` | keeps that release's server version in `UPDATE.json`, runs only the pages' tests; containers swap the pages without a restart |
| Pre-release? | a suffix on the tag | `--prerelease`, no template, never a pages-only release |
| Asked by a branch? | pushed `release/vX.Y.Z` or `release-template/vX.Y.Z` | the tag is the branch's name; the commit must be on `main`; `release-template/` also rebuilds the template; the branch is deleted afterwards |
| Re-run? | the release exists | `--clobber` the assets, rewrite the notes |

The fixed template name means one link for the docs and Proxmox's
**Download from URL**, forever. It only works because the container updates
itself on first boot (`references/updates.md`); an application without an
updater must rebuild and publish the template with every release instead.
