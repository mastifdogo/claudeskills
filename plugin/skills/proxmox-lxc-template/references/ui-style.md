# The web pages: Ledger's look

Every application packaged with this skill gets the same look as Ledger
(mastifdogo/Bookeeping), so someone running several of these containers
moves between them without relearning anything. The kit is in `assets/ui/`:

| File | What it is |
|---|---|
| `app.css` | Ledger's stylesheet: colours, type, forms, buttons, tables, badges, notices, and the frame (sidebar + window) |
| `shell.js` | The sidebar's collapse button (remembered per browser) and the phone menu |
| `theme.js` | Optional dark mode: System (follows the device), Light or Dark, chosen by the visitor and remembered per browser |
| `wallpaper.js` | Optional wallpaper behind the frame, from wallpapers the admin added from Wallhaven: see `references/wallpapers.md` |
| `updates.html` | The frame, showing the **Updates** page every container has |
| `choose-password.html` | A page without the sidebar: the first sign-in, where the admin replaces the generated password with their own |

Copy `app.css`, `shell.js` and `theme.js` into the application's static
files (served from `/`), and build its pages from the two examples.
Replace `myapp` (also in the storage keys in `shell.js` and `theme.js`). With a framework
(Svelte, React, server templates) keep `app.css` as the global stylesheet
and write the same markup; Ledger's own pages are SvelteKit with this CSS.
Don't add a CSS framework or a component library on top: they bring their
own look.

## The frame

```html
<div class="shell">
  <aside class="sidebar"><nav>
    <div class="top">brand · collapse button · menu button (phones)</div>
    <div class="links">
      <ul> the application's pages </ul>
      <ul class="bottom"> Settings · Updates · Log out </ul>
    </div>
  </nav></aside>
  <div class="window"><main> the page </main></div>
</div>
```

- The sidebar and the page are rounded windows (`--win-radius`) with a small
  gap (`--win-gap`) between them, filling the screen. A long page scrolls
  inside its window, so the sidebar's foot stays in view.
- The current page's link has `aria-current="page"` (bold, an accent bar on
  its left).
- Each link is a 20px line icon (`viewBox="0 0 24 24"`, stroke only; the CSS
  sets the stroke) and a `<span class="label">`, with a `title` that
  shows when the sidebar is collapsed to icons.
- **Settings, Updates, Theme and Log out sit at the foot**, in that order, in
  every application.
- Under 760px the sidebar becomes a top bar with a menu button.
- Sign-in and choose-your-password pages have no sidebar: `<div class="single"><div class="card">`.

## Building blocks (don't invent new ones)

| Class | Use |
|---|---|
| `card` | a white panel around a group of things |
| `toolbar` | a row of controls; `<span class="spacer">` pushes the rest right |
| `grid` | tiles that wrap, at least 260px wide |
| `button` / `primary` / `danger` / `link` | a link styled as a button / the one main action / deleting / a button styled as a link |
| `icon-button` | an icon alone: give it `aria-label` and `title` |
| `table-wrap` around a `table` | every list; it scrolls sideways on a phone instead of the page |
| `num`, `neg` | right-aligned numbers in a cell; a negative one in red |
| `badge` + `ok` / `warn` / `danger` | a short status in a row |
| `notice` + `ok` / `warn` / `error` | a sentence about the whole page (saved, failed, needs attention) |
| `segmented` | a choice of two to four, side by side (radio buttons in labels; the chosen one has `on`) |
| `label` around a field | words above the field; `label.inline` puts a checkbox beside its words |
| `muted`, `small`, `mono`, `empty` | quieter text, smaller text, versions and codes, "nothing here yet" |
| `walls` of `button.wall` | picture tiles (wallpapers); the chosen one has `aria-pressed="true"`, a `<span class="tag">` labels it |

## Rules

- **Colours and sizes are the variables** (`--bg`, `--surface`, `--text`,
  `--muted`, `--border`, `--accent`, `--accent-text`, `--ok(-bg)`,
  `--warn(-bg)`, `--danger(-bg)`, `--row-hover`, `--radius`, `--win-gap`,
  `--win-radius`), never literals: dark mode comes from swapping them with
  the system's setting, and a literal colour breaks it. Don't change their
  values per application; the accent blue is the family's.
- **Dark mode is optional, and the visitor's choice.** Load `theme.js` in
  `<head>` with no `defer` (so a dark page never flashes white), and offer
  it as the sidebar's **Theme** button (`button.link.theme-toggle`: System →
  Light → Dark) and/or radio buttons named `theme` (values `system`,
  `light`, `dark`) in a `segmented` group on Settings. System is the
  default and follows the device. It sets `data-theme` on `<html>`; the
  colours come from the dark blocks in `app.css` (two copies of the same
  values: change both). An app that wants light only deletes both blocks
  and `theme.js`. Keep the choice in the browser, not on the server.
- **A wallpaper is optional, and the visitor's choice**, like the theme.
  Only if the user asks for it: `references/wallpapers.md` has the
  Wallhaven API, the server rules (the browser sends an id, never a URL;
  downloads only from Wallhaven's hosts; files kept on this server), the
  admin's Wallpapers page and the Settings picker. `wallpaper.js` loads in
  `<head>` with no `defer`, after `theme.js`, and sets `data-wallpaper`;
  the windows turn see-through by the visitor's opacity (`--win`).
- Type is the system font at 15px. `h1` once per page, `h2` for sections.
- Wording: plain sentences, sentence case, no jargon. A button says what it
  does ("Check now", "Save and sign in"), and its `title` says it in full.
  An error says what happened and what to do.
- A choice about how a page looks (collapsed, sort order) is remembered in
  the browser: `localStorage` under `<app>.<page>.<what>`, inside
  `try`/`catch`.
- One `primary` button per form or page.
- Look at each page at 1280px and 390px, light and dark, before shipping.

## The pages every container has

1. **Sign in**: a single card. The first password is the one first boot
   generated into a root-only file (never one from the release notes, and
   never chosen by whoever visits first).
2. **Choose your password** (`choose-password.html`): shown after the first
   sign-in, and nothing else is reachable until it is done. It asks for the
   current password and the new one twice; the new one needs **at least 4
   characters**, checked in the page (`minlength="4"`) and on the server.
   The same page, reached from Settings, changes the password later.
3. **Updates** (`updates.html`): the notice from `status.json`'s message
   (`ok` / `error`, or a plain one while running), the installed version and
   last check, **Check now** (writes `run-now`), and the checkbox for
   automatic updates (writes `auto`). See `references/updates.md`.
4. **Settings**: whatever the application needs, in `card`s, with the
   Theme choice (and the Wallpaper choice, when the app has wallpapers).
