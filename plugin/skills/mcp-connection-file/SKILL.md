---
name: mcp-connection-file
description: "Use with proxmox-lxc-template when a home-lab container's app should be readable by Claude through mastifdogo/mcp-server: add its mcp-connection command and mcp-connection/1 file."
---

# Connecting a container to the home lab's MCP server

The home lab's MCP server (mastifdogo/mcp-server) gives Claude read-only
access to the other containers. It has no code for any of them: each
container describes itself in a **connection file**, and the MCP server
loads it. Use this alongside `proxmox-lxc-template` for any app with an API
(Ledger, the wiki, DMS-like services), unless the user says Claude must not
see it. The MCP server's README, section "Connection files", is the full
reference: read it from the repository if anything here seems out of date.

## What the app ships

A command, `<app> mcp-connection`, run as root in the app's own container.
It:

1. creates (or replaces) a **read-only** API token named `mcp-server`;
2. prints the connection file to stdout, and nothing else (messages go to
   stderr).

Everything that token can read, Claude can read. Withhold what the user
marked private in the API itself (as DMS does with local-only documents),
never by leaving it out of the file.

Add it to the app's README and to the template's `/etc/motd`.

## How the user connects it

On the Proxmox host, over the home network:

```sh
sh pve-template.sh connect <mcp-ctid> <app-ctid> <app>
```

This runs `<app> mcp-connection` in the app's container, saves the output as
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
- Every tool is one **GET**. There is no `method` field, and a tool that has
  one is refused. Don't add write endpoints to the API for the MCP server.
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
- `check`: optional, a path that answers 200 with the token.
- `enabled` (file or tool): optional, default `true`.
- At most 50 tools. Offer the few reads that answer real questions (search,
  one item, a list, a summary), not every endpoint.

## Done means

- `<app> mcp-connection` prints a file that parses, with the right `format`
  and `name`, and makes a token that is refused for every write.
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
