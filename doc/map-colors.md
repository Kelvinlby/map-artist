# Map colors: how terrain becomes map pixels (Minecraft Java 26.3)

Source: the unobfuscated 26.3 jar (`~/.gradle/caches/fabric-loom/26.3/minecraft-merged.jar`, Mojang names), decompiled with Vineflower. Every claim cites a class and method. Floating-point thresholds were evaluated in IEEE-754 doubles, as Java does. The per-block color data was dumped from the game's own registries (see [map-color-table.md](map-color-table.md)). Companion notes: [map-updates.md](map-updates.md) (binding and update range).

## Pipeline at a glance

For each map pixel `(imgX, imgY)` that is inside the update range on a given tick (see [map-updates.md](map-updates.md)):

1. **Area.** The pixel covers an `s×s` block area (`s` = 1, 2, 4, 8, 16 for scale 0..4), aligned to a grid anchored at X/Z ≡ −64.
2. **Surface per column.** Start at the `WORLD_SURFACE` heightmap (the topmost non-air block) and go down past every block whose `MapColor` is `NONE` (glass, panes, torches, rails, buttons, heads, ...). The first block with a color is the surface. An empty column counts as bedrock (STONE).
3. **Fluids.** If the surface block holds a fluid (water, lava, or waterlogged), count the fluid depth downward. The block is drawn as the fluid (WATER / FIRE) unless its top face is sturdy.
4. **Vote.** The pixel's color is the most common color among the `s²` columns. Ties go to the color seen first. Its height is the mean surface Y.
5. **Brightness.** WATER is shaded by depth plus a checkerboard dither. Everything else is shaded by comparing its height with the pixel **directly north** (`imgY−1`, i.e. −Z), plus a ±0.2 checkerboard dither. The result is LOW (×180/255), NORMAL (×220/255) or HIGH (×255/255).
6. **Byte.** `packed = colorId·4 + brightnessId` is stored in `colors[imgX + imgY·128]`, but only if it differs from the stored byte. The client turns the byte into RGB with `floor(channel·multiplier/255)`. ID 0 is transparent.

Key numbers: **62 base colors** (ID 0 `NONE` = transparent, plus **61 visible colors**, IDs 1..61), and **4 brightness levels**, of which terrain produces only 3. That gives **183 colors** reachable by building in the world (244 if LOWEST is counted; LOWEST can only be written directly).

Notation: `s = 1 << data.scale` (blocks per pixel, 1/2/4/8/16), `imgX` = map column (east, +X), `imgY` = map row (south, +Z), `p = (imgX + imgY) & 1` (checkerboard parity).

---

## 0. Where colors are computed

* The color is computed **server-side only** in `MapItem.update(Level, Entity, MapItemSavedData)` and stored in `MapItemSavedData.colors` (`byte[16384]`, index `x + y*128`).
* `update` runs from `MapItem.inventoryTick` only when `!data.locked && slot.getType() == EquipmentSlot.Type.HAND` (main hand or off hand). Maps in item frames, in the inventory, or locked never update.
* Changed pixels reach clients as `ClientboundMapItemDataPacket` with a `MapPatch` (dirty rectangle; `MapItemSavedData.HoldingPlayer.createPatch` / `nextUpdatePacket`). The client copies the bytes as-is (`MapPatch.applyToMap` → `setColor`). A client (or ZenithProxy) never re-derives colors; it only sees the packed bytes.

## 1. Per-pixel sampling (`MapItem.update`)

### 1.1 Map placement (`MapItemSavedData.createFresh`)

```java
int size = 128 * (1 << scale);
int areaX = Mth.floor((originX + 64.0) / size);
int x = areaX * size + size / 2 - 64;          // centerX, same for Z
```

In `update`, the pixel's sample area origin is

```java
int averagingAreaMinX = (centerX / scale + imgX - 64) * scale;   // scale here = s
int averagingAreaMinZ = (centerZ / scale + imgY - 64) * scale;
```

Because `s | 64`, `centerX / s` is exact, so pixel `imgX` covers block X in `[128·areaX·s − 64 + imgX·s, … + s)`. Map grid corners sit at `X ≡ −64 (mod 128·s)`. Each pixel's `s×s` area is `s`-aligned, so it lies in exactly one chunk; `update` fetches only the chunk of `(averagingAreaMinX, averagingAreaMinZ)`.

