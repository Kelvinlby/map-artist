# MapArtist

Map art automation for ZenithProxy: one website coordinates many ZenithProxy bots ("agents") and builds map art with them in parallel.
Repo: https://github.com/Kelvinlby/map-artist.

## Layout

Two separate programs plus the contract between them. Each folder builds on its own; run its commands from inside it.

```
plugin/     the agent: ZenithProxy plugin, Java 25 + Gradle. Package plugin.kelvinlby.mapartist, plugin id map-artist
website/    the coordinator: web app, TypeScript + Node 24 + npm
protocol/   agent-api.md: the HTTP API between them (source of truth)
doc/        research notes on Minecraft map mechanics (MC 26.3) and designs (build paradigm, agent build state machine, platform)
```

## Rules

1. **Commit and push whenever possible.** After each coherent change that builds and passes its checks, commit and push to `origin/main` without asking. Plugin: `cd plugin && ./gradlew build`. Website: `cd website && npm run typecheck && npm test && npm run build`.
2. **Target ZenithProxy 26.3** (`mc=26.3.0` in `plugin/gradle.properties`). Use the 26.3.0 API only; check the JavaDocs at https://maven.2b2t.vc/javadoc/releases/com/zenith/ZenithProxy/26.3.0-SNAPSHOT or the ZenithProxy `26.3.0` branch, not older versions.
3. **No ZenithProxy commands and no UI in the plugin.** Do not register `Command`s and do not serve pages. The plugin is controlled only through its agent API, which binds to localhost by default.
4. **The plugin's config lives in one file, read and written atomically.** It is loaded at launch, saved at shutdown, and saved immediately on every change made over the API.
5. **Plugin and website are decoupled.** They never share code, build files or dependencies. They share only the agent API, specified in `protocol/agent-api.md`. A protocol change updates the spec, `AgentApiServer.java`, `website/src/shared/agent-protocol.ts`, the website's agent client and `website/scripts/mock-agent.ts` in the same commit.
6. **Only the website knows about more than one agent.** An agent knows only itself: it reports its state and runs the one task it is given. Planning happens at two levels, and the levels must not mix:
   - **The website plans the work queue.** It splits projects into tasks, estimates each task's cost, and decides which agent gets which task and when, so that the whole queue finishes as early as possible. All cross-agent decisions live here.
   - **The plugin plans its own task.** It decides how to execute the one task it was given: trips, loads, edits, holds, eating, tool upkeep (`doc/build-paradigm.md`, `doc/build-state-machine.md`). It never sees other agents or other tasks.

## Agent API (summary; details in protocol/agent-api.md)

