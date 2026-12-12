# Build paradigm: trailing-edge finalization in 3 layers

Status: design. It has been verified by simulation ([tools/mapart_sim.py](tools/mapart_sim.py), which re-implements vanilla 26.3 `MapItem.update` line by line, including column stepping, the dither ring and double-precision shading). In every simulated run, all 16384 pixels came out exactly as the blueprint asked. It has **not** been tested in game yet, and not on 2b2t (see §9).

Builds on: [map-updates.md](map-updates.md) (update range, ring, timing) and [map-colors.md](map-colors.md) (shading).

## 1. Problem

* **Input:** a blueprint giving every pixel of a 1:1 (scale 0) overworld map a `(color id, shade)` pair, with shade ∈ {LOW, NORMAL, HIGH}. That is exactly the packed byte `id·4 + shade`.
* **World:** superflat, ground block at `Y = G`. The top ground layer may be dug out (superflat has dirt below it). There is one supply chest per block type.
* **Inventory:** 36 slots. The offhand holds a totem. The hotbar holds a pickaxe, food and the map, which leaves **33 slots for blocks**. Because the offhand is taken, the map is updated only while its hotbar slot is selected.
* **Output:** a map item whose 16384 bytes equal the blueprint.
* **Constraints:**
  * Reuse blocks, so the build needs far fewer than 16384 color blocks plus supports.
  * Build only in 3 block layers. These are **`G .. G+2`**: the ground layer itself plus two above it. Holes dug in the ground layer serve as the lowest reference height (§4.1).
  * A classic staircase build needs columns as tall as the longest monotone run of shades, which is unbounded.

## 2. The facts it rests on

All of these are verified in source (26.3):

1. **A byte is only changed when its pixel is written.** Its final value is whatever was written last. A pixel outside the update disc is never touched (`MapItem.update`, `updateColor`).
2. **A write reads exactly two things, both fresh from the world:** the pixel's own column (surface block color and surface height), and the surface height of the pixel directly north (`imgY − 1`). The north pixel's color and whether the north pixel is written are irrelevant.
3. **The disc** (radius `r = 128` px at scale 0, overworld), with `d²` the squared pixel distance from the player's pixel:
   * `d² ≤ 126²`: always written.
   * `126² < d² < 128²` (the **ring**): written only if `(x + y)` is odd.
   * Otherwise: never written.
4. **Updates happen only while the map is in the main hand (selected slot) or offhand.** Here the offhand holds the totem, so the map sits in a hotbar slot. The bot "holds" it by selecting that slot and "releases" it by switching to the pickaxe or food slot. Selecting the map only at planned spots puts the bot in full control of where updates happen.
5. **At 1:1, shade comes from the height difference with the north neighbor:** `Δh ≥ +1` gives HIGH, `Δh = 0` gives NORMAL, `Δh ≤ −1` gives LOW, on both parities (the double rounding is checked in map-colors.md §3).

## 3. Core idea: finalize pixels on the trailing edge of the disc

The player stays in map column `PX = 64` and moves **south** one block at a time, starting about 108 rows south of the map's north edge and ending about 127 rows south of the map. As the player moves south, map pixels leave the disc across its **northern arc** and are never written again. A pixel's last write happens just before it leaves. That last write is the only one that matters, so the world only has to be right at that moment, and only where that write reads it.

With the player at row `k` and `dy = k − y` (rows north of the player), column `x` has two thresholds:

```
b(x) = max dy with (x−64)² + dy² ≤ 126²      // last row that is always written
c(x) = max dy with (x−64)² + dy² <  128²     // last row written on odd pixels
even pixel (x+y even) is final at  k = y + b(x)
odd  pixel (x+y odd)  is final at  k = y + c(x)
```

| columns | b | c | w = c − b |
|---|---|---|---|
| 64 | 126 | 127 | 1 |
| 49–63, 65–79 | 125 | 127 | 2 |
| … (the arc bends) | … | … | 2 (3 at x = 4, 6, 8, 10, 17, 111, 118, 120, 122, 124) |
| 0 | 108 | 110 | 2 |

The full table comes from `ring_bounds()` in the simulator. The finalizing pixels form an **arc band** 108–128 rows north of the player, sagging by 18 rows between the center and the map's side edges. At standing position `k` the world matters in only two ways, for each pixel being finalized at `k`:

