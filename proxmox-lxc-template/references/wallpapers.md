# Wallpapers from Wallhaven (optional)

An application can let each visitor put a wallpaper behind the frame, with
the windows turned partly see-through. The admin finds wallpapers on
[Wallhaven](https://wallhaven.cc) from a **Wallpapers** page, the server
downloads the chosen ones into its data directory, and visitors pick one on
**Settings**. Visitors' browsers only ever load wallpapers from this server,
never from Wallhaven. This is how mastifdogo/devotion_app does it
(`server/src/wallpapers.js`, its admin page's Wallpapers tab, and the
reader's settings); the kit's versions are:

| File | What it is |
|---|---|
| `assets/wallhaven.mjs` | Server side: search URL, parsing, look-up by id, checked downloads. Storage is left to the app |
| `assets/ui/wallpaper.js` | Browser: applies the visitor's wallpaper before the page draws, fills the Settings picker and the opacity slider |
| `app.css` (wallpaper block) | `:root[data-wallpaper]` see-through windows, and the `.walls` tile grid |

Leave it out unless the user asks for it: it is a look, not a feature.

## The Wallhaven API, as used

No account and no API key. Without a key, Wallhaven only answers with
safe-for-work images, and the code asks for those alone anyway (`purity=100`)
and checks `purity === 'sfw'` again on everything it gets back.

**Search**: `GET https://wallhaven.cc/api/v1/search?…`

| Parameter | Value used |
|---|---|
| `q` | the search words (a topic's words, or the admin's own), at most 100 characters |
| `categories` | three bits, general/anime/people: `100` general only, `110` general and anime |
| `purity` | always `100` (SFW) |
| `sorting` | `toplist` (with `topRange=1M`, "top this month"), `date_added` (latest), or `random` |
| `seed` | with `random`: the `meta.seed` of the first page, sent back for "Load more" so the order holds |
| `ratios`, `atleast` | `portrait` + `1080x1920` for phones; `atleast=1920x1080` for a desktop page |
| `page` | 1 upward; `meta.last_page` says when to stop |

The answer: `data[]` with `id` (short, `[A-Za-z0-9]`), `purity`,
`category`, `resolution`, `dimension_x`/`dimension_y`, `file_size`,
`colors` (hex, most dominant first), `path` (the full image) and
`thumbs.large`/`thumbs.small`; and `meta` with `current_page`,
`last_page` and `seed`.

**One wallpaper**: `GET https://wallhaven.cc/api/v1/w/<id>` answers
`{ data: { … the same fields … } }`.

**Images** come from `w.wallhaven.cc` (full) and `th.wallhaven.cc`
(thumbnails), over HTTPS.

**Limits**: about 45 requests a minute. Over that it answers **429**: say
"Wallhaven is busy, try again in a minute", and stop a batch at the first
429 instead of pressing on.

## The server

Use `assets/wallhaven.mjs` (`search`, `fetchWallpaper`, `TOPICS`,
`isWallhavenId`) and keep these rules, which are the point of it:

- **The browser sends an id, never a URL.** To add a wallpaper the server
  looks the id up on Wallhaven itself and downloads `path`; an id that is not
  `[A-Za-z0-9]{1,16}` is refused. Otherwise the server would fetch whatever
  a visitor names.
- **Downloads only from Wallhaven's image hosts**, checked again after
  redirects (`res.url`); only `image/jpeg`, `png`, `webp`; at most 30 MB,
  counted while it streams in so an endless answer stops at the limit.
- **Files** under `<data dir>/wallpapers/` as `<id>.<ext>` and
  `<id>-thumb.<ext>`, written to `.part` and renamed. On a bind-mounted data
  directory they live on the host with the rest.
- **A table** with: id (Wallhaven's, the key), topic id and name, width,
  height, colours (JSON), file, type, bytes, sha256, thumb file and type,
  source URL (`https://wallhaven.cc/w/<id>`), added at. Leave wallpapers out
  of backups: they can be downloaded again.
- **Several at once in the background**: adding twelve images takes a
  while, so answer `202` and download one after the other, skipping ones
  already there. Re-adding an existing id only changes its topic.

Routes (admin ones need the admin's session, like every other admin route):

| Route | What it does |
|---|---|
| `GET /api/wallpapers` | `{ topics: [{id,name,count}], wallpapers: [{id, topic, topic_name, width, height, colors, sha256}] }`, for the Settings picker |
| `GET /api/wallpapers/<id>` and `/<id>/thumb` | the file from the data directory; `etag` from the sha256, `cache-control: private, max-age=86400` |
| `GET /admin/api/wallpapers` | the topic list (`TOPICS`) and what is on the server |
| `POST /admin/api/wallpapers/search` | `{ q, kinds, order, portrait, page, seed }` → `{ results: [{id, thumb, resolution, colors, on_server}], page, last_page, seed }` |
| `POST /admin/api/wallpapers/add` | `{ ids: [...], topic }` (at most 48), downloaded in the background → `202` |
| `POST /admin/api/wallpapers/<id>/delete` | removes the files and the row |

Whether the public routes need a signed-in visitor is the application's
call: devotion_app serves them to anyone who can reach the server, so its
start page can show one before sign-in.

**Headers.** The admin page shows search thumbnails straight from
Wallhaven, so its Content-Security-Policy allows that one host for images:
`img-src 'self' https://th.wallhaven.cc`. Every other page keeps
`default-src 'self'`. Send `referrer-policy: no-referrer` so the
application's address is not passed to Wallhaven.

**Network.** The container needs outbound HTTPS to `wallhaven.cc`,
`w.wallhaven.cc` and `th.wallhaven.cc`. Nothing about this goes in the
template or first boot: the folder is made on the first download.

## The pages (in Ledger's look)

**Wallpapers** (admin), in the sidebar with the application's pages:

- A `card` for searching: topic buttons from `TOPICS` (the chosen one is
  the `primary` button, or a `segmented` group), a field for the admin's own
  words ("Or your own topic, e.g. lavender fields"), checkboxes
  (`label.inline`) for General, Anime, People, and the order (Top this
  month, Latest, Random) in a `select`. A **Search Wallhaven** button.
- The results in `<div class="walls">`: each a `button.wall` with an
  `<img loading="lazy">` of the thumbnail and a `<span class="tag">`
  (resolution, "selected", or "on server"). A click selects it
  (`aria-pressed="true"`); ones already on the server don't toggle.
  Then **Add 3 selected** (`primary`, hidden until something is selected),
  and **Load more** while `page < last_page`.
- A second `card`, **On this server**: counts per topic, and the
  wallpapers as tiles with their topic; a click asks to confirm, then
  removes it.
- After adding, a `notice` ("Downloading 3 to the server…"), and the list
  reloaded a few seconds later. Wallhaven's errors are shown in a
  `notice error` as the server words them.
- Say on the page that only safe-for-work images are searched and that
  wallpapers come from wallhaven.cc.

**Settings** (every visitor), a **Wallpaper** `card` beside the Theme
choice:

```html
<div class="card">
  <h2>Wallpaper</h2>
  <p class="small muted">Wallpapers on this server, from wallhaven.cc. Your choice is kept in this browser.</p>
  <div class="walls" data-wallpaper-picker></div>
  <label>Window opacity <input type="range" name="wall-opacity" min="50" max="100" /></label>
</div>
```

`wallpaper.js` fills the picker with **None** and a tile per wallpaper
(background colour first, from its dominant colour, then the thumbnail),
marks the chosen one, and drops a choice whose wallpaper the admin removed.
Load it in `<head>` without `defer`, after `theme.js`, on every page,
including sign-in, so a page never flashes without its wallpaper. Replace
`myapp` in its storage keys as in the other scripts.

With a wallpaper, the sidebar and window (and the sign-in card) take
`--win` of their colour and blur what is behind them by the rest; cards,
tables and fields inside stay solid, so text keeps its contrast in light and
dark. Look at a page with a light and a dark wallpaper, at 100% and 50%,
in both themes, desktop and phone.

devotion_app goes further, and these are for when they are asked for: "a
new wallpaper on each visit" from a topic (never the last one twice), dark
wallpapers in the evening (judged by the mean luminance of `colors`, the
first weighing most), and a random horizontal crop of a picture wider than
the window (`background-position-x`). Its `server/src/wallpick.js` has them.