| scale byte | s (blocks/px) | map width (blocks) | columns sampled per pixel | update radius `128/s` (px) |
|---|---|---|---|---|
| 0 | 1 | 128 | 1 | 128 |
| 1 | 2 | 256 | 4 | 64 |
| 2 | 4 | 512 | 16 | 32 |
| 3 | 8 | 1024 | 64 | 16 |
| 4 | 16 | 2048 | 256 | 8 |

`MAX_SCALE = 4`; the scale is clamped to 0..4 in the codec constructor. Radius is halved again when `level.dimensionType().hasCeiling()`.

### 1.2 Which pixels get (re)computed per tick

```java
int playerImgX = Mth.floor(player.getX() - centerX) / scale + 64;   // int division truncates toward 0
for (imgX = playerImgX - radius + 1; imgX < playerImgX + radius; imgX++)
  if ((imgX & 15) == (holdingPlayer.step & 15) || foundConsecutiveChanges)   // 1 column in 16 per tick, plus the next column after one that changed
    for (imgY = playerImgY - radius - 1; imgY < playerImgY + radius; imgY++)
      if (imgX >= 0 && imgY >= -1 && imgX < 128 && imgY < 128) { ...compute... }
```

A computed pixel is written only if `imgY >= 0 && dist² < radius² && (!ditherBlack || p != 0)` where `ditherBlack = dist² > (radius-2)²` (outer 2-px ring is written only on odd-parity pixels per pass). Writing goes through `MapItemSavedData.updateColor` (sets `foundConsecutiveChanges` if the byte changed). Quirk: `Mth.floor(..)/scale` truncates toward zero, so `playerImgX` is off by one west/north of center when `s > 1` (affects only which pixels are in range, not colors).

### 1.3 Surface search per column (non-ceiling dimensions)

For each of the `s×s` columns `(averagingAreaMinX + dx, averagingAreaMinZ + dz)`, `dx` outer loop, `dz` inner loop:

```java
int columnY = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) + 1;
if (columnY <= level.getMinY()) {
    state = Blocks.BEDROCK.defaultBlockState();                // empty column
} else {
    do { blockPos.setY(--columnY); state = chunk.getBlockState(blockPos); }
    while (state.getMapColor(level, blockPos) == MapColor.NONE && columnY > level.getMinY());
    if (columnY > level.getMinY() && !state.getFluidState().isEmpty()) {
        ...count waterDepth (section 2)...
        state = this.getCorrectStateForFluidBlock(level, state, blockPos);
    }
}
data.checkBanners(level, x, z);
averageAreaHeight += (double) columnY / (scale * scale);
colorCount.add(state.getMapColor(level, blockPos));
```

* **Heightmap:** `WORLD_SURFACE` (predicate `NOT_AIR` = `!state.isAir()`, `Heightmap.Types`). `ChunkAccess.getHeight` returns `getFirstAvailable − 1` = Y of the topmost non-air block. `+1` then pre-decrement means the first block tested is that topmost block.
* **Descent:** skips every block whose `MapColor` is `NONE` (glass, panes, torches, rails, etc.; see 5.3), down to `minY` inclusive. The first non-`NONE` block is the surface; `columnY` is its Y.
* **Empty column** (heightmap says no non-air block, `getHeight == minY−1`): the column counts as **bedrock** → `MapColor.STONE`, height `minY`.
* **All-NONE column** (e.g. glass down to the bottom, or air at `minY` in a void world with a non-empty heightmap): the loop stops at `minY` and adds that block's color, which is `NONE`. The fluid branch is skipped because `columnY > minY` fails.
* **Fluids / waterlogging:** triggered when the surface block's `getFluidState()` is non-empty: water, lava, bubble column, kelp, seagrass, and any waterlogged block whose own color is non-`NONE`. `getCorrectStateForFluidBlock` replaces the state with `fluidState.createLegacyBlock()` (the water/lava block) **unless** the block's top face is sturdy (`isFaceSturdy(level, pos, Direction.UP)`). Result: waterlogged bottom slab, stairs, fence, leaves, etc. → `WATER`; waterlogged top slab or full-top block → keeps its own color (but water depth is still counted). A waterlogged block whose color is `NONE` (pane, iron bars, chain) is skipped by the descent and does not trigger the branch itself.
* **Lava** also enters the depth branch (`FluidState` non-empty); its color is `FIRE` and it is shaded by the height rule, not the depth rule.
* **Chunk access:** `Level.getChunk(cx, cz)` = `getChunk(cx, cz, ChunkStatus.FULL, true)` (loads or generates on the server). The pixel is skipped entirely only if `chunk.isEmpty()` (only `EmptyLevelChunk` returns `true`).
* `BlockStateBase.getMapColor(level, pos)` returns a per-state cached field (`properties.mapColor.apply(state)` in the `BlockStateBase` constructor); `level` and `pos` are ignored. No block class in the jar overrides it (byte scan of the jar for `getMapColor`: only `MapItem`, `BlockBehaviour*`, `DyeColor`, `AnvilBlock`, `ConcretePowderBlock`, `FallingDustParticle` reference it). So **map color is a pure function of block state**.

