# Agent API, protocol version 1

The contract between the MapArtist **website** (`website/`) and each **agent** (a ZenithProxy running the plugin in `plugin/`). This file is the source of truth. The implementations are:

- Agent (server side): `plugin/src/main/java/plugin/kelvinlby/mapartist/api/AgentApiServer.java`
- Website (client side): `website/src/shared/agent-protocol.ts` (types) and `website/src/server/agents/agent-client.ts`
- Mock agent for development: `website/scripts/mock-agent.ts`

Change the spec and all of them in the same commit.

## Transport

- The website connects to the agent: plain HTTP/1.1, JSON bodies (`application/json`, UTF-8).
- The agent listens on `api.host:api.port` from its `plugins/map-artist/config.json`, default `127.0.0.1:8686`. To reach an agent on another machine, bind it to a reachable address and protect the port (firewall, VPN such as Tailscale, or an SSH tunnel). Traffic is not encrypted by the agent itself.
- Every request carries `Authorization: Bearer <api.token>`. The agent generates the token on first launch and stores it in its config. A missing or wrong token gets `401`.
- Errors are `{"error": "<message>"}` with a 4xx/5xx status: `400` bad body, `401` bad token, `404` unknown route, `405` wrong method, `409` conflict (a task is already running), `503` the agent cannot run tasks (its build machine is not loaded).

## Versioning

- `protocol` in `GET /v1/info` is the major version. Any change that an older peer would misread (removed or renamed field, changed meaning, new required request field) bumps it, and the URL prefix moves with it (`/v2/...`).
- Adding a response field or a new route is compatible and does not bump the version. Clients ignore fields they do not know.
- The website checks `protocol` before anything else and refuses an agent with a different version (shown as `incompatible`).

## Routes

### `GET /v1/info`

Identity; cheap, call it first.

```json
{"protocol": 1, "agentId": "5b69a48a-...", "pluginVersion": "1.0.0", "mcVersion": "26.3.0"}
```

`agentId` is a UUID generated on the agent's first launch and kept in its config. It stays the same when the agent's address changes.

### `GET /v1/status`

Snapshot of runtime state.

```json
{
  "agentId": "5b69a48a-...",
  "moduleEnabled": true,
  "connection": {"online": true, "server": "2b2t.org:25565", "inQueue": false, "queuePosition": 0},
  "player": {"username": "Steve", "dimension": "minecraft:overworld", "x": 0.5, "y": 64.0, "z": 0.5, "health": 20.0, "food": 20},
  "task": {
    "id": "proj3-map7", "state": "BUILD.HOLD", "trip": 3, "trips": 9, "load": 5, "loads": 14, "holdRow": 41,
    "pixelsVerified": 3640, "defects": 0, "mapId": 4711, "paused": null
  },
  "inventory": {
    "items": {"minecraft:red_concrete": 192, "minecraft:cobblestone": 64},
    "tools": [{"item": "minecraft:diamond_pickaxe", "durability": 1402, "maxDurability": 1561, "mending": true}],
    "food": 48,
    "totem": true
  }
}
```

- `player` is `null` while the agent is not connected to a server. Inside it, `username`, `dimension`, `health` and `food` may be `null` while still loading.
- `task` is the current task (doc/build-state-machine.md §9), or `null` when there is none: none was started, the last one was cleared, or the agent cannot run tasks. A finished task stays visible in a terminal state until it is cleared or replaced.
  - `id`: the task's `taskId`.
  - `state`: the machine state: a top-level state (`VALIDATE`, `FINAL_VERIFY`, `LOCK_MAP`, `DELIVER`, `CLEANUP`, `RESTORE`, `PAUSED`) or a sub-state written `PREPARE.<step>` / `BUILD.<step>` (e.g. `PREPARE.EQUIP`, `BUILD.HOLD`). Terminal: `DONE`, `FAILED`, `CANCELLED`. Clients must accept states they do not know.
  - `trip` / `trips`: current trip (1-based, 0 before the build) and the planned number of trips (0 until planned). `load` / `loads` the same for depot loads, counted over the whole task.
  - `holdRow`: the standing row being held (map row 0..127).
  - `pixelsVerified`: map pixels (of 16384) confirmed to match the blueprint. `defects`: pixels recorded as unfixable.
  - `mapId`: the map item's id once created, else `null`.
  - `paused`: `null`, or `{"reason", "item"}` while paused; `item` is the missing item id for a supply pause, else `null`.
