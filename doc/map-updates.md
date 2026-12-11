# Map binding and updating (Minecraft Java 26.3)

Source: decompiled Minecraft Java 26.3 (`minecraft-merged.jar`, Mojang names, Vineflower 1.12.0). Every claim cites a class and method. Notation: `s` = `data.scale` (0..4), `S = 1 << s` (blocks per pixel), `r` = update radius in pixels. Java `/` on ints truncates toward zero; this matters in a few places, which are flagged.

Secondary check: minecraft.wiki "Map". It agrees where it says anything, and is silent on dithering, column stepping, and chunk loading.

Companion notes: [map-colors.md](map-colors.md) (how a pixel's color is computed) and [map-color-table.md](map-color-table.md).

## Summary

* **Binding.** A new map is always scale 0. It is centered on a fixed 128·2^s grid anchored at −64: it covers `[128a−64, 128a+63]` in X and in Z, for the grid cell `a` the player stands in. It is also bound to the current dimension. Zooming out makes a new, **blank** map on the enclosing coarser cell.
* **Who updates.** Only the server, only while a player holds the unlocked map in the **main hand (selected slot) or offhand**, and only in the map's dimension. Item frames never update a map; they only show the shared data.
* **The two radii.** Let `r = 128 / 2^s` pixels (halved in the Nether), which is always 128 blocks (64 in the Nether). `d²` is the squared pixel distance from the player's pixel.
  * **Inner disc, `d² ≤ (r−2)²`:** every pixel is (re)computed and written.
  * **Ring, `(r−2)² < d² < r²`:** only pixels with odd `(imgX + imgY)` are written. The even half of this 2-pixel ring is never touched, which makes the checkered fringe.
  * **Outside, `d² ≥ r²`:** never written.
  * In blocks, the inner disc is 126 / 124 / 120 / 112 / 96 blocks for scales 0..4, and the outer edge is always 128.
* **Time stepping.** On each tick only every 16th column (`imgX & 15 == step & 15`) is processed, plus the next column after any column that actually changed a pixel. A static area is fully refreshed every 16 ticks; new terrain sweeps east in a single tick.
* **Edge behavior.** A pixel's shade depends on the height of the pixel north of it. That north pixel is always **sampled fresh in the same pass**, even when it lies outside the radius, in the unwritten half of the ring, or one row north of the map. So written pixels always get correct shading. A pixel that is *not* written keeps its old byte, so it can show a stale shade or color until the player comes close enough. Row 0 is shaded against the blocks just north of the map.
* **Chunks.** In vanilla, the map synchronously loads (or generates) every chunk it samples. Forks may differ.

---

## 1. Binding

### 1.1 Using an empty map
`EmptyMapItem.use` runs on the server only (`level instanceof ServerLevel`; the client just returns SUCCESS). It consumes one empty map and calls:

```java
MapItem.create(serverLevel, player.getBlockX(), player.getBlockZ(), (byte)0, /*trackPosition*/true, /*unlimitedTracking*/false)
```

`MapItem.create` → `applyNewSavedData` → `createNewSavedData`:
- `MapItemSavedData.createFresh(x, z, scale, tracking, unlimited, level.dimension())`
- `MapId id = level.getFreeMapId()`, then `level.setMapData(id, data)`, and the stack gets `DataComponents.MAP_ID = id`.

So a fresh map is always scale 0, tracks position, has limited tracking, is unlocked, and is bound to the player's current dimension.

### 1.2 Grid snapping (`MapItemSavedData.createFresh`)
```java
int size  = 128 * (1 << scale);
int areaX = Mth.floor((originX + 64.0) / size);
int areaZ = Mth.floor((originY + 64.0) / size);   // originY is the Z coord
int x = areaX * size + size / 2 - 64;             // centerX
int z = areaZ * size + size / 2 - 64;             // centerZ
```
This gives `centerX = a*size + 64*(S-1)`. The map covers world X in `[a*size - 64, a*size - 64 + size - 1]`, and the same for Z. Grid cells at every scale are anchored at -64 and nest inside one another: each scale-s+1 cell contains exactly 2x2 scale-s cells.

| s | S (blocks/px) | size (blocks) | centerX for cell a | X bounds for cell a | cell a=0 |
|---|---|---|---|---|---|
| 0 | 1 | 128 | 128a | 128a-64 .. 128a+63 | center 0, -64..63 |
| 1 | 2 | 256 | 256a+64 | 256a-64 .. 256a+191 | center 64, -64..191 |
| 2 | 4 | 512 | 512a+192 | 512a-64 .. 512a+447 | center 192, -64..447 |
| 3 | 8 | 1024 | 1024a+448 | 1024a-64 .. 1024a+959 | center 448, -64..959 |
| 4 | 16 | 2048 | 2048a+960 | 2048a-64 .. 2048a+1983 | center 960, -64..1983 |

The wiki gives "-64 to 959" for a level-3 map at (0,0), which matches.

**Pixel → world mapping** (`MapItem.update`): `averagingAreaMinX = (centerX / S + imgX - 64) * S`. `centerX` is always divisible by S, so this is exact: `centerX + (imgX-64)*S`. Pixel `imgX` therefore covers world X `[minX, minX+S-1]`, and likewise for imgY/Z. Pixel (0,0) is the north-west corner. `colors[x + y*128]`, where y is Z (south is +).

### 1.3 Dimension, tracking flags, id
- `dimension` is stored in the saved data (`CODEC` field `"dimension"`). `MapItem.update` returns immediately unless `level.dimension() == data.dimension`. `tickCarriedBy` adds a player marker only if `otherPlayer.level().dimension() == this.dimension && trackingPosition`.
- `trackingPosition` (default true) enables player and frame markers. `unlimitedTracking` (default false; explorer maps set it) shows `PLAYER_OFF_LIMITS` beyond ±320 px instead of removing the marker (`decorationTypeForPlayerOutsideMap`). Within ±320 px but outside ±63 px the marker is `PLAYER_OFF_MAP`.
- Ids: `ServerLevel.getFreeMapId()` → `server.getDataStorage().computeIfAbsent(MapIndex.TYPE).getNextMapId()`, which returns `++lastMapId` (starts at -1, so the first map is id 0). The counter is saved as `maps/last_id`, and each map as data `map_<id>` (`MapId.key()`). Storage is server-global, not per dimension.
- Saved fields (`CODEC`): `dimension, xCenter, zCenter, scale (clamped 0..4 on load), colors (16384 bytes), trackingPosition, unlimitedTracking, locked, banners, frames`.

### 1.4 Scaling (zoom out)
Two routes, both of which only tag the result `MAP_POST_PROCESSING = SCALE`:
- `MapExtendingRecipe`: 8 paper around a filled map (`"###","#x#","###"`). `matches` requires `data.scale < 4`.
- `CartographyTableMenu.setupResultSlot`: paper + map in `ItemTags.EXTENDABLE_MAPS`, `!locked`, `scale < 4`.

When the result is taken (`ResultSlot`, or `CartographyTableMenu` result slot `onTake` → `Item.onCraftedBy` → `onCraftedPostProcess`; the crafter calls `ItemStack.onCraftedBySystem`), `MapItem.scaleMap` runs:
```java
MapId id = level.getFreeMapId();
level.setMapData(id, original.scaled());
```
`MapItemSavedData.scaled()` is `createFresh(centerX, centerZ, scale+1, trackingPosition, unlimitedTracking, dimension)`. The new map:
- is re-snapped from the old center to the containing cell at the next scale (nested grids, so the old area lies inside the new one);
- is **blank**: no colors, banners, frames, or decorations are copied;
- gets a **new id**. The old id and its data are untouched.

The wiki agrees that zooming out resets the contents.

### 1.5 Locking
Glass pane in the cartography table (`!locked`) tags the result `LOCK`, then `MapItem.lockMap` → `mapData.locked()`. This produces a new id with `locked=true` and copies `colors`, `bannerMarkers`, `decorations`, and `trackedDecorationCount` (frame markers are not copied). `MapItem.inventoryTick` skips `update` when `data.locked`; `tickCarriedBy` and its markers still run. Copying a map (empty map in the table) gives `mapStack.copyWithCount(2)`: same id, shared data.

---

## 2. When `MapItem.update` runs

The only caller is `MapItem.inventoryTick(ItemStack, ServerLevel, Entity owner, EquipmentSlot slot)`:
```java
MapItemSavedData data = getSavedData(itemStack, level);
if (data != null) {
   if (owner instanceof Player player) data.tickCarriedBy(player, itemStack, null);
   if (!data.locked && slot != null && slot.getType() == Type.HAND) this.update(level, owner, data);
}
```
- It is server only: `ItemStack.inventoryTick` dispatches to `Item.inventoryTick` only when `level instanceof ServerLevel`. The client never computes map colors; it only applies packets.
- Call paths, once per server tick per player:
  - `Player.aiStep` → `Inventory.tick()`: every slot of the 36 `items` gets `inventoryTick`, with `slot = MAINHAND` only for `i == selected`, else `null`.
  - `LivingEntity.aiStep` → `EntityEquipment.tick(owner)`: offhand and armor slots with their real `EquipmentSlot`. `PlayerEquipment` routes MAINHAND to the inventory, so the map isn't ticked twice.
- Result: `tickCarriedBy` (markers and holder registration) runs for a map **anywhere in the inventory**. Color updates (`update`) run only for maps in the **selected hotbar slot or the offhand** (`Type.HAND`), every tick, only if unlocked. `update` also requires `owner instanceof Player` and a matching dimension.
- Item frames never call `update`. `ServerEntity.sendChanges` only calls `tickCarriedBy(..., frame)` and sends packets (see 6). A framed map changes only because the shared `MapItemSavedData` is updated by someone holding the same id.
- If the same id is in both main hand and offhand, `update` runs twice per tick, so `step` advances by 2 (derived from code).

---

## 3. The update range (core)

Full logic of `MapItem.update(Level, Entity, MapItemSavedData)`:

```java
int scale = 1 << data.scale;
int playerImgX = Mth.floor(player.getX() - centerX) / scale + 64;   // int '/' truncates toward 0
int playerImgY = Mth.floor(player.getZ() - centerZ) / scale + 64;
int radius = 128 / scale;
if (level.dimensionType().hasCeiling()) radius /= 2;                  // Nether
HoldingPlayer hp = data.getHoldingPlayer(player); hp.step++;
boolean foundConsecutiveChanges = false;
for (imgX = playerImgX - radius + 1; imgX < playerImgX + radius; imgX++) {
  if ((imgX & 15) == (hp.step & 15) || foundConsecutiveChanges) {
    foundConsecutiveChanges = false;
    double previousAverageAreaHeight = 0.0;
    for (imgY = playerImgY - radius - 1; imgY < playerImgY + radius; imgY++) {
      if (imgX >= 0 && imgY >= -1 && imgX < 128 && imgY < 128) {
        int d2 = sq(imgX - playerImgX) + sq(imgY - playerImgY);
        boolean ditherBlack = d2 > (radius - 2) * (radius - 2);
        ... compute color + brightness (needs previousAverageAreaHeight) ...
        previousAverageAreaHeight = averageAreaHeight;
        if (imgY >= 0 && d2 < radius * radius && (!ditherBlack || (imgX + imgY & 1) != 0))
          foundConsecutiveChanges |= data.updateColor(imgX, imgY, color.getPackedId(brightness));
      }
    }
  }
}
```
(The color and brightness computation runs only `if (!chunk.isEmpty())`; see 5.)

### 3.1 Which pixels are written on a given tick
A pixel (imgX, imgY) is written this tick iff **all** of the following hold:
1. **Column selected:** `(imgX & 15) == (step & 15)`, or the previously iterated column wrote at least one *changed* byte this tick (`foundConsecutiveChanges`, which is reset at the start of each selected column and OR-ed with `updateColor`'s return value).
2. **In the loop box:** `playerImgX-r+1 <= imgX <= playerImgX+r-1`, and `imgY <= playerImgY+r-1`, and in map bounds `0..127`.
3. **Within radius:** `d2 < r²` (strict).
4. **Dither ring:** if `d2 > (r-2)²` (strict), then only when `(imgX+imgY)` is odd. In `(r-2)² < d2 < r²` only the odd checkerboard half is written; the even half is never touched there.
5. The pixel's chunk is not empty (`LevelChunk.isEmpty()`, see 5).

`updateColor` writes only if the byte differs (`oldColor != newColor`) and returns whether it did. Only a real change marks the pixel dirty (`setColor` → `setColorsDirty`).

So:
- **Inner disc** `d2 <= (r-2)²`: always written when the column is visited.
- **Ring** `(r-2)² < d2 < r²`: odd-parity pixels only, so the edge looks checkered.
- **Outside** `d2 >= r²`: never written.

**Column interleaving:** `step` (per `HoldingPlayer`, so per player per map) increments once per `update` call. A static scene therefore refreshes one column in 16 per tick, and the whole disc every 16 ticks (0.8 s at 20 TPS). When a visited column changes, the next column is also processed in the same tick, and so on. Exploring new terrain (every column changes) sweeps from the stepped column to the east edge of the range in a single tick. Columns west of it wait until `step` reaches them.

### 3.2 Concrete radii (distances are integer pixel-index offsets from the player's pixel)

Overworld/End (`hasCeiling()` false):

| s | S | r (px) | r in blocks (r·S) | inner `(r-2)` px | inner blocks | ring width | note |
|---|---|---|---|---|---|---|---|
| 0 | 1 | 128 | 128 | 126 | 126 | 2 px = 2 bl | r > map; whole map if player near center |
| 1 | 2 | 64 | 128 | 62 | 124 | 2 px = 4 bl | |
| 2 | 4 | 32 | 128 | 30 | 120 | 2 px = 8 bl | |
| 3 | 8 | 16 | 128 | 14 | 112 | 2 px = 16 bl | |
| 4 | 16 | 8 | 128 | 6 | 96 | 2 px = 32 bl | |

Nether (`hasCeiling()` true, `r /= 2`):

| s | r (px) | r blocks | inner px | inner blocks |
|---|---|---|---|---|
| 0 | 64 | 64 | 62 | 62 |
| 1 | 32 | 64 | 30 | 60 |
| 2 | 16 | 64 | 14 | 56 |
| 3 | 8 | 64 | 6 | 48 |
| 4 | 4 | 64 | 2 | 32 |

In the Nether every pixel gets pseudo-random dirt/stone with height 100 (`ceilingNoise`), so it shows no real terrain. The End has no ceiling, so it uses Overworld radii.

At s=0 with the player at the map center pixel (64,64), the farthest pixel (0,0) has d2 = 64²+64² = 8192 < 126² = 15876. The whole map is in the inner disc. The ring only matters when the player is far off-center or the map is zoomed.

### 3.3 Player pixel: truncation quirk
`Mth.floor(x - centerX) / S` truncates toward zero. For negative offsets (west or north of center) the player pixel is one higher than true floor division whenever the offset isn't a multiple of S. Example: S=16, offset -1..-15 gives `0`, so pixel 64 instead of 63. The update disc is centered up to 1 px toward the map center on the west and north halves. This has no effect at s=0. Decorations use float division (`addDecoration`), so the marker and the update center can disagree by 1 px.

### 3.4 Worked example
Overworld, s=4 (S=16), cell a=0, so centerX = centerZ = 960 and the map covers -64..1983. Player at X=1000.0, Z=900.5.
- `playerImgX = floor(40.0)/16 + 64 = 2 + 64 = 66`.
- `playerImgY = floor(-59.5)/16 + 64 = (-60)/16 + 64 = -3 + 64 = 61`. (True floor gives -4 → 60. The player stands in pixel 60, which covers Z 896..911. The quirk in 3.3.)
- r = 8, so r² = 64 and (r-2)² = 36. Columns iterated: 59..73. Rows computed: 52..68 (row 52 only seeds the shading height). Rows writable: 53..68.
- Pixel (66,61): d2 = 0, written; it covers X 992..1007, Z 912..927.
- (72,61): d2 = 36, not > 36, so inner, always written.
- (73,61): d2 = 49, ring; 73+61 = 134 is even, so never written.
- (73,62): d2 = 50, ring; 135 is odd, so written.
- (66,69): outside the loop (imgY < 69). (66,68): d2 = 49, ring; 134 is even, so skipped.
- On a tick where `step & 15 == 5`, only column 69 is selected in 59..73 (69 & 15 = 5). If any byte in column 69 changes, column 70 is processed too, then 71 if 70 changed, and so on up to 73.

---

## 4. Colors, shading, and edge behavior

### 4.1 Per-pixel color
For each of the S×S block columns starting at `(averagingAreaMinX, averagingAreaMinZ)`:
- `columnY = chunk.getHeight(WORLD_SURFACE, x, z) + 1`, then step down until `state.getMapColor != MapColor.NONE` (or `columnY <= minY` gives BEDROCK).
- If that block has a fluid: count `waterDepth` down to the first non-fluid block, and use `getCorrectStateForFluidBlock` (the fluid's legacy block unless the top face is sturdy).
- `data.checkBanners(level, x, z)` runs per column.
- Accumulate `averageAreaHeight += columnY / S²` and add the color to a `LinkedHashMultiset`.

The pixel color is the most frequent MapColor (`Multisets.copyHighestCountFirst`). Ties go to the first-inserted color; insertion order is X outer, Z inner, from the NW corner. `waterDepth /= S²` (int).

Brightness (`MapItem.update`):
- **Water:** `diff = waterDepth*0.1 + ((imgX+imgY)&1)*0.2`. `< 0.5` gives HIGH, `> 0.9` gives LOW, otherwise NORMAL.
- **Everything else:** `diff = (h - hNorth)*4/(S+4) + (((imgX+imgY)&1) - 0.5)*0.4`. `> 0.6` gives HIGH, `< -0.6` gives LOW, otherwise NORMAL.
  - At s=0 the factor is 1 and heights are integers: north lower by ≥1 gives HIGH, equal gives NORMAL, north higher by ≥1 gives LOW. Parity noise (±0.2) never flips the result.
  - At s>0 fractional averages make the checker noise matter.
- `update` never produces `Brightness.LOWEST`; only `renderBiomePreviewMap` (explorer maps) does.

### 4.2 The shading neighbor
`hNorth` is `previousAverageAreaHeight`: the height computed for `(imgX, imgY-1)` **in the same column pass, this tick**. It is reset to 0.0 at the start of each column. The loop starts one row above the first writable row (`playerImgY - r - 1`, or row -1 at the map's north edge, since rows `< -1` are skipped). That first row is computed only to seed the height and is never written: its d2 ≥ (r+1)² > r², or imgY = -1 fails `imgY >= 0`.

Consequences:
- Every written pixel is shaded against the **current** terrain of its north neighbor, even when that neighbor is outside the radius, in the dither's even half, or north of the map. Shading never comes from stale stored data.
- **Row 0** is shaded from the blocks one pixel north of the map (row -1, Z = `centerZ - 64*S - S .. -1`). Map art needs a correct row north of the map. That row's chunk is accessed, and on the server loaded (see 5).
- A stored pixel can still be stale relative to its neighbor:
  - If the north terrain changes and pixel y-1 is rewritten but pixel y is not (outside r, even parity in the ring, or never visited again), y keeps the old shade. Moving the player so both are in the inner disc fixes it on the next visit of that column.
  - Pixels in the even half of the ring are only fixed by moving closer.
- If a column's pixel lies in an "empty" chunk, its block is skipped, so `previousAverageAreaHeight` is not updated. The next pixel south would be shaded against an older row (client-only situation; on the server this doesn't happen, see 5).

### 4.3 Writes only on change
`updateColor` compares bytes and returns false if equal, so no dirty mark and no packet. A recolor to the same byte costs nothing on the network. `setColor` (used by `MapPatch.applyToMap` and biome preview) always marks dirty.

---

## 5. Chunk loading

```java
LevelChunk chunk = level.getChunk(SectionPos.blockToSectionCoord(averagingAreaMinX), SectionPos.blockToSectionCoord(averagingAreaMinZ));
if (!chunk.isEmpty()) { ... }
```
- `Level.getChunk(int,int)` → `getChunk(x, z, ChunkStatus.FULL)` → `LevelReader.getChunk(x, z, status, loadOrGenerate=true)`.
- On the server, `ServerChunkCache.getChunk` → `getChunkFutureMainThread` adds `Ticket(TicketType.UNKNOWN, level(FULL))` and blocks with `managedBlock` until the chunk is FULL. So **vanilla maps synchronously load, and if needed fully generate, every chunk they sample**. (`TicketType.UNKNOWN`: timeout 1 tick.) That includes the row -1 chunk north of the map and the seed row above the disc.
- `LevelChunk.isEmpty()` returns false; only `EmptyLevelChunk.isEmpty()` returns true. On the server the empty check never skips. It would only matter on a client-side level, but the client never runs `update`.
- Server render distance doesn't gate updates. The sampled range is at most 128 blocks plus 1 pixel north (64 in the Nether), so with view distance ≥ 9 the chunks are usually already loaded. With smaller view distance, the map loads chunks itself.
- **Unverified:** Paper, Folia, or other forks (e.g. 2b2t) may patch this to use loaded chunks only. Check before relying on vanilla behavior.

---

## 6. Network sync

### 6.1 Holder bookkeeping (`MapItemSavedData.HoldingPlayer`)
- A `HoldingPlayer` is created per (map, player) by `tickCarriedBy` or `getHoldingPlayer`. Initial state: `dirtyData = true`, dirty rect `0,0..127,127`, `dirtyDecorations = true`. **The first packet to a new holder is the full 128×128 map (16384 bytes).**
- `tickCarriedBy(tickingPlayer, stack, frame=null)` removes every holder that is removed or no longer has a matching stack in their inventory (`Inventory.contains(mapMatcher)`), unless a frame is the caller. Re-acquiring the map creates a new holder, so the full map is resent.
- `setColor` → `setColorsDirty(x,y)`: `setDirty()` (save) plus `markColorsDirty` on **every** holder. The dirty region is one bounding rectangle (min/max x/y) per holder that grows until sent.
- Decoration changes (`addDecoration` when the value changes, `removeDecoration`) call `markDecorationsDirty` on every holder.

### 6.2 Packet production (`HoldingPlayer.nextUpdatePacket`)
```java
patch = dirtyData ? (dirtyData = false, createPatch()) : null;          // bounding rect of changed pixels
decorations = (dirtyDecorations && tick++ % 5 == 0) ? (dirtyDecorations=false, all decorations) : null;
return both null ? null : new ClientboundMapItemDataPacket(id, scale, locked, decorations, patch);
```
- A color patch goes out on the next call after any change. The rectangle covers all changes since the last send, so two far-apart changes ship the whole box between them.
- Decorations: `tick` advances only on calls where they are dirty (short-circuit). While continuously dirty (e.g. the player is moving) they go out every 5th call, at most every 5 ticks. After a quiet period, latency is 0–4 calls.

### 6.3 Callers
- **Inventory:** `ServerPlayer.doTick` runs every tick. For every slot of `getInventory().getContainerSize()` (36 + armor + offhand), it calls `synchronizeSpecialItemUpdates(stack)` → `data.getUpdatePacket(mapId, this)`, and sends the packet if it isn't null. This runs after `super.tick()`, so changes made in the same tick's `aiStep` are sent that tick. Any carried map is synced, held or not; only held maps produce color changes.
- **Item frames:** `ServerEntity.sendChanges` (called from `ChunkMap.tick` when the frame's section changed, it `needsSync`, or it is in entity-ticking range) runs when `tickCount % 10 == 0`. For a frame holding a `MapItem`, it loops over **all players in the level** (`level.players()`, not just trackers): `data.tickCarriedBy(player, stack, frame)`, then `getUpdatePacket`, then send. A framed map is therefore pushed every 10 ticks to everyone in the dimension, full map first.
  - Derived from code, unverified in practice: if someone also carries the same id, their `tickCarriedBy(null)` drops non-carrying holders, and the frame re-adds them 10 ticks later. Those players may get full 16 KB resends repeatedly.
- The frame also adds a `FRAME` decoration (if `trackingPosition`) and `MapFrame` persistence.

### 6.4 Packet format (`ClientboundMapItemDataPacket`, 26.3)
`record(MapId mapId, byte scale, boolean locked, Optional<List<MapDecoration>> decorations, Optional<MapPatch> colorPatch)`.

Wire order: `MapId` (VarInt), `byte scale`, `bool locked`, optional list of `MapDecoration` (type holder, byte x, byte y, byte rot, optional name), then `MapPatch`:
- `ubyte width`; `0` means no patch.
- Otherwise `ubyte height, ubyte startX, ubyte startY, byte[] colors` (VarInt length + bytes, index `x + y*width`).

Client side, `ClientPacketListener.handleMapItemData`: if the id is unknown, `MapItemSavedData.createForClient(scale, locked, level.dimension())`, with center (0,0) and tracking off. Then `packet.applyToMap` replaces all decorations (`addClientSideDecorations`), `MapPatch.applyToMap` → `setColor` per byte, and `MapTextureManager.update`.

**The client, and therefore a proxy like ZenithProxy, never receives `centerX/centerZ` or the bound dimension.** It gets only id, scale, locked, color patches, and decorations. Decoration x/y are `clampMapCoordinate`: `(byte)(delta*2 + 0.5)`, where delta = (world - center)/S, so half-pixel units, clamped to -128/127 beyond ±63.

The center can be inferred, unverified:
- from the player marker together with the player's known position, or
- by recomputing `createFresh` from the position at creation time, if the proxy saw the empty map being used.

---

## 7. Discrepancies and notes
- Wiki: "128-block radius" (64 in the Nether). Source: the radius is r pixels (`d2 < r²`), always 128/64 blocks in pixel units, minus a 2-px dithered ring. At s=4 the always-updated disc is only 6 px = 96 blocks.
- Wiki: framed copies update "along with the held map". Source: correct, because frames share `MapItemSavedData` by id; frames themselves never call `update`.
- The wiki is silent on column stepping, dithering, the truncation quirk, and synchronous chunk loading. All of these come from source.

## 8. Implications for map-art automation

* **Coordinates.** For a target map with scale `s` and grid cell `(a, b)`, the art area is X `[a·128·2^s − 64, +128·2^s)` and Z likewise. The shading reference row is the `2^s`-block strip just north of the area (Z = minZ − 2^s .. minZ − 1). Build it at the height that gives row 0 its intended shade, or leave it at a known height.
* **Capture position.** To write all 128×128 pixels of a 1:1 map in one go, stand within ~126 px of every pixel. The map center is well inside that: the farthest corner is ≈ 90.5 px away. The holder must stay in the map's dimension with the map in the main hand or offhand, unlocked, for at least 16 ticks (one full column cycle) after the last block change.
* **Proxy view.** `ClientboundMapItemDataPacket` carries no center and no dimension. The plugin has to track which map id belongs to which area, for example by recording the player's position when a fresh map is created and applying the snapping formula in §1.2.
* **Locking.** Lock the map (cartography table + glass pane) once it is finished, so it never changes again. Locking creates a new map id holding a copy.