* **its own column:** the right color block on top, at the planned height;
* **its north neighbor's column:** the planned **height**, any block.

Nothing else matters. Pixels south of the band are in the inner disc and get junk written to them; they will be written again correctly when the band reaches them. Pixels north of the band are finished and outside the disc.

## 4. Why the parity ring caps the height at 3 layers

In a classic staircase every pixel is the north neighbor of the next, so heights add up all the way down a column. The ring breaks that chain:

* **Odd pixel `O`, final at `dy = c`.** Its north neighbor is even and sits at `dy = c + 1`, outside the disc, so it is not written. It became final `w + 1 ≥ 2` steps earlier, at `dy = b`. Its column is now a **free reference**: the bot can reset its height to whatever `O` needs, using any block.
* **Even pixel `E`, final at `dy = b`.** Its north neighbor is odd and sits at `dy = b + 1`, which is in the ring, so it is written but is not yet final (unless `w = 1`). Its height is pinned, and that is fine: it is the odd pixel's own planned height.

So each column splits into independent links. Each odd pixel hangs from a free reference, and each even pixel hangs from the odd pixel north of it. **Heights never accumulate.** One fixed assignment ("anchored") proves that three layers are enough. Heights below are **planner levels** 0–3, as used by the simulator. §4.1 maps them to world Y:

| block | HIGH | NORMAL | LOW |
|---|---|---|---|
| odd pixel (its own column) | 2 | 2 | 2 |
| even pixel (its own column), relative to the odd pixel north of it at level 2 | 3 | 2 | 1 |
| free reference north of an odd pixel | 0 | 2 | 3 |

*Heights are surface Y. Anything below the top block is filler, and fillers can be any block that does not map to `NONE`: no glass, no panes.*

### 4.1 Levels in the world, and why the top layer is G+2

| level | surface | how |
|---|---|---|
| 0 | `G−1` | the ground block is mined out: a hole; the dirt below is the surface |
| 1 | `G` | the untouched ground, or the ground block replaced by a color block (mine it, place the color on the dirt below) |
| 2 | `G+1` | one block on the ground |
| 3 | `G+2` | two blocks on the ground (the lower one is any filler) |

An earlier version used `G+1 .. G+3` and never dug. **That cannot be built from the ground.**
* A block at Y is placed by clicking the UP face of the block below it, at height Y. That keeps logs upright and slabs bottom.
* The plugin's `BlockPlacer.find` only clicks a face whose outward side faces the eyes, which stand at feet + 1.62 = `G+2.62`.
* So the top face at `G+3` that a `G+3` block needs is out of reach from the ground.
* With layers `G−1 .. G+2`, every face the bot clicks is at most `G+2`: always below its eyes.

Digging also saves work:
* Level 1 needs no block at all for references.
* Every mined ground block drops dirt, which is free filler.

**Re-leveling window.** After an even pixel's final update (at `k = t_E`), its column becomes the free reference for the odd pixel south of it, which is final at `t_E + w + 1`. Between those two updates the column must be re-leveled to the reference height. That means adding fillers on top or mining the top off; the color no longer matters. During that window the column is never written: it is even and in the ring, or outside the disc.

## 5. Trips

The band is about 120 blocks from the standing position, so the bot cannot edit while it holds the map. The work therefore runs in **trips**. Each trip has one static world and a run of consecutive standing positions:

1. edit the band so that every pixel finalized at positions `k … k+m−1` has its own column and its north neighbor's height right (§3);
2. walk to row `k`, hold the map, step one block south, hold again, and so on up to `k+m−1`;
3. walk back.

**A trip can always cover at least 2 positions,** because every re-level window spans at least 2 steps (`w + 1 ≥ 2`). It can cover more when no column needs a re-level inside it.

**Adaptive heights (recommended planner).** In a static world, the pixels finalized during one trip form short chains in each column. Each chain hangs from a free reference: a pixel finalized in an earlier trip, an odd pixel that becomes final later, or row −1. `solve_trip()` runs a 4-state dynamic program per chain over levels `0 … 3` (pixel tops at level ≥ 1). The executor ([build-state-machine.md](build-state-machine.md) §5.1) picks, among the feasible levels, the ones that need the fewest edits against the world as it stands. The planner greedily extends a trip while every chain still fits. This needs fewer trips and far fewer block edits than the anchored table, and still only uses the 3 layers.

Simulated results (the default columns use 16 update ticks per position, 147 standing positions, 0 wrong pixels in every run):

