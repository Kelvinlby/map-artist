# Agent build state machine (design)

Status: design for the plugin (`plugin/`), to be implemented by other agents. It drives **one ZenithProxy bot through one map-art task**, from receiving the blueprint to putting the locked map in the product chest. It runs the build paradigm in [build-paradigm.md](build-paradigm.md) (trailing-edge finalization in 3 layers) and depends on [map-updates.md](map-updates.md) and [map-colors.md](map-colors.md).

Every ZenithProxy fact below was checked on the `26.3.0` branch, and every Minecraft fact on the 26.3 jar. Class names are given so implementers can find them.

The machine has been **simulated** with [tools/statemachine_sim.py](tools/statemachine_sim.py), which turns this document into an executable model:
* a single sequential bot whose actions have physical preconditions;
* the real map-update model;
* a server with autosave and rollback;
* about 50 kinds of injected faults.

The simulation found several flaws, which are fixed below; §12 lists them, with results.

Contents:
1. Task input
2. Services the machine relies on
3. Inventory layout and invariants
4. The state machine
5. The build loop in detail
6. Events and service needs (interrupts)
7. Persistence and resume
8. Time optimization
9. Reporting to the website
10. Requirements on the scheduler
11. Open decisions
12. Simulation results

---

## 1. Task input

The website sends `taskId`, `blueprint`, `palette` and `settings`. Every position (`platform`, the chests and stations,
`filler`, `settings.airplace`) comes from the agent's own configured platform (platform.md, `build/Yard.java`) and never
crosses the agent API.