### 1.4 Aggregation at scale > 1

* `Multiset<MapColor> colorCount = LinkedHashMultiset.create()`; one `add` per column (`s²` entries).
* `MapColor color = Iterables.getFirst(Multisets.copyHighestCountFirst(colorCount), MapColor.NONE)`: the **most frequent color**. Guava `copyHighestCountFirst` (checked in guava 33.6 sources) sorts entries with `Arrays.sort` (stable) by decreasing count over the `LinkedHashMultiset` entry set, which is in first-insertion order. **Ties go to the color whose first occurrence came first** in the scan order (`dx` = 0..s−1 outer, `dz` = 0..s−1 inner, i.e. west column first, north to south within it).
* `NONE` participates in the vote; if it wins, the pixel is transparent.
* Height: `averageAreaHeight = Σ columnY / s²` (exact arithmetic: `s²` is a power of two). All columns count, not only those of the winning color.
* Water depth: `waterDepth` is an `int` summed over all fluid-surfaced columns of the area, then `waterDepth /= scale * scale` (integer division, truncates).

### 1.5 Dimensions with a ceiling (Nether; also `overworld_caves`)

`dimension_type` data in the 26.3 jar: `the_nether` and `overworld_caves` have `has_ceiling: true`; `overworld` and `the_end` have `false`.

```java
int ceilingNoise = averagingAreaMinX + averagingAreaMinZ * 231871;      // int overflow arithmetic
ceilingNoise = ceilingNoise * ceilingNoise * 31287121 + ceilingNoise * 11;
if ((ceilingNoise >> 20 & 1) == 0) colorCount.add(DIRT color, 10);      // MapColor.DIRT
else                               colorCount.add(STONE color, 100);    // MapColor.STONE
averageAreaHeight = 100.0;
```

No blocks are read; the pixel is `DIRT` or `STONE` from bit 20 of the hash of the pixel's corner block coordinates (one sample per pixel, any scale). The height is constant, so the shade is always `NORMAL` (diff = ±0.2, section 3). `waterDepth` = 0. Radius is halved (`radius /= 2`). Banners are not checked.

## 2. Water depth → brightness

Counting (inside the fluid branch, `columnY` = Y of the surface fluid block):

```java
int solidY = columnY - 1;
do { belowPos.setY(solidY--); belowBlock = chunk.getBlockState(belowPos); waterDepth++; }
while (solidY > level.getMinY() && !belowBlock.getFluidState().isEmpty());
```

Per column, `waterDepth` += number of consecutive fluid-bearing blocks from the surface down, **including the surface block** (n fluid blocks on a solid floor → +n). Waterlogged blocks, kelp, seagrass, and bubble columns count as fluid. The loop also stops just above `minY`.

Brightness, used only when the winning `color == MapColor.WATER`:

```java
double diff = waterDepth * 0.1 + (imgX + imgY & 1) * 0.2;   // precedence: ((imgX+imgY) & 1)
if (diff < 0.5) HIGH; else if (diff > 0.9) LOW; else NORMAL;
```

Evaluated in doubles:

| depth (after `/s²`) | p = 0 | p = 1 | visual |
|---|---|---|---|
| 0 to 2 | HIGH | HIGH | light |
| 3, 4 | HIGH | NORMAL | checker light/normal |
| 5, 6 | NORMAL | NORMAL | normal |
| 7, 8, 9 | NORMAL | LOW (`0.7000000000000001+0.2 = 0.9000000000000001 > 0.9`) | checker normal/dark |
| ≥ 10 | LOW | LOW | dark |

At 1:1 a WATER pixel always has depth ≥ 1. Depth 0 can only occur at s > 1 when the summed depth is less than `s²` (integer division). Height is ignored for water pixels, but the water pixel's `averageAreaHeight` (fluid surface Y) still becomes `previousAverageAreaHeight` for the next pixel south.

## 3. Relative-height shading (non-water)

```java
double diff = (averageAreaHeight - previousAverageAreaHeight) * 4.0 / (scale + 4)
            + ((imgX + imgY & 1) - 0.5) * 0.4;                // dither = -0.2 (p=0) or +0.2 (p=1)
if (diff > 0.6) HIGH; else if (diff < -0.6) LOW; else NORMAL;
previousAverageAreaHeight = averageAreaHeight;              // after every computed pixel, water included
```

