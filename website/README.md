# MapArtist website (coordinator)

One web app that connects to every MapArtist agent (ZenithProxy + plugin), turns pictures into map art, queues the maps
and hands them to the agents, and shows every agent building live.

Run every command below from this `website/` folder. Needs Node 24 or newer.

## Run

```bash
npm install
npm run build                        # builds the browser UI into dist/web
npm run user -- add <name> --admin   # first admin; prints a generated password once
npm start                            # serves UI + API on http://127.0.0.1:8787, open it at http://localhost:8787
```

Environment variables:

| variable | default | meaning |
|---|---|---|
| `HOST`, `PORT` | `127.0.0.1`, `8787` | bind address |
| `DATA_DIR` | `./data` | holds `website.db` (SQLite) |
| `ORIGIN` | `http://localhost:<PORT>` | the URL people open. State-changing requests must come from it, and passkeys are bound to its host name (passkeys do not work on a bare IP) |
| `ACCENT_COLOR` | `#4f6df5` | UI accent, `#rrggbb`. Only set here, never from the web UI |
| `RP_NAME` | `MapArtist` | name shown in passkey prompts |
| `TRUST_PROXY` | off | `1`: take the client address from `X-Forwarded-For` (only behind a proxy that sets it) |
| `INSECURE_COOKIES` | off | `1`: drop the cookie's `Secure` flag. Needed only for plain HTTP on a host other than localhost; prefer HTTPS |

To serve other machines, put it behind HTTPS (a reverse proxy), set `ORIGIN=https://your.host` and `TRUST_PROXY=1`.

Users from the shell: `npm run user -- add <name> [--admin] | reset <name> | role <name> admin|user | enable <name> | disable <name> | list`.

## Deploy (mapbot.reedlab.site)

Production runs on the `racknerd` host at https://mapbot.reedlab.site: Cloudflare (proxied CNAME to the host's
tunnel) → cloudflared → nginx (Cloudflare origin cert, origin locked to Cloudflare and the tunnel) → this server on
`127.0.0.1:8787` as systemd unit `mapbot` (user `mapbot`, code in `/opt/mapbot`, Node 24 in `/opt/mapbot/node`,
database in `/var/lib/mapbot`, extra env such as `ACCOUNT_KEY` in `/etc/mapbot/env`). Files in `deploy/`.

```bash
deploy/deploy.sh                                              # build on the host and install; asks for the sudo password
```

```bash
ssh -t racknerd 'sudo /opt/mapbot/app/deploy/user.sh add <name> --admin'   # users on the live database
```

Agents on other hosts are published to the website only: `plugin/deploy/expose-api.sh <public-ip> <port> 104.168.46.41`
(root, on the agent host) puts nginx TLS in front of the agent API on that port, with a private CA whose key is deleted
after signing, and lets only the website's address through ufw (default deny drops everyone else, so the port shows
nothing). `deploy/trust-agent-ca.sh <ca.pem>` (root, on the website host) adds that CA to
`/etc/ssl/mapbot-agents.pem` (`NODE_EXTRA_CA_CERTS`). Then add the agent as `https://<public-ip>:<port>` with the
token from its `plugins/map-artist/config.json`. hk-cn2: `https://206.187.201.196:41877`.

## What it does

- **Accounts.** Admins and members. Sign in with username and password, or a passkey (WebAuthn). Admins add users
  (a strong password is generated and shown once), change roles, disable, reset passwords, sign users out, and see the
  security log. Everyone manages their own password, passkeys and sessions under Account.
