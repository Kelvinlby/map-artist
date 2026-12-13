# Map-art platform (design)

The physical site one build task needs: the map cell, the lane, and the station yard. It satisfies the inputs of
[build-state-machine.md](build-state-machine.md) §1 and the scheduler rules of §10, and puts every station on the bot's
path (layout A in §8, the fastest layout simulated). `plugin/maplab/` builds exactly this on the local lab server.

All positions are relative to the cell: `cx = 128a`, `cz = 128b`, ground block at `Y = G` (superflat: `G = -61`).

Each agent has one platform, fixed for good, set in its own config file (`platform`: `a`, `b`, `groundY` = `G`,
`airplace`, `xpBath`, `xpLeverInverted` (true when the bath runs while its lever is off), `filler`: the support and reference block, default `minecraft:resin_block` (Block of Resin), `stations`: any station built off its spot below, as `[x, y, z]`; protocol/agent-api.md). The agent derives every station below from it
(`plugin/.../build/Yard.java`); no position ever leaves the agent, so the website cannot see where a platform is.
Map row `r` is block `z = cz - 64 + r`; the map's south edge is row 127 (`z = cz + 63`).

## 1. Areas

| area | blocks | rule |
|---|---|---|
| **Cell** (map rows 0..127, columns 0..127) | X `[cx-64, cx+63]`, Z `[cz-64, cz+63]` | flat ground at `G` with solid ground at `G-1`, nothing above `G` before the build |
| **North strip** (row -1) | Z `cz-65` | flat ground: the free references of row 0. It is the south row of the cell to the north |
| **Lane** (column 64, rows 100..255) | X `cx`, Z `[cz+36, cz+191]` | flat ground, nothing built on it, ever. Rows 128..255 lie in the cell to the south |
| **Station yard** (rows 130..160) | X `[cx-6, cx+6]`, Z `[cz+66, cz+96]` | stations on both sides of the lane, never on it |
| **Safe spot** (row 148) | `(cx, G+1, cz+84)` | on the lane in the yard: outside the sampled area, on the way to everything |

Rows 128..129 (`z = cz+64 .. cz+65`) are left empty between the map and the yard, so nothing in the yard can ever be
sampled (the sampled area ends at row 127).

The whole platform (cell, north strip, lane, yard) is lit to light level 8 or more on a survival server: mobs are the
attack event of §6.2, and the bot has no weapon by default. Light it with blocks that do not stand in the cell (lamps
on the yard, light from below the ground, or a fully lit grid of light blocks placed and removed by an admin).

## 2. Station yard

The lane runs north-south through the middle of the yard. The bot walks on the lane and on the shoulders next to it
(`cx-1` and `cx+1`, kept clear), and every station is within reach from there (≤ 3 blocks).

```
        z        west (x = cx-6 .. cx-1)            lane cx         east (x = cx+1 .. cx+6)
  cz+66  ............ D(cx-2)  .                     |          .  R0 (cx+2)   R20 (cx+5)
  cz+68  ............ F(cx-2)  .                     |          .  R1          R21
  cz+70  ............ P(cx-2)  .                     |          .  R2          R22
  cz+72  ............ T(cx-2)  .                     |          .  R3          ...
  cz+74  ............ A(cx-2)  .                     |          .  R4
  cz+76  clock(cx-8..cx-4) X(bath cx-3)                      |          .  ...
  cz+78                                              |          .  R9  (cz+84)
  cz+80  spawn (cx-2, G+1, cz+80)                    |
  cz+84                                    safe spot @
```

| station | block | notes |
|---|---|---|
| dump chest `D` | `(cx-2, G+1, cz+66)` | the bot's own items go here; tools (pickaxes, shovels, axes, all with Silk Touch so every mined block drops itself) and totems come from here |
| food chest `F` | `(cx-2, G+1, cz+68)` | one food type, high saturation (golden carrots) |
| product chest `P` | `(cx-2, G+1, cz+70)` | locked maps go here; empty it often (it fills at 27 maps) |
| cartography table `T` | `(cx-2, G+1, cz+72)` | fixed; the only vanilla way to lock a map |
| anvil `A` | `(cx-2, G+1, cz+74)` | the locked map is renamed here with the task's name (one level, from the xp bath when short); anvils wear out with use, so replace a damaged one. Optional: without it maps go out unnamed |
| restock chests `R0..R19` | `(cx+2, G+1, cz+66+2i)` | the default chest grid (four columns, R0..R79), every other block so neighbors never merge into double chests; or any chests the config lists (`platform.restockChests`). Nothing ties a chest to an item: the agent reads them all at a task's start and takes each color, the filler, maps and glass panes from wherever they are |
| overflow `R20..R39` | `(cx+5, G+1, cz+66+2i)` | for palettes over 17 colors; opened from the aisle `cx+4`, kept clear |
| xp bath `X` | feet in `(cx-3, G+1, cz+76)` | §3 |
| spawn point | `(cx-2, G+1, cz+80)` | a bed or `/spawnpoint`; within 50 blocks of the dump chest (§1), so a death never strands the map |