* **Neighbour:** the inner loop walks `imgY` (Z, north to south) inside a fixed `imgX`; `previousAverageAreaHeight` is reset to `0.0` at the start of each column. So each pixel is compared to the pixel **directly north** (same X, Z − s).
* **Top row:** the loop starts at `imgY = playerImgY − radius − 1` clipped to `−1`. Row `−1` (the strip of blocks just north of the map, Z in `[mapMinZ − s, mapMinZ)`) is sampled from the world and only used as the "previous" height; it is never written (`imgY >= 0` required). When the player is far from the north edge, the first computed row is outside the radius circle and likewise only seeds the height. So written pixels always have a real northern predecessor; the initial `0.0` is never compared against a written pixel. Exception: if a predecessor's chunk `isEmpty()`, that pixel is skipped and `previousAverageAreaHeight` keeps the value from the pixel before it.
* `scale` in the formula is `s` (1..16), so the height factor is `4/(s+4)` = 0.8, 0.667, 0.5, 0.333, 0.2.

Let `h = 4d/(s+4)` with `d = averageAreaHeight − previousAverageAreaHeight` (a multiple of `1/s²`). Mathematically: p=0 (dither −0.2) → HIGH iff `h > 0.8`, LOW iff `h < −0.4`; p=1 (dither +0.2) → HIGH iff `h > 0.4`, LOW iff `h < −0.8`. Exact-boundary cases are decided by double rounding (`0.8 − 0.2 = 0.6000000000000001 > 0.6`), which makes them shade. Smallest |d| giving each shade, found by brute force over all `k/s²` in doubles:

| s | p=0 HIGH if d ≥ | p=0 LOW if d ≤ | p=1 HIGH if d ≥ | p=1 LOW if d ≤ |
|---|---|---|---|---|
| 1 | +1 | −1 | +1 | −1 |
| 2 | +1.25 | −0.75 | +0.75 | −1.25 |
| 4 | +1.625 | −0.8125 | +0.8125 | −1.625 |
| 8 | +2.40625 | −1.203125 | +1.203125 | −2.40625 |
| 16 | +4 | −2 | +2 | −4 |

Everything between is NORMAL. Consequences:
* **1:1 (s = 1):** `d = ±1` gives `±0.8 ∓ 0.2 = ±0.6000000000000001`, so any 1-block rise is HIGH and any 1-block drop is LOW on **both** parities; flat is NORMAL. No dither in practice.
* **s > 1:** between the two thresholds the result is a checkerboard (one parity shaded, the other NORMAL). The band is asymmetric per parity: p=0 darkens more easily, p=1 brightens more easily.

Survival terrain therefore only ever produces brightness **LOW, NORMAL, HIGH** from `MapItem.update`.

## 4. `MapColor`

### 4.1 Brightness (`MapColor.Brightness`)

| enum | id (low 2 bits) | modifier | factor | produced by terrain? |
|---|---|---|---|---|
| LOW | 0 | 180 | 180/255 ≈ 0.706 | yes |
| NORMAL | 1 | 220 | 220/255 ≈ 0.863 | yes |
| HIGH | 2 | 255 | 1.0 | yes |
| LOWEST | 3 | 135 | 135/255 ≈ 0.529 | **no**; only `MapItem.renderBiomePreviewMap` (explorer/treasure maps via `ExplorationMapFunction`) or edited map data |

### 4.2 Packing and decoding

```java
public byte getPackedId(Brightness b) { return (byte)(this.id << 2 | b.id & 3); }   // packed = baseId*4 + brightnessId

public static int getColorFromPackedId(int packedId) {
    int val = packedId & 0xFF;                                   // byte is signed; base ids >= 32 (packed >= 128) are negative bytes
    return byIdUnsafe(val >> 2).calculateARGBColor(Brightness.byIdUnsafe(val & 3));
}
public int calculateARGBColor(Brightness b) {
    return this == NONE ? 0 : ARGB.scaleRGB(ARGB.opaque(this.col), b.modifier);
}
// ARGB.scaleRGB(int color, int scale): each channel = clamp((long)ch * scale / 255, 0, 255)   (floor)
```

