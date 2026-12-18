# Agent API, protocol version 2

The contract between the MapArtist **website** (`website/`) and each **agent** (a ZenithProxy running the plugin in `plugin/`). This file is the source of truth. The implementations are:

- Agent (server side): `plugin/src/main/java/plugin/kelvinlby/mapartist/api/AgentApiServer.java`
- Website (client side): `website/src/shared/agent-protocol.ts` (types) and `website/src/server/agents/agent-client.ts`
- Mock agent for development: `website/scripts/mock-agent.ts`

Change the spec and all of them in the same commit.

**No world coordinate crosses this API.** Each agent builds on one fixed platform (doc/platform.md), set only in its own
config file (`platform`, below) and never readable over the API. The agent derives every chest and station position from
it. Requests carry what to build (blueprint, palette, policies); responses report progress in map terms (rows, pixels,
trips) and distances. The one position reported is relative to the agent's own cell and only inside its platform
view (`player.platformPos`), so the platform's place in the world stays unknown.

## Transport

- The website connects to the agent: plain HTTP/1.1, JSON bodies (`application/json`, UTF-8).
- The agent listens on `api.host:api.port` from its `plugins/map-artist/config.json`, default `127.0.0.1:8686`. To reach an agent on another machine, bind it to a reachable address and protect the port (firewall, VPN such as Tailscale, or an SSH tunnel). Traffic is not encrypted by the agent itself.
- Every route is under `/v2/`. An agent also answers `GET /v1/info` (with `protocol: 2`), so a website of protocol 1 shows it as incompatible rather than unreachable.
- Every request carries `Authorization: Bearer <api.token>`. The agent generates the token on first launch and stores it in its config. A missing or wrong token gets `401`.
- Errors are `{"error": "<message>"}` with a 4xx/5xx status: `400` bad body, `401` bad token, `404` unknown route, `405` wrong method, `409` conflict (a task is already running), `503` the agent cannot run tasks (its build machine is not loaded, or it has no platform configured).

## Versioning

- `protocol` in `GET /v2/info` is the major version. Any change that an older peer would misread (removed or renamed field, changed meaning, new required request field) bumps it, and the URL prefix moves with it (`/v3/...`).
- Adding a response field or a new route is compatible and does not bump the version. Clients ignore fields they do not know.
- The website checks `protocol` before anything else and refuses an agent with a different version (shown as `incompatible`). It falls back to `GET /v1/info` when `/v2/info` is `404`, to tell an older agent from a dead link.
- Version 2 removed every coordinate: `player.x/y/z` in status, and `platform`, `restockChests`, `filler`, the station positions and `settings.airplace` in a task. It added `status.platform` and `status.task.metersWalked`.

## The platform (agent config only)

`plugins/map-artist/config.json` on the agent holds, next to `api`:

```json
"platform": {"configured": true, "a": 2, "b": -1, "groundY": -61, "airplace": false, "xpBath": true, "xpLeverInverted": false, "filler": "minecraft:resin_block",
             "restockChests": [[258, -60, 66], [258, -60, 68], [258, -60, 70]]}
```

| field | meaning |
|---|---|
| `configured` | `false` (the default) until the rest describes a built platform; the agent reports `status.platform: false` and answers `PUT /v2/task` with `503` |
| `a`, `b` | the map cell: the map covers X `[128a−64, 128a+63]`, Z `[128b−64, 128b+63]` |
| `groundY` | Y of the floor block: the ground, or a platform of any block (glass, sea lantern...). The build uses `groundY−1 .. groundY+2`, digging into the floor; with `airplace`, the four blocks above it, the floor untouched. Stations stand on `groundY+1` |
| `airplace` | airplace every block (the server must allow placing against air): no supports, nothing dug; a falling block (sand, gravel, concrete powder) over air gets one filler block under it first |
| `xpBath` | the xp bath of doc/platform.md §3 is built; without it no tool is mended |
| `filler` | item used for supports and references; it sits in one of the restock chests like every block |
| `restockChests` | the restock chests as `[x, y, z]`, in any order; empty (the default): the grid of doc/platform.md §2, `(128a+2+3·⌊i/20⌋, groundY+1, 128b+66+2·(i mod 20))` for `i < 80`, spots without a chest skipped |
| `stations` | stations built off their standard spots, each `[x, y, z]`: `dumpChest`, `foodChest`, `productChest`, `cartographyTable`, `anvil`, `xpBath` (the feet block; its lever in it or the block above), `spawnPoint`; one left out stands at its standard spot below |