Chests need air above them (a block on top keeps them shut). Single chests one block apart never merge.

**Stock.** Each restock chest holds 27 stacks (1 728 blocks), more than the 18–66 peak per color the planner reports
(build-paradigm §5), so one chest per color is enough for a whole map; the filler chest holds the ~350–450 filler. The
agent sends supply requests (§6.2) before a chest runs dry.

## 3. XP bath

A lever-operated bottle dispenser (§1 `xpBath`, §6.4). While the lever is on, a torch clock fires the dispenser about
once a second at the bot's head; turning the lever off stops it on the next pulse. Verified in the lab: 20 bottles in
20 s with the lever on, none with it off, no torch burnout. A machine built the other way round, running while its lever is off, is fine too: set `platform.xpLeverInverted` and the agent reads the lever that way: powered means running, or unpowered on an inverted machine.

How it works: the lever hangs from the ceiling block `C` and powers it. An inverter torch `I` on `C` goes off, which
releases block `X`; the clock torch `T` on `X` then toggles through two repeaters `R1`, `R2` that loop back into `X`.
The pulse line runs on to dust on top of the dispenser. With the lever off, `I` is lit, keeps `X` powered and holds `T`
off. **No dust may touch `C`:** a strongly powered `C` would power that dust constantly and the dispenser would fire
only once (the first lab build made this mistake). A comparator clock (subtract mode, output looped into its side) was
also tried and settled at a steady output instead of oscillating.

With `B = (bx, G+1, bz) = (cx-3, G+1, cz+76)` the feet block, and `x = bx-3`:

| block | at | role |
|---|---|---|
| ceiling `C` (stone) | `(bx, G+3, bz)` | above the bot's head |
| **lever**, `face=ceiling` | `(bx, G+2, bz)` | in the block above `xpBath`, as §1 allows; powers `C` |
| `I`: redstone wall torch, `facing=west` | `(bx-1, G+3, bz)` | on `C`'s west face; off while the lever is on |
| dust | `(bx-2, G+3, bz)` | `I` → `X` |
| `X` (stone) | `(x, G+3, bz)` | |
| `T`: redstone wall torch, `facing=west` | `(x-1, G+3, bz)` | on `X`'s west face: the clock |
| `R1`: repeater, `facing=north`, delay 2 | `(x-1, G+3, bz+1)` | input `T`, output south |
| dust | `(x-1, G+3, bz+2)`, `(x, G+3, bz+2)` | |
| `R2`: repeater, `facing=south`, delay 2 | `(x, G+3, bz+1)` | output north into `X`. Two 2-tick repeaters give a 10-tick half period: 6 toggles per 60 ticks, under the burnout limit of 8 |
| dust | `(bx-2, G+3, bz+2)`, `(bx-1, G+3, bz+2)`, `(bx, G+3, bz+2)` | the pulse line; the last one sits on the dispenser |
| dispenser, `facing=north`, `experience_bottle` | `(bx, G+2, bz+2)` | fires through the open block `(bx, G+2, bz+1)` at the bot's head |
| stone | walls: west `(bx-1, G+1..G+2, bz)`, north `(bx, G+1..G+2, bz-1)`, south `(bx, G+1, bz+1)`; under the dispenser `(bx, G+1, bz+2)`; supports at `G+2` under every dust and repeater | the bath is entered from the east (`bx+1`), which stays open |

(Repeater and comparator `facing` is the side the input comes from.) Bottles break on contact with the bot and the orbs
fly to it; mending repairs the held mending tool (§6.4). 9 stacks = 576 bottles ≈ 4 000 XP ≈ 8 000 durability; about
14 durability per second.

## 4. Rules for placing platforms

The website cannot see platforms, so these rules are kept by whoever configures the agents.

* A running build reserves its cell, the north strip and its lane (§10). So the cells directly north and south cannot
  be built at the same time, but cells east and west can.
* The yard is in the cell to the south (rows 130..160 of this cell's lane). That cell cannot be built while its north
  neighbor's yard stands in it. A row of cells is therefore built in two passes, or every second row of cells is kept
  as yards: the cells of row `b` use yards in row `b+1`, and row `b+1` is never mapped.
* Stations belong to one build at a time: two agents never share a product chest or a bath (a bath fires at whoever
  stands in it), while restock chests may be shared by builds of the same palette.

## 5. Lab instance

`plugin/maplab/maplab.sh platform` builds this platform for cell `(0, 0)` on the lab's superflat world (`G = -61`), with
the stations stocked for the lab blueprint, writes it into the lab agent's config, and `maplab.sh task` sends a matching
task. See `plugin/maplab/README.md`.