* Base ID 0 (`NONE`) → ARGB `0x00000000` (fully transparent) for all four packed values 0..3.
* `MATERIAL_COLORS` has 64 slots; IDs 62 and 63 are unassigned, so `byIdUnsafe` returns `NONE` → transparent (packed 248..255).
* Client: `MapTextureManager.MapInstance.updateTextureIfNeeded` writes `getColorFromPackedId(colors[x + y*128])` into a 128×128 `DynamicTexture` (`NativeImage.setPixel` converts ARGB→ABGR). `MapRenderer.render` draws it as a quad with `RenderTypes.text(texture)`, vertex color `-1` (white), and `lightCoords` (so in-world brightness is modulated by the lightmap; see 6).
* Per-channel: `out = floor(c · m / 255)`, opaque alpha.

### 4.3 Base colors (62 defined: NONE + 61 real colors, IDs 0..61)

Counted from `MapColor.java` static fields. Shade columns computed with the exact `ARGB.scaleRGB` integer formula.

| id | name | base RGB | LOW (b=0, x180) | NORMAL (b=1, x220) | HIGH (b=2, x255) | LOWEST (b=3, x135) | packed ids |
|---:|---|---|---|---|---|---|---|
| 0 | NONE | (0x000000) | transparent | transparent | transparent | transparent | 0-3 |
| 1 | GRASS | #7FB238 | #597D27 | #6D9930 | #7FB238 | #435E1D | 4-7 |
| 2 | SAND | #F7E9A3 | #AEA473 | #D5C98C | #F7E9A3 | #827B56 | 8-11 |
| 3 | WOOL | #C7C7C7 | #8C8C8C | #ABABAB | #C7C7C7 | #696969 | 12-15 |
| 4 | FIRE | #FF0000 | #B40000 | #DC0000 | #FF0000 | #870000 | 16-19 |
| 5 | ICE | #A0A0FF | #7070B4 | #8A8ADC | #A0A0FF | #545487 | 20-23 |
| 6 | METAL | #A7A7A7 | #757575 | #909090 | #A7A7A7 | #585858 | 24-27 |
| 7 | PLANT | #007C00 | #005700 | #006A00 | #007C00 | #004100 | 28-31 |
| 8 | SNOW | #FFFFFF | #B4B4B4 | #DCDCDC | #FFFFFF | #878787 | 32-35 |
| 9 | CLAY | #A4A8B8 | #737681 | #8D909E | #A4A8B8 | #565861 | 36-39 |
| 10 | DIRT | #976D4D | #6A4C36 | #825E42 | #976D4D | #4F3928 | 40-43 |
| 11 | STONE | #707070 | #4F4F4F | #606060 | #707070 | #3B3B3B | 44-47 |
| 12 | WATER | #4040FF | #2D2DB4 | #3737DC | #4040FF | #212187 | 48-51 |
| 13 | WOOD | #8F7748 | #645432 | #7B663E | #8F7748 | #4B3F26 | 52-55 |
| 14 | QUARTZ | #FFFCF5 | #B4B1AC | #DCD9D3 | #FFFCF5 | #878581 | 56-59 |
| 15 | COLOR_ORANGE | #D87F33 | #985924 | #BA6D2C | #D87F33 | #72431B | 60-63 |
| 16 | COLOR_MAGENTA | #B24CD8 | #7D3598 | #9941BA | #B24CD8 | #5E2872 | 64-67 |
| 17 | COLOR_LIGHT_BLUE | #6699D8 | #486C98 | #5884BA | #6699D8 | #365172 | 68-71 |
| 18 | COLOR_YELLOW | #E5E533 | #A1A124 | #C5C52C | #E5E533 | #79791B | 72-75 |
| 19 | COLOR_LIGHT_GREEN | #7FCC19 | #599011 | #6DB015 | #7FCC19 | #436C0D | 76-79 |
| 20 | COLOR_PINK | #F27FA5 | #AA5974 | #D06D8E | #F27FA5 | #804357 | 80-83 |
| 21 | COLOR_GRAY | #4C4C4C | #353535 | #414141 | #4C4C4C | #282828 | 84-87 |
| 22 | COLOR_LIGHT_GRAY | #999999 | #6C6C6C | #848484 | #999999 | #515151 | 88-91 |
| 23 | COLOR_CYAN | #4C7F99 | #35596C | #416D84 | #4C7F99 | #284351 | 92-95 |
| 24 | COLOR_PURPLE | #7F3FB2 | #592C7D | #6D3699 | #7F3FB2 | #43215E | 96-99 |
| 25 | COLOR_BLUE | #334CB2 | #24357D | #2C4199 | #334CB2 | #1B285E | 100-103 |
| 26 | COLOR_BROWN | #664C33 | #483524 | #58412C | #664C33 | #36281B | 104-107 |
| 27 | COLOR_GREEN | #667F33 | #485924 | #586D2C | #667F33 | #36431B | 108-111 |
| 28 | COLOR_RED | #993333 | #6C2424 | #842C2C | #993333 | #511B1B | 112-115 |
| 29 | COLOR_BLACK | #191919 | #111111 | #151515 | #191919 | #0D0D0D | 116-119 |
| 30 | GOLD | #FAEE4D | #B0A836 | #D7CD42 | #FAEE4D | #847E28 | 120-123 |
| 31 | DIAMOND | #5CDBD5 | #409A96 | #4FBCB7 | #5CDBD5 | #307370 | 124-127 |
| 32 | LAPIS | #4A80FF | #345AB4 | #3F6EDC | #4A80FF | #274387 | 128-131 |
| 33 | EMERALD | #00D93A | #009928 | #00BB32 | #00D93A | #00721E | 132-135 |
| 34 | PODZOL | #815631 | #5B3C22 | #6F4A2A | #815631 | #442D19 | 136-139 |
| 35 | NETHER | #700200 | #4F0100 | #600100 | #700200 | #3B0100 | 140-143 |
| 36 | TERRACOTTA_WHITE | #D1B1A1 | #937C71 | #B4988A | #D1B1A1 | #6E5D55 | 144-147 |
| 37 | TERRACOTTA_ORANGE | #9F5224 | #703919 | #89461F | #9F5224 | #542B13 | 148-151 |
| 38 | TERRACOTTA_MAGENTA | #95576C | #693D4C | #804B5D | #95576C | #4E2E39 | 152-155 |
| 39 | TERRACOTTA_LIGHT_BLUE | #706C8A | #4F4C61 | #605D77 | #706C8A | #3B3949 | 156-159 |
| 40 | TERRACOTTA_YELLOW | #BA8524 | #835D19 | #A0721F | #BA8524 | #624613 | 160-163 |
| 41 | TERRACOTTA_LIGHT_GREEN | #677535 | #485225 | #58642D | #677535 | #363D1C | 164-167 |
| 42 | TERRACOTTA_PINK | #A04D4E | #703637 | #8A4243 | #A04D4E | #542829 | 168-171 |
| 43 | TERRACOTTA_GRAY | #392923 | #281C18 | #31231E | #392923 | #1E1512 | 172-175 |
| 44 | TERRACOTTA_LIGHT_GRAY | #876B62 | #5F4B45 | #745C54 | #876B62 | #473833 | 176-179 |
| 45 | TERRACOTTA_CYAN | #575C5C | #3D4040 | #4B4F4F | #575C5C | #2E3030 | 180-183 |
| 46 | TERRACOTTA_PURPLE | #7A4958 | #56333E | #693E4B | #7A4958 | #40262E | 184-187 |
| 47 | TERRACOTTA_BLUE | #4C3E5C | #352B40 | #41354F | #4C3E5C | #282030 | 188-191 |
| 48 | TERRACOTTA_BROWN | #4C3223 | #352318 | #412B1E | #4C3223 | #281A12 | 192-195 |
| 49 | TERRACOTTA_GREEN | #4C522A | #35391D | #414624 | #4C522A | #282B16 | 196-199 |
| 50 | TERRACOTTA_RED | #8E3C2E | #642A20 | #7A3327 | #8E3C2E | #4B1F18 | 200-203 |
| 51 | TERRACOTTA_BLACK | #251610 | #1A0F0B | #1F120D | #251610 | #130B08 | 204-207 |
| 52 | CRIMSON_NYLIUM | #BD3031 | #852122 | #A3292A | #BD3031 | #641919 | 208-211 |
| 53 | CRIMSON_STEM | #943F61 | #682C44 | #7F3653 | #943F61 | #4E2133 | 212-215 |
| 54 | CRIMSON_HYPHAE | #5C191D | #401114 | #4F1519 | #5C191D | #300D0F | 216-219 |
| 55 | WARPED_NYLIUM | #167E86 | #0F585E | #126C73 | #167E86 | #0B4246 | 220-223 |
| 56 | WARPED_STEM | #3A8E8C | #286462 | #327A78 | #3A8E8C | #1E4B4A | 224-227 |
| 57 | WARPED_HYPHAE | #562C3E | #3C1F2B | #4A2535 | #562C3E | #2D1720 | 228-231 |
| 58 | WARPED_WART_BLOCK | #14B485 | #0E7F5D | #119B72 | #14B485 | #0A5F46 | 232-235 |
| 59 | DEEPSLATE | #646464 | #464646 | #565656 | #646464 | #343434 | 236-239 |
| 60 | RAW_IRON | #D8AF93 | #987B67 | #BA967E | #D8AF93 | #725C4D | 240-243 |
| 61 | GLOW_LICHEN | #7FA796 | #597569 | #6D9081 | #7FA796 | #43584F | 244-247 |

