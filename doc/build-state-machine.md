# Agent build state machine (design)

Status: design for the plugin (`plugin/`), to be implemented by other agents. It drives **one ZenithProxy bot through one map-art task**, from receiving the blueprint to putting the locked map in the product chest. It runs the build paradigm in [build-paradigm.md](build-paradigm.md) (trailing-edge finalization in 3 layers) and depends on [map-updates.md](map-updates.md) and [map-colors.md](map-colors.md).

Every ZenithProxy fact below was checked on the `26.3.0` branch, and every Minecraft fact on the 26.3 jar. Class names are given so implementers can find them.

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

---

## 1. Task input

| field | meaning | validated at `VALIDATE` |
|---|---|---|
| `taskId` | id from the website | |
| `blueprint` | 16384 packed bytes (`colorId·4 + shade`, shade 0 = LOW, 1 = NORMAL, 2 = HIGH), indexed `x + 128·y` | no shade 3 (LOWEST); no color 0; WATER (12) only with HIGH (build-paradigm §9) |
| `palette` | for each color id used: the block item that gives it (e.g. `12 → ...`, `28 → red_concrete`) | the item's block really maps to that color (map-color-table.md), and is not state-dependent unless the rule is handled (§5.3) |
| `platform` | map cell `(a, b)` and the ground surface `G`: the map covers X `[128a−64, 128a+63]`, Z `[128b−64, 128b+63]` | overworld; ground at `G` is walkable and breakable-free of bedrock up to `G+3` |
| `restockChests` | position of the one chest per item: every palette block, `filler` (any non-`NONE` block; usually the same as a cheap palette block), `minecraft:map` (empty map), `minecraft:glass_pane` | all chests reachable; **none inside the sampled area** (§10) |
| `dumpChest` | where the bot's original items go, and where pickaxes (and other tools) and totems come from | |
| `foodChest` | unlimited food | |
| `productChest` | where the locked map goes | |
| `cartographyTable` | position of a cartography table. **Not in the original list, but locking needs one** (vanilla has no other way to lock a map). If absent: take a `cartography_table` item from a restock chest, place it beside the product chest, use it, mine it back. | |
| `xpBath` | the block the bot stands in (feet) to be mended. The bath's **lever** is in that block or the block above it. While the lever is on, XP bottles are thrown and are guaranteed to break on the bot; turning it off stops them | a lever is at `xpBath` or `xpBath + (0,1,0)` (checked when the bot first arrives, since the chunk may not be loaded at `VALIDATE`) |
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
| hotbar 0 | pickaxe. Optional tools (axe, shovel, shears) go in hotbar 1–3 if `settings.tools` lists them (§8.4) |
| hotbar 7 | food, one stack |
| hotbar 8 | **the map** (the task's `map_id`) |
| the other 33 slots | blocks (minus one per optional tool or spare carried) |

Invariants. The machine checks them every tick, and breaking one is an event (§6).

* **I1, hold discipline:** the map slot is selected **only** in state `HOLD`, and only while the bot's server position is the planned standing block. Anywhere else, any selection of hotbar 8 is undone the same tick (select hotbar 0). An update at an unplanned position rewrites finished pixels, and that cannot be repaired (build-paradigm §6).
* **I2, one map:** exactly one item with the task's `map_id`, always in hotbar 8. A copy anywhere else (another player, an item frame) also updates the map when held.
* **I3, control locked:** from `PREPARE` until `RESTORE`, no player is the controlling player (§6.1).
* **I4, tool never breaks:** tool durability stays above `settings.toolReserve` (default 10). A non-mending tool is swapped before then; a mending tool is mended.
* **I5, sprint stays possible:** food stays above 6. Sprinting needs food > 6, and walking dominates the build time.
* **I6, the machine owns movement:** while running (not `PAUSED`), it submits an `InputRequest` every bot tick at `Walker.INPUT_PRIORITY` (8000), the walk's input or "stand still". That way `AntiAFK` (5000) and `SpawnPatrol` never move the bot off a standing block.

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
        TO_LANE --> HOLD
        HOLD --> HOLD: next standing row
        HOLD --> VERIFY: last row
        VERIFY --> NEXT_TRIP: all pixels of the trip match
        VERIFY --> TO_LANE: mismatch, world fine: re-hold
        VERIFY --> SERVICE_STOP: mismatch traced to the band
    }
    BUILD --> FINAL_VERIFY: no trips left
    FINAL_VERIFY --> LOCK_MAP
    LOCK_MAP --> DELIVER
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
| `PREPARE.GUARD_MODULES` | saves and changes ZenithProxy modules for the task: `AutoMend` off (it would move the pickaxe into the offhand and take the totem's place); `AutoEat` on with `hungerThreshold = 6` as an emergency net only (the machine eats on its own schedule, §6.3); `AutoTotem` on; `AutoRespawn` on; `AntiAFK` left on (I6 keeps it idle while running, and it keeps 2b2t's AFK kick away while `PAUSED`) | |
| `PREPARE.DUMP_INVENTORY` | walks to `dumpChest` and deposits everything not part of the layout (§3). Records what it deposited (for `RESTORE`) | dump chest full → `FAILED` |
| `PREPARE.EQUIP` | from `dumpChest`: pickaxe (and listed tools) with the most durability, a totem into the offhand. From `foodChest`: one stack of food | none available → `FAILED` |
| `PREPARE.FETCH_MAP` | one `minecraft:map` from its restock chest into hotbar 8 | out → `PAUSED(supply: map)` |
| `PREPARE.PLAN` | runs BuildPlanner (§5.1), or reloads a saved plan on resume | |
| `PREPARE.CREATE_MAP` | walks to the lane's first standing block (inside the cell), selects hotbar 8 and uses the empty map, then deselects at once. Records the new `map_id` from the item's `map_id` component and waits for its first `ClientboundMapItemDataPacket` | not overworld or not inside the cell → abort (the map would bind elsewhere) |
| `BUILD` | the trip loop (§5) | |
| `FINAL_VERIFY` | all 16384 bytes in MapView equal the blueprint | mismatches → recorded as defects (§5.7); continue or `FAILED` per `settings.onDefect` |
| `LOCK_MAP` | takes 1 glass pane from its chest. Opens the cartography table, puts map + pane in, takes the result (a **new** `map_id`, locked; the old item is consumed, `CartographyTableMenu`). Places and removes the table if it had to bring one | no pane → `PAUSED(supply: glass_pane)` |
| `DELIVER` | puts the locked map in `productChest` and checks it arrived | chest full → `PAUSED(product chest full)` |
| `CLEANUP` | per `settings.cleanup`: `LEAVE` (fastest) or `RECOVER` (mines the platform's remaining blocks and returns them to their chests by type) | |
| `RESTORE` | returns tools and spare food to `dumpChest`/`foodChest`, takes back the recorded original items if `settings.restoreInventory`, restores the module settings, turns ControlLock off | |
| `DONE` / `FAILED` | reports to the website (§9). `FAILED` always runs `RESTORE` first | |

## 5. The build loop in detail

### 5.1 The plan

`BuildPlanner` (a port of `plan_adaptive`) turns the blueprint into trips. Each trip has:
* `rows`: its standing rows `k … k+m−1`;
* `req`: the static world the trip needs, as `position → (surface height, map color or ANY)`.

`inventory_plan` then splits a trip's edits into **loads** that fit the 33 block slots, ordered along the arc.

The plan is deterministic, so it is recomputed on resume rather than stored (only the trip and load index are stored). Edits themselves are **not** taken from the plan: they are computed at the band from the world as it actually is (§5.4). The plan's edit counts are only estimates, used for withdrawals and for scheduling services.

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

* **Order along the band:** a load covers one contiguous arc segment. The bot walks along the **south side** of it, where the ground is clear: rows south of the band have not been built yet. Within the segment it works **north to south**, so it never has to reach past or stand on blocks it just placed. Loads alternate west and east of the lane to keep depot legs short.
* **Per column:** compare the current surface with the requirement `(h, color)`.
  1. Mine from the top down until the surface is below `h`, or until the block at `h` is the one wanted.
  2. Place supports bottom-up up to `h−1`. Any non-`NONE` block will do, and **recycled blocks come first**: mined color blocks are used as supports and references before `filler` from the depot.
  3. Place the color block last.
  * For `ANY` (reference) columns, just add or remove blocks until the surface is at `h`.
* **Place against the face below:** every placement clicks the **UP face of the block underneath**. This keeps logs upright (`axis=y`, the "top" map color, map-color-table.md §3) and slabs as bottom slabs. It also means gravity blocks (sand, gravel, concrete powder) are always placed on support.
* **Never place** a block whose map color is `NONE` (glass, panes, torches...). The map looks straight through it, so it does not count as height.
* **Mining dead columns (recycling):** a column no later standing row needs is "dead". `settings.recycle`:
  * `SCARCE` (default): mine it only if its blocks are needed. That is the case when the depot's stock of that type plus what the bot carries is short of the type's remaining plan demand.
  * `ALL`: always mine.
  * `NONE`: never mine; the depot then needs about 16 000+ blocks.
  Dead columns are harmless where they stand: they are north of the band, outside every later update disc.
* **Collecting drops:** the pickup box is the player's hitbox grown by 1 / 0.5 / 1 blocks (`Player.aiStep`), so drops 4 blocks away are not collected. After a segment's mining, `COLLECT` walks over every item entity in the segment that the entity cache shows, nearest first, then returns. Drops despawn after 5 minutes. Skip `COLLECT` for drops of types the plan no longer needs.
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
4. Hold for `settings.holdTicks` **server** ticks (default 20; 16 are needed so that `step & 15` sweeps every column, and the simulator shows 8 leaves wrong pixels). Convert to client ticks using the TickClock TPS estimate. On 2b2t the server runs slower than 20 TPS.
5. Select hotbar 0, step one block south and repeat.

Abort `HOLD`, selecting hotbar 0 first, on:
* a position change or setback;
* damage;
* a service emergency (§6);
* a disconnect.

Holding again later is safe as long as the band has not changed: in a static world every rewrite gives the same byte. So after an abort, re-hold from the aborted row. After a long absence (the bot left the lane, or was disconnected), go back through `AUDIT` of the whole trip first.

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

## 6. Events and service needs (interrupts)

The service layer keeps a set of **needs**, each with a priority. At each safe point the machine handles the highest-priority need due; otherwise it continues.

Safe points:
* between two column edits;
* between loads (the depot);
* between holds.

`HOLD` can only be interrupted by `EMERGENCY` needs. `CREATE_MAP`, `LOCK_MAP` and container operations finish their current atomic step first.

| priority | class |
|---|---|
| 0 | `EMERGENCY`: life, control, map at risk. Interrupts anything, including `HOLD` |
| 1 | `DUE_NOW`: must happen before the next action |
| 2 | `DUE_AT_DEPOT`: done at the next `SERVICE_STOP` (the cheap moment, §8.3) |

### 6.1 Player connects (control lock)

* **Mechanism, ZenithProxy 26.3:** `SLoginFinishedOutgoingHandler` logs a whitelisted player in as `CONTROLLER_OR_SPECTATOR`. It tries `tryControllerLogin` (a CAS on `Proxy.getCurrentPlayer()`) first when `server.preferLoginAsController`, then `trySpectatorLogin`. A spectator can also take control with the `swap` command (`SpectatorSwapCommand` → `ServerSession.transferToControllingPlayer`).
* **ControlLock:**
  * **Mixin 1** on `SLoginFinishedOutgoingHandler.tryControllerLogin` returns `false` while locked. A `CONTROLLER_OR_SPECTATOR` login then falls through to spectator. A login that explicitly asks for `CONTROLLER` (ZenithProxy transfer cookie) is refused with ZenithProxy's own "Someone is already controlling the player" message.
  * **Mixin 2** on `ServerSession.transferToControllingPlayer` cancels it while locked and sends the spectator a chat line ("MapArtist task <id> is running; control is locked").
  * While locked, `server.spectator.allowSpectator` is forced to `true` (saved and restored by ModuleGuard). Otherwise the fallback would disconnect the player instead of making them a spectator.
  * At lock time, a controller who is already connected is moved with `transferToSpectator()`.
* **Releasing:** the lock is released only by `RESTORE`, by `DELETE /v1/task`, or by a website "release control" action. There is no in-game way to release it (rule 3: no ZenithProxy commands).
* Spectator connects and disconnects (`SpectatorConnectedEvent`, `SpectatorDisconnectedEvent`) are only reported.

### 6.2 Event table

| event / need | detection | class | handling, then resume |
|---|---|---|---|
| **Hungry** | `food ≤ 20 − nutrition(food item)` (eating does not waste food) or predicted `food` after the next load `≤ 7` | `DUE_AT_DEPOT` | at `SERVICE_STOP`: eat until the rule no longer holds (§6.3) |
| **Very hungry** | `food ≤ 7` (sprint stops below 7) | `DUE_NOW` | stop at the next safe point, eat |
| **Out of food in the inventory** | the food slot is empty, or below `settings.foodReserve` items | `DUE_AT_DEPOT` (`DUE_NOW` if hungry) | go to `foodChest`, refill one stack |
| **Food chest empty** | ContainerService finds no food | — | keep working while `food > 7` (send `event: task warning`). At `food ≤ 7`: `PAUSED(supply: food)` at a safe spot near the food chest; recheck every 30 s. ZenithProxy `AutoEat` can still eat anything left |
| **Tool low, mending** | `durability − need(next load) < toolReserve`, where `need = blocks to mine × 1/(unbreaking+1)` | `DUE_AT_DEPOT` | §6.4 xp bath |
| **Tool low, no mending** | same test | `DUE_AT_DEPOT` | §6.4 swap at `dumpChest` |
| **Tool critical** | `durability ≤ toolReserve` during `EDIT` | `DUE_NOW` | stop mining. Mending: xp bath. Otherwise: swap. Then return to the same column |
| **Tool missing** | not in hotbar 0 (broke, dropped) | `DUE_NOW` | fetch one from `dumpChest` |
| **XP bath gives nothing** | lever on, no durability gain for 5 s | — | turn the lever off. If a non-mending or spare tool is in `dumpChest`, swap; otherwise `PAUSED(xp bath empty)` |
| **XP bath lever missing** | no lever at `xpBath` or the block above | — | warn; treat like an empty bath |
| **Lever left on** | the lever at `xpBath` is `powered=true` while the bot is not mending (after an abort, a disconnect or a restart) | `DUE_NOW` when the bot is within reach, else `DUE_AT_DEPOT` | walk there and turn it off. Bottles thrown at an empty spot are wasted |
| **Need blocks** | the load's withdrawal (§5.2) | normal flow | `RESTOCK` |
| **Restock chest empty** for a type | ContainerService | — | if the shortage only affects later loads, continue and warn. If this load needs it: first try recycling (mine dead columns of that type, if any exist and `recycle ≠ NONE`). Otherwise `PAUSED(supply: <item>)`, report, recheck every 30 s |
| **Inventory full** | no free slot while mining, or the predicted peak `> 33` | `DUE_NOW` | finish the column, then go to the depot: deposit by type into the restock chests |
| **Restock chest full** (deposit) | ContainerService | — | deposit into `dumpChest` instead; warn |
| **Totem popped** | `TotemPopEvent` | `EMERGENCY` | AutoTotem refills from a spare if carried. If the offhand is still empty (`NoTotemsEvent`), abort `HOLD` and go to `dumpChest` for a totem (this need goes before everything else) |
| **Low health** | `health ≤ settings.healthLow` (default 10) | `EMERGENCY` | abort `HOLD`; move away from the threat (§6.5); eat to full saturation to regenerate; resume when `health ≥ 16` |
| **Attacked by a mob** | damage without a player attacker | `EMERGENCY` | if `settings.weapon` is set and ZenithProxy `KillAura` is allowed, let KillAura kill it. Otherwise move 10 blocks away along the lane, wait 10 s, come back. Report repeated attacks (the platform should be lit or fenced) |
| **Attacked by a player** | `ServerPlayerAttackedUsEvent` | `EMERGENCY` | per `settings.onPlayerAttack`: `DISCONNECT` (default on 2b2t: let ZenithProxy disconnect, then `PAUSED`, resume on reconnect) or `FLEE` |
| **Stranger in visual range** | `VisualRangeEnterEvent` | report | per `settings.onStranger`: `IGNORE` (default) / `PAUSE` / `DISCONNECT` |
| **Death** | `ClientDeathEvent` | `EMERGENCY` | ZenithProxy `AutoRespawn` respawns. Note the death position: every item is there, **including the map**. Run `RECOVER_DROPS`: re-equip from `dumpChest`/`foodChest`, walk back, collect within the 5-minute despawn time, map first. If the map is recovered, re-audit the current trip and resume. If not: **map lost** |
| **Map lost** | no item with `map_id` in the inventory, and not recoverable | fatal for this map | per `settings.onMapLost`: `RESTART` (default: new empty map, `CREATE_MAP`, trip 0; the band that is still standing helps `AUDIT`) or `FAIL`. A map item with a given id cannot be remade in survival |
| **Map moved** | the map is not in hotbar 8 (AutoEat or another module swapped it) | `DUE_NOW` | move it back before any `HOLD` |
| **Map selected outside `HOLD`** | I1 check | `EMERGENCY` | select hotbar 0 the same tick, log who did it (the input owner) |
| **Position setback during `HOLD`** | a teleport packet | abort hold | re-check the position, re-hold the row |
| **Disconnect** (kick, network, server restart, manual) | `ClientDisconnectEvent` | — | `PAUSED(offline)`. Store the state (§7). ZenithProxy's `AutoReconnect` handles reconnecting; on `ClientOnlineEvent`, `RESUME` (§7). After a manual disconnect, wait for a manual reconnect |
| **Queue** (2b2t) | `QueueStartEvent` … `QueueCompleteEvent` | — | stay `PAUSED`, report the queue position |
| **Server restarting soon** | `ServerRestartingEvent` | `DUE_NOW` | finish or abort the current hold, then wait in place (nothing is lost) |
| **Chunk not loaded at the band** | WorldView has no chunk for a column the bot reached | — | wait for it (up to 10 s), then continue |
| **Cancel** | `DELETE /v1/task` | `EMERGENCY` | deselect the map, then `RESTORE` with the map kept (deliver it unlocked to `productChest` if `settings.deliverOnCancel`) |
| **Plugin or ZenithProxy restart** | startup finds `task.json` | — | `RESUME` (§7) |

### 6.3 Eating policy

* Eat only at safe points. You cannot eat while holding the map (the map is selected) or with a container open.
* The best moment is `SERVICE_STOP`, which the bot reaches once per load anyway.
* Eat **before** a load if the hunger predicted for that load (exhaustion: sprinting 0.1 per meter, mining 0.005 per block, jumping 0.2) would take food to 7 or below. Otherwise eat when one item fits without waste.
* Prefer high-saturation food in `foodChest`: golden carrots give 6 food + 14.4 saturation. A whole build (~18 000 m sprinting, ~26 000 blocks mined) burns about 450 food points, roughly 25 golden carrots, so one stack is enough.

### 6.4 Tool policy

* **Mending tool:** each XP point repairs 2 durability (`mending.json`, `repair_with_xp × 2`). Mending picks a random damaged equipped mending item. Keep armor unenchanted or undamaged so the XP goes to the tool.
  1. Walk to `xpBath` (feet in that block). Find the lever: the block at `xpBath`, else the one above it. If neither is a lever, see §6.2.
  2. Select the tool (hotbar 0). The XP goes to damaged equipped mending items, and the main hand counts.
  3. If the lever's state is `powered=false`, right-click it (`BlockPlacer.use`) and wait until the chunk cache shows `powered=true`. If it already reads `powered=true`, leave it: a second click would turn it off.
  4. Stay until the tool is at full durability, or until 5 s pass with no gain.
  5. **Turn the lever off** (right-click until `powered=false`) before leaving. This also applies when mending is cut short: any `EMERGENCY` that makes the bot leave the bath first turns the lever off if it is in reach, and otherwise records `leverOn` in `task.json` so the "lever left on" need (§6.2) turns it off later.
  Always mend to full: the trip to the bath costs more than the bath.
* **Non-mending tool:** at `dumpChest`, put the worn tool back and take the one with the most durability. With `settings.spareTool = true` the bot carries one spare (1 slot fewer for blocks). It then swaps on the spot, and refetches at the next depot stop that passes `dumpChest`.
* **The trigger looks ahead** (§6.2), so a tool never runs out mid-load in normal operation.

### 6.5 Safe spot

The lane, about 20 blocks south of the map's south edge. It is outside the sampled area, on the way to everything, and clear of the band.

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
4. If the state was in `BUILD`: restart the **current trip** at its current load with `AUDIT` of every load already done in the trip. The world is the truth; the stored progress only says where to look. Holds already done in the trip are redone: holding again is safe and cheap.
5. Earlier phases are idempotent and restart from their beginning (`PREPARE` steps check before acting: chest already emptied, tool already equipped, map already created, `mapId` stored).

## 8. Time optimization

Where the time goes, from simulations of a random-color build (build-paradigm §5, §7–8):
* ~26 000 placements and as many breaks;
* 50 trips × (2 × ~120 m band ↔ lane + ~130 m along the arc), about 18 000 m of walking;
* 1–3 depot loads per trip for typical art;
* 147 holds of 1 s each.

Decisions, in order of payoff:

1. **The planner:** adaptive heights, and trips as long as the static-world constraint allows (`plan_adaptive`). This already cuts trips from 62 to 50 and placements from 40 000 to 26 000 compared with the fixed-anchor plan.
2. **Recycle only what is scarce** (`recycle = SCARCE`). Mining a dead column only pays when its blocks are short. If the depot is well stocked, the ~10 000+ dead-column breaks are skipped entirely. The cost: blocks stay on the platform until `CLEANUP`, which can be done later by a low-priority task.
3. **Coalesce services at the depot.** Every need that can wait (eat, refill food, swap or mend the tool, deposit) waits for the next `SERVICE_STOP`, which the bot passes once per load anyway. Look-ahead thresholds (§6.2) make sure nothing runs out before then.
   * Place the depot, food chest, dump chest and xp bath **together, beside the lane just south of the map** (outside the sampled area). The bot passes them on every trip between band and lane, so a service costs a few seconds instead of a detour.
4. **Tools and block choice:** mining time depends heavily on the block and tool.
   * With a pickaxe only, planks (hardness 2) take 3 s each and wool 1.2 s, against 2 ticks for stone-type blocks with a netherite Efficiency V pickaxe.
   * The palette should pick, for each color, the candidate block that mines fastest with the carried tools (map-color-table.md lists every block per color): concrete and terracotta over wool and wood wherever the color allows.
   * Where a color needs wood or wool, carrying an axe or shears (`settings.tools`) costs one block slot each and pays for itself after a few dozen blocks.
5. **Sprint everywhere** (keep `food > 7`, I5) and plan walks along the arc as one sweep per load, alternating sides of the lane.
6. **Hold for the right length:** 20 server ticks, converted using the TPS estimate (§5.5). Do not hold for a fixed wall-clock time: on a lagging server that is too short, and on a fast one it wastes time.
7. **Verify once per trip**, not once per row. MapView fills itself while the bot walks; a re-hold is cheap (the bot is already on the lane).
8. **Withdraw exactly** what each load needs, plus a margin of 2 per type when slots allow. That way an `AUDIT` fix seldom costs an extra depot trip.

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

1. **Where the planner runs.** CLAUDE.md rule 6 puts "all planning" in the website. The trip plan is single-map execution logic, deterministic from the blueprint, and needed again on every resume. This design runs it in the agent (`PREPARE.PLAN`). The alternative: the website runs it and sends the plan in the task, and the agent only splits loads.
2. **Cartography table:** a fixed station (simplest), or carried and placed per task (one restock chest more).
3. **2b2t specifics not yet tested:**
   * whether its server loads chunks for map updates 108–128 blocks from the holder, as vanilla does (map-updates.md §5);
   * whether its anticheat allows the placement and break rate the edit policy assumes.
   
   Test both on a scratch map before the first real build.