What each restock chest holds is not configured anywhere: when a task starts (`PREPARE.SURVEY`), and again when it resumes from a supply pause, the agent reads every listed chest and takes each palette value (usually a color token: any block of that color), the filler, `minecraft:map` and `minecraft:glass_pane` from the chest holding the most of it; when that chest runs dry it moves on to another one holding it. A value no chest holds gets an empty chest (where the blocks it mines back go) and a supply request; the operator may stock it in any listed chest, mixing blocks of one color freely. From the platform the agent also places the other stations of doc/platform.md §2: dump, food and product chests, the cartography table and the anvil at `x = 128a−2`, `z = 128b+66, 68, 70, 72, 74`; the xp bath feet at `(128a−3, groundY+1, 128b+76)`; the spawn point at `(128a−2, groundY+1, 128b+80)`; `platform.stations` moves any of them. Edit the file only while ZenithProxy is stopped (it saves the config at shutdown); the operator keeps the platforms of different agents apart (doc/platform.md §4), since the website cannot see them.

## The block engines (agent config only)

Next to `platform`, the same file holds how this agent breaks and places blocks. It depends on the server (its rules and anticheat), not on the task, so no task carries it:

```json
"engine": {"rotationBreak": false, "multiBreak": 100, "rotationPlace": true, "multiPlace": 9}
```

| field | default | meaning |
|---|---|---|
| `rotationBreak` | `false` | breaking needs the look on each block: `true` breaks one block per tick (`multiBreak` counts as 1); `false` sends the extra blocks as dig packets without turning |
| `multiBreak` | `100` | blocks broken in one tick when the held tool (Efficiency, Haste or a beacon included) breaks them instantly: the current one plus others in reach and sight; at least 1 |
| `rotationPlace` | `true` | placing needs the look on each block: `true` places one block at a time, turned to it (`multiPlace` counts as 1); `false` places litematica-printer style from the hotbar without turning |
| `multiPlace` | `9` | with `rotationPlace: false`, placements per tick and per 310 ms window, blocks of different items mixed as long as each is in the hotbar. The printer's other defaults are fixed: the click hits the nearest point of a face (0.05 inside its edges) within reach, a solid support's face must face the player, no line-of-sight check, a block is not tried again for 10 ticks |

Edit it only while ZenithProxy is stopped, like `platform`.

## Routes

### `GET /v2/info`

Identity; cheap, call it first.

```json
{"protocol": 2, "agentId": "5b69a48a-...", "pluginVersion": "1.0.0", "mcVersion": "26.3.0"}
```

`agentId` is a UUID generated on the agent's first launch and kept in its config. It stays the same when the agent's address changes.

### `GET /v2/status`

Snapshot of runtime state.

```json
{
  "agentId": "5b69a48a-...",
  "moduleEnabled": true,
  "connection": {"online": true, "server": "2b2t.org:25565", "inQueue": false, "queuePosition": 0},
  "platform": true,
  "player": {"username": "Steve", "uuid": "069a79f4-44e9-4726-a5be-fca90e38aaf5", "dimension": "minecraft:overworld", "health": 20.0, "food": 20, "platformPos": {"x": 0.5, "z": 84.5}},
  "task": {
    "id": "proj3-map7", "state": "BUILD.HOLD", "trip": 3, "trips": 9, "load": 5, "loads": 14, "holdRow": 41,
    "pixelsVerified": 3640, "defects": 0, "mapId": 4711, "paused": null, "metersWalked": 5210
  },
  "inventory": {
    "items": {"minecraft:red_concrete": 192, "minecraft:resin_block": 64},
    "tools": [{"item": "minecraft:diamond_pickaxe", "durability": 1402, "maxDurability": 1561, "mending": true}],
    "food": 48,
    "totem": true,
    "chests": {"minecraft:map": 3, "minecraft:red_concrete": 1408, "minecraft:resin_block": 576},
    "needed": {"minecraft:red_concrete": 2210, "minecraft:resin_block": 320}
  }
}
```