DyeColor → MapColor (`DyeColor` enum ctor args): white→SNOW / TERRACOTTA_WHITE, orange→COLOR_ORANGE, magenta→COLOR_MAGENTA, light_blue→COLOR_LIGHT_BLUE, yellow→COLOR_YELLOW, lime→COLOR_LIGHT_GREEN, pink→COLOR_PINK, gray→COLOR_GRAY, light_gray→COLOR_LIGHT_GRAY, cyan→COLOR_CYAN, purple→COLOR_PURPLE, blue→COLOR_BLUE, brown→COLOR_BROWN, green→COLOR_GREEN, red→COLOR_RED, black→COLOR_BLACK (second value is `getTerracottaColor()`, the matching TERRACOTTA_*).

## 5. How a block state gets its `MapColor`

### 5.1 Mechanism (`BlockBehaviour.Properties`)

```java
private Function<BlockState, MapColor> mapColor = state -> MapColor.NONE;          // default: NONE
public Properties mapColor(DyeColor c)                     { mapColor = s -> c.getMapColor(); }
public Properties mapColor(MapColor c)                     { mapColor = s -> c; }
public Properties mapColor(Function<BlockState, MapColor> f) { mapColor = f; }
// BlockStateBase ctor: this.mapColor = properties.mapColor.apply(this.asState());   cached per state
// BlockBehaviour.defaultMapColor(): mapColor.apply(defaultBlockState())
```