| blueprint | planner | round trips | blocks placed (= mined) | peak blocks in world | stock: filler + Σ per-color peaks (max for one color) |
|---|---|---|---|---|---|
| random colors and shades | anchored | 62 | 40 181 | 1 315 | 879 + 758 (18) |
| random colors and shades | adaptive | 50 | 26 207 | 790 | 355 + 805 (18) |
| dithered image (16×16 tiles with 4-color palettes, random shades) | adaptive | 48 | 26 160 | 791 | 353 + 1 634 (42) |
| image-like (shade regions) | adaptive | 57 | 27 267 | 854 | 455 + 1 251 (66) |
| all NORMAL | adaptive (64-step cap) | 3 | 16 635 | 8 444 | 304 + 8 237 (168) |

**Ring by ring (implemented):** the plugin caps a trip at 4 standing rows (`BuildPlanner.RING_ROWS`), so the band is always about one ring deep, and mines back every block the build placed as soon as its column is dead, the blocks that replaced the ground included. Then no blueprint keeps more than about 700 blocks standing at once (the all-NORMAL row above drops from 8 444 to about 700, for 37 trips instead of 3), and the depot needs about 1 600–2 600 blocks of stock (build-state-machine.md §5.1, §5.3).

A 4th layer (level 4) cuts random art to 36–39 trips. That is the trade-off if 3 layers is not a hard limit. For art with long flat runs, cap the steps per trip by what the inventory can carry, not by feasibility.

Compare a classic staircase: 16 384 color blocks plus up to tens of thousands of supports, all standing at once, with columns far taller than 3.

## 6. Bot procedure

### Setup