- `platform`: the agent has a platform configured and can take tasks. The website hands queue tasks only to such agents.
- `player` is `null` while the agent is not connected to a server. Inside it, `username`, `dimension`, `health` and `food` may be `null` while still loading.
- `task` is the current task (doc/build-state-machine.md §9), or `null` when there is none: none was started, the last one was cleared, or the agent cannot run tasks. A finished task stays visible in a terminal state until it is cleared or replaced.
  - `id`: the task's `taskId`.
  - `state`: the machine state: a top-level state (`VALIDATE`, `FINAL_VERIFY`, `LOCK_MAP`, `RENAME`, `DELIVER`, `CLEANUP`, `RESTORE`, `PAUSED`) or a sub-state written `PREPARE.<step>` / `BUILD.<step>` (e.g. `PREPARE.EQUIP`, `BUILD.HOLD`). Terminal: `DONE`, `FAILED`, `CANCELLED`. Clients must accept states they do not know.
  - `trip` / `trips`: current trip (1-based, 0 before the build) and the planned number of trips (0 until planned). `load` / `loads` the same for depot loads, counted over the whole task.
  - `holdRow`: the standing row being held (map row 0..127).
  - `pixelsVerified`: map pixels (of 16384) confirmed to match the blueprint. `defects`: pixels recorded as unfixable.
  - `mapId`: the map item's id once created, else `null`.
  - `paused`: `null`, or `{"reason", "item"}` while paused; `item` is the missing item id for a supply pause, else `null`.
  - `metersWalked`: horizontal distance the bot moved during the task, in blocks (teleports and respawns not counted).