`Properties.ofFullCopy` / `ofLegacyCopy` copy the function (stairs, slabs, walls derived from a base block inherit its color).

### 5.2 State-dependent colors (every lambda in `Blocks.java`)

| block(s) | rule | source |
|---|---|---|
| logs built with `logProperties(top, side, …)` with different top and side colors: oak, spruce, birch, jungle, acacia, cherry, pale oak, mangrove, poplar, stripped cherry, bamboo block (other stripped logs and all `_wood` / hyphae have one color) | `AXIS == Y ? topColor : sideColor` (upright log seen from above = top color; sideways log = bark color) | `Blocks.logProperties` |
| e.g. OAK_LOG | top WOOD, side PODZOL | |
| SPRUCE_LOG | top PODZOL, side COLOR_BROWN | |
| BIRCH_LOG | top SAND, side QUARTZ | |
| JUNGLE_LOG | top DIRT, side PODZOL | |
| ACACIA_LOG | top COLOR_ORANGE, side STONE | |
| CHERRY_LOG | top TERRACOTTA_WHITE, side TERRACOTTA_GRAY | |
| DARK_OAK_LOG | COLOR_BROWN both | |
| MANGROVE_LOG | top COLOR_RED, side PODZOL | |
| POPLAR_LOG (new in 26.x) | top COLOR_LIGHT_GRAY, side PODZOL | |
| PALE_OAK_LOG | top QUARTZ, side STONE | |
| STRIPPED_CHERRY_LOG | top TERRACOTTA_WHITE, side TERRACOTTA_PINK | |
| BAMBOO_BLOCK | top COLOR_YELLOW, side PLANT | |
| beds (16 colors) | `PART == FOOT ? dyeColor.getMapColor() : MapColor.WOOL` (head half is always WOOL) | `Blocks.BED` |
| WHEAT | `AGE >= 6 ? COLOR_YELLOW : PLANT` | `Blocks.WHEAT` |
| BARRIER, LIGHT | `waterloggedMapColor(NONE)`: `WATERLOGGED ? WATER : NONE` | `Blocks.waterloggedMapColor` |
| crimson/warped stems (`netherStemProperties`) | lambda but constant | |
| copper door/trapdoor/grate/bulb (`WeatheringCopperCollection`) | lambda but constant per weathering stage: COPPER_BLOCK colors COLOR_ORANGE / TERRACOTTA_LIGHT_GRAY / WARPED_STEM / WARPED_NYLIUM (unaffected/exposed/weathered/oxidized) | `Blocks.COPPER_BLOCK` |