- `inventory` is `null` while offline or when the agent cannot run tasks. `items`: count by item id (blocks, maps, panes...). `tools`: every tool carried, with durability left. `food`: food items carried. `totem`: a totem is in the offhand. The scheduler uses it to send supplies before a `PAUSED(supply)` happens. Agents older than this addition omit the field.

### `GET /v1/settings`, `PUT /v1/settings`

Settings the website controls. `PUT` replaces all of them, saves them to the agent's config file at once, applies them, and returns the saved settings.

```json
{"enabled": true, "dropDespawnSeconds": 180}
```

`enabled` turns the map art module on or off. `dropDespawnSeconds` (default `180`, `10..3600`) is how long the server keeps a dropped item before removing it, a server setting (vanilla: 300); the agent collects every mined block well within it. Send the whole object: a field left out takes its default. Local-only settings (`api.*`, `agentId`) are never readable or writable here.

### `PUT /v1/task`

Gives the agent a map-art task (doc/build-state-machine.md §1). The agent runs one task at a time. The body is a `BuildTask`:

```json
{
  "taskId": "proj3-map7",
  "blueprint": "<base64 of 16384 bytes>",
  "palette": {"28": "minecraft:red_concrete", "29": "minecraft:black_concrete"},
  "platform": {"a": 2, "b": -1, "groundY": -61},
  "restockChests": {
    "minecraft:red_concrete": {"x": 100, "y": -60, "z": -300},
    "minecraft:black_concrete": {"x": 101, "y": -60, "z": -300},
    "minecraft:cobblestone": {"x": 102, "y": -60, "z": -300},
    "minecraft:map": {"x": 103, "y": -60, "z": -300},
    "minecraft:glass_pane": {"x": 104, "y": -60, "z": -300}
  },
  "filler": "minecraft:cobblestone",
  "dumpChest": {"x": 105, "y": -60, "z": -300},
  "foodChest": {"x": 106, "y": -60, "z": -300},
  "productChest": {"x": 107, "y": -60, "z": -300},
  "cartographyTable": {"x": 108, "y": -60, "z": -300},
  "xpBath": {"x": 110, "y": -60, "z": -298},
  "spawnPoint": {"x": 109, "y": -60, "z": -296},
  "settings": {"holdTicks": 20, "recycle": "SCARCE"}
}
```

| field | type | meaning |
|---|---|---|
| `taskId` | string, required | the website's id for the task; echoed as `status.task.id` and in every `task` event |
| `blueprint` | string, required | base64 of exactly 16384 bytes, one per map pixel, indexed `x + 128·y`; each byte is `colorId·4 + shade` (shade 0 LOW, 1 NORMAL, 2 HIGH) |
| `palette` | object, required | map color id (decimal string key) → block item id that gives that color, or `"color:<id>"` for **any** block of that map color, for every color the blueprint uses. With a token the agent counts, withdraws, deposits and places blocks by color only: a chest may hold any mix of blocks of that color |
| `platform` | `{a, b, groundY}` integers, required | the map cell: the map covers X `[128a−64, 128a+63]`, Z `[128b−64, 128b+63]`; `groundY` is the Y of the floor block: the ground, or a platform of any block (glass, sea lantern...). The build uses `groundY−1 .. groundY+2`, digging into the floor; with `settings.airplace`, the four blocks above it, the floor untouched |
| `restockChests` | object, required | item id (or `"color:<id>"` token) → `{x, y, z}` of the one chest holding it: every palette value, the filler item, `minecraft:map` and `minecraft:glass_pane`. The filler and dirt are always counted as themselves, never as a color. With tokens, `status.inventory.items` and `supply` events name the token (`"color:32": 64`) |
| `filler` | string, default `minecraft:cobblestone` | item used for supports and references; must have a restock chest |
| `dumpChest` | `{x, y, z}` | the bot's original items go here; tools and totems come from here |
| `foodChest` | `{x, y, z}` | food supply |
| `productChest` | `{x, y, z}` | the locked map is delivered here |
| `cartographyTable` | `{x, y, z}` | the table used to lock the map |
| `xpBath` | `{x, y, z}` or `null` | the feet block for mending (its lever is in that block or the one above); `null` when no tool has mending |
| `spawnPoint` | `{x, y, z}` | where the bot respawns; should be near the stations |
| `settings` | object, optional | per-task policies, below. Omitted fields take their defaults |

