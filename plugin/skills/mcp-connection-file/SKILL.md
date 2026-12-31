---
name: mcp-connection-file
description: "Use with proxmox-lxc-template when a home-lab container's app should be readable by Claude through mastifdogo/mcp-server, or should let Claude create drafts (invoices, quotes, estimates) there: add its mcp-connection command and mcp-connection/1 file."
---

# Connecting a container to the home lab's MCP server

The home lab's MCP server (mastifdogo/mcp-server) is a bridge between
Claude and the other containers. It has no code for any of them: each
container publishes its own tools in a **connection file**, and the MCP
server loads it. Tools read, except **draft tools** (below), which create a
draft for the user to review in the app and nothing else. Use this alongside `proxmox-lxc-template` for any app with an API
(Ledger, the wiki, DMS-like services), unless the user says Claude must not
see it. The MCP server's README, section "Connection files", is the full
reference: read it from the repository if anything here seems out of date.

## What the app ships

A command, `<app> mcp-connection`, run as root in the app's own container.
It:

1. creates (or replaces) a **read-only** API token named `mcp-server`
   (with `--drafts`, one that may also create drafts: see below);
2. prints the connection file to stdout, and nothing else (messages go to
   stderr).

Everything that token can read, Claude can read. Withhold what the user
marked private in the API itself (as DMS does with local-only documents),
never by leaving it out of the file.

Add it to the app's README and to the template's `/etc/motd`.

## The app publishes its tools, and holds their switches

The user wants every tool's on/off switch on the app's own server and none on
the MCP server (from MCP server 0.7.0). So the connection file carries
`"tools_from": "/mcp-tools"` in place of `"tools"`, and the app has:

1. **`GET <base_url>/mcp-tools`**, answered to the read-only token:

   ```json
   { "format": "mcp-tools/1", "about": "What it holds, for Claude.",
     "tools": [ { "name": "accounts", "title": "Chart of accounts",
                  "description": "Every account with its code.", "path": "/accounts" } ] }
   ```

   `tools` are written as in the file format below, and only the ones that are
   switched on are listed (an empty list is fine). Draft tools (below) only for a
   token made with `--drafts`.
2. **Settings → MCP tools**, for admins: each tool's title and description
   with a checkbox, whether the MCP server has a token, the `connect` command,
   and that an app connected before it had switches must be connected once
   more (the old file lists its own tools, so the switches do nothing until
   then). The token itself can't reach the switches.

Keep only the names that are switched **off**, where the app's backups carry
them, so a tool added later starts on and a restore doesn't switch one back on.
Making a new token leaves the switches alone. The MCP server asks for the list
every minute and keeps the last one for ten minutes when the app is away.
Ledger, the wiki, the devotion app and the print server do it this way (Ledger:
`backend/src/mcp-tools.ts`; the wiki: `wiki/mcp_connection.py`).

## How the user connects it

On the Proxmox host, over the home network:

```sh
sh pve-template.sh connect <mcp-ctid> <app-ctid> <app>
sh pve-template.sh connect <mcp-ctid> <app-ctid> <app> --drafts   # options after <app> go to its command
```

This runs `<app> mcp-connection [options]` in the app's container, saves the output as
`/etc/mcp-server/connections/<name>.json` in the MCP server's container (root
writes it, the service only reads it), reloads the server and runs
`mcp-server check`. Running it again replaces the file. With a file on the
host instead: `sh pve-template.sh connect <mcp-ctid> <file.json>`.

## The format: mcp-connection/1

```json
{
  "format": "mcp-connection/1",
  "name": "ledger",
  "title": "Ledger (bookkeeping)",
  "about": "What it holds and how to use its tools, for Claude (at most 1000 characters).",
  "base_url": "https://ledger.lan/api/v1",
  "token": "lgr_...",
  "ca": "-----BEGIN CERTIFICATE-----\n...",
  "check": "/status",
  "enabled": true,
  "tools": [
    { "name": "accounts", "title": "Chart of accounts",
      "description": "Every account with its code, type and balance.",
      "path": "/accounts",
      "params": { "q": { "type": "string", "description": "Only names with this" } } },
    { "name": "invoice", "description": "One invoice with its lines.",
      "path": "/invoices/{id}", "result": "json",
      "params": { "id": { "type": "integer", "minimum": 1 } } }
  ]
}
```

Rules (the MCP server refuses what breaks them, and `mcp-server check` says
why):

- `name`: lowercase letters and digits, the app's name, and the file's name.
  Claude sees the tools as `<name>_<tool>`. `dms`, `connector`, `mcp` and
  `server` are taken.
- `base_url`: the address the MCP server's container reaches on the home
  network. `https://` with the app's own root certificate in `ca`, or plain
  `http://` only to a home-network address (a private IP, `.lan`, `.local`,
  `.home.arpa` or a bare name); `check` warns about plain http.
- `token`: sent as `Authorization: Bearer <token>`.
- A tool is one **GET**, unless it has `"write": true` (a draft tool, below).
  There is no `method` field, and a tool that has one is refused. No PUT,
  PATCH or DELETE, ever.
- `tools[].name`: lowercase letters, digits and `_`.
- `tools[].description` is required: it is how Claude knows when to use the
  tool. `about` tells Claude what the whole server holds.
- `tools[].params`: each `{ "type": "string" | "integer" | "number" |
  "boolean" | "date", "description", "required", "enum", "minimum",
  "maximum", "max_length" }`. A `{param}` in `path` is filled in, URL-encoded,
  and is always required; the rest go in the query string. Claude's
  arguments are checked against these before anything is sent.
- `tools[].result`: `json` (default; return an object), `text`, or `image`
  (jpeg, png, webp, gif).