- The website connects to each agent over HTTP with `Authorization: Bearer <token>`. Agents on other machines bind to a reachable address behind a firewall, VPN or SSH tunnel.
- Protocol version 2, routes under `/v2/`: `GET info`, `GET status`, `GET/PUT settings`, `GET events` (Server-Sent Events: `settings` on change, `status` every second). The agent also answers `GET /v1/info`, so an old website sees it as incompatible.
- `protocol` in `/v2/info` is the major version; an incompatible change bumps it and the URL prefix. Adding fields or routes is compatible. The website refuses agents with another version.
- **No world coordinate crosses the API, and the website never stores or shows one.** Each agent's platform (cell, floor Y, airplace, xp bath, filler) lives only in its config file; the agent derives every station from it (`build/Yard`). Status reports `platform: true/false`, `task.metersWalked` and `player.platformPos` (the bot relative to its own cell's center, only inside the platform view, else null: the card's dot), never a world position; task events go through `build/Redact`, which scrubs positions out of failure texts (the local log keeps them).
- Account swap: `POST /v2/account/swap` (body `{"refreshToken"}`: a saved Microsoft sign-in; without it ZenithProxy's device-code login), `DELETE /v2/account/swap` (cancel), `POST /v2/account/logout`; `status.account` reports the account and the swap (`HANDOVER` → `RECONNECT` → `LOGIN`). The agent clears ZenithProxy's auth cache on every swap and signs the next account in with ZenithProxy's own MinecraftAuth (`account/AccountSwap`); no route returns a token. A running task is handed back first (`build/machine/Handover`, doc/build-state-machine.md §6.6) and the next account carries it on.
- Saved accounts (website): members add Microsoft sign-ins with a device code run by the website (`accounts/microsoft.ts`, the same application as ZenithProxy's device-code type), delete them, and use them on any agent; admins see, use and delete all. Refresh tokens are sealed with AES-256-GCM (`accounts/vault.ts`; key in env `ACCOUNT_KEY` or `DATA_DIR/account.key`, never in the database), refreshed every 3 days, handed only to the agent chosen (freshly refreshed) and only over https or to a loopback agent URL (SSH tunnel; `AGENT_PLAIN_HTTP=1` allows plain http on a private VPN), never returned by any route. Agent API tokens are sealed the same way. The server runs with umask 077 and makes `DATA_DIR` 0700 and the database files 0600; deleting a secret checkpoints the WAL (with `secure_delete`). On the agent, ZenithProxy's `mc_auth_cache.json` is kept 0600 by the plugin. Deleting an account (or its owner) signs out agents playing as it. `agents/agent-accounts.ts` records whose account each agent plays as (`agent_accounts`); `/api/heads/:uuid` serves skins of players on agents or saved accounts.
- Task routes: `PUT /v2/task` (a `BuildTask`: blueprint, palette, settings; `409` while one runs, `503` until the build machine is loaded or while no platform is configured), `DELETE /v2/task` (cancel), `POST /v2/task/release-control`, `GET /v2/task/map` (the held map's colors, for live previews; `404` while none); `status.task`, `status.inventory` and `event: task` report progress. The website reaches them through `AgentHub.putTask/cancelTask/releaseControl/getTaskMap` and `/api/agents/:id/task`.

## Plugin (plugin/)

```
src/main/java/plugin/kelvinlby/mapartist/
  MapArtistPlugin.java     entrypoint: loads config, registers module, starts the agent API, adds shutdown hook
  config/MapArtistConfig   config POJO (public mutable fields; nested static classes = nested JSON)
  config/ConfigStore       owns the config file: load / save / update / replaceSettings, all atomic
  module/MapArtistModule   ZenithProxy Module; enabled state comes from config.settings.enabled
  api/AgentApiServer       the agent API (JDK com.sun.net.httpserver, no shaded deps)
  mixin/                   mixins into ZenithProxy classes (matched by @Plugin mixins pattern)
  navigate/Walker          walking navigator service (MapArtistPlugin.WALKER): walkTo(goal, options) -> future
  navigate/bounce/         elytra sprint-jump bounce: ElytraBounce (keys and look, fixed pitch), BounceLeg (runway, park)
  navigate/walk/           Singularity's walker, ported: WalkPlanner (A*), WalkController (per-tick keys),
                           WalkPhysics (vanilla movement model), WalkCells, WalkEngine (planner thread),
                           States (block knowledge by ZenithProxy state id), WalkWorld (live chunk cache view)
  navigate/geom/           MC-style BlockPos / Vec3 / AABB / Direction / Mth used by the walker
  interact/                block engines BreakEngine / PlaceEngine (config.engine) and their utils: BlockBreaker,
                           BlockPlacer, Tools (break speed), Hotbar, Rotations, Sight, Faces
  build/                   the build module (doc/build-state-machine.md): BuildTask input, TaskRecord (task.json),
                           Cell coordinates, Yard (stations and chest spots from the configured platform, chest assignment), Redact (no positions
                           in events), Activity, TaskRunner; plan/ (BuildPlanner, pure, JUnit-tested), control/
                           (ControlLock, ModuleGuard), io/ (Containers, Inventory, MapView, WorldView, TickClock,
                           TaskStore), edit/ (ColumnEditor, Collector, Audit), service/ (needs, §6), machine/ (BuildMachine)
```

### Walker

- Ported from Singularity's `executor.navigate` walk stack (`~/Code/Java/singularity`). Keep the walk code close to the original so fixes there can be carried over.
- Block-precise: a walk completes `ARRIVED` only once a physics check says the bot comes to rest with its feet in the goal block (`floor` of the feet = goal x, y, z; x, z only for a column goal); until then it steers for the block's middle. With `Options.hold` (default on) it then holds the block (sneak on ladders, kept up in water, walks back if pushed out) until the next `walkTo`, `cancel()` or `release()`; this also keeps AntiAFK, which otherwise walks off right after a walk, from moving it. The one exception: a goal block the feet cannot stand in (the floor below is a path block or farmland, 15/16 high) ends in that column, one block lower.
- One walk at a time; inputs go through `INPUTS` at `Walker.INPUT_PRIORITY`, item switches through `INVENTORY`. While a block is mined/placed/clicked the look is on the block and the planned keys are re-picked to push the same way.
- Input/inventory priority 8000: above AntiAFK (5000, on by default, walks and sneaks), SpawnPatrol and ZenithProxy's pathfinder (7000); below Click, AutoEat, AutoArmor, AutoTotem. AntiAFK's occasional hand swing (50000) takes a single tick.
- `Walker.trace()` keeps the last 200 ticks (keys, look, body, step) for debugging.
- Test harness `navigate/WalkLab`: off unless env `MAPARTIST_WALKLAB` or file `plugins/map-artist/walklab.port` (in ZenithProxy's working dir, e.g. `plugin/run/`) holds a port; then `GET /walk?x=&y=&z=[&mode=&mine=&place=&interact=&timeout=]`, `/state`, `/trace`, `/cancel` on 127.0.0.1. Gradle's `run` does not pass env vars through, so use the file. Driven by `plugin/walklab/lab.sh` (setup / start / restart / grim / ping / server-restart / test / precise / stop; `grim` installs production's Grim build and config from 2b2t-plus-deployment, `ping 220 10` puts a 210-230 ms floating round trip between ZenithProxy and the server through `bouncelab/delay.py`): a local offline Paper 26.3 server, test courses, and a check that every walk rests in its exact goal block; see its README. Run it after changing the walker.
- Bounce lab `plugin/bouncelab/lab.sh` (setup / start / test / restart / stop): a local offline Folia 26.3 server with Grim on its own ports (25740 server, 25791 proxy, 25792 WalkLab, 8786 agent API, bot `BounceBot`), driving WalkLab's `GET /bounce?x=&z=` and reporting bounce speeds and Grim flags; `lab.sh ping <ms>` puts a fixed round trip between ZenithProxy and the server (`delay.py`); stops only its own processes. `plugin/bouncelab/E2E.md` is the full end-to-end test plan. Run it after changing `navigate/bounce`.
- Map-art lab `plugin/maplab/maplab.sh` (start / platform / task / watch / status / cancel / stop): on the walk lab's server, builds the platform of `doc/platform.md` for cell (0, 0) and runs a whole task through the agent API. Run it after changing the build module (`build/`).
- Only the walk stack is ported (`walk/` and the `Walking` adapter, as `Walker`). Not ported, and not to be carried over: elytra flight (the plugin's own bounce in `navigate/bounce/` is not a port: fixed pitch, nothing else; keep Singularity's elytra internals out of this repo, its history and its commit messages), highway travel, supplies/replenishing, route proofs, paired mining (PacketMine), entity avoidance, airplace bridging/pillaring, air-supply tracking (the planner assumes full air), incident logs.

### Build module

- Container clicks are single server-side actions (shift-click or number-key swap), never cursor sequences: ZenithProxy plans a click from its cached cursor, which it does not update itself, so cursor bursts misfire. So a withdraw may overshoot by a stack and stacks are never split.
- Inputs that must win over the machine's per-tick stand-still request (I6, priority 8000, first in the tick) go in at `Walker.INPUT_PRIORITY + 1`.
- The band is usually out of view from the depot: the planner reads each unseen column as the bot last saw it (`Run.seen`, filled at every NEXT_TRIP and AUDIT; `BuildPhase.view`), and a column never seen as untouched ground of `groundColor` (sampled under the bot); the editor re-reads every column live.
- EDIT breaks off for COLLECT when the oldest drop reaches 2/3 of `dropDespawnSeconds` less 2 s per drop waiting, never before 1/2 (`BuildPhase.dropsDue`). Agent settings and engine config mirror the production server: optimize under them, never by changing them.
- The depot is likewise out of view from the band: a container op whose chest's chunk is not loaded first walks toward its column until stand spots can be read.
- Container walks keep this trip's pixels: a container op walks walk-only first and, when that fails, may mine and place (`ContainerOp`). That fallback never places in the trip's columns (`r.req`'s columns, each pixel with its north reference: `Run.passColumns`, `WalkPlanner.noPlace`), and what it digs out of them (`Walker.onMine`, recorded in `Run.dug`) is put back once the bot is out (`edit/DugMender` through `Containers.Mender`: the walk stops when every dug block is 2.5 blocks off or one is leaving reach, places each in reach farthest first with a block of the same key, walks on; at most 3 mends per op, never walks itself). What it cannot put back is left to the editor's live reads, AUDIT and VERIFY. Cleared at each trip, at the recovery pass (no hold follows) and at the task's end.
- `settings.airplace`: levels are the 4 blocks above the floor (`Cell.airplace`, internal G = floor + 2), columns start empty (planner level -1), blocks go straight into the air. A falling block over air gets one support under it first (`PlaceEngine.supportFor`; the planner counts it through `BuildPlanner.falls`).
- Elytra bounce (doc/build-state-machine.md §13): `Walker.flight(...)` installs a hook asked at the start of every walk and again every second on the way (on the ground, no block action in the last second, a path in hand); it may return a `Walker.Leg` run before the walk or in place of the rest of the path (the walk then plans again from wherever it ends). So a walk that starts where the straight line is blocked (the depot between the restock chest columns) bounces once it is clear. Walks to pick up drops (Collector's, the death-recovery walk) keep their last `Collector.ON_FOOT` (8) blocks on foot (`Walker.walkTo(x, y, z, options, onFoot)`, `Steps.walkNear`): the hook aims the bounce that far short of the drop (`ElytraTravel.aimShort`), so a far drop is bounced toward and the last stretch walked, never a bounce up to a drop. The build's `service/ElytraTravel` bounces a walk with at least 12 blocks of straight, flat, clear runway (`BounceLeg.MIN_RUNWAY`, short enough for chest to chest in the stock area; `BounceLeg.runway`) when the kit's elytra has durability for it and `engine.elytraBounce` is on: sprint-jump with a glide started on a fresh jump press in the air, pitch 72.65, park once 3 blocks of runway are left (`BounceLeg.STOP_DISTANCE`, fixed, not from the speed), the runway ending 3 blocks short of the goal; while the glide runs, jump presses alternate, phased to the measured delay of the server's glide end so the glide restarts on the tick it ends (no plain air tick; needs 2+ ticks of ping, ~148 km/h at 50-200 ms, ~79 km/h on localhost). The elytra is worn the whole task (no slot used, nothing clicked per bounce): kept if the bot already wears one, else taken from the dump chest at EQUIP; a worn chestplate is parked in the dump chest (`record.chestplate`) and worn again at RESTORE, where the dump's elytra (`record.elytraFromDump`) goes back. Clicks (`io/Elytra`) are single shift-clicks, only while standing still. AutoArmor is off for the task. Mended at the xp bath after the tools (food selected); a worn-out one swapped at the dump chest (`Kind.ELYTRA`).
- Rename (`RENAME`, between `LOCK_MAP` and `DELIVER`, `EndPhase.rename`): the locked map gets the task's `name` (the website's queued name: the project, plus `col,row` for several maps, `website/src/server/queue/agent-task.ts mapName`; ≤ 50 characters) at the anvil `(cx-2, G+1, cz+74)` (`Containers.renameMap`: shift-click in, ZenithProxy's `RenameItem`, shift-click the named copy out, swap into hotbar 8). Short of the one level: the xp bath first (`ServiceLayer.gainLevels`, `Mend` with food selected so the orbs reach the experience bar once the kit is mended); no xp bath, no anvil, no name or a failed rename: a warning and the map goes out unnamed, never a pause. `TaskRecord.renameDone` keeps a resume from renaming twice.
- Engines: the editor never clicks itself; `interact/BreakEngine` and `interact/PlaceEngine` do every break and placement, one call per tick, taking the op's block plus candidates from the next columns. They know nothing of tasks or walking (keep it so: no walker or planner logic in them) and follow `config.engine`: `rotationBreak`/`multiBreak` (extra instant breaks as dig packets without turning, default 100), `rotationPlace`/`multiPlace` (true: manual, one turned placement; false: litematica-printer style, up to 9 a tick and per 310 ms from the hotbar, held-item packets between items, its other defaults baked in as constants).
- Printer sweep (`build/edit/ColumnEditor`, rules in `build/edit/Sweep`, doc/build-state-machine.md §5.3): with `engine.rotationPlace` off, placements are not column steps. Each tick the sweep sends every placement in reach while the column loop only moves the bot (columns left to the sweep "trail" until they match; walks are not stopped for them). Body-height blocks only north of the bot and off the walker's route; the walk is held a tick before an unsent trailing placement leaves reach. Every placement is watched with its expected color; a refusal, revert or wrong block puts the column back in reach of the sweep or right after the current column. Columns already passed are re-read every 10 ticks while near: a missing or wrong block is fixed the same way. Mining stays stop-and-mine.
- Walks keep the band: each trip sets `WalkPlanner.keep` (`BuildPhase.keepBand`: every required column's wanted top block, and on the ground the blocks below it down to the hole level), which costs the walker 20 s per block to mine, so paths go round the trip's work instead of digging through it (grass mines in a tick with the shovel; re-placing what walks dug out ran loads out of grass). Cleared for the recovery pass and at the task's end. The planner's tool prices skip tools at their reserve too.
- Blocks that die covered (grass, mycelium to dirt; nylium to netherrack: `BuildPlanner.diesCovered`) are mined before a block goes on them (airplace: any level; ground: level 2 up), in the editor's `nextOp` and the planner's column ops alike.
- Color tokens all the way: the website sends a palette of `color:N` tokens only (no palette at all means tokens), and no chest is tied to an item. `PREPARE.SURVEY` reads every restock chest spot (`BuildTask.chestSpots`, from `Yard.chestSpots`) when a task starts and on resuming from a supply pause (`TaskRecord.afterSurvey`), keeps the contents (`TaskRecord.chests`) and assigns each key to the chest holding the most of it (`Yard.assign`; a key held nowhere gets an empty chest); a withdraw from a chest run dry moves to another chest last seen holding the key (`Yard.another`). Which block a token becomes is whatever the chests hold. A palette value or restock chest key `color:N` means any block of map color N. `io.Items.key(item)` maps items to what they count as (set per task in `Run`); inventory/chest counts, Containers withdraw/deposit, the editor's hold and the planner's mined-block credit all compare keys. Filler and dirt are exempt.
- Ring by ring: a trip covers at most `BuildPlanner.RING_ROWS` (4) standing rows, so about one ring's band (~700 blocks) stands at once. Recycling takes every placed block back (`BuildPlanner.holdsPlaced`: a color block that replaced the ground at level 1 too; dead holes get dirt back while dirt is carried). `settings.cleanup` `RECOVER` (default) runs a recovery pass after the last trip (`tripIndex` = trip count, `BuildPhase.startRecovery`): the last bands are mined back in up to 3 rounds, then the stray blocks placed outside the map's columns (recorded as placed through `BlockPlacer.onPlace` into `TaskRecord.strays`; mined by `edit/StrayMiner`), then a final deposit empties the inventory into the chests, then `FINAL_VERIFY`. The editor's walks never scaffold.
- Drops: `io/Drops` tracks every drop on the platform from when it is first seen, also while out of view, and saves the list in the task record (`TaskRecord.drops`), so leaving and coming back or a restart keeps its age (a drop first seen far off or after a gap counts as half a lifetime old); drops elsewhere are ignored; agent setting `dropDespawnSeconds` (server's item lifetime, default 180). EDIT breaks off to COLLECT when a drop reaches half of it; COLLECT takes every drop in the trip area (Silk Touch kit, so every mined block drops itself); a drop no standing cell reaches is not given up: `Collector.blockedColumns` names the columns to clear (the one it rests on or is trapped under, or the tall ones walling it in), BuildPhase clears them to the floor, collects again, and AUDIT rebuilds them.
- Kit: hotbar 0 pickaxe, 1 shovel, 2 axe (`Inventory.Tool`), 3 an optional extra tool, 4-6 blocks, 7 food, 8 the map. Mining takes the fastest hotbar stack that gives the block itself back (`interact.Tools.dropsItself`: Silk Touch where the block drops something else without it, the right tool where it drops nothing; never the hand or a block item for those) and is not worn, the walker's path digging and burst breaks too (`interact.Tools.allowed`, set by the build). Worn = at or below `toolReserve` + one burst (`Inventory.wornAt`); a worn pickaxe, shovel or axe while mining is TOOL_CRITICAL: the xp bath at once, then back to the band; the xp bath mends every damaged mending tool in one visit.

### Config

- File: `plugins/map-artist/config.json`, relative to ZenithProxy's working directory (`MapArtistPlugin.CONFIG_FILE`). We do not use `PluginAPI.registerConfig`.
- Two parts: local fields (`agentId`, `api.host`, `api.port`, `api.token`, `platform`, `engine`) are only edited in the file and never exposed over the API; `settings` is what the website reads and replaces through `/v2/settings`.
- `platform` (`configured`, `a`, `b`, `groundY`, `airplace`, `xpBath`, `xpLeverInverted`, `filler`, `restockChests`, `stations`; `restockChests`: the restock chests as `[x, y, z]`, empty = the doc/platform.md grid; `stations`: `dumpChest`, `foodChest`, `productChest`, `cartographyTable`, `anvil`, `xpBath` (feet), `spawnPoint` as `[x, y, z]` where built off the standard spot (`Yard.apply`), missing = standard; `xpLeverInverted`: the bath runs while its lever is off, for inverted machines; the agent switches the bath by the lever's powered state read through it (`Mend.running`), and stops a bath read as running at once): the agent's one fixed map-art platform (`doc/platform.md`). Edit it with ZenithProxy stopped (the config is saved at shutdown); `plugin/maplab/maplab.sh platform` does this for the lab.
- `engine` (`rotationBreak`, `multiBreak`, `rotationPlace`, `multiPlace`, `elytraBounce`): how this agent breaks and places, set for its server and the same for every task (protocol/agent-api.md). Edit it with ZenithProxy stopped.
- `agentId` and `api.token` are generated on first load if empty.
- Writes go to a temp file in the same directory, get fsynced, then `ATOMIC_MOVE` over the real file. Reads read the whole file at once.
- Read the config through `MapArtistPlugin.CONFIG.get()`. Change it through `CONFIG.update(c -> ...)` or `CONFIG.replaceSettings(json)`. Both save immediately.
- If loading fails (corrupt file), defaults are used and the shutdown save is skipped, so the user's file is not clobbered.
- Shutdown: ZenithProxy's `Proxy.stop()` ends in `System.exit`, so the JVM shutdown hook handles both proxy stop and SIGTERM. It stops the API server and saves the config.
- When adding a config field, give it a default in `MapArtistConfig`. Old files pick it up on the next load, which rewrites the file. Put it under `settings` only if the website should control it.

### Agent API server

- Default bind: `127.0.0.1:8686` (`config.api`). Changing host or port needs a ZenithProxy restart.
- Requests run on virtual threads; each `/v2/events` stream holds one virtual thread.
- New routes go in `AgentApiServer` through `handle(...)`, which does auth, method check and closing. After a settings change, call `module.syncEnabledFromConfig()` or the module's own apply logic.
- Gson comes from ZenithProxy's classpath. Do not shade it.

### Build / run

- `./gradlew build`: writes the jar to `plugin/build/libs/MapArtist-<version>.jar`.
- `./gradlew run`: runs ZenithProxy with the plugin in `plugin/run/`.
- JDK 25 is the toolchain and the minimum runtime. Users must be on the ZenithProxy `java` release channel.

## Website (website/)

```
src/shared/        types used by server and browser; agent-protocol.ts mirrors the protocol spec
src/server/        Node server (Hono), run with tsx
  main.ts          entry: store, agent hub, auth, dispatcher, live tracker, /api, /theme.css, static UI
  store.ts         SQLite via node:sqlite; schema changes are appended to MIGRATIONS, never edited
  api.ts           /api routes for the UI (role checks per route); http.ts security headers, CSRF (Origin), JSON
  auth/            sessions (hashed tokens, cookie), scrypt passwords, passkeys (@simplewebauthn/server), throttling
  accounts/        saved Microsoft sign-ins: accounts.ts (add by device code, refresh, delete, permissions), microsoft.ts, vault.ts (AES-GCM, key outside the DB)
  queue/           dispatcher.ts (projects/tasks queue, FIFO + admin order, leases), agent-task.ts (BuildTask for a map, no coordinates)
  live.ts          per-agent walked distance (reported by the agent) and map colors for the visualizer (SSE /api/live)
  agents/          agent-client.ts (one agent's link: info check, SSE follow, reconnect with backoff, 10 s silence watchdog), agent-hub.ts (all agents), sse.ts
src/web/           browser UI (React, bundled by Vite into dist/web): pages/, components/AgentCard (visualizer), convert/ (image to map art, Web Worker)
scripts/mock-agent.ts   fake agent implementing the protocol, for development without Minecraft
scripts/user.ts         user management from the shell (first admin: `npm run user -- add <name> --admin`)
```

- `npm run dev:server` + `npm run dev:web` for development (set `ORIGIN=http://localhost:5173` for the server); `npm run build && npm start` to run. Env: `HOST` (127.0.0.1), `PORT` (8787), `DATA_DIR` (./data), `ORIGIN` (http://localhost:PORT; CSRF and passkey RP id), `ACCENT_COLOR` (UI accent, server-side only), `TRUST_PROXY`, `INSECURE_COOKIES`, `ACCOUNT_KEY` (base64 of 32 bytes: the key sealing saved Microsoft sign-ins; without it `DATA_DIR/account.key` is created, mode 0600; keep it out of database backups, and losing it means re-adding every account and agent), `AGENT_PLAIN_HTTP` (`1`: send saved sign-ins to plain-http agents on other hosts; only on an encrypted private network).
- TypeScript only checks (`tsc --noEmit`); tsx runs the server, Vite builds the UI. Relative imports keep their `.ts`/`.tsx` extension, and only erasable syntax is allowed (no enums, namespaces or parameter properties).
- Security: every route but sign-in and the theme needs a session; admin routes check the role on the server. Members submit projects and withdraw their own unstarted ones; admins manage users, agents and the queue order. Agent tokens never reach a browser; agent URLs only reach admins. The CSP forbids inline scripts: keep the UI a static bundle. New routes need tests in `src/server/api.test.ts`.
- The website talks to agents only through `AgentHub`. The dispatcher (`src/server/queue/`) uses the hub.

## Scheduling (website)

Implemented now: a FIFO queue of projects (admins reorder), one task per map, handed to each idle agent that reports a
platform (configured in the agent; the website never knows where), with leases (requeue after 2 minutes unreachable or when the agent loses the task).
Not yet: cost estimates, longest-processing-time balancing, supply tasks. The plan below still holds.


Goal: share a map-art build across all online agents in parallel and finish the whole queue as early as possible (minimise the makespan, not the time of any single task).

- A project is an image converted into a block plan (colors from `doc/map-colors.md`), cut into **tasks** that never overlap in space: one 128x128 map area per task by default, split further into strips for large or busy builds. Each task lists the blocks it needs.
- Each task gets a **cost estimate** before it is assigned. Tasks differ hugely in cost: a plain-color padding map needs a few trips, a dithered image map many trips and depot loads. The estimate comes from the same model the plugin plans with (trips, depot loads, blocks to place and mine, walking), and is corrected from the agents' reported progress rates.
- The website knows no positions. Travel distance and spacing between agents are not its inputs: each agent builds only on its own fixed platform, and the operator places platforms apart (`doc/platform.md` §4).
- **Balance the load.** Hand out heavy tasks first, to the agents that will be free earliest (longest-processing-time first), and fill the gaps with light tasks. Never let one agent end up with all the heavy maps while others finish the easy ones and sit idle.
- Assignment is re-evaluated whenever an agent becomes idle, joins, leaves or a task finishes. Score each (agent, task) pair by its effect on the predicted finish time of the queue: the task's cost, materials already in its inventory, and dependencies. Every map is built on the agent's own platform, so spacing (interaction range, the north strip and lane of `doc/build-state-machine.md` §10) is settled once, when platforms are configured, not by the scheduler.
- Tasks are **leases**: an agent holds a task while it keeps reporting progress. If an agent disconnects, dies or goes silent past the lease timeout, the task returns to the queue and resumes from the last verified progress; the next agent re-checks placed blocks rather than trusting the old report.
- Material supply is its own kind of task (fetch from a storage location), scheduled like build tasks so builders do not idle waiting for blocks.
- Projects, tasks, assignments and progress are stored in the website's SQLite database, so a website restart resumes work. Agents keep running their current task while the website is away.