| field | meaning | validated at `VALIDATE` |
|---|---|---|
| `taskId` | id from the website | |
| `blueprint` | 16384 packed bytes (`colorId·4 + shade`, shade 0 = LOW, 1 = NORMAL, 2 = HIGH), indexed `x + 128·y` | no shade 3 (LOWEST); no color 0; WATER (12) only with HIGH (build-paradigm §9) |
| `palette` | for each color id used: a color token `color:N` (any block of that color, what the website sends; omitted = tokens for all) or one block item that gives it (`28 → red_concrete`). Which block a token becomes is decided only at build time, by what the restock chests hold | a block item really maps to that color (map-color-table.md), and is not state-dependent unless the rule is handled (§5.3) |
| `platform` | map cell `(a, b)` and the ground block's Y `G`: the map covers X `[128a−64, 128a+63]`, Z `[128b−64, 128b+63]`. The build uses **`G−1 .. G+2`**: the top ground layer is dug into where a hole is needed (build-paradigm §4.1) | overworld; ground at `G` is walkable, breakable, and has a solid block at `G−1` (superflat dirt) |
| `chestSpots` | the restock chests (the agent's config `platform.restockChests`, or the platform grid): which holds what is read at `PREPARE.SURVEY` and becomes `restockChests`, key → chest, for every palette value, `filler` (any non-`NONE` block), `minecraft:map` (empty map) and `minecraft:glass_pane` | all chests reachable; **none inside the sampled area** (§10) |
| `dumpChest` | where the bot's original items go, and where pickaxes (and other tools) and totems come from | |
| `foodChest` | unlimited food | |
| `productChest` | where the locked map goes | |
| `cartographyTable` | position of the fixed cartography table used to lock the map (vanilla has no other way to lock one) | reachable; checked to be a `cartography_table` when the bot arrives at `LOCK_MAP` |
| `anvil` | position of the anvil the locked map is renamed at (`RENAME`): `(cx−2, G+1, cz+74)` | optional: no anvil there, renaming is skipped with a warning |
| `name` | the task's name from the website, given to the locked map at the anvil (≤ 50 characters) | optional: blank, the map is not renamed |
| `xpBath` | the block the bot stands in (feet) to be mended. The bath's **lever** is in that block or the block above it. While the lever is on, XP bottles are thrown and are guaranteed to break on the bot; turning it off stops them | a lever is at `xpBath` or `xpBath + (0,1,0)` (checked when the bot first arrives, since the chunk may not be loaded at `VALIDATE`) |
| `spawnPoint` | where the bot respawns (bed or respawn point). It must be **near the stations**: after a death every item, the map included, lies where the bot died, and it has 5 minutes of loaded-chunk time to get back | within ~50 blocks of `dumpChest` (otherwise warn: a death far from spawn can lose the map) |
| `settings` | thresholds and policies, defaults in §6 and §8 | |

Derived and fixed for the whole task:
* `centerX = 128a`, `centerZ = 128b` (scale 0, `MapItemSavedData.createFresh`).
* **Lane:** block column `X = centerX` (map pixel 64), from map row ~100 to row 255.
* **Standing position for row `k`:** feet in block `(centerX, *, centerZ − 64 + k)`, i.e. the player's map pixel is `(64, k)`.
* **Sampled area:** map rows −1..127 × columns 0..127, i.e. X `[centerX−64, centerX+63]`, Z `[centerZ−65, centerZ+63]`.

## 2. Services the machine relies on

| service | exists? | used for |
|---|---|---|
| **Navigator**: `goTo(block, options) → future(ARRIVED/FAILED/CANCELLED)`, block-precise | yes, `navigate/Walker` (assumed to meet the "block-precise" guarantee) | all movement |
| **Placer**: `place(pos, item, face) → future` | yes, `interact/BlockPlacer` (+ `Hotbar`) | building. The machine always asks for the **UP face of the block below** (§5.3) |
| **Breaker**: `break(pos) → future` | yes, `interact/BlockBreaker` (+ `Tools`) | mining |
| **ContainerService**: open a block container, read its slots, move N items of a type in or out, close | **new**, on ZenithProxy `INVENTORY` (`InventoryActionRequest`, `ShiftClick`, `ClickItem`, `ChestQuickMoveMenu`) and `CACHE.getPlayerCache().getInventoryCache()` | chests, cartography table |
| **ControlLock**: no player may take control while a task runs | **new**, two mixins (§6.1) | |
| **ModuleGuard**: remember, change and restore ZenithProxy module settings | **new**, on `CONFIG.client.extra.*` | §4 `PREPARE`/`RESTORE` |
| **MapView**: the bytes of a map id | ZenithProxy `CACHE.getMapDataCache().getMapDataMap().get(id)` (filled by `ClientboundMapItemDataPacket`, sent every tick while the map is anywhere in the inventory) | verification |
| **WorldView**: block states near the bot | ZenithProxy chunk cache (`navigate/walk/WalkWorld`) | audit (§5.4) |
| **TickClock**: server ticks elapsed | **new**: server TPS estimated from world-time packets (`ClientboundSetTimePacket`) against wall time | hold length (§5.5) |
| **TaskStore**: the task's state on disk, written atomically (temp file, fsync, `ATOMIC_MOVE`, like `ConfigStore`) | **new**, file `plugins/map-artist/task.json` | §7 |
| **BuildPlanner**: blueprint → trips | **new**, a port of `plan_adaptive` + `inventory_plan` in [tools/mapart_sim.py](tools/mapart_sim.py) | §5.1 |

The machine runs on `ClientBotTick`, which ZenithProxy only posts while **no player controls the account** (`ClientTickManager.tick`). That is why ControlLock matters: if a player took control, bot ticks would stop and the build would freeze.

## 3. Inventory layout and invariants

| slot | content |
|---|---|
| offhand | totem. ZenithProxy `AutoTotem` (priority 13000) keeps it filled from the inventory if a spare is carried |
| hotbar 0–2 | the kit: pickaxe (required), shovel, axe. Each block is mined with whichever mines it fastest (dirt, grass, clay: shovel; planks, logs, mushroom blocks: axe), never with a tool at `toolReserve` |
| hotbar 3 | one extra tool if `settings.tools` lists one (shears, a hoe...; §8) |
| chest armor | the elytra (agent config `engine.elytraBounce`, on by default), worn for the whole task, so it takes no slot. An elytra the bot already wears is kept (and stays on after the task). Otherwise `EQUIP` takes the best one from `dumpChest`; a chestplate the bot wears goes into `dumpChest` first (recorded as `record.chestplate`) and is worn again at `RESTORE`, where the dump's elytra goes back. Protected like the tools (I7). ZenithProxy's `AutoArmor` is off for the task (it would swap a chestplate in over the elytra) |
| (optional) 2 slots | shulker boxes used as palettes (`settings.shulkers = 2`, recommended, §8) |
| hotbar 7 | food, one stack |
| hotbar 8 | **the map** (the task's `map_id`) |
| the other 30 slots (main inventory, hotbar 4–6) | blocks (minus one for a spare pickaxe) |

Invariants. The machine checks them every tick, and breaking one is an event (§6).

* **I1, hold discipline:** the map slot is selected **only** in state `HOLD`, and only while the bot's server position is the planned standing block. Anywhere else, any selection of hotbar 8 is undone the same tick (select hotbar 0). An update at an unplanned position rewrites finished pixels, and that cannot be repaired (build-paradigm §6).
  * There is one exception: the use in `CREATE_MAP`. It happens before any pixel is final, so its writes are harmless junk.
  * **On every join** (reconnect, ZenithProxy restart, after a crash) the server still has the slot selected at logout. The machine selects hotbar 0 on the first tick online. The few ticks before that rewrite pixels with the world as it was saved, which matches the map as it was saved, so they do no harm.
  * On a server restart warning (`ServerRestartingEvent`), deselect too.
* **I2, one map:** exactly one item with the task's `map_id`, always in hotbar 8. A copy anywhere else (another player, an item frame) also updates the map when held.
* **I3, control locked:** from `PREPARE` until `RESTORE`, no player is the controlling player (§6.1).
* **I4, tool never breaks:** tool durability stays above `settings.toolReserve` (default 10). A non-mending tool is swapped before then; a mending tool is mended.
* **I5, sprint stays possible:** food stays above 6. Sprinting needs food > 6, and walking dominates the build time.
* **I7, protected items:** ContainerService never moves the map, the tools, the food stack or the totem into a container. Deposits move block items only.
* **I6, the machine owns movement:** while running (not `PAUSED`), it submits an `InputRequest` every bot tick at `Walker.INPUT_PRIORITY` (8000), the walk's input or "stand still". `AntiAFK` and `SpawnPatrol` are also switched off by ModuleGuard for the task, so no anti-AFK action (walk, sneak, swing, rotate) happens while working.

## 4. The state machine

Hierarchical: top-level phases, a trip loop inside `BUILD`, and a service layer (§6) that can interrupt any state marked **interruptible** at its next safe point.

```mermaid
stateDiagram-v2
    [*] --> VALIDATE
    VALIDATE --> FAILED: bad input
    VALIDATE --> PREPARE
    state PREPARE {
        [*] --> LOCK_CONTROL
        LOCK_CONTROL --> GUARD_MODULES
        GUARD_MODULES --> DUMP_INVENTORY
        DUMP_INVENTORY --> EQUIP
        EQUIP --> FETCH_MAP
        FETCH_MAP --> PLAN
        PLAN --> CREATE_MAP
    }
    PREPARE --> BUILD
    state BUILD {
        [*] --> NEXT_TRIP
        NEXT_TRIP --> SERVICE_STOP: load starts at the depot
        SERVICE_STOP --> RESTOCK
        RESTOCK --> TO_BAND
        TO_BAND --> EDIT
        EDIT --> COLLECT
        COLLECT --> AUDIT
        AUDIT --> EDIT: mismatch (bounded)
        AUDIT --> SERVICE_STOP: more loads in this trip
        AUDIT --> TO_LANE: last load
        NEXT_TRIP --> RECOVER: every trip held (cleanup RECOVER)
        RECOVER --> FINAL_DEPOSIT: every placed block mined back
        FINAL_DEPOSIT --> NEXT_TRIP: inventory emptied into the chests
        TO_LANE --> HOLD
        HOLD --> HOLD: next standing row
        HOLD --> VERIFY: last row
        VERIFY --> NEXT_TRIP: all pixels of the trip match
        VERIFY --> TO_LANE: mismatch, world fine: re-hold
        VERIFY --> SERVICE_STOP: mismatch traced to the band
    }
    BUILD --> FINAL_VERIFY: no trips left
    FINAL_VERIFY --> LOCK_MAP
    LOCK_MAP --> RENAME
    RENAME --> DELIVER
    DELIVER --> CLEANUP
    CLEANUP --> RESTORE
    RESTORE --> DONE
    BUILD --> PAUSED: disconnect / supply missing / manual pause
    PAUSED --> BUILD: resume (re-audit)
    BUILD --> FAILED: map lost / unrecoverable
    FAILED --> RESTORE
```

### 4.1 Top-level states

| state | does | exits |
|---|---|---|
| `VALIDATE` | checks the input (§1); checks the stations are outside the sampled area; checks the bot is online in the overworld | `PREPARE`, or `FAILED(reason)` |
| `PREPARE.LOCK_CONTROL` | turns ControlLock on. A controller already connected is moved to spectator (`ServerSession.transferToSpectator()`; a client older than 1.20.6 cannot be transferred and is disconnected with a message) | when no controller is left |
| `PREPARE.GUARD_MODULES` | saves and changes ZenithProxy modules for the task: `AutoMend` off (it would move the pickaxe into the offhand and take the totem's place); `AutoEat` on with `hungerThreshold = 6` as an emergency net only (the machine eats on its own schedule, §6.3); `AutoTotem` on; `AutoRespawn` on; `AutoArmor` off (the elytra stays worn, §3); **`AntiAFK` off** for the whole task, together with every other module that moves, looks, swings or switches items on its own (`SpawnPatrol`...): no anti-AFK action may run while the bot works. It is switched back on only while the task is `PAUSED` and idle (2b2t's AFK kick), and off again on resume | |
| `PREPARE.DUMP_INVENTORY` | walks to `dumpChest` and deposits everything not part of the layout (§3). Records what it deposited (for `RESTORE`) | dump chest full → `FAILED` |
| `PREPARE.EQUIP` | from `dumpChest`: the pickaxe, shovel and axe with the most durability (and the extra tool), a totem into the offhand. From `foodChest`: one stack of food | no pickaxe or totem → `PAUSED(supply)`; no shovel or axe → a warning, the task runs without it |
| `PREPARE.SURVEY` | opens every restock chest spot (a loaded spot without a container is skipped) and records what each holds, by key (a block of a token's color counts as the token). Each key is taken from the chest holding the most of it; a key no chest holds gets an empty chest (for what is mined back). Also runs on resuming from a supply pause, so the operator may stock any chest; during the build a chest that runs dry hands over to another one last seen holding the key | → `FETCH_MAP`, or the resumed state |
| `PREPARE.FETCH_MAP` | one `minecraft:map` from its restock chest into hotbar 8 | out → `PAUSED(supply: map)` |
| `PREPARE.PLAN` | runs BuildPlanner (§5.1). This is the agent-level plan of its own task (CLAUDE.md rule 6); the website only decides which task this agent gets. **Stock check:** computes the peak stock needed per color by a dry run of this same executor with full recycling, and checks it against what SURVEY read in the restock chests (a key no chest holds counts as none). It also checks tools and totems. Every shortfall is sent to the website as a supply request now, not when the bot runs into it | |
| `PREPARE.CREATE_MAP` | walks to the lane's first standing block (inside the cell), selects hotbar 8 holding **exactly one** empty map (with more, the new map lands in another slot) and uses it, then deselects at once. Records the new `map_id` from the item's `map_id` component and waits for its first `ClientboundMapItemDataPacket` | not overworld or not inside the cell → abort (the map would bind elsewhere) |
| `BUILD` | the trip loop (§5) | |
| `FINAL_VERIFY` | all 16384 bytes in MapView equal the blueprint, except recorded defects | other mismatches (e.g. a crash rollback undid finished trips) → back to `BUILD` at the **first trip with a mismatched pixel** (§7); recorded defects → continue or `FAILED` per `settings.onDefect` |
| `LOCK_MAP` | **Precondition:** `FINAL_VERIFY` passed in this session, with no disconnect since. A resume in `LOCK_MAP` or `DELIVER` that finds the unlocked map in the inventory goes back to `FINAL_VERIFY`: a crash rollback can undo both the lock and the last trips, and locking then would freeze an unfinished map. Takes 1 glass pane from its chest. Opens the cartography table, puts map + pane in, takes the result (a **new** `map_id`, locked; the old item is consumed, `CartographyTableMenu`). | no pane → `PAUSED(supply: glass_pane)`; no table at `cartographyTable` → `PAUSED(station: cartography table)` |
| `RENAME` | Names the locked map with the task's `name` at the anvil: map into the anvil's first slot (shift-click), the name sent, the named copy shift-clicked out of the result slot (one level) and swapped into hotbar 8. Short of a level: the xp bath first, with the food selected so the orbs go to the experience bar once the mending kit is full (until the level is reached, or 10 s without gain). Never pauses: no name, no anvil, no level with no xp bath, or a failed rename → a warning and the map goes out unnamed. A resume with the locked map in the inventory comes back here until it is done (`renameDone`) | → `DELIVER` |
| `DELIVER` | puts the locked map in `productChest` and checks it arrived | chest full → `PAUSED(product chest full)` |
| `CLEANUP` | nothing left to do: with `settings.cleanup = RECOVER` (default) the platform was already cleared by BUILD's recovery pass (§5.8), before `FINAL_VERIFY`; with `LEAVE` the last bands stay standing | |
| `RESTORE` | returns tools and spare food to `dumpChest`/`foodChest`, takes back the recorded original items if `settings.restoreInventory`, restores the module settings, turns ControlLock off | |
| `DONE` / `FAILED` | reports to the website (§9). `FAILED` always runs `RESTORE` first | |

## 5. The build loop in detail

### 5.1 The plan

`BuildPlanner` (a port of `plan_adaptive`) turns the blueprint into trips. Each trip has:
* `rows`: its standing rows `k … k+m−1`;
* `req`: the static world the trip needs, as `position → (surface height, map color or ANY)`.

`inventory_plan` then splits a trip's edits into **loads** that fit the 30 block slots, ordered along the arc.

The plan is deterministic, so it is recomputed on resume rather than stored. Only the trip and load index are stored, and on resume even those yield to the map bytes (§7).

* **Trip boundaries** (which standing rows go together) come from the plan. **Ring by ring:** a trip is extended while its chains stay feasible, but never past `RING_ROWS` = 4 standing rows (`BuildPlanner.RING_ROWS`; it was 64). A trip's band is its rows plus the ring (2–3 rows) along the whole arc, so every row more keeps another ~128 columns standing at once. With 4 rows, images (random, dithered, smooth) keep their 50–58 trips, and a flat blueprint goes from 3 trips with ~8 400 blocks standing to 37 trips with ~700; every blueprint now stands at most ~700 blocks at once (§12).
* **Each trip's heights** are chosen when the trip starts, against the world as it is. Among the levels that satisfy every chain, the dynamic program picks the assignment with the fewest edits.
  * A column that already has a usable height and top costs nothing, so references keep whatever is standing.
  * In simulation, "lowest level first" takes 20 % longer (§8, §12).
* **The world it plans against** is the live view where it reaches, else each column as the bot last saw it (the run keeps every column's last seen surface: all of them at `NEXT_TRIP`, the load's columns at `AUDIT`). The band and the dead columns behind it are mostly beyond the view distance from the depot, and what stands there is what the bot built, so planning against the last sight counts the blocks a dead column gives back and the columns already standing right. A column never seen counts as untouched (empty with airplace).
* Edits are the difference between that assignment and the world (§5.4). The plan's counts are only estimates, used for withdrawals and for scheduling services.

### 5.2 One trip

```
for each load L of trip T:
    SERVICE_STOP   at the depot: handle due services (§6.2)
    RESTOCK        deposit surplus, withdraw L's estimated needs (+ margin)
    TO_BAND        walk to the south side of L's arc segment
    EDIT           mine/place the segment's columns (§5.3)
    COLLECT        pick up the drops (§5.3)
    AUDIT          re-read the segment and fix mismatches (§5.4)
TO_LANE            walk to standing row k (map NOT selected)
HOLD k … k+m−1     §5.5
VERIFY             §5.6
```

### 5.3 Edit policy (where, in what order, how)

* **Order along the band:** a load covers one contiguous arc segment, worked in slices about 4 columns wide. Within a slice the bot works **north to south**, so it never reaches past, or stands on, blocks it just placed.
  * It stands on cells it has not edited yet: the fresh ground at the band's south edge, or band cells it will edit later.
  * The band is up to about 9 rows deep (a trip's rows plus the ring), so the bot does not reach it all from outside. It walks into the band from the south as the north part gets done.
  * The band surface varies by up to 3 blocks (a hole next to a 2-block stack), so walking there needs the navigator's step and jump handling.
  * Loads alternate west and east of the lane to keep depot legs short.
* **Layers:** every block goes in `G−1 .. G+2` (planner levels 0–3, build-paradigm §4.1). The ground block is mined for a hole (level 0) or replaced for a color at level 1.
  * Every face the bot clicks is therefore at most at `G+2`, below its eyes at `G+2.62` while it stands on the ground.
  * The old layout `G+1 .. G+3` would need the face at `G+3`, which `BlockPlacer.find` rejects. The simulator reports it as a physics violation on the first trip.
* **Per column:** compare the current surface with the requirement `(h, color)`.
  1. Mine from the top down until the surface is below `h`, or until the block at `h` is the one wanted.
  2. Place supports bottom-up up to `h−1`. Any non-`NONE` block will do.
     * **Filler first:** the dirt from dug ground, then the filler chest.
     * Then only colors with a **surplus**, meaning chest plus carried stock is more than that color's remaining demand plus one stack.
     * In simulation, burying scarce colors as hidden supports drained their stock and stalled tight-stock builds.
  3. Place the color block last.
  * For `ANY` (reference) columns, just add or remove blocks until the surface is at `h`.
* **Colors, not blocks:** a palette value `color:<id>` asks for any block of that map color. The agent then counts, withdraws, deposits and places by color (`io.Items.key`): its color chest may hold any mix (white concrete, white wool, snow...), and the planner credits a mined block to its color. The filler and dirt are always counted as themselves.
* **Airplace** (`settings.airplace`, for servers that allow placing against air): the platform's floor, whatever block it is (grass, glass, sea lantern...), is never touched; the four levels are the four blocks above it and every column starts empty. Each block is placed straight at its level by clicking the target block itself on its face toward the eyes (the server places into a clicked block that is air), after one tick of looking at that face (with manual placing; printer placing sends it without turning): one placement per column, no supports, nothing dug. The one exception is a falling block (sand, gravel, concrete powder) over air: one filler block (or dirt, never a falling one) goes under it first, and the planner counts it. Dead columns are mined down to the floor when in reach; the bot stands two blocks lower relative to the band than without airplace, so one behind the band may be out of sight and is left (its pixels are on the map already). `AUDIT` never counts dead columns.
* **Tools:** each block is mined with the fastest kit tool (pickaxe, shovel, axe; §3) that gives the block itself back and is not worn, by the editor, its burst breaks and the walker digging its own path alike. *Gives the block back:* Silk Touch for a block that drops something else without it (grass and mycelium drop dirt, leaves saplings, stone cobblestone, ice nothing...), the right tool for one that drops nothing without it (concrete, terracotta); never the bare hand or a block item for those, however the speeds compare (with the shovel worn, ties sent grass to the hand and it came back as dirt). *Worn:* at or below `toolReserve` plus one burst of breaks (`engine.multiBreak`), so no burst takes it below the reserve. A worn pickaxe, shovel or axe while mining is an emergency (`TOOL_CRITICAL`): at the next safe point the bot goes to the xp bath, mends, and walks back to the band; until then the blocks only it can mine are left for later, never mined with another tool.
* **Engines:** the editor never clicks itself. It hands each block to `interact.BreakEngine` or `interact.PlaceEngine`, which follow the agent's `engine` config (protocol/agent-api.md), the same for every task. Candidates for extra blocks in the same tick come from the next 8 columns of the load.
  * **Instant breaks:** when the held tool breaks the block in one tick (Efficiency V diamond on grass, dirt, clay, leaves, netherrack, nylium, packed ice; netherite on more; Haste and beacons count), up to `engine.multiBreak` (default 100) blocks go in the same tick: the current one, then lower blocks of the same column, then the tops of the next columns of the load, each in reach and in sight with the same tool. Each extra break is its own `START_DESTROY_BLOCK`, numbered from ZenithProxy's block-prediction sequence so the server's acks stay in step, sent without turning. With `engine.rotationBreak` one block per tick. A break the server refuses is simply mined again when its column comes up.
  * **Printer placing** (`engine.rotationPlace: false`): the current placement and then the next columns' placements go in the same tick, up to `engine.multiPlace` (default 9) a tick and per 310 ms, litematica-printer style: no turn, a held-item packet to the hotbar slot of each block's item, the click on the nearest point of a face that faces the bot (any face of the target with airplace), no line-of-sight check, no retry of a block for 10 ticks. With `rotationPlace: true` (default) one manual placement at a time, turned to it.
  * **Printer sweep: placing while walking.** With printer placing a placement needs no turn and no stop, so it is no longer a step of a column. Every tick the bot plans or walks, the *sweep* hands the place engine every placement of the load in reach (the trailing columns and the next 32), nearest first, and the engine sends as many as `multiPlace` allows. The column loop only moves the bot:
    * a column whose next step is a placement the sweep can send (or has sent) is left to the sweep at once (*trailing*) and the loop goes straight on, up to 16 columns a tick;
    * a walk to a stand keeps going while its stand also reaches the next column, and a column reached on the way is left to the sweep without arriving; stands are scored by how many of the next columns' placements they reach;
    * mining stays a stop-and-mine step (the break engine holds the look and a tool), and so does a placement the sweep refused 3 times or cannot take (beside the bot at body height): it is placed the manual way once the bot stands;
    * a block at the bot's feet or head height goes in only north of its body (the band is worked north to south, so it lands behind it) and off the walker's remaining route, so the sweep never walls in its own path; blocks above the head or below the feet go anywhere in reach;
    * while an unsent trailing placement is within 1 block of the edge of reach, the walk is held back for a tick (a stand-still input above the walker's);
    * the block hotbar slots (4–6) are kept stocked with the items the sweep's placements in reach want most, one move every 4 ticks at most, never displacing an item wanted more.
  * **Errors are fixed where they are found.** Every sweep placement is watched with the color it must show. A placement not shown within 20 ticks (refused), reverted within 2 s, or showing another color (a slot changed under the printer) puts its column back in play at once: still in reach, the sweep sends it again on the next tick (another color is mined first by the column loop); out of the sweep's reach for 5 ticks, a block to mine, or no placement of it showing for 5 s, the column is queued right after the current one, so the bot fixes it before moving on (at most 3 times per column, then `AUDIT`). A load is done only when every column, trailing ones included, matches and the watch list is empty.
  * **Missing blocks count as errors too.** Every 10 ticks (both engines) the editor re-reads the columns it has already passed that are within reach plus 2 blocks. One that does not match (a block never sent, refused unseen, gone after its watch, or of another color) is fixed at once the same way: back to the sweep when its next block is a placement it can send, else right after the current column (the same limit of 3 per column; dead columns are left to recycling).
* **Rollbacks:** a change counts once the chunk cache shows it; the editor goes straight on and keeps the block on a watch list for 2 s. A block the server puts back (lag, an anticheat setback) in the column being edited needs nothing, since every step is re-derived from the world; one in a column already finished queues that column again (at most 3 times, then `AUDIT`). A load is not done until its watch list is empty.
* **Place against the face below:** every placement clicks the **UP face of the block underneath**. This keeps logs upright (`axis=y`, the "top" map color, map-color-table.md §3) and slabs as bottom slabs. It also means gravity blocks (sand, gravel, concrete powder) are always placed on support (airplace adds one, above).
* **Never place** a block whose map color is `NONE` (glass, panes, torches...). The map looks straight through it, so it does not count as height.
* **Mining dead columns (recycling):** a column some earlier row needed and no later standing row needs is "dead". `settings.recycle`:
  * `ALL` (default, **tight reuse**): mine every dead column down to the floor, wherever it stands behind the band. **Every block the build placed comes out** (`BuildPlanner.holdsPlaced`): anything above the floor, and also a color block that **replaced the ground block** at level 1 (a column left at level 1 with a color). That sunk block used to stay in the ground for good: most columns of an image end at level 1 with a color, so a random image lost about 5 000 color blocks, and the depot had to stock about 5 100 blocks instead of about 1 600. A level-1 block counts as ground when it is grass, dirt or the like (whatever drops dirt); anything else is mined, leaving a hole. A dead **hole** (a sunk block mined out, or a dug reference) gets a dirt block back while the bot carries dirt (it keeps a stack): the dirt dug out of the ground goes back into it instead of piling up in the dump chest, and the platform is left flat for the next map. A hole with no dirt carried is left. The depot holds one chest per item, so a block left in a finished column is lost to the rest of the build: leaving references and hidden supports standing used up the lab's whole filler chest (1 728 cobblestone) in 16 of 48 trips.
    * Each trip's loads take every dead column still standing, in the same slice order as the band (north to south within a slice), so the bot works down from the dead rows into the band.
    * The task record keeps which columns were last seen standing (`standing`, updated at every NEXT_TRIP for all columns in view and at every AUDIT for the load's columns). A dead column out of view when the trip is planned (the band usually is, from the lane) is still taken if it was last seen standing; when the editor gets there it reads the column live.
    * A dead column gets up to 3 walks; one still out of reach stays marked standing and is tried again on the next trip.
  * `SCARCE`: mine a dead column only if its top color's chest plus carried stock is below that color's remaining demand (this trip and all later ones) plus one stack. Faster with an ample depot (§8), but it never takes back references or supports, so the filler runs out.
  * `NONE`: never mine; the depot then needs about 16 000+ blocks.
  Dead columns are harmless where they stand: they are north of the band, outside every later update disc.
* **Collecting drops: no block is ever lost.** The pickup box is the player's hitbox grown by 1 / 0.5 / 1 blocks (`Player.aiStep`), so a drop is taken from a standing cell within one block of it whose feet are at most 2.3 below and 0.5 above it; on a built band a drop often rests on a column too tall to climb and is reached from a neighbouring column. After every load, `COLLECT` takes **every** item entity in the whole trip's area plus 4 blocks, nearest first, trying up to 4 standing cells per drop; standing cells on top of a lone column it cannot climb (no neighbour one block lower or level to step up from) are not tried. **No drop is given up:** one that no cell reaches (resting on a column too tall to reach, under a floating block, or walled in by tall columns) gets its column, or the tall columns around it, cleared down to the floor, so it falls or opens within reach; `COLLECT` runs again and `AUDIT` builds the columns back (up to 4 rounds a load; each brings the drop at least a block lower). The digging walk to a drop's own block may mine but never scaffolds, since a scaffold block left in the world is a block lost. Only a drop still there after all that is logged as left behind. With no room left, the bot deposits at the depot and comes back for the rest. Drops despawn after the server's item lifetime, the agent setting `dropDespawnSeconds` (default 180; vanilla 300). The agent tracks every drop on the platform from when it first sees it, keeps it on the list while it is out of view and across a restart (saved in the task record), and ignores drops elsewhere; a drop it did not see fall (first seen far off or after a gap) counts as half a lifetime old. `EDIT` stops at the next safe point for a `COLLECT` (oldest drops first), then carries on with the load, once the oldest drop in the trip's area has lain 2/3 of that time less about 2 s per drop waiting (the collection's own time), but never before half of it. Every break-off costs the collection walk and the walk back, so it comes as late as is safe: a few drops wait until 2/3, a big pile goes earlier. Leaving the band for the depot never leaves drops to age there: a load that runs out of an item collects first, and every depot stop (a resume starts with one, as does the return after a full inventory) first goes back to collect when a tracked drop in the trip's area is past 1/3 of the lifetime, once per stop and only with room for it.
* **Silk Touch tools** keep every mined block whole: without it grass and mycelium drop dirt, stone drops cobblestone, clay drops balls, mushroom blocks drop mushrooms, nylium drops netherrack, and leaves, packed ice and glass drop nothing, so their stock would shrink with every re-level.
* **Walks keep the band:** the editor's walks may dig through blocks in the way, and grass mines in a single tick with the kit's shovel, so a path straight through the band cost the walker almost nothing: every block it dug out had to be placed again, and its drop came back only at the next `COLLECT`, so loads ran out of grass mid-way. Each trip now tells the walker which blocks are its work (every required column's wanted top block; on the ground also the blocks below it down to the hole level), and mining one costs the walk 20 s extra: paths go round the band and dig through it only when there is no other way. The recovery pass keeps nothing.
* **Blocks that die covered:** grass and mycelium turn into dirt, crimson and warped nylium into netherrack, as soon as a block is placed on them. Such a block is mined before anything goes on top of it (with airplace at any level, on the ground from level 2 up; the ground's own block at level 1 is the platform's), so it goes back to its chest whole. Without this, with airplace every grass column raised by a level came back as dirt: the lab's grass ran short every other trip and 5 stacks of dirt piled up in the dump chest.
* **Unstable blocks** (avoid in the palette; if used, place them as late as possible and re-check in `AUDIT`):
  * dirt next to grass turns into grass (use coarse dirt);
  * concrete powder next to water turns into concrete;
  * coral dies out of water;
  * copper oxidizes;
  * crops grow;
  * ice and snow melt near light.

### 5.4 Audit

After `EDIT` + `COLLECT`, re-read every required column of the segment from the WorldView. Compare using **map surface semantics**, the same rules as `MapItem.update`:
* surface = the top block that is not `NONE`;
* if that block holds a fluid and its top face is not sturdy, it counts as the fluid's color;
* height = that block's Y.

Fix any mismatch (go back to `EDIT` for those columns). After 3 rounds that leave the same column wrong, record it and continue. `VERIFY` will catch the pixels it affects.

Causes worth recognizing:
* a placement rejected by the server (anticheat or lag);
* a mob or item standing in the cell;
* an enderman taking a block;
* a block that changed (§5.3 unstable list).

### 5.5 Hold

For each standing row `k` of the trip, in increasing order:

1. Walk to the standing block, with the map **not** selected (I1).
2. **Check the position:** the bot's last server-confirmed position has `floor(x − centerX) = 0` and `floor(z − centerZ) = k − 64`, and no teleport or setback is pending.
3. Select hotbar 8. Count server ticks from the tick the selection was sent. The server applies `SetCarriedItem` on receipt, then runs `MapItem.inventoryTick → update` once per server tick.
4. Hold for `settings.holdTicks` **server** ticks, **counting only ticks with hotbar 8 confirmed selected**. A higher-priority module (AutoEat at 11000) can take the hand; the count pauses and the machine reselects. Hold (default 20; 16 are needed so that `step & 15` sweeps every column, and the simulator shows 8 leaves wrong pixels). Convert to client ticks using the TickClock TPS estimate. On 2b2t the server runs slower than 20 TPS.
5. Select hotbar 0, step one block south and repeat.

Abort `HOLD`, selecting hotbar 0 first, on:
* a position change or setback;
* damage;
* a service emergency (§6);
* a disconnect.

Holding again later is safe as long as the band has not changed: in a static world every rewrite gives the same byte. So after an abort, re-hold from the aborted row.

There is no need to walk back and re-audit the band after an absence. If the band did change, the affected pixels come out wrong in **this trip only**. `VERIFY` finds them, the band gets fixed, and re-holding the whole trip rewrites them. Pixels of earlier trips are outside every standing position of this trip, so they cannot be affected.

### 5.6 Verify

After the last row, wait 10 ticks for the map patches, then compare MapView with the blueprint for **every pixel this trip finalized** (the plan knows them: `final_step(x, y) ∈ rows`). Then:
* **All match:** store the trip as verified (§7) and go to the next trip.
* **Mismatch on pixels whose band columns passed `AUDIT` and nothing has happened since:** re-hold the trip once (`TO_LANE`). This covers a hold that was too short or a missed setback.
* **Still mismatching:** the band is wrong. Go back to the band (`SERVICE_STOP` → ... `AUDIT`) for the columns involved: each pixel's own column and the column north of it. Then re-hold the whole trip.
* **After 3 rounds:** record the pixels as defects and continue.

Also compare the pixels of **earlier** trips, which is cheap. A change there means an I1 or I2 violation (map held at an unplanned place, or another copy exists). That cannot be repaired. Raise `event: task` with `defect` and stop holding until the cause is found.

### 5.7 Defects

A pixel that is wrong after it was finalized cannot be fixed without rewriting a large area. Any standing position that reaches it also reaches everything within 126 blocks. `settings.onDefect`:
* `CONTINUE` (default): build the rest, lock, deliver, report the defect list;
* `FAIL`: stop, report, keep the unlocked map.

### 5.8 Recovery pass (cleanup `RECOVER`)

With `settings.cleanup = RECOVER` (the default), `NEXT_TRIP` after the last trip does not go to `FINAL_VERIFY` yet. It plans one more pass with no standing rows (`tripIndex` = number of trips): every column any trip needed that still holds a placed block (`BuildPlanner.leftStanding`: the last trips' bands, dead columns left out of reach, sunk blocks) becomes a dead column, and they are split into loads exactly like a trip's recycling. Each load runs `SERVICE_STOP` → `RESTOCK` (which deposits what the last load brought back) → `TO_BAND` → `EDIT` → `COLLECT` → `AUDIT`. After the last load comes the **final deposit**: one more `SERVICE_STOP` → `RESTOCK` that keeps nothing, not even the stack of filler and dirt, so every block goes back into its chest (the dump chest for items without one). Then `tripIndex` moves past the pass and `NEXT_TRIP` goes to `FINAL_VERIFY`.

* **Rounds:** after its loads the pass looks again at what still stands and plans another round, from where the bot is then, up to 3 rounds: a column one round could not reach from any stand is tried from others.
* **Stray blocks:** every block the bot places outside the map's columns (a walk's scaffolding, a placement gone astray) is recorded in the task record (`strays`) as it is placed. After the column rounds the pass walks to each one still standing, mines it (same tool rules) and collects the drops. It never mines anything it did not record, so stations and machines on the platform are safe. The editor's walks no longer scaffold at all; the record catches the walks that still may (container and service walks). During a trip those walks never place in the trip's own columns (every column a pixel of the trip depends on: its own and its north reference), and a block they dig out of those columns is put back as soon as the bot is out of where it dug (`DugMender`); what cannot be put back is left to AUDIT and VERIFY.
* No hold follows, so the pass cannot touch the map (I1 still holds: the map is never selected).
* It is derived from the world and the record's `standing` columns, not stored: a resume whose map bytes show every trip done, with the pass not finished, simply runs it again (§7).
* After the pass the depot holds what it started with, less the blocks a trip could not recover (logged as drops left behind or columns out of reach).

## 6. Events and service needs (interrupts)

The service layer keeps a set of **needs**, each with a priority. At each safe point the machine handles the highest-priority need due; otherwise it continues.

Safe points:
* between two column edits;
* between loads (the depot);
* between holds.

`HOLD` can only be interrupted by `EMERGENCY` needs. `CREATE_MAP`, `LOCK_MAP` and container operations finish their current atomic step first.

**Between holds, only in-place services run.** That means eating, since the food is in the hotbar. Needs that require walking somewhere wait until `VERIFY`, because the next trip starts at the depot anyway.

| priority | class |
|---|---|
| 0 | `EMERGENCY`: life, control, map at risk. Interrupts anything, including `HOLD` |
| 1 | `DUE_NOW`: must happen before the next action |
| 2 | `DUE_AT_DEPOT`: done at the next `SERVICE_STOP` (the cheap moment, §8) |

### 6.1 Player connects (control lock)

* **Mechanism, ZenithProxy 26.3:** `SLoginFinishedOutgoingHandler` logs a whitelisted player in as `CONTROLLER_OR_SPECTATOR`. It tries `tryControllerLogin` (a CAS on `Proxy.getCurrentPlayer()`) first when `server.preferLoginAsController`, then `trySpectatorLogin`. A spectator can also take control with the `swap` command (`SpectatorSwapCommand` → `ServerSession.transferToControllingPlayer`).
* **ControlLock:**
  * **Mixin 1** on `SLoginFinishedOutgoingHandler`: while locked, **every** login becomes a spectator login, whatever it asked for. `tryControllerLogin` returns `false`, so a `CONTROLLER_OR_SPECTATOR` login falls through to spectator, and a login that explicitly asks for `CONTROLLER` (ZenithProxy transfer cookie) is also made a spectator instead of being refused.
  * **Mixin 2** on `ServerSession.transferToControllingPlayer` cancels it while locked and sends the spectator a chat line ("MapArtist task <id> is running; control is locked").
  * While locked, `server.spectator.allowSpectator` is forced to `true` (saved and restored by ModuleGuard). Otherwise the fallback would disconnect the player instead of making them a spectator.
  * At lock time, a controller who is already connected is moved with `transferToSpectator()`.
* **Releasing:** the lock is released only by `RESTORE`, by `DELETE /v2/task`, or by a website "release control" action. There is no in-game way to release it (rule 3: no ZenithProxy commands).
* Spectator connects and disconnects (`SpectatorConnectedEvent`, `SpectatorDisconnectedEvent`) are only reported.

### 6.2 Event table

| event / need | detection | class | handling, then resume |
|---|---|---|---|
| **Hungry** | `food ≤ 20 − nutrition(food item)` (eating does not waste food) or predicted `food` after the next load `≤ 7` | `DUE_AT_DEPOT` | at `SERVICE_STOP`: eat until the rule no longer holds (§6.3) |
| **Very hungry** | `food ≤ 7` (sprint stops below 7) | `DUE_NOW` | stop at the next safe point, eat |
| **Out of food in the inventory** | the food slot is empty, or below `settings.foodReserve` items | `DUE_AT_DEPOT` (`DUE_NOW` if hungry) | go to `foodChest`, refill one stack |
| **Food chest empty** | ContainerService finds no food | — | request supply and keep working, even at walking pace below food 7. Pausing costs more than walking slowly, and an idle bot barely burns food. At `food ≤ 3`: `PAUSED(supply: food)` at the safe spot; recheck every 30 s. ZenithProxy `AutoEat` can still eat anything left |
| **Tool low, mending** | `durability − need(next load) < toolReserve`, where `need = blocks to mine × 1/(unbreaking+1)` | `DUE_AT_DEPOT` | §6.4 xp bath |
| **Tool low, no mending** | same test | `DUE_AT_DEPOT` | §6.4 swap at `dumpChest` |
| **Tool critical** | `durability ≤ toolReserve` during `EDIT` | `DUE_NOW` | stop mining. Mending: xp bath. Otherwise: swap. Then return to the same column |
| **Tool missing** | no pickaxe in hotbar 0 (broke, dropped) | `DUE_NOW` | fetch one from `dumpChest` |
| **Shovel or axe low or missing** | the same look-ahead test, or not in its slot | `DUE_AT_DEPOT` | with the pickaxe's service: mend or swap. None in `dumpChest`, or only worn ones: a warning, and no retry for 10 min. Never critical: the editor stops using a tool at `toolReserve` and mines with the next fastest |
| **Elytra missing, to mend or worn out** | with `engine.elytraBounce`: no elytra worn (a carried one is put on, a chestplate parked as at `EQUIP`); a mending one (and an xp bath) below 150 durability; any below `ElytraTravel.need(400)` (about two of the longest bounces) | `DUE_AT_DEPOT` | mending: the xp bath (the same visit as the tools). Still worn out, or not mending: back into `dumpChest` and the best one there taken. None usable there: a warning, no retry for 10 min, and the walks walk meanwhile |
| **XP bath gives nothing** | lever on, no durability gain for 5 s | — | turn the lever off. If a non-mending or spare tool is in `dumpChest`, swap; otherwise `PAUSED(xp bath empty)` |
| **XP bath lever missing** | no lever at `xpBath` or the block above | — | warn; treat like an empty bath |
| **Lever left on** | the lever at `xpBath` is `powered=true` while the bot is not mending (after an abort, a disconnect or a restart) | `DUE_NOW` when the bot is within reach, else `DUE_AT_DEPOT` | walk there and turn it off. Bottles thrown at an empty spot are wasted |
| **Need blocks** | the load's withdrawal (§5.2) | normal flow | `RESTOCK` |
| **Stock running low** | at each `RESTOCK`: for a color, chest plus carried stock is below its demand over the next 4 trips | — | request supply from the website now (amount: the shortfall + 1 stack). In simulation this look-ahead cut a tight-stock build from 9 h to 4.3 h (§12) |
| **Restock chest empty** for a type | ContainerService | — | if the shortage only affects later loads, continue and warn. If this load needs it: first try recycling (mine dead columns of that type, if any exist and `recycle ≠ NONE`). Otherwise `PAUSED(supply: <item>)`, report, recheck every 30 s |
| **Inventory full** | no free slot while mining, or the predicted peak `> 33` | `DUE_NOW` | finish the column, then go to the depot: deposit by type into the restock chests |
| **Restock chest full** (deposit) | ContainerService | — | deposit into `dumpChest` instead; warn |
| **Totem popped** | `TotemPopEvent` | `EMERGENCY` | AutoTotem refills from a spare if carried. If the offhand is still empty (`NoTotemsEvent`), abort `HOLD` and go to `dumpChest` for a totem (this need goes before everything else) |
| **Low health** | `health ≤ settings.healthLow` (default 10) | `EMERGENCY` | abort `HOLD`; move away from the threat (§6.5); eat to full saturation to regenerate; resume when `health ≥ 16` |
| **Attacked by a mob** | damage without a player attacker | `EMERGENCY` | if `settings.weapon` is set and ZenithProxy `KillAura` is allowed, let KillAura kill it. Otherwise move 10 blocks away along the lane, wait 10 s, come back. Report repeated attacks (the platform should be lit or fenced) |
| **Attacked by a player** | `ServerPlayerAttackedUsEvent` | `EMERGENCY` | per `settings.onPlayerAttack`: `DISCONNECT` (default on 2b2t: let ZenithProxy disconnect, then `PAUSED`, resume on reconnect) or `FLEE` |
| **Stranger in visual range** | `VisualRangeEnterEvent` | report | per `settings.onStranger`: `IGNORE` (default) / `PAUSE` / `DISCONNECT` |
| **Death** | `ClientDeathEvent` | `EMERGENCY` | ZenithProxy `AutoRespawn` respawns at `spawnPoint`. Note the death position: every item is there, **including the map**. Run `RECOVER_DROPS`: re-equip from `dumpChest`/`foodChest`, walk back, collect within the 5-minute despawn time, map first. Items only age while their chunk is loaded, so a far respawn freezes the clock until someone comes near. If the map is recovered, re-audit the current trip and resume. If not: **map lost** |
| **Map lost** | no item with `map_id` in the inventory, and not recoverable | fatal for this map | per `settings.onMapLost`: `RESTART` (default: new empty map, `CREATE_MAP`, trip 0; the band that is still standing helps `AUDIT`) or `FAIL`. A map item with a given id cannot be remade in survival |
| **Map moved** | the map is not in hotbar 8 (AutoEat or another module swapped it) | `DUE_NOW` | move it back before any `HOLD` |
| **Map selected outside `HOLD`** | I1 check | `EMERGENCY` | select hotbar 0 the same tick, log who did it (the input owner) |
| **Position setback during `HOLD`** | a teleport packet | abort hold | re-check the position, re-hold the row |
| **Disconnect** (kick, network, server restart, manual) | `ClientDisconnectEvent` | — | `PAUSED(offline)`. Store the state (§7). ZenithProxy's `AutoReconnect` handles reconnecting; on `ClientOnlineEvent`, `RESUME` (§7). After a manual disconnect, wait for a manual reconnect |
| **Queue** (2b2t) | `QueueStartEvent` … `QueueCompleteEvent` | — | stay `PAUSED`, report the queue position |
| **Server restarting soon** | `ServerRestartingEvent` | `DUE_NOW` | abort the hold and **deselect the map**, then wait in place. The server saves the selected slot, and the bot should not rejoin with the map in hand |
| **Chunk not loaded at the band** | WorldView has no chunk for a column the bot reached | — | wait for it (up to 10 s), then continue |
| **Cancel** | `DELETE /v2/task` | `EMERGENCY` | deselect the map, then `RESTORE` with the map kept (deliver it unlocked to `productChest` if `settings.deliverOnCancel`) |
| **Plugin or ZenithProxy restart** | startup finds `task.json` | — | `RESUME` (§7) |

### 6.3 Eating policy

* Eat only at safe points. You cannot eat while holding the map (the map is selected) or with a container open.
* The best moment is `SERVICE_STOP`, which the bot reaches once per load anyway.
* Eat **before** a load if the hunger predicted for that load (exhaustion: sprinting 0.1 per meter, mining 0.005 per block, jumping 0.2) would take food to 7 or below. Otherwise eat when one item fits without waste.
* Prefer high-saturation food in `foodChest`: golden carrots give 6 food + 14.4 saturation. A whole build (~37 km sprinting, ~7 500 blocks mined) burns about 1 000 food points, roughly 50 golden carrots. That is less than one stack, but `foodReserve` triggers one refill on the way.
* **Eating never clicks a block.** Eating is a held right click, and ZenithProxy still traces the crosshair: a right click with a block in it clicks that block first. So while eating the bot looks where nothing clickable is in reach (down, the four sides, then up; levers, buttons, doors, chests, dispensers count as clickable).

### 6.4 Tool policy

* **Mending tool:** each XP point repairs 2 durability (`mending.json`, `repair_with_xp × 2`). Mending picks a random damaged equipped mending item. Keep armor unenchanted or undamaged so the XP goes to the tool.
  1. Walk to `xpBath` (feet in that block). Find the lever: the block at `xpBath`, else the one above it. If neither is a lever, see §6.2.
  2. Select a tool. The XP goes to damaged equipped mending items, and the main hand counts; the offhand holds the totem, so only the held tool mends. One visit mends every damaged mending kit tool (pickaxe, shovel, axe) in turn, the lever left on between them.
  3. If the lever's state is `powered=false`, right-click it (`BlockPlacer.use`) and wait until the chunk cache shows `powered=true`. If it already reads `powered=true`, leave it: a second click would turn it off.
  4. Stay until the tool is at full durability, or until 5 s pass with no gain; then the next tool. After the tools, the
     worn elytra if it is mending and damaged, with the food selected so every orb goes to it, until full or 5 s without
     gain.
  5. **Turn the lever off** (right-click until `powered=false`) before leaving. This also applies when mending is cut short: any `EMERGENCY` that makes the bot leave the bath first turns the lever off if it is in reach, and otherwise records `leverOn` in `task.json` so the "lever left on" need (§6.2) turns it off later.
  Always mend to full: the trip to the bath costs more than the bath.
* **Non-mending tool:** at `dumpChest`, put the worn tool back and take the one with the most durability. With `settings.spareTool = true` the bot carries one spare (1 slot fewer for blocks). It then swaps on the spot, and refetches at the next depot stop that passes `dumpChest`.
* **The trigger looks ahead** (§6.2), so a tool never runs out mid-load in normal operation.
* **Starting and stopping the xp bath** goes by its lever's powered state and the platform's `xpLeverInverted`: the bath runs while the lever is powered, or unpowered on an inverted machine. The bot clicks only while standing in the bath and waits for the lever to read the wanted state; before leaving it always switches the bath off. A bath read as running while the bot is not mending is stopped at once, wherever the bot is. The polarity is read from the agent's live config, not the task's copy, so a task accepted before the setting changed follows it too.

### 6.5 Safe spot

The lane, about 20 blocks south of the map's south edge. It is outside the sampled area, on the way to everything, and clear of the band.

### 6.6 Account swap (HANDOVER)

The website can swap the account the agent plays as (protocol/agent-api.md, Account). The account logged in gives a
running task back first, so that the next account finds everything in the stations (`build/machine/Handover.java`):

| step | does |
|---|---|
| stop | deselect, walk cancelled, the activity and service aborted (in `HOLD`, the hold is aborted) |
| map | the unlocked map goes into `productChest` (`mapHandedOver` in `task.json`); a locked map not delivered yet is delivered |
| blocks | the carried blocks go back by type into their restock chests (`dumpChest` for anything without one). Skipped when the swap comes before `DUMP_INVENTORY` ran: the blocks carried then are the account's own |
| restore | `RESTORE`: tools and food back, the account's own items back, modules restored, control unlocked |
| wait | `PAUSED(account swap)` until the swap is over and the next account is online |

A failing step is reported (`warning`) and skipped: the swap goes on. A disconnect during the handover ends it where it
is. Offline or with the module off, nothing is given back.

The next account resumes through `VALIDATE` and the whole `PREPARE`: it dumps its own items, takes the kit, and
`FETCH_MAP` takes the task's map (by its map id) from `productChest` instead of an empty map; `CREATE_MAP` is skipped
(the map exists) and the build goes on from the map bytes (§7). An account that logs in away from the platform (not in
the overworld, or more than 160 blocks from `dumpChest`) waits `PAUSED(account away from the platform)`, rechecked
every 30 s. A locked map delivered by the handover goes straight to `CLEANUP`.

## 7. Persistence and resume

`task.json`, written atomically on every state change and at least every 5 s while running. It holds:
* the task input (or its hash plus the input, so a restart does not need the website);
* `state`, `tripIndex`, `loadIndex`, `holdRow`;
* `mapId` (and the locked `productMapId` after `LOCK_MAP`);
* `verifiedTrips`, `defects`;
* the saved module settings and recorded original items (for `RESTORE`);
* counters for reporting.

`RESUME` after a restart, a disconnect or `PAUSED`:
1. Wait for online, in the overworld, alive.
2. If `task.json` says `leverOn`, add the "lever left on" need (§6.2). Check the invariants. Inventory: is the map in it? If not: death, map lost. Is the layout right? If not: go to the right station. Totem in the offhand?
3. Recompute the plan from the blueprint (deterministic).
4. **Progress comes from the map, not from `task.json`.** Wait for the full map packet: a new holder always gets the whole 128×128 first. Resume at the **first trip that has a pixel not matching the blueprint**, recorded defects excluded.
   * A crash rolls the world, the player and the map back to the last autosave together, so `task.json` can be trips ahead of the server. Trusting it left 1 400–1 700 wrong pixels in simulation. Reading the map left none (§12).
   * Restarting at an earlier trip is always valid: every later trip is redone in order.
   * If that trip's band is behind built rows (a rollback of several trips), the navigator has to cross the built area: mining and placing allowed.
5. Within the trip: if its loads were not all done, recompute them from the world and start at load 0. Columns already right cost nothing. If they were done, go straight to the lane and hold all of the trip's rows again.
6. Earlier phases are idempotent and restart from their beginning (`PREPARE` steps check before acting: chest already emptied, tool already equipped, map already created, `mapId` stored).

## 8. Time optimization

Measured with the simulator (§12) on a dithered 128×128 blueprint: 59 colors, 4-color palettes per 16×16 tile, random shades.

**Baseline: 3.45 h** of game time for one map, with these defaults:
* stations beside the lane just south of the map (layout A);
* `recycle = SCARCE` with ample stock (the default is now `ALL`, see the table);
* cost-aware heights;
* 20-tick holds.

What it does:
* 37.5 km walked;
* 21 400 blocks placed and 7 500 mined;
* 95 depot loads over 49 trips;
* 147 holds.

Walking (sprinting) takes ~57 % of the time, placing 26 %, mining 15 %; holds, chests and eating take the rest.

Decisions, measured against the baseline:

| decision | effect |
|---|---|
| **Cost-aware heights** (§5.1) instead of "lowest level first" | −17 % (lowest-first: 4.13 h, 17 700 breaks instead of 7 500) |
| `recycle = SCARCE` instead of mining every dead column | −19 % (`ALL`: 4.27 h, 21 100 breaks). Not the default: it needs an ample depot, and with one chest per item the filler runs out (§5.3) |
| **Stations beside the lane just south of the map** (layout A) instead of west of the map | −3 % (west: 3.56 h) |
| Waiting services for the depot stop (coalescing) | no measurable effect with layout A, since every service station is already on the path. With stations elsewhere it saves the detours |
| **Recommended: 2 shulker boxes as palettes** (`settings.shulkers = 2`) | **−14 %** (2.98 h): one load per trip instead of ~2, 26 km walked instead of 37.5. 4 boxes are slower (−10 %): handling time outweighs the few loads saved |
| **Recommended: sprint-jump on walks over 20 m** | **−8 %** (3.16 h): ~7.1 m/s instead of 5.6, for about 50 % more hunger, which the food chest covers |
| Shulkers + sprint-jump together | **−19 % (2.79 h)** |
| Supply look-ahead (§6.2) under a tight stock | 4.3 h instead of 8.3–9.1 h |
| Up-front stock check (§4.1 `PLAN`) under a tight stock | 4.3 h instead of 5.0 h |

How the shulker palettes work:
* At the depot, the bot fills the boxes with the next load's colors.
* At the band, it places a box on fresh ground south of the band, takes what the slice needs, breaks it and picks it up.
* A placed box is a block inside the map area. That is harmless because no hold happens until it is picked up again, and `AUDIT` checks the cell.
* Each use costs about 4 s.

Further levers not simulated:
* **Tools for slow blocks:** planks take 3 s with a pickaxe, against 2 ticks for stone-type blocks. Pick fast-mining blocks per color (map-color-table.md), or carry an axe or shears.
* **Withdraw exactly** per load, plus 2 per type when slots allow (implemented in the simulator; it keeps `AUDIT` fixes from forcing depot trips).

## 9. Reporting to the website (proposal, protocol 1 compatible)

To be added to `protocol/agent-api.md` together with the task routes (CLAUDE.md rule 5: spec and both sides in one commit):

* `status.task`:
  ```json
  {"id", "state", "trip", "trips", "load", "loads", "holdRow",
   "pixelsVerified", "defects", "mapId", "paused": null | {"reason", "item"?}}
  ```
* `event: task`: `{id, kind: "done" | "failed" | "paused" | "resumed" | "warning" | "defect", reason, detail}`.
* `status.inventory`: block counts by item, tool durability, food count, totem present. The scheduler (CLAUDE.md "Scheduling") uses this to send supply tasks before a `PAUSED(supply)` happens.

## 10. Requirements on the scheduler

* **A running build reserves more than its cell:**
  * the cell (the sampled area's columns 0..127);
  * row −1, the strip just north of the cell, which is the **south row of the cell to the north**;
  * the lane: column `centerX`, through 128 rows of the **cell to the south**.
  
  So the cells directly north and south of a running build cannot be built at the same time. Cells east and west of it can.
* **Stations** (all chests, the cartography table, the xp bath) must lie outside the sampled area of every build that uses them, and outside its lane.
* **One copy of a map per id:** never give two agents the same map item.

## 11. Open decisions

1. **2b2t specifics not yet tested:**
   * whether its server loads chunks for map updates 108–128 blocks from the holder, as vanilla does (map-updates.md §5);
   * whether its anticheat allows the placement and break rate the edit policy assumes.
   
   Test both on a scratch map before the first real build.

## 12. Simulation results

```bash
python3 -I doc/tools/statemachine_sim.py suite --seeds 3     # every scenario, in parallel
python3 -I doc/tools/statemachine_sim.py one crash_rollback@hold 1
python3 -I doc/tools/statemachine_sim.py regress             # each fix switched off under its fault
python3 -I doc/tools/statemachine_sim.py compare             # time experiments (§8)
```

**What the model enforces:**
* The bot does **one action at a time**, so it cannot walk for food and for placement at once.
* Every action takes time and has physical preconditions:
  * chests within 4.5 blocks;
  * no eating with a container open or while holding the map;
  * the map selected only on the standing block during `HOLD`;
  * no walking with the map selected;
  * no clicked face above the eyes.
* The server runs the real map update (`SimMap`: the verified `MapItem.update`, any player column). It also tracks:
  * world columns, chests and dropped items (5-minute despawn);
  * the saved selected slot, which rejoins with the player;
  * autosaves every 5 minutes, which a crash rolls the world, the player and the map back to.
* Only `task.json` survives a ZenithProxy restart.
* Faults arrive at random times, or at the first moment a given context holds: `kind@hold`, `@container`, `@edit`, `@mend`, `@CREATE_MAP`, `@LOCK_MAP`, `@DELIVER`.
* A supplier plays the website, answering supply requests 10–30 minutes later.

**Checks at the end:**
* the product chest holds a locked map whose 16 384 bytes equal the blueprint;
* no invariant was broken;
* the lever is off;
* the control lock is released;
* the module settings are restored;
* the task ended `DONE` (or `CANCELLED` when cancelled), not stuck.

**Result: 56 scenarios × 3 seeds, all passing.** They cover:
* every single fault: disconnect, graceful server restart, crash with rollback, ZenithProxy restart, death, totem pop, mob attack, player attack, player trying to take control, food chest empty, a restock chest empty, xp bath empty, lever missing, 2 % rejected placements, enderman, setback, AutoEat taking the hand, TPS drop to 11, cancel, missing cartography table or glass pane, full product chest, inventory flooded with junk, non-mending tool, tight stock (60 per color, below the peak need), slow-mining blocks;
* 26 faults aimed at the worst moment: during a hold, a chest operation, mending, editing, `CREATE_MAP`, `LOCK_MAP` or `DELIVER`;
* every fault at once.

Faults cost 0–10 % extra time, and a tight stock 23 %. No run produced a wrong pixel.

**Flaws the simulation found, now fixed above:**

| flaw | how it showed | fix |
|---|---|---|
| Layers `G+1..G+3` need a placement face above the eyes | physics violation on the first trip | layers `G−1..G+2`, digging the ground layer (§5.3, build-paradigm §4.1) |
| Resume trusted `task.json` | after a crash rollback: 1 536–1 792 wrong pixels in the locked map | progress from the map bytes (§7) |
| `LOCK_MAP` after a rollback locked an older, unfinished map | crash at `DELIVER`: 81–269 wrong pixels | lock only right after a `FINAL_VERIFY` in the same session (§4.1) |
| Holds timed by wall clock | TPS 11: 3 permanent defects | count server ticks with the map confirmed selected (§5.5) |
| Supply discovered only when out | tight stock: 8–9 h, hours paused | stock check at `PLAN` from a dry run of this executor + look-ahead requests (§4.1, §6.2) |
| Scarce colors buried as supports, dead columns skipped | tight stock never finished | supports from filler first; every dead column mined back (`recycle = ALL`, §5.3) |
| Heights chosen lowest-first | +20 % time | cost-aware heights (§5.1) |

**Limits of the model:**
* Walking is a straight line at sprint speed. Pathing over the uneven band, and across built rows after a long rollback, is left to the navigator.
* Times per action are estimates: place 0.15 s, break 0.25 s, chest 0.6 s + 0.15 s per stack.
* Columns are modeled as height + top block. Hidden supports keep no identity, so recovered supports count as filler.
* Mobs, players and enderman are coarse events.
* 2b2t's own server behavior is not modeled (§11).

## 13. Elytra bounce

Walking is most of a trip's time, and the platform is flat. So a walk whose goal is far starts with an elytra
sprint-jump bounce (`navigate/bounce`, no rockets), which parks when 3 blocks of runway are left (a fixed distance, whatever the speed), the runway ending 3 blocks short of the goal; the walker then walks the
rest, block-precise. `Walker.flight` is asked at the start of every walk and again every second on the way, so a walk that starts where the straight line is blocked (between the restock chests) bounces once it is out in the open; the build's `ElytraTravel` answers it while a
task works (`SURVEY` through `CLEANUP`, never while paused or restoring). A walk to pick up drops (`COLLECT`'s walks and
the walk back to a death position) keeps its last 8 blocks on foot (`Walker.walkTo` with `onFoot`, `Collector.ON_FOOT`),
since a bounce slides past what it came for: the hook aims the bounce that far short of the drop and measures the rules
below to that point, so a far drop is bounced toward and the last stretch walked, a near one walked all the way. It
bounces only when:

* agent config `engine.elytraBounce` is on (default);
* the bot stands on the ground at a whole-block height, out of water, no container open, food above 6 (a sprint needs it);
* the worn elytra has durability for the trip plus 10 (a glide wears about 1 a second);
* the straight line to the goal has at least 12 blocks of runway (so chest to chest in the stock area bounces too): every column the bot's box crosses has a full plain
  floor block (friction and jump factor of stone, no fluid) at the start's floor height and three blocks of air above.

The bounce: forward and sprint held, jump on the ground, and in the air a fresh jump press (released for a tick first) to
start the glide; pitch fixed at 72.65. The server ends the glide when the bot lands, and the bot learns it D ticks
later (measured every bounce). A tick flown after that without a glide is a plain air tick (0.91 drag against 0.99) and
costs as much speed as the rest of the bounce, so while the glide still runs jump is pressed and released on alternate
ticks, phased so a fresh press falls on the tick the glide ends and restarts it at once. With D of 2 or less (no
latency) one air tick per bounce is unavoidable. Bounce lab, 1500 m: about 79 km/h on localhost, 148 km/h (best 2 s;
130 average) at 50, 100 and 200 ms ping, flagless on Grim. The runway ahead is re-read every tick as chunks load, and the bot parks (no keys,
pitch 90) once what is left is about what it needs to stop: the rest of the air, the server's glide end (measured), ground
friction. A bump, a drop off the floor or a stall parks it early. Wherever it stops, the walk goes on from there.

Grim: the glide starts only on a jump edge in the air (ElytraB, ElytraF); the jump tick sprints, so its impulse is the
one Grim predicts; no sprint is started in the air. The elytra is worn the whole task, so a bounce clicks nothing; at
`EQUIP`, `RESTORE` and a swap it goes on and off only while the bot stands still, not sprinting, with no keys held
(MultiActionsC), one shift-click at a time (never cursor sequences).