- **New map art.** The picture is converted in the browser (Web Worker) into `X × Y` maps: every pixel takes the nearest
  of the 60 buildable map colors in all three shades (LOW, NORMAL, HIGH: the staircase heights), with Floyd–Steinberg,
  Atkinson, ordered or no dithering, Lab or weighted-RGB matching, and brightness / contrast / saturation. Each map uses
  at most 37 colors (one station yard's restock chests, `doc/platform.md`); a busier map keeps its most used colors.
  Pick the block per color. Only the blueprints go to the server; the image never leaves the browser.
- **Queue.** Each map is a task. Members' projects are built first come, first served; a member can withdraw their own
  project until it starts. Admins reorder projects, delete them (cancelling running maps), retry failed maps and switch
  the dispatcher on or off. The dispatcher gives the first queued map to each idle agent that reports a **platform**.
  Platforms are set in each agent's own config and never reach the website: a task holds only the blueprint, the
  palette and policies, and no coordinate is stored, sent or shown here.
  A running map is a lease: if the agent loses it or is unreachable for 2 minutes, the map goes back to the queue.
- **Agents.** One card per agent: a schematic of its platform (cell, lane, yard, drawn relative to the cell) with the
  bot's standing row and the map's update disc while holding; the map item as the agent sees it (`GET /v2/task/map`) over a ghost of the
  blueprint; the machine state in words; and the three metrics: trip, blocks walked, rows final.

## Security

- Sessions: random 256-bit token in an `HttpOnly`, `SameSite=Strict`, `Secure` (`__Host-`) cookie; only its SHA-256 is
  stored. They end after 3 days idle or 30 days, on sign-out, and for all of a user's sessions when their password,
  role or status changes.
- Passwords: scrypt (N=2¹⁵, r=8), at least 12 characters. Failed sign-ins are throttled per username (5 / 15 min) and
  per address (20 / 15 min); unknown users cost the same time and get the same answer. Changing the password and adding
  or removing a passkey need the current password.
- Passkeys: discoverable credentials, user verification required, single-use challenges that expire in 2 minutes.
- CSRF: state-changing requests must carry the site's `Origin`; JSON bodies only.
- Headers: strict CSP (`script-src 'self'`, no inline scripts, no third parties), `frame-ancestors 'none'`, nosniff,
  no referrer, HSTS on HTTPS. Request bodies are size-limited.
- Authorization is checked on the server for every route. A compromised member account can only submit projects (at most
  10 unfinished), withdraw its own unstarted projects, and read the queue and agents: agent tokens never reach a
  browser, and agent URLs are shown to admins only. Submitted blueprints are checked pixel by pixel (buildable color and
  shade) and every block against the color's allowed list. Admins cannot remove the last active admin or change their
  own role. Security events go to the audit log.

## Develop

Two terminals:

```bash
ORIGIN=http://localhost:5173 npm run dev:server   # API server, restarts on change (port 8787)
```

```bash
npm run dev:web      # UI with hot reload on http://localhost:5173, forwards /api and /theme.css to the server
```

No Minecraft needed: start fake agents and add them in the UI (URL `http://127.0.0.1:8701`, token `dev`, a home
platform per agent, e.g. cells (0,0), (1,0), (2,0)):

```bash
npm run mock-agent -- --port 8701 --token dev
```

A mock agent accepts tasks and fakes their progress, one state per `--step-ms` (default 1000) over `--trips` trips
(default 4): it walks the task's platform and fills in the map from north to south. It supports cancel and release
control (paused for 10 steps).

Checks: `npm run typecheck`, `npm test`.

## Layout

```
src/
  shared/       types used by both the server and the browser
    agent-protocol.ts   agent API wire types (mirror of protocol/agent-api.md)
    website-api.ts      this website's own /api types and limits
    map-colors.ts       map colors and their blocks (from doc/map-color-table.md)
  server/       Node server (Hono), run by tsx
    main.ts             entry point
    settings.ts         env settings
    store.ts            SQLite (node:sqlite), schema migrations
    api.ts              /api routes; http.ts: headers, CSRF, JSON; theme.ts: /theme.css
    auth/               sessions, passwords (scrypt), passkeys, throttling
    queue/              dispatcher.ts (queue, leases), agent-task.ts (BuildTask for a map: no coordinates)
    live.ts             live agent data for the visualizer (walked, map colors)
    agents/             links to agents: agent-client.ts (one agent), agent-hub.ts (all), sse.ts
  web/          browser UI (React, bundled by Vite)
    pages/              Agents, Queue, Convert, Users, Account
    components/         AgentCard (visualizer), ui, ...
    convert/            the image converter and its Web Worker
scripts/
  mock-agent.ts fake agent for development
  user.ts       user management from the shell
```