1. **Pick the map cell.** A scale-0 map covers X `[128a − 64, 128a + 63]` and Z likewise (`MapItemSavedData.createFresh`). Use an empty map anywhere inside that cell. Creating it, or holding it before the plan starts, only writes junk that later updates overwrite, so it does no harm.
2. **Clear the work area to flat ground at `G`:**
   * the map area;
   * row −1, the strip just north of the map, which holds the free references for row 0;
   * the walking lane in column `x = centerX` (pixel 64) south of the map, out to about row 255 (127 blocks past the map's south edge).
3. **Place the supply depot outside the sampled area,** where it never affects the map. The sampled area is pixel rows −1..127 and columns 0..127. A good spot is just south of the map beside the lane, because the bot passes it on most trips.
4. **Plan** the full trip list offline from the blueprint (`plan_adaptive`). Each trip yields its edit list, its standing rows and the exact count of each block type it needs.

### Per trip

1. **Restock** at the depot: deposit the blocks recovered from mining, and withdraw what this trip's edits need.
2. **Go to the band** and approach from the south, since the area south of the band is clear. Apply the edits:
   * mine columns no longer needed by any later position, to recycle them;
   * re-level free references;
   * place pixel columns: fillers first, then the color block. Gravity blocks (sand, gravel, concrete powder) are always supported because the column below is filled. Mine from the top down.
   * Place logs upright (`axis=y`) to get their top color (map-color-table.md §3).
3. **Keep the map slot deselected** (pickaxe or food selected) while editing and walking. Updating at an unplanned position (any position north of `k`) re-finalizes band pixels with half-built blocks.
4. **Hold the map** at each standing row in order. Stand exactly in block column `centerX` (pixel 64) and at Z = `centerZ + k − 64 + 0.5`. Select the map's hotbar slot for at least **16 server ticks** so that `step & 15` sweeps every column; use 20 for margin. The simulator shows 8 ticks leaves wrong pixels. Then switch back to the pickaxe slot, step one block south and repeat.
5. **Verify** before leaving the lane:
   * ZenithProxy receives the map's `ClientboundMapItemDataPacket` patches whenever the map is in the inventory.
   * Compare every pixel this trip finalized with the blueprint.
   * If any is wrong, for example after a setback or lag, hold the trip's positions again in the same order. With the world unchanged, the rewrites are identical, so this is safe.
   * Do not try to fix pixels after later trips have run. Any position that reaches a finished pixel also covers the large region around it and writes junk over it.

### Finish

After the last trip, lock the map in a cartography table with a glass pane. This produces a new id holding a copy that never changes. Until then, never hold the original anywhere except at planned positions.

## 7. Materials and inventory (33 block slots)

* **Blocks in the world:** blocks are recycled all the time. At most about **800 blocks** are placed at once. The depot needs about 1 200–2 000 blocks in total, with 18–60 of each color depending on the art. A staircase build needs 16 384 color blocks or more.
* **Recycling rule:** anything below a color top, and every free reference, can be any block that does not map to `NONE`. So a mined color block is reused on the spot as hidden support or as a reference, before any filler is taken from the depot.
* **Everything comes back:** a dead column is mined down to the ground, and a color block that replaced the ground block is mined out too (its hole gets dirt back). After the last trip a recovery pass mines the last bands and returns every block to its chest.
* **The limit is distinct types per load, not block count.** A trip places about 500 blocks along a 128-column arc. Those need one slot per color type, plus slots for the mined blocks being brought back. When the band uses more than about 30 colors, one load cannot do the whole trip.
* **How trips are split:** `inventory_plan()` in the simulator splits each trip's edits, ordered west to east along the arc, into **loads**. Each load is one depot round trip, and it starts with exactly the shortfall per type withdrawn. A load ends when its inventory would go over 33 slots at any point.

| blueprint | trips | depot loads in total | loads per trip |
|---|---|---|---|
| image-like (few colors per region) | 57 | 57 | 1 |
| dithered image (4-color palette per 16×16 tile) | 48 | 96–101 | 1–3 |
| random noise over 59 colors (worst case) | 50 | 636 | 2–16 |

So for typical art the inventory adds about one extra depot visit per trip. Pure noise art is dominated by depot trips. Ways to cut loads:
* put the depot just south of the map next to the lane, so the bot passes it on the way to its standing positions;
* carry sorted **shulker boxes**, where one slot holds 27 stacks;
* plan trips with fewer steps when a band is very colorful. The planner can trade standing positions per trip against loads per trip.

## 8. Rough cost

For random art with the adaptive planner, there are 50 trips. Each trip is about 2 × 120 blocks of walking between the band and the lane, plus about 130 blocks along the arc: roughly 18 000 blocks of walking. The extra depot loads from §7 come on top of that: about 50 extra depot-to-band legs for dithered art. The trip also involves about 26 000 placements, as many breaks, and 147 holds of about 1 s each. Placing and mining dominate.

**Second-account variant (not simulated, same schedule):** one account builds while a second stands on the lane holding a copy of the map (same id, cloned in a cartography table). The holder selects the map only when the builder reports that the band is ready. This removes all walking between the band and the lane.

## 9. Limits and risks

* **WATER (id 12)** is shaded by depth, not height (map-colors.md §2).
  * Within 3 layers only HIGH works: use a waterlogged bottom slab on a solid block, which is depth 1.
  * NORMAL needs depth 5–6 and LOW needs depth ≥ 10, which means pits below `G`. That is not supported.
  * The planner should reject WATER with those shades, or remap it.
  * A water pixel's height for its south neighbor is the slab's Y.
* **Unstable colors:** coral dies (and turns gray) out of water, copper oxidizes, wheat grows. Avoid them, or place them just before their final update.
* **Position accuracy:** the plan assumes the player's pixel is exactly (64, k), meaning `floor(player.x − centerX) = 0` and `floor(player.z − centerZ) = k − 64`. A setback into a neighboring column changes `b` and `c` for the whole arc. Verify the server-side position before selecting the map.
* **Other holders:** anyone else holding a copy of the map id also updates it at their own position. Keep the map private until it is locked.
* **Server differences:** vanilla loads band chunks synchronously, 108–128 blocks from the holder. 2b2t runs a modified server, so check with a small test map that pixels at that distance update, before relying on the plan.
* **Map scale:** the scheme assumes scale 0, the only scale where a 1-block step always shades. At larger scales shades come from averaged heights (map-colors.md §3) and the ring is 2 px = 2·2^s blocks wide; the same idea applies, but the height table is different.

## 10. Simulator

```bash
python3 -I doc/tools/mapart_sim.py <seed> <random|dither|smooth|flat> <adaptive|anchored>
```

* It prints wrong pixels, trips, placements, peak blocks, stock, and depot loads at 33 block slots.
* `plan()` and `plan_adaptive()` are the reference planners to port into the plugin.
* `Map.update` is the vanilla reference used to check them.
* Negative controls: swapping the parity roles leaves 11 276 wrong pixels, and holding for 8 ticks instead of 16 leaves 60.