`settings` fields (all optional):

| field | default | meaning |
|---|---|---|
| `holdTicks` | `20` | server ticks to hold the map per standing row |
| `toolReserve` | `10` | tool durability never goes below this |
| `foodReserve` | `16` | food items carried below which a refill is due |
| `healthLow` | `10` | health below which the bot retreats and eats |
| `recycle` | `"SCARCE"` | `SCARCE`, `ALL` or `NONE`: mining placed blocks back for reuse |
| `onDefect` | `"CONTINUE"` | `CONTINUE` or `FAIL` when unfixable pixels remain |
| `onMapLost` | `"RESTART"` | `RESTART` or `FAIL` when the map item is lost |
| `onPlayerAttack` | `"DISCONNECT"` | `DISCONNECT` or `FLEE` |
| `onStranger` | `"IGNORE"` | `IGNORE`, `PAUSE` or `DISCONNECT` when a stranger comes into visual range |
| `cleanup` | `"LEAVE"` | `LEAVE` or `RECOVER` (mine the platform's blocks back into their chests) |
| `tools` | `[]` | one extra tool item id for hotbar 3, e.g. `minecraft:shears` (pickaxe, shovel and axe are always part of the kit; later entries are ignored) |
| `airplace` | `false` | airplace every block (the server must allow placing against air): the four levels sit above the floor, which is never touched; no supports, nothing dug |
| `instantBreaks` | `3` | blocks broken in one tick when the held tool breaks them instantly (the current one plus others in reach); `1` = one at a time, at most `8` |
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
- `503` when the agent cannot run tasks.

### `DELETE /v1/task`

Cancels the current task (state machine §6.2): the bot stops at a safe point, delivers the unlocked map if `settings.deliverOnCancel`, restores its inventory and modules, and the task ends `CANCELLED` with a `cancelled` event. `204` (also when there is no task); `503` when the agent cannot run tasks.

### `GET /v1/task/map`

The colors of the current task's map item, for live previews: `200` with

```json
{"mapId": 4711, "colors": "<base64 of 16384 bytes>"}
```

`colors` is the map's packed color bytes (`colorId·4 + shade`, indexed `x + 128·y`) as the agent last received them;
pixels not drawn yet are `0`. `404` while there is no task or the task has no map (or no map data has arrived yet);
`503` when the agent cannot run tasks. Agents older than this addition answer `404`.

### `POST /v1/task/release-control`

Turns the agent's control lock off without stopping the task, so a player can log in and take over the account. The task pauses (`paused` event) while a player controls the account and resumes when control is locked again. `204`; `503` when the agent cannot run tasks.

### `GET /v1/events`

A [Server-Sent Events](https://html.spec.whatwg.org/multipage/server-sent-events.html) stream that stays open.

- `event: settings`: sent first, then whenever settings change. `data` is the settings object.
- `event: status`: sent every second. `data` is the status object.
- `event: task`: sent as soon as the task machine reports something. Every open stream gets every event. `data` is
  ```json
  {"id": "proj3-map7", "kind": "paused", "reason": "supply", "detail": {"item": "minecraft:red_concrete"}}
  ```
  `id` is the task id; `kind` is `done`, `failed`, `cancelled`, `paused`, `resumed`, `warning`, `defect` or `supply` (a supply request: something will run out); `reason` is a short text or `null`; `detail` is kind-specific JSON or `null`. Clients must accept kinds they do not know. Events are not replayed: a client that reconnects reads the current state from `status.task`.

Each `data` is one line of JSON. If no event arrives for 10 seconds the website treats the link as dead and reconnects.