- `player.platformPos` is `{"x", "z"}`: where the bot stands relative to its own cell's center (`x − 128a`, `z − 128b`, blocks, to 0.1), for the website's platform view; `null` outside the view (X `[−66, 66)`, Z `[−66, 194)`: the cell, its north strip, the lane to row 255, the yard), in another dimension, or without a platform. Never a world coordinate. Agents older than this addition omit it.
- `player.uuid` is the player's profile UUID (with dashes); agents older than this addition omit it.
- `account` is the Minecraft account and a swap in progress (see [Account](#account)); agents without account swapping omit it.
- `inventory` is `null` while offline or when the agent cannot run tasks. `items`: count by item id (blocks, maps, panes...). `tools`: every tool carried (and the elytra, worn or carried), with durability left. `food`: food items carried. `totem`: a totem is in the offhand. The scheduler uses it to send supplies before a `PAUSED(supply)` happens. Agents older than this addition omit the field.
  - `chests`: while a task runs, the restock chests' contents by item id (or color token), as the agent last read them (a chest it has not opened yet this task is missing); absent or `null` without a running task or before the first chest is read. `needed`: while a task runs, the estimated blocks the remaining trips still place, by item id (or color token), from the current trip on, with mined blocks reused; absent or `null` before the plan. Agents older than this addition omit both.

### `GET /v2/settings`, `PUT /v2/settings`

Settings the website controls. `PUT` replaces all of them, saves them to the agent's config file at once, applies them, and returns the saved settings.

```json
{"enabled": true, "dropDespawnSeconds": 180}
```

`enabled` turns the map art module on or off. `dropDespawnSeconds` (default `180`, `10..3600`) is how long the server keeps a dropped item before removing it, a server setting (vanilla: 300); the agent collects every mined block well within it. Send the whole object: a field left out takes its default. Local-only settings (`api.*`, `agentId`, `platform`) are never readable or writable here.

### `PUT /v2/task`

Gives the agent a map-art task (doc/build-state-machine.md §1). The agent runs one task at a time. The body is a `BuildTask`:

```json
{
  "taskId": "proj3-map7",
  "name": "Sunset 2,1",
  "blueprint": "<base64 of 16384 bytes>",
  "palette": {"28": "color:28", "29": "color:29"},
  "settings": {"holdTicks": 20, "recycle": "ALL", "cleanup": "RECOVER"}
}
```

The agent builds it on its configured platform (above), with its configured block engines. Fields of version 1 (`platform`, `restockChests`, `filler`, the station positions) and `settings.instantBreaks` (now the agent's `engine.multiBreak`) are ignored.

| field | type | meaning |
|---|---|---|
| `taskId` | string, required | the website's id for the task; echoed as `status.task.id` and in every `task` event |
| `name` | string, optional | the name the finished (locked) map gets at the platform's anvil, at most 50 characters (longer is cut). Omitted or blank: the map is not renamed. Renaming costs one level: the agent takes it from its xp bath when short, and delivers the map unnamed when it has no xp bath, or no anvil stands at its spot |
| `blueprint` | string, required | base64 of exactly 16384 bytes, one per map pixel, indexed `x + 128·y`; each byte is `colorId·4 + shade` (shade 0 LOW, 1 NORMAL, 2 HIGH) |
| `palette` | object, optional | map color id (decimal string key) → `"color:<id>"` for **any** block of that map color (what the website sends), or one block item id that gives that color, for every color the blueprint uses. Omitted or empty: a token for every color the blueprint uses. With a token the agent counts, withdraws, deposits and places blocks by color only: a chest may hold any mix of blocks of that color. The filler and dirt are always counted as themselves, never as a color. With tokens, `status.inventory.items` and `supply` events name the token (`"color:32": 64`) |
| `settings` | object, optional | per-task policies, below. Omitted fields take their defaults |

`settings` fields (all optional):

| field | default | meaning |
|---|---|---|
| `holdTicks` | `20` | server ticks to hold the map per standing row |
| `toolReserve` | `10` | tool durability never goes below this |
| `foodReserve` | `16` | food items carried below which a refill is due |
| `healthLow` | `10` | health below which the bot retreats and eats |
| `recycle` | `"ALL"` | `ALL` (every dead column is mined back, a block sunk into the ground included, and dug holes get their dirt back), `SCARCE` (only tops of colors running short) or `NONE`: mining placed blocks back for reuse |
| `onDefect` | `"CONTINUE"` | `CONTINUE` or `FAIL` when unfixable pixels remain |
| `onMapLost` | `"RESTART"` | `RESTART` or `FAIL` when the map item is lost |
| `onPlayerAttack` | `"DISCONNECT"` | `DISCONNECT` or `FLEE` |
| `onStranger` | `"IGNORE"` | `IGNORE`, `PAUSE` or `DISCONNECT` when a stranger comes into visual range |
| `cleanup` | `"RECOVER"` | `RECOVER` (after the last trip, mine every block the build placed back and return everything carried to the chests, before `FINAL_VERIFY`) or `LEAVE` (the last bands stay standing) |
| `tools` | `[]` | one extra tool item id for hotbar 3, e.g. `minecraft:shears` (pickaxe, shovel and axe are always part of the kit; later entries are ignored) |
| `spareTool` | `false` | carry one spare non-mending pickaxe |
| `shulkers` | `0` | shulker palettes; not implemented yet, must be `0` |
| `sprintJump` | `true` | sprint-jump on walks over 20 m |
| `weapon` | `null` | weapon item id to fight mobs, or `null` to flee |
| `restoreInventory` | `true` | take back the bot's original items at the end |
| `deliverOnCancel` | `true` | on cancel, put the unlocked map in the product chest |

Enum values are upper case and exact. Responses:

- `200` with the task status (`status.task`, usually in `VALIDATE`) when accepted. The full checks of §1 run in `VALIDATE`; a task that fails them ends in `FAILED` with a `failed` event.
- `400` when the body is not a well-formed task (not JSON, missing `taskId`, blueprint not 16384 bytes, unknown enum value...).
- `409` when a task is already running (not in a terminal state). Cancel it first.
- `503` when the agent cannot run tasks or has no platform configured.

### `DELETE /v2/task`

Cancels the current task (state machine §6.2): the bot stops at a safe point, delivers the unlocked map if `settings.deliverOnCancel`, restores its inventory and modules, and the task ends `CANCELLED` with a `cancelled` event. `204` (also when there is no task); `503` when the agent cannot run tasks.

### `GET /v2/task/map`

The colors of the current task's map item, for live previews: `200` with

```json
{"mapId": 4711, "colors": "<base64 of 16384 bytes>"}
```

`colors` is the map's packed color bytes (`colorId·4 + shade`, indexed `x + 128·y`) as the agent last received them;
pixels not drawn yet are `0`. `404` while there is no task or the task has no map (or no map data has arrived yet);
`503` when the agent cannot run tasks. Agents older than this addition answer `404`.

### `POST /v2/task/release-control`

Turns the agent's control lock off without stopping the task, so a player can log in and take over the account. The task pauses (`paused` event) while a player controls the account and resumes when control is locked again. `204`; `503` when the agent cannot run tasks.

### Account

The agent plays as ZenithProxy's own account, kept in ZenithProxy's auth cache (`mc_auth_cache.json`). A swap signs the
next account in either from a **saved Microsoft refresh token** the website sends (the website keeps its members'
sign-ins, encrypted) or, without one, through ZenithProxy's own **device-code** login. The token goes one way only:
no route returns a token, and the agent keeps none after the account is swapped out (the auth cache is cleared on
every swap). The link between website and agent must be protected (localhost, VPN, SSH tunnel), since it carries the
token in the request.

`status.account`:

```json
{"uuid": "069a79f4-44e9-4726-a5be-fca90e38aaf5", "name": "Steve", "signedIn": true,
 "swap": {"state": "LOGIN", "logout": false,
          "login": {"url": "https://www.microsoft.com/link?otc=ABCD1234", "verificationUri": "https://www.microsoft.com/link", "code": "ABCD1234", "expiresAt": 1765400000000}},
 "error": null}
```

| field | meaning |
|---|---|
| `uuid` | profile UUID while online, else `null` |
| `name` | the account's player name while signed in, else `null` |
| `signedIn` | ZenithProxy has an account to log in with (`false` after a logout or a failed login) |
| `swap` | `null`, or the swap under way: `state` `HANDOVER` (the account gives a running task back), `RECONNECT` (signing out), `LOGIN` (waiting for a sign-in); `logout` for a logout (no `LOGIN` follows); `login` once ZenithProxy has a device code, else `null` |
| `error` | why the last swap or login failed, else `null` |

#### `POST /v2/account/swap`

Swaps the account. Body (optional):

```json
{"refreshToken": "<Microsoft refresh token>"}
```

The token is from MinecraftAuth's default Java application (client `00000000402b5328` on login.live.com, scope
`service::user.auth.xboxlive.com::MBI_SSL`), the one ZenithProxy's device-code type uses. Without a body the agent
asks for a device code instead. `202` with `status.account`; `400` for a malformed body; `409` while a swap is under
way; `503` when the agent cannot swap.

1. `HANDOVER`: a running task is given back (doc/build-state-machine.md §6.6): the map goes into the product chest,
   the task's blocks into their restock chests, tools and food back, the account's own items back from the dump
   chest, modules restored, control unlocked. The task waits `PAUSED` with reason `account swap`. Offline, or with the
   module off, nothing is given back (the account keeps what it carries). At most 10 minutes.
2. `RECONNECT`: a manual disconnect (ZenithProxy's AutoReconnect stays out), the auth cache cleared (always: no
   account is kept for later), the device-code login type. Accounts ZenithProxy's whitelist auto-added for the old
   account are removed again, so a former account cannot connect to the proxy.
3. `LOGIN`: with a token, the agent builds ZenithProxy's auth cache from it (MinecraftAuth
   `JavaAuthManager.create(...).login(refreshToken)`, the cache saved, the configured username set to the profile) and
   connects; a refused token ends the swap with `error` set. Without one, ZenithProxy connects and asks for a device
   code; `swap.login` shows it until someone signs in or it expires (ZenithProxy tries up to 3 codes). On success the new account is online and the task resumes with it:
   `VALIDATE` (it waits `PAUSED(account away from the platform)` while the account is not in the overworld within 160
   blocks of the yard), the whole `PREPARE` with the map taken from the product chest, then the build from the map
   bytes. On failure `error` is set and the agent stays offline with no account.

#### `DELETE /v2/account/swap`

Cancels a swap. In `HANDOVER` the handover finishes and the same account carries the task on; in `LOGIN` the login is
cancelled and the agent stays offline with no account. `204`; `409` during `RECONNECT` (try again a moment later).

#### `POST /v2/account/logout`

A swap without `LOGIN`: the task is given back and the account signed out; the agent stays offline. `202` with
`status.account`; `409` while a swap is under way.

### `GET /v2/events`

A [Server-Sent Events](https://html.spec.whatwg.org/multipage/server-sent-events.html) stream that stays open.

- `event: settings`: sent first, then whenever settings change. `data` is the settings object.
- `event: status`: sent every second. `data` is the status object.
- `event: task`: sent as soon as the task machine reports something. Every open stream gets every event. `data` is
  ```json
  {"id": "proj3-map7", "kind": "paused", "reason": "supply", "detail": {"item": "minecraft:red_concrete"}}
  ```
  `id` is the task id; `kind` is `done`, `failed`, `cancelled`, `paused`, `resumed`, `warning`, `defect` or `supply` (a supply request: something will run out); `reason` is a short text or `null`; `detail` is kind-specific JSON or `null`. Clients must accept kinds they do not know. Events are not replayed: a client that reconnects reads the current state from `status.task`.

Each `data` is one line of JSON. If no event arrives for 10 seconds the website treats the link as dead and reconnects.