Not state-dependent (verified constants): huge mushroom blocks (BROWN_MUSHROOM_BLOCK = DIRT, RED_MUSHROOM_BLOCK = COLOR_RED, MUSHROOM_STEM = WOOL, regardless of face properties); leaves (`leavesProperties`: PLANT); shulker boxes (dye color, except purple → TERRACOTTA_PURPLE); snow layer (SNOW, any layer count); water, bubble column, kelp, seagrass (WATER); lava (FIRE).

Other state effects come from the map algorithm, not the block: waterlogging (section 1.3) and axis only via the log lambda.

### 5.3 Blocks with `MapColor.NONE` (invisible to maps; the descent passes through them)

The default color of a block that sets none is `NONE`. The authoritative list (a dump of all 1286 blocks, 151 of them NONE in at least one state) is in [map-color-table.md §4](map-color-table.md). Main groups:
- air, cave_air, void_air, structure_void
- glass and every glass pane (stained **glass blocks** do have their dye color; tinted glass is COLOR_GRAY)
- torches, redstone wire, repeater, comparator, rails, ladder, lever, buttons, tripwire and hook, iron/copper bars and chains, end rod, nether portal
- flower pots and potted plants, cake and candle cakes, mob heads
- barrier and light (unless waterlogged, see 5.2)

## 6. Other factors

| factor | effect | source |
|---|---|---|
| Scale | sample area `s×s`, majority vote, height factor `4/(s+4)`, depth `/s²`, update radius `128/s` | `MapItem.update` |
| Dimension | must equal `data.dimension` or no update; ceiling dimensions use the DIRT/STONE noise and radius/2 | `MapItem.update` |
| Locked | `MapItem.inventoryTick` skips `update` when `data.locked`; locking (cartography table + glass pane, `MapPostProcessing.LOCK` → `MapItem.lockMap` → `MapItemSavedData.locked()`) copies colors, banners, decorations into a new map ID | `CartographyTableMenu`, `MapItem` |
| Scaling (cartography + paper, needs `!locked && scale < 4`) | `MapItemSavedData.scaled()` → `createFresh(centerX, centerZ, scale+1)`: **new blank map** (colors not carried over), re-centered on the larger grid | `MapItem.scaleMap` |
| Cloning (cartography + empty map) | same map ID, same data | `CartographyTableMenu` |
| Explorer maps | `renderBiomePreviewMap`: COLOR_ORANGE / COLOR_BROWN with LOWEST/LOW/NORMAL/HIGH from `BiomeTags.WATER_ON_MAP_OUTLINES` neighbour counts; terrain shading then overwrites pixels as the map is held | `MapItem.renderBiomePreviewMap`, `ExplorationMapFunction` (default zoom 2) |
| Banners / frames / players | **decorations**, rendered as sprites over the texture (`MapRenderer.render`, `MapDecoration`); never change `colors`. `checkBanners` only removes stale banner markers | `MapItemSavedData` |
| Item frame | map drawn with `showOnlyFrame = true` (only decorations with `renderOnFrame`); normal frame uses world light; glow frame uses `lightCoords = 15728850` (`0xF000D2`: sky 15, block ≈ 13; `BRIGHT_MAP_LIGHT_ADJUSTMENT = 30`) | `ItemFrameRenderer` |
| In-hand / frame lighting | `RenderTypes.text` with `lightCoords`: displayed pixels are multiplied by the lightmap. The stored packed byte and `getColorFromPackedId` value are unaffected | `MapRenderer.render` |
| Item icon tint | `assets/minecraft/items/filled_map.json` in 26.3 has no tint source; the map item icon is not colored by map data | jar asset |
| Biome | no effect on terrain map colors (grass, leaves, water use fixed MapColors) | `MapColor`, `Blocks` |

## 7. Verification and caveats

* The RGB values of all 62 colors and the 180/220/255/135 multipliers with floor rounding match minecraft.wiki "Map item format". Its water depth bands match section 2.
* The block-to-color mapping in section 5 was confirmed against a runtime dump of every block state ([tools/MapColorDump.java](tools/MapColorDump.java)).
* The 1-block step result at 1:1 (section 3) was re-run in Java: `1*4.0/5 + (0-0.5)*0.4 = 0.6000000000000001 > 0.6`, so it is HIGH. If someone reimplements this check with exact arithmetic, even-parity pixels would come out NORMAL instead. Mirror the double expression exactly.
* The tie-break rule (first-inserted color wins) comes from Guava's `Multisets.copyHighestCountFirst` (stable sort over a `LinkedHashMultiset`). It has not changed in many Guava releases, but the exact Guava version shipped with 26.3 was not checked.
* Servers running Paper or other forks may change map rendering. These notes describe vanilla.