- `tools_from`: the path of the app's own list, in place of `tools` (above).
- `check`: optional, a path that answers 200 with the token.
- `enabled` (file or tool): optional, default `true`.
- At most 50 tools. Offer the few reads that answer real questions (search,
  one item, a list, a summary), not every endpoint.

## Draft tools: creating, never changing

When the user wants Claude to create something in an app (Ledger's Sales
invoices, estimates and quotes, for example), the app publishes **draft
tools**. A draft tool creates one new draft that the user reviews and sends
from the app; it can't send, issue, post, approve, edit or delete anything.

```json
{ "name": "create_invoice", "title": "Create a draft invoice",
  "description": "Creates a new DRAFT invoice for an existing customer. Nothing is sent: the owner reviews it in Ledger. Use it only when the owner asks.",
  "path": "/m/sales/invoices", "write": true,
  "params": {
    "customer_id": { "type": "integer", "required": true, "minimum": 1 },
    "lines": { "type": "array", "required": true, "max_items": 200,
      "items": { "description": { "type": "string", "required": true, "max_length": 1000 },
                 "quantity": { "type": "number", "minimum": 0 },
                 "unit_price": { "type": "number", "required": true } } } } }
```

- `"write": true` makes the tool one **POST** to `base_url` + `path`, with
  the arguments that aren't in the path as a JSON body. The app answers
  200 or 201 with JSON: what it made, with its id and status `draft`.
- Only draft tools may have a list parameter: `"type": "array"` with
  `items` (1 to 20 simple fields, each spec'd like a parameter) and
  `max_items` (at most 200). Each entry is checked field by field.
- A draft tool's `result` is `json`.
- **Allowed on the app's side, with `--drafts`.** Only when its command is run
  with `--drafts` does the app give its token the right to create, publish the
  draft tools at `/mcp-tools` to that token, and put `"drafts": true` in the
  connection file. The MCP server (newer than 0.8.0) loads draft tools only
  when that file, which only root can put there, says so; otherwise it leaves
  them out and `check` says so. There is nothing to set on the MCP server.
  Without `--drafts` the command makes a read-only token again, which takes
  the right away. Each draft tool also has its switch in Settings → MCP tools.
- **In the app**, check the token in one place, as for reads: a token with
  the draft right may POST only to the exact create paths listed (a list in
  the code, like Ledger's `DRAFT_CREATES` in `api-tokens.ts`), with only the
  fields of a plain draft (refuse any other field with 422, don't drop it:
  no status, no "send", no links to other records). Run that one request
  with the least role that can create (Ledger: bookkeeper); everywhere else
  the token is still a viewer. Record the token's name as who created it.
- The create endpoint must make a draft whatever it is sent, and must not
  email, post to the books or number anything as final. Prefer an endpoint
  the app's own pages already use for "new draft" over a new one.
- Descriptions say it only makes a draft, that nothing is sent, and to use
  it only when the owner asks. Name them `create_<thing>`.
- Publish the reads Claude needs to fill one in (customers with their ids,
  categories, taxes), next to the draft tools.

## Done means

- `<app> mcp-connection` prints a file that parses, with the right `format`
  and `name`, and makes a token that is refused for every write.
- A tool switched off in Settings is gone from `/mcp-tools`, stays off after a
  new token, and only an admin can switch it.
- With draft tools: `<app> mcp-connection --drafts` lists them and makes a
  token that can POST each create path and is refused for everything else
  that writes (send, edit, delete, other fields, other paths: 403 or 422);
  without `--drafts`, no draft tools and the create paths answer 403.
- Every tool's path answers 200 with that token, with the documented
  parameters.
- Loaded into a scratch MCP server (`MCP_CONFIG=<dir> node src/main.mjs
  check` in mastifdogo/mcp-server, with the file in `<dir>/connections/`),
  `check` reports no problems and the connection answers.
- The app's README says how to connect it.
## Lessons from the five containers

Ledger, the wiki, the devotion server and the print server were connected
this way (DMS is built into the MCP server, so `dms` is taken):

- **Prefix the token** (`lgr_`, `wk_`, `dvt_`, `pst_`) and treat a Bearer
  token as an API token only when it has the prefix. Through the VPS gateway
  the same header carries the Pocket ID token, and the session cookie must
  still work there.
- **Check the token in one place**, before any route: a token that isn't
  valid gets 401, anything but GET gets 403 (or 405), and so does any path the
  token isn't meant for (admin pages, module APIs, downloads of backups). Keep
  the browser's session login exactly as it was.
- **Store only a SHA-256 hash**, under the token's name: running the command
  again replaces the token and the old one stops working.
- **Root reads, the service writes.** The command runs as root, but the app's
  data belongs to the service user. Read the root certificate and the address
  (`<app>-tls url`) as root, then drop to the service user (or pass them on)
  to write the token. Keep stdout for the file only: a log line printed at
  start-up breaks the JSON.
- **`<app>` is the command's name**, which may differ from the connection's
  `name`: the print server's is `printserver-admin`, its file says
  `printserver`.
- **Add read endpoints the tools need** when the API has none that fit (the
  wiki had no JSON API; the devotion server's list carried every entry's whole
  text): a search, a list without bodies, one item. Keep each answer under the
  MCP server's 4 MB.
- **Test it**: a test that every tool's path answers 200 with the token and
  that writes are refused, plus `mcp-server check` with the generated file.
- **Ledger's Sales drafts** (the first draft tools): only with
  `--drafts`, the token reads Sales through the module API on the paths in
  `MODULE_READS` and may POST `/m/sales/{invoices,quotes,estimates}`, which Sales
  already makes as drafts. Sales' `customer_id` is the Sales customer's id,
  not Ledger's entity id, so `sales_customers` comes first. Prices are
  dollars with 2 decimals (`45.5`), not cents.
