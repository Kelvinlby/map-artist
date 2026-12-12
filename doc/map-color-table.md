# Map color reference table (Minecraft Java 26.3)

Companion to [map-colors.md](map-colors.md) (pipeline) and [map-updates.md](map-updates.md) (update range).

Generated from the 26.3 game itself, not by hand. A small Java program ([tools/MapColorDump.java](tools/MapColorDump.java), run with the 26.3 jar and its libraries on the classpath) bootstraps the vanilla 26.3 registries from `minecraft-merged.jar` and calls `BlockState.getMapColor(...)` on **every block state** (1286 blocks, 35723 states). That covers every helper factory (logs, beds, `ColorCollection` dye families, `ofFullCopy`/`ofLegacyCopy` stairs/slabs/walls, `waterloggedMapColor`, lambdas) exactly as the game resolves them. Colour constants and shading come from `net/minecraft/world/level/material/MapColor.java` and `net/minecraft/util/ARGB.java` (decompiled 26.3).

## Key facts from source

- **Default map colour** when a block sets none: `MapColor.NONE` (`BlockBehaviour.Properties.mapColor = state -> MapColor.NONE`). Copies (`ofLegacyCopy`, and `ofFullCopy` which calls it) copy the source block's `mapColor` function, so stairs, slabs and walls use their base block's colour.
- **Shading**: `calculateARGBColor(b) = ARGB.scaleRGB(opaque(col), b.modifier)` with the **int** overload: each channel is `clamp((long)ch * modifier / 255, 0, 255)`, i.e. `ch * m // 255` (floor). NONE always gives 0 (fully transparent).
- **Brightness** (`MapColor.Brightness`): LOW id 0 x180, NORMAL id 1 x220, HIGH id 2 x255 (base colour unchanged), LOWEST id 3 x135.
- **Packed byte** = `(byte)(id << 2 | brightness.id)`. Ids 0-3 (NONE) are transparent; `getColorFromPackedId` reads `packed & 0xFF`.
- **The terrain renderer never produces LOWEST.** `MapItem.update` picks only HIGH/NORMAL/LOW from height differences (water: from depth plus a checkerboard dither). LOWEST appears only when map data is written directly, e.g. by map-art tools that set colours themselves, so in-world staircase map art has **3 usable shades per colour**.
- **Height shading**: a pixel is HIGH if the block is higher than the pixel to its north (the previous row, `imgY-1`), LOW if lower, NORMAL if equal (at 1:1 the test is `Δh·4/5 ± 0.2` against ±0.6, so any 1-block step gives HIGH or LOW on **every** pixel. On even-parity pixels that relies on double rounding: 0.8−0.2 = 0.6000000000000001 > 0.6. At larger scales see [map-colors.md §3](map-colors.md)). Water instead uses depth: on even-parity pixels, depth 1-4 -> HIGH, 5-9 -> NORMAL, >=10 -> LOW; on odd-parity pixels (`(x+z)&1`) the extra 0.2 shifts the bands to 1-2 HIGH, 3-6 NORMAL, >=7 LOW (computed with Java double arithmetic, since 0.7+0.2 > 0.9). Depth is averaged over the scale area.
- **NONE blocks are looked through**: the renderer walks down the column from the WORLD_SURFACE heightmap while `getMapColor == NONE`.
- **Fluids**: if the found block has a fluid and its top face is not sturdy, the renderer uses the fluid's legacy block (`getCorrectStateForFluidBlock`). In practice a **waterlogged non-full block (slab, stair, fence, ...) shows as WATER**, and a waterlogged full block keeps its own colour. Lava gives FIRE (id 4).
- **Grass/mycelium/nylium** turn to dirt/netherrack only when an opaque block covers them, which a map-art top layer never does, so they are listed as practical. Silk Touch is needed to collect them.
- **Nether-type dimensions** (`hasCeiling`) ignore blocks and show DIRT/STONE noise.
- **Base RGB differences vs minecraft.wiki "Map item format": none.** Both list 62 colours (ids 0-61), and the wiki states the same 180/220/255/135 multipliers with floor rounding.

## 1. Colour table

62 MapColor constants (ids 0-61; 62-63 unused of the 64-slot array). 61 are non-NONE, giving 183 in-world shades (3 each) or 244 shades counting LOWEST.

Packed columns are `unsigned / signed byte`.

| id | field | base | LOW x180 (b0) | NORMAL x220 (b1) | HIGH x255 (b2) | LOWEST x135 (b3) | packed b0 | b1 | b2 | b3 |
|---|---|---|---|---|---|---|---|---|---|---|
| 0 | NONE | transparent | transparent | transparent | transparent | transparent | 0 / 0 | 1 / 1 | 2 / 2 | 3 / 3 |
| 1 | GRASS | #7FB238 | #597D27 | #6D9930 | #7FB238 | #435E1D | 4 / 4 | 5 / 5 | 6 / 6 | 7 / 7 |
| 2 | SAND | #F7E9A3 | #AEA473 | #D5C98C | #F7E9A3 | #827B56 | 8 / 8 | 9 / 9 | 10 / 10 | 11 / 11 |
| 3 | WOOL | #C7C7C7 | #8C8C8C | #ABABAB | #C7C7C7 | #696969 | 12 / 12 | 13 / 13 | 14 / 14 | 15 / 15 |
| 4 | FIRE | #FF0000 | #B40000 | #DC0000 | #FF0000 | #870000 | 16 / 16 | 17 / 17 | 18 / 18 | 19 / 19 |
| 5 | ICE | #A0A0FF | #7070B4 | #8A8ADC | #A0A0FF | #545487 | 20 / 20 | 21 / 21 | 22 / 22 | 23 / 23 |
| 6 | METAL | #A7A7A7 | #757575 | #909090 | #A7A7A7 | #585858 | 24 / 24 | 25 / 25 | 26 / 26 | 27 / 27 |
| 7 | PLANT | #007C00 | #005700 | #006A00 | #007C00 | #004100 | 28 / 28 | 29 / 29 | 30 / 30 | 31 / 31 |
| 8 | SNOW | #FFFFFF | #B4B4B4 | #DCDCDC | #FFFFFF | #878787 | 32 / 32 | 33 / 33 | 34 / 34 | 35 / 35 |
| 9 | CLAY | #A4A8B8 | #737681 | #8D909E | #A4A8B8 | #565861 | 36 / 36 | 37 / 37 | 38 / 38 | 39 / 39 |
| 10 | DIRT | #976D4D | #6A4C36 | #825E42 | #976D4D | #4F3928 | 40 / 40 | 41 / 41 | 42 / 42 | 43 / 43 |
| 11 | STONE | #707070 | #4F4F4F | #606060 | #707070 | #3B3B3B | 44 / 44 | 45 / 45 | 46 / 46 | 47 / 47 |
| 12 | WATER | #4040FF | #2D2DB4 | #3737DC | #4040FF | #212187 | 48 / 48 | 49 / 49 | 50 / 50 | 51 / 51 |
| 13 | WOOD | #8F7748 | #645432 | #7B663E | #8F7748 | #4B3F26 | 52 / 52 | 53 / 53 | 54 / 54 | 55 / 55 |
| 14 | QUARTZ | #FFFCF5 | #B4B1AC | #DCD9D3 | #FFFCF5 | #878581 | 56 / 56 | 57 / 57 | 58 / 58 | 59 / 59 |
| 15 | COLOR_ORANGE | #D87F33 | #985924 | #BA6D2C | #D87F33 | #72431B | 60 / 60 | 61 / 61 | 62 / 62 | 63 / 63 |
| 16 | COLOR_MAGENTA | #B24CD8 | #7D3598 | #9941BA | #B24CD8 | #5E2872 | 64 / 64 | 65 / 65 | 66 / 66 | 67 / 67 |
| 17 | COLOR_LIGHT_BLUE | #6699D8 | #486C98 | #5884BA | #6699D8 | #365172 | 68 / 68 | 69 / 69 | 70 / 70 | 71 / 71 |
| 18 | COLOR_YELLOW | #E5E533 | #A1A124 | #C5C52C | #E5E533 | #79791B | 72 / 72 | 73 / 73 | 74 / 74 | 75 / 75 |
| 19 | COLOR_LIGHT_GREEN | #7FCC19 | #599011 | #6DB015 | #7FCC19 | #436C0D | 76 / 76 | 77 / 77 | 78 / 78 | 79 / 79 |
| 20 | COLOR_PINK | #F27FA5 | #AA5974 | #D06D8E | #F27FA5 | #804357 | 80 / 80 | 81 / 81 | 82 / 82 | 83 / 83 |
| 21 | COLOR_GRAY | #4C4C4C | #353535 | #414141 | #4C4C4C | #282828 | 84 / 84 | 85 / 85 | 86 / 86 | 87 / 87 |
| 22 | COLOR_LIGHT_GRAY | #999999 | #6C6C6C | #848484 | #999999 | #515151 | 88 / 88 | 89 / 89 | 90 / 90 | 91 / 91 |
| 23 | COLOR_CYAN | #4C7F99 | #35596C | #416D84 | #4C7F99 | #284351 | 92 / 92 | 93 / 93 | 94 / 94 | 95 / 95 |
| 24 | COLOR_PURPLE | #7F3FB2 | #592C7D | #6D3699 | #7F3FB2 | #43215E | 96 / 96 | 97 / 97 | 98 / 98 | 99 / 99 |
| 25 | COLOR_BLUE | #334CB2 | #24357D | #2C4199 | #334CB2 | #1B285E | 100 / 100 | 101 / 101 | 102 / 102 | 103 / 103 |
| 26 | COLOR_BROWN | #664C33 | #483524 | #58412C | #664C33 | #36281B | 104 / 104 | 105 / 105 | 106 / 106 | 107 / 107 |
| 27 | COLOR_GREEN | #667F33 | #485924 | #586D2C | #667F33 | #36431B | 108 / 108 | 109 / 109 | 110 / 110 | 111 / 111 |
| 28 | COLOR_RED | #993333 | #6C2424 | #842C2C | #993333 | #511B1B | 112 / 112 | 113 / 113 | 114 / 114 | 115 / 115 |
| 29 | COLOR_BLACK | #191919 | #111111 | #151515 | #191919 | #0D0D0D | 116 / 116 | 117 / 117 | 118 / 118 | 119 / 119 |
| 30 | GOLD | #FAEE4D | #B0A836 | #D7CD42 | #FAEE4D | #847E28 | 120 / 120 | 121 / 121 | 122 / 122 | 123 / 123 |
| 31 | DIAMOND | #5CDBD5 | #409A96 | #4FBCB7 | #5CDBD5 | #307370 | 124 / 124 | 125 / 125 | 126 / 126 | 127 / 127 |
| 32 | LAPIS | #4A80FF | #345AB4 | #3F6EDC | #4A80FF | #274387 | 128 / -128 | 129 / -127 | 130 / -126 | 131 / -125 |
| 33 | EMERALD | #00D93A | #009928 | #00BB32 | #00D93A | #00721E | 132 / -124 | 133 / -123 | 134 / -122 | 135 / -121 |
| 34 | PODZOL | #815631 | #5B3C22 | #6F4A2A | #815631 | #442D19 | 136 / -120 | 137 / -119 | 138 / -118 | 139 / -117 |
| 35 | NETHER | #700200 | #4F0100 | #600100 | #700200 | #3B0100 | 140 / -116 | 141 / -115 | 142 / -114 | 143 / -113 |
| 36 | TERRACOTTA_WHITE | #D1B1A1 | #937C71 | #B4988A | #D1B1A1 | #6E5D55 | 144 / -112 | 145 / -111 | 146 / -110 | 147 / -109 |
| 37 | TERRACOTTA_ORANGE | #9F5224 | #703919 | #89461F | #9F5224 | #542B13 | 148 / -108 | 149 / -107 | 150 / -106 | 151 / -105 |
| 38 | TERRACOTTA_MAGENTA | #95576C | #693D4C | #804B5D | #95576C | #4E2E39 | 152 / -104 | 153 / -103 | 154 / -102 | 155 / -101 |
| 39 | TERRACOTTA_LIGHT_BLUE | #706C8A | #4F4C61 | #605D77 | #706C8A | #3B3949 | 156 / -100 | 157 / -99 | 158 / -98 | 159 / -97 |
| 40 | TERRACOTTA_YELLOW | #BA8524 | #835D19 | #A0721F | #BA8524 | #624613 | 160 / -96 | 161 / -95 | 162 / -94 | 163 / -93 |
| 41 | TERRACOTTA_LIGHT_GREEN | #677535 | #485225 | #58642D | #677535 | #363D1C | 164 / -92 | 165 / -91 | 166 / -90 | 167 / -89 |
| 42 | TERRACOTTA_PINK | #A04D4E | #703637 | #8A4243 | #A04D4E | #542829 | 168 / -88 | 169 / -87 | 170 / -86 | 171 / -85 |
| 43 | TERRACOTTA_GRAY | #392923 | #281C18 | #31231E | #392923 | #1E1512 | 172 / -84 | 173 / -83 | 174 / -82 | 175 / -81 |
| 44 | TERRACOTTA_LIGHT_GRAY | #876B62 | #5F4B45 | #745C54 | #876B62 | #473833 | 176 / -80 | 177 / -79 | 178 / -78 | 179 / -77 |
| 45 | TERRACOTTA_CYAN | #575C5C | #3D4040 | #4B4F4F | #575C5C | #2E3030 | 180 / -76 | 181 / -75 | 182 / -74 | 183 / -73 |
| 46 | TERRACOTTA_PURPLE | #7A4958 | #56333E | #693E4B | #7A4958 | #40262E | 184 / -72 | 185 / -71 | 186 / -70 | 187 / -69 |
| 47 | TERRACOTTA_BLUE | #4C3E5C | #352B40 | #41354F | #4C3E5C | #282030 | 188 / -68 | 189 / -67 | 190 / -66 | 191 / -65 |
| 48 | TERRACOTTA_BROWN | #4C3223 | #352318 | #412B1E | #4C3223 | #281A12 | 192 / -64 | 193 / -63 | 194 / -62 | 195 / -61 |
| 49 | TERRACOTTA_GREEN | #4C522A | #35391D | #414624 | #4C522A | #282B16 | 196 / -60 | 197 / -59 | 198 / -58 | 199 / -57 |
| 50 | TERRACOTTA_RED | #8E3C2E | #642A20 | #7A3327 | #8E3C2E | #4B1F18 | 200 / -56 | 201 / -55 | 202 / -54 | 203 / -53 |
| 51 | TERRACOTTA_BLACK | #251610 | #1A0F0B | #1F120D | #251610 | #130B08 | 204 / -52 | 205 / -51 | 206 / -50 | 207 / -49 |
| 52 | CRIMSON_NYLIUM | #BD3031 | #852122 | #A3292A | #BD3031 | #641919 | 208 / -48 | 209 / -47 | 210 / -46 | 211 / -45 |
| 53 | CRIMSON_STEM | #943F61 | #682C44 | #7F3653 | #943F61 | #4E2133 | 212 / -44 | 213 / -43 | 214 / -42 | 215 / -41 |
| 54 | CRIMSON_HYPHAE | #5C191D | #401114 | #4F1519 | #5C191D | #300D0F | 216 / -40 | 217 / -39 | 218 / -38 | 219 / -37 |
| 55 | WARPED_NYLIUM | #167E86 | #0F585E | #126C73 | #167E86 | #0B4246 | 220 / -36 | 221 / -35 | 222 / -34 | 223 / -33 |
| 56 | WARPED_STEM | #3A8E8C | #286462 | #327A78 | #3A8E8C | #1E4B4A | 224 / -32 | 225 / -31 | 226 / -30 | 227 / -29 |
| 57 | WARPED_HYPHAE | #562C3E | #3C1F2B | #4A2535 | #562C3E | #2D1720 | 228 / -28 | 229 / -27 | 230 / -26 | 231 / -25 |
| 58 | WARPED_WART_BLOCK | #14B485 | #0E7F5D | #119B72 | #14B485 | #0A5F46 | 232 / -24 | 233 / -23 | 234 / -22 | 235 / -21 |
| 59 | DEEPSLATE | #646464 | #464646 | #565656 | #646464 | #343434 | 236 / -20 | 237 / -19 | 238 / -18 | 239 / -17 |
| 60 | RAW_IRON | #D8AF93 | #987B67 | #BA967E | #D8AF93 | #725C4D | 240 / -16 | 241 / -15 | 242 / -14 | 243 / -13 |
| 61 | GLOW_LICHEN | #7FA796 | #597569 | #6D9081 | #7FA796 | #43584F | 244 / -12 | 245 / -11 | 246 / -10 | 247 / -9 |

## 2. Blocks per colour

Legend for the block lists: plain = single colour in all states; `*` = state-dependent (see section 3); `(G)` = gravity / falls; `(N)` = not a full-cube collision shape (slab, carpet, plant, ...), usually needs support or leaves a gap; `(X)` = no block item or not survival-obtainable; `(V)` = changes colour over time (see note). Lists come from the runtime dump and include every registered block, including technical ones.

**Practical** = full-cube collision, no gravity, has an item, survival-obtainable, and the same colour in every state. Blocks that change colour over time are listed separately. Gravity blocks get their own line because they need a support layer or careful placement order. Transparent-render full cubes (leaves, ice, slime, honey, tinted glass...) still count, since the map only cares about the colour.

### 0 NONE
See section 4.

### 1 GRASS (#7FB238)
- **Practical:** grass_block, slime_block
- All 2 blocks: grass_block, slime_block

### 2 SAND (#F7E9A3)
- **Practical:** birch_planks, bone_block, end_stone, glowstone, sandstone, cut_sandstone, end_stone_bricks, smooth_sandstone (+5 more)
- **Full blocks, state-dependent:** birch_log (axis=y -> SAND, axis=x/z -> QUARTZ)
- **Gravity:** sand, scaffolding, suspicious_sand
- All 40 blocks: birch_door(N), birch_fence(N), birch_fence_gate(N), birch_hanging_sign(N), birch_log*, birch_planks, birch_pressure_plate(N), birch_shelf(N), birch_sign(N), birch_slab(N), birch_stairs(N), birch_trapdoor(N), birch_wall_hanging_sign(N), birch_wall_sign(N), birch_wood, bone_block, candle(N), chiseled_sandstone, cut_sandstone, cut_sandstone_slab(N), end_stone, end_stone_brick_slab(N), end_stone_brick_stairs(N), end_stone_brick_wall(N), end_stone_bricks, glowstone, ochre_froglight, sand(G), sandstone, sandstone_slab(N), sandstone_stairs(N), sandstone_wall(N), scaffolding(G)(N), smooth_sandstone, smooth_sandstone_slab(N), smooth_sandstone_stairs(N), stripped_birch_log, stripped_birch_wood, suspicious_sand(G)(X), turtle_egg(N)

### 3 WOOL (#C7C7C7)
- **Practical:** mushroom_stem
- All 19 blocks: black_bed*(N), blue_bed*(N), brown_bed*(N), cobweb(N), cyan_bed*(N), gray_bed*(N), green_bed*(N), light_blue_bed*(N), light_gray_bed*(N), lime_bed*(N), magenta_bed*(N), mushroom_stem, orange_bed*(N), pink_bed*(N), purple_bed*(N), red_bed*(N), white_bed*(N), white_candle(N), yellow_bed*(N)

### 4 FIRE (#FF0000)
- **Practical:** redstone_block, tnt
- All 4 blocks: fire(N)(X), lava(N)(X), redstone_block, tnt

### 5 ICE (#A0A0FF)
- **Practical:** blue_ice, packed_ice
- **Changes over time:** ice (melts near light >11; turns to water if broken)
- All 4 blocks: blue_ice, frosted_ice(X), ice(V), packed_ice

### 6 METAL (#A7A7A7)
- **Practical:** iron_block, lodestone, pale_oak_leaves
- **Gravity:** anvil, chipped_anvil, damaged_anvil
- All 25 blocks: anvil(G)(N), brewing_stand(N), chipped_anvil(G)(N), closed_eyeblossom(N), copper_lantern(N), damaged_anvil(G)(N), exposed_copper_lantern(N), grindstone(N), heavy_core(N), heavy_weighted_pressure_plate(N), iron_block, iron_door(N), iron_trapdoor(N), lantern(N), lodestone, oxidized_copper_lantern(N), pale_oak_leaves, pale_oak_sapling(N), poplar_sapling(N), soul_lantern(N), waxed_copper_lantern(N), waxed_exposed_copper_lantern(N), waxed_oxidized_copper_lantern(N), waxed_weathered_copper_lantern(N), weathered_copper_lantern(N)

### 7 PLANT (#007C00)
- **Practical:** oak_leaves, birch_leaves, acacia_leaves, azalea_leaves, jungle_leaves, spruce_leaves, dark_oak_leaves, mangrove_leaves (+1 more)
- **Full blocks, state-dependent:** bamboo_block (axis=x/z -> PLANT, axis=y -> COLOR_YELLOW)
- All 70 blocks: acacia_leaves, acacia_sapling(N), allium(N), attached_melon_stem(N)(X), attached_pumpkin_stem(N)(X), azalea(N), azalea_leaves, azure_bluet(N), bamboo(N), bamboo_block*, beetroots(N), big_dripleaf(N), big_dripleaf_stem(N), birch_leaves, birch_sapling(N), blue_orchid(N), bush(N), cactus(N), carrots(N), cave_vines(N), cave_vines_plant(N)(X), cocoa(N), cornflower(N), dandelion(N), dark_oak_leaves, dark_oak_sapling(N), fern(N), firefly_bush(N), flowering_azalea(N), flowering_azalea_leaves, golden_dandelion(N), jungle_leaves, jungle_sapling(N), large_fern(N), lilac(N), lily_of_the_valley(N), lily_pad(N), mangrove_leaves, mangrove_propagule(N), melon_stem(N), oak_leaves, oak_sapling(N), orange_tulip(N), oxeye_daisy(N), peony(N), pink_petals(N), pink_tulip(N), pitcher_crop(N), pitcher_plant(N), poppy(N), potatoes(N), pumpkin_stem(N), red_tulip(N), rose_bush(N), short_grass(N), small_dripleaf(N), spore_blossom(N), spruce_leaves, spruce_sapling(N), sugar_cane(N), sunflower(N), sweet_berry_bush(N), tall_grass(N), torchflower(N), torchflower_crop(N), vine(N), wheat*(N), white_tulip(N), wildflowers(N), wither_rose(N)

### 8 SNOW (#FFFFFF)
- **Practical:** white_concrete, white_wool, snow_block, white_glazed_terracotta, white_shulker_box, white_stained_glass
- **Gravity:** white_concrete_powder
- All 15 blocks: powder_snow(N), snow(N), snow_block, white_bed*(N), white_carpet(N), white_concrete, white_concrete_powder(G), white_concrete_slab(N), white_concrete_stairs(N), white_glazed_terracotta, white_shulker_box, white_stained_glass, white_wool, white_wool_slab(N), white_wool_stairs(N)

### 9 CLAY (#A4A8B8)
- **Practical:** clay
- All 7 blocks: clay, infested_chiseled_stone_bricks(X), infested_cobblestone(X), infested_cracked_stone_bricks(X), infested_mossy_stone_bricks(X), infested_stone(X), infested_stone_bricks(X)

### 10 DIRT (#976D4D)
- **Practical:** jungle_planks, brown_mushroom_block, granite, jukebox, packed_mud, coarse_dirt, jungle_wood (+4 more). Not plain dirt: grass spreads onto it in daylight (a lab build lost DIRT pixels to GRASS this way), and the agent uses dirt as filler
- **Full blocks, state-dependent:** jungle_log (axis=y -> DIRT, axis=x/z -> PODZOL)
- All 33 blocks: brown_mushroom_block, coarse_dirt, dirt, dirt_path(N)(X), farmland(N)(X), granite, granite_slab(N), granite_stairs(N), granite_wall(N), hanging_roots(N), jukebox, jungle_door(N), jungle_fence(N), jungle_fence_gate(N), jungle_hanging_sign(N), jungle_log*, jungle_planks, jungle_pressure_plate(N), jungle_shelf(N), jungle_sign(N), jungle_slab(N), jungle_stairs(N), jungle_trapdoor(N), jungle_wall_hanging_sign(N), jungle_wall_sign(N), jungle_wood, packed_mud, polished_granite, polished_granite_slab(N), polished_granite_stairs(N), rooted_dirt, stripped_jungle_log, stripped_jungle_wood

### 11 STONE (#707070)
- **Practical:** stone, cobblestone, redstone_ore, smooth_stone, stone_bricks, piston, smoker, crafter (+20 more)
- **Full blocks, state-dependent:** acacia_log (axis=x/z -> STONE, axis=y -> COLOR_ORANGE), pale_oak_log (axis=x/z -> STONE, axis=y -> QUARTZ)
- **Gravity:** gravel, suspicious_gravel
- All 66 blocks: acacia_log*, andesite, andesite_slab(N), andesite_stairs(N), andesite_wall(N), bedrock(X), blast_furnace, cauldron(N), chiseled_stone_bricks, coal_ore, cobblestone, cobblestone_slab(N), cobblestone_stairs(N), cobblestone_wall(N), copper_ore, cracked_stone_bricks, crafter, diamond_ore, dispenser, dropper, emerald_ore, ender_chest(N), furnace, gold_ore, gravel(G), hopper(N), iron_ore, lapis_ore, lava_cauldron(N), mossy_cobblestone, mossy_cobblestone_slab(N), mossy_cobblestone_stairs(N), mossy_cobblestone_wall(N), mossy_stone_brick_slab(N), mossy_stone_brick_stairs(N), mossy_stone_brick_wall(N), mossy_stone_bricks, moving_piston(N)(X), observer, pale_oak_log*, pale_oak_wood, piston, piston_head(N)(X), polished_andesite, polished_andesite_slab(N), polished_andesite_stairs(N), powder_snow_cauldron(N), redstone_ore, smoker, smooth_stone, smooth_stone_slab(N), spawner(X), sticky_piston, stone, stone_brick_slab(N), stone_brick_stairs(N), stone_brick_wall(N), stone_bricks, stone_pressure_plate(N), stone_slab(N), stone_stairs(N), stonecutter(N), suspicious_gravel(G)(X), trial_spawner(X), vault(X), water_cauldron(N)

### 12 WATER (#4040FF)
- **Practical:** _none_
- _No full block. Use water source blocks (shade comes from water depth, not height), or waterlogged non-full blocks such as slabs and stairs, which render as WATER. Kelp and seagrass also map as WATER._
- All 9 blocks: barrier*(X), bubble_column(N)(X), frogspawn(N), kelp(N), kelp_plant(N)(X), light*(N)(X), seagrass(N), tall_seagrass(N)(X), water(N)(X)

### 13 WOOD (#8F7748)
- **Practical:** oak_planks, note_block, loom, barrel, beehive, oak_wood, bookshelf, crafting_table (+6 more)
- **Full blocks, state-dependent:** oak_log (axis=y -> WOOD, axis=x/z -> PODZOL)
- All 68 blocks: bamboo_sapling(N)(X), barrel, beehive, black_banner(N), black_wall_banner(N), blue_banner(N), blue_wall_banner(N), bookshelf, brown_banner(N), brown_wall_banner(N), cartography_table, chest(N), chiseled_bookshelf, composter(N), crafting_table, cyan_banner(N), cyan_wall_banner(N), daylight_detector(N), dead_bush(N), fletching_table, gray_banner(N), gray_wall_banner(N), green_banner(N), green_wall_banner(N), lectern(N), light_blue_banner(N), light_blue_wall_banner(N), light_gray_banner(N), light_gray_wall_banner(N), lime_banner(N), lime_wall_banner(N), loom, magenta_banner(N), magenta_wall_banner(N), note_block, oak_door(N), oak_fence(N), oak_fence_gate(N), oak_hanging_sign(N), oak_log*, oak_planks, oak_pressure_plate(N), oak_shelf(N), oak_sign(N), oak_slab(N), oak_stairs(N), oak_trapdoor(N), oak_wall_hanging_sign(N), oak_wall_sign(N), oak_wood, orange_banner(N), orange_wall_banner(N), petrified_oak_slab(N)(X), pink_banner(N), pink_wall_banner(N), purple_banner(N), purple_wall_banner(N), red_banner(N), red_wall_banner(N), smithing_table, spruce_wall_hanging_sign(N), stripped_oak_log, stripped_oak_wood, trapped_chest(N), white_banner(N), white_wall_banner(N), yellow_banner(N), yellow_wall_banner(N)

### 14 QUARTZ (#FFFCF5)
- **Practical:** pale_oak_planks, quartz_block, chiseled_quartz_block, target, diorite, sea_lantern, quartz_bricks, quartz_pillar (+4 more)
- **Full blocks, state-dependent:** birch_log (axis=y -> SAND, axis=x/z -> QUARTZ), pale_oak_log (axis=x/z -> STONE, axis=y -> QUARTZ)
- All 35 blocks: birch_log*, chiseled_quartz_block, diorite, diorite_slab(N), diorite_stairs(N), diorite_wall(N), pale_oak_door(N), pale_oak_fence(N), pale_oak_fence_gate(N), pale_oak_hanging_sign(N), pale_oak_log*, pale_oak_planks, pale_oak_pressure_plate(N), pale_oak_shelf(N), pale_oak_sign(N), pale_oak_slab(N), pale_oak_stairs(N), pale_oak_trapdoor(N), pale_oak_wall_hanging_sign(N), pale_oak_wall_sign(N), polished_diorite, polished_diorite_slab(N), polished_diorite_stairs(N), quartz_block, quartz_bricks, quartz_pillar, quartz_slab(N), quartz_stairs(N), sea_lantern, smooth_quartz, smooth_quartz_slab(N), smooth_quartz_stairs(N), stripped_pale_oak_log, stripped_pale_oak_wood, target

### 15 COLOR_ORANGE (#D87F33)
- **Practical:** orange_concrete, orange_wool, terracotta, acacia_planks, honeycomb_block, raw_copper_block, waxed_copper_block, red_sandstone (+17 more)
- **Full blocks, state-dependent:** acacia_log (axis=x/z -> STONE, axis=y -> COLOR_ORANGE)
- **Gravity:** orange_concrete_powder, red_sand
- **Changes over time:** chiseled_copper (oxidizes over time unless waxed (use waxed_ variant)), copper_block (oxidizes over time unless waxed (use waxed_ variant)), copper_bulb (oxidizes over time unless waxed (use waxed_ variant)), copper_grate (oxidizes over time unless waxed (use waxed_ variant)), cut_copper (oxidizes over time unless waxed (use waxed_ variant))
- All 74 blocks: acacia_door(N), acacia_fence(N), acacia_fence_gate(N), acacia_hanging_sign(N), acacia_log*, acacia_planks, acacia_pressure_plate(N), acacia_shelf(N), acacia_sign(N), acacia_slab(N), acacia_stairs(N), acacia_trapdoor(N), acacia_wall_hanging_sign(N), acacia_wall_sign(N), carved_pumpkin, chiseled_copper(V), chiseled_red_sandstone, copper_block(V), copper_bulb(V), copper_chest(N), copper_door(N), copper_golem_statue(N), copper_grate(V), copper_trapdoor(N), creaking_heart, cut_copper(V), cut_copper_slab(N), cut_copper_stairs(N), cut_red_sandstone, cut_red_sandstone_slab(N), honey_block(N), honeycomb_block, jack_o_lantern, lightning_rod(N), open_eyeblossom(N), orange_bed*(N), orange_candle(N), orange_carpet(N), orange_concrete, orange_concrete_powder(G), orange_concrete_slab(N), orange_concrete_stairs(N), orange_glazed_terracotta, orange_poplar_leaves, orange_shulker_box, orange_stained_glass, orange_wool, orange_wool_slab(N), orange_wool_stairs(N), pumpkin, raw_copper_block, red_sand(G), red_sandstone, red_sandstone_slab(N), red_sandstone_stairs(N), red_sandstone_wall(N), smooth_red_sandstone, smooth_red_sandstone_slab(N), smooth_red_sandstone_stairs(N), stripped_acacia_log, stripped_acacia_wood, terracotta, waxed_chiseled_copper, waxed_copper_block, waxed_copper_bulb, waxed_copper_chest(N), waxed_copper_door(N), waxed_copper_golem_statue(N), waxed_copper_grate, waxed_copper_trapdoor(N), waxed_cut_copper, waxed_cut_copper_slab(N), waxed_cut_copper_stairs(N), waxed_lightning_rod(N)

### 16 COLOR_MAGENTA (#B24CD8)
- **Practical:** magenta_concrete, magenta_wool, purpur_block, magenta_glazed_terracotta, purpur_pillar, magenta_shulker_box, magenta_stained_glass
- **Gravity:** magenta_concrete_powder
- All 17 blocks: magenta_bed*(N), magenta_candle(N), magenta_carpet(N), magenta_concrete, magenta_concrete_powder(G), magenta_concrete_slab(N), magenta_concrete_stairs(N), magenta_glazed_terracotta, magenta_shulker_box, magenta_stained_glass, magenta_wool, magenta_wool_slab(N), magenta_wool_stairs(N), purpur_block, purpur_pillar, purpur_slab(N), purpur_stairs(N)

### 17 COLOR_LIGHT_BLUE (#6699D8)
- **Practical:** light_blue_concrete, light_blue_wool, light_blue_glazed_terracotta, light_blue_shulker_box, light_blue_stained_glass
- **Gravity:** light_blue_concrete_powder
- All 14 blocks: light_blue_bed*(N), light_blue_candle(N), light_blue_carpet(N), light_blue_concrete, light_blue_concrete_powder(G), light_blue_concrete_slab(N), light_blue_concrete_stairs(N), light_blue_glazed_terracotta, light_blue_shulker_box, light_blue_stained_glass, light_blue_wool, light_blue_wool_slab(N), light_blue_wool_stairs(N), soul_fire(N)(X)

### 18 COLOR_YELLOW (#E5E533)
- **Practical:** yellow_concrete, yellow_wool, bamboo_planks, hay_block, yellow_glazed_terracotta, stripped_bamboo_block, sponge, sulfur (+9 more)
- **Full blocks, state-dependent:** bamboo_block (axis=x/z -> PLANT, axis=y -> COLOR_YELLOW)
- **Gravity:** yellow_concrete_powder
- **Changes over time:** horn_coral_block (dies (turns dead coral, gray) without adjacent water)
- All 58 blocks: bamboo_block*, bamboo_door(N), bamboo_fence(N), bamboo_fence_gate(N), bamboo_hanging_sign(N), bamboo_mosaic, bamboo_mosaic_slab(N), bamboo_mosaic_stairs(N), bamboo_planks, bamboo_pressure_plate(N), bamboo_shelf(N), bamboo_sign(N), bamboo_slab(N), bamboo_stairs(N), bamboo_trapdoor(N), bamboo_wall_hanging_sign(N), bamboo_wall_sign(N), bee_nest, chiseled_sulfur, hay_block, horn_coral(N), horn_coral_block(V), horn_coral_fan(N), horn_coral_wall_fan(N), polished_sulfur, polished_sulfur_slab(N), polished_sulfur_stairs(N), polished_sulfur_wall(N), short_dry_grass(N), sponge, straw_bed(N), stripped_bamboo_block, sulfur, sulfur_brick_slab(N), sulfur_brick_stairs(N), sulfur_brick_wall(N), sulfur_bricks, sulfur_slab(N), sulfur_spike(N), sulfur_stairs(N), sulfur_wall(N), tall_dry_grass(N), wet_sponge, wheat*(N), yellow_bed*(N), yellow_candle(N), yellow_carpet(N), yellow_concrete, yellow_concrete_powder(G), yellow_concrete_slab(N), yellow_concrete_stairs(N), yellow_glazed_terracotta, yellow_poplar_leaves, yellow_shulker_box, yellow_stained_glass, yellow_wool, yellow_wool_slab(N), yellow_wool_stairs(N)

### 19 COLOR_LIGHT_GREEN (#7FCC19)
- **Practical:** lime_concrete, lime_wool, lime_glazed_terracotta, melon, lime_shulker_box, lime_stained_glass
- **Gravity:** lime_concrete_powder
- All 14 blocks: lime_bed*(N), lime_candle(N), lime_carpet(N), lime_concrete, lime_concrete_powder(G), lime_concrete_slab(N), lime_concrete_stairs(N), lime_glazed_terracotta, lime_shulker_box, lime_stained_glass, lime_wool, lime_wool_slab(N), lime_wool_stairs(N), melon

### 20 COLOR_PINK (#F27FA5)
- **Practical:** pink_concrete, pink_wool, pink_glazed_terracotta, cherry_leaves, pink_shulker_box, pink_stained_glass, pearlescent_froglight
- **Gravity:** pink_concrete_powder
- **Changes over time:** brain_coral_block (dies (turns dead coral, gray) without adjacent water)
- All 21 blocks: brain_coral(N), brain_coral_block(V), brain_coral_fan(N), brain_coral_wall_fan(N), cactus_flower(N), cherry_leaves, cherry_sapling(N), pearlescent_froglight, pink_bed*(N), pink_candle(N), pink_carpet(N), pink_concrete, pink_concrete_powder(G), pink_concrete_slab(N), pink_concrete_stairs(N), pink_glazed_terracotta, pink_shulker_box, pink_stained_glass, pink_wool, pink_wool_slab(N), pink_wool_stairs(N)

### 21 COLOR_GRAY (#4C4C4C)
- **Practical:** gray_concrete, gray_wool, dead_fire_coral_block, dead_horn_coral_block, dead_tube_coral_block, dead_brain_coral_block, dead_bubble_coral_block, gray_glazed_terracotta (+4 more)
- **Gravity:** gray_concrete_powder
- All 36 blocks: acacia_wood, dead_brain_coral(N), dead_brain_coral_block, dead_brain_coral_fan(N), dead_brain_coral_wall_fan(N), dead_bubble_coral(N), dead_bubble_coral_block, dead_bubble_coral_fan(N), dead_bubble_coral_wall_fan(N), dead_fire_coral(N), dead_fire_coral_block, dead_fire_coral_fan(N), dead_fire_coral_wall_fan(N), dead_horn_coral(N), dead_horn_coral_block, dead_horn_coral_fan(N), dead_horn_coral_wall_fan(N), dead_tube_coral(N), dead_tube_coral_block, dead_tube_coral_fan(N), dead_tube_coral_wall_fan(N), dried_ghast(N), gray_bed*(N), gray_candle(N), gray_carpet(N), gray_concrete, gray_concrete_powder(G), gray_concrete_slab(N), gray_concrete_stairs(N), gray_glazed_terracotta, gray_shulker_box, gray_stained_glass, gray_wool, gray_wool_slab(N), gray_wool_stairs(N), tinted_glass

### 22 COLOR_LIGHT_GRAY (#999999)
- **Practical:** light_gray_concrete, light_gray_wool, poplar_planks, pale_moss_block, light_gray_glazed_terracotta, light_gray_shulker_box, light_gray_stained_glass, stripped_poplar_log (+1 more)
- **Full blocks, state-dependent:** poplar_log (axis=y -> COLOR_LIGHT_GRAY, axis=x/z -> PODZOL)
- **Gravity:** light_gray_concrete_powder
- All 35 blocks: jigsaw(X), light_gray_bed*(N), light_gray_candle(N), light_gray_carpet(N), light_gray_concrete, light_gray_concrete_powder(G), light_gray_concrete_slab(N), light_gray_concrete_stairs(N), light_gray_glazed_terracotta, light_gray_shulker_box, light_gray_stained_glass, light_gray_wool, light_gray_wool_slab(N), light_gray_wool_stairs(N), pale_hanging_moss(N), pale_moss_block, pale_moss_carpet(N), poplar_door(N), poplar_fence(N), poplar_fence_gate(N), poplar_hanging_sign(N), poplar_log*, poplar_planks, poplar_pressure_plate(N), poplar_shelf(N), poplar_sign(N), poplar_slab(N), poplar_stairs(N), poplar_trapdoor(N), poplar_wall_hanging_sign(N), poplar_wall_sign(N), stripped_poplar_log, stripped_poplar_wood, structure_block(X), test_block(X)

### 23 COLOR_CYAN (#4C7F99)
- **Practical:** cyan_concrete, cyan_wool, cyan_glazed_terracotta, prismarine, cyan_shulker_box, cyan_stained_glass
- **Gravity:** cyan_concrete_powder
- All 24 blocks: calibrated_sculk_sensor(N), cyan_bed*(N), cyan_candle(N), cyan_carpet(N), cyan_concrete, cyan_concrete_powder(G), cyan_concrete_slab(N), cyan_concrete_stairs(N), cyan_glazed_terracotta, cyan_shulker_box, cyan_stained_glass, cyan_wool, cyan_wool_slab(N), cyan_wool_stairs(N), nether_sprouts(N), prismarine, prismarine_slab(N), prismarine_stairs(N), prismarine_wall(N), sculk_sensor(N), twisting_vines(N), twisting_vines_plant(N)(X), warped_fungus(N), warped_roots(N)

### 24 COLOR_PURPLE (#7F3FB2)
- **Practical:** purple_concrete, purple_wool, amethyst_block, purple_glazed_terracotta, mycelium, shulker_box, chorus_flower, purple_stained_glass
- **Gravity:** purple_concrete_powder
- **Changes over time:** bubble_coral_block (dies (turns dead coral, gray) without adjacent water)
- All 27 blocks: amethyst_block, amethyst_cluster(N), bubble_coral(N), bubble_coral_block(V), bubble_coral_fan(N), bubble_coral_wall_fan(N), budding_amethyst(X), chorus_flower, chorus_plant(N), large_amethyst_bud(N), medium_amethyst_bud(N), mycelium, purple_bed*(N), purple_candle(N), purple_carpet(N), purple_concrete, purple_concrete_powder(G), purple_concrete_slab(N), purple_concrete_stairs(N), purple_glazed_terracotta, purple_stained_glass, purple_wool, purple_wool_slab(N), purple_wool_stairs(N), repeating_command_block(X), shulker_box, small_amethyst_bud(N)

### 25 COLOR_BLUE (#334CB2)
- **Practical:** blue_concrete, blue_wool, blue_glazed_terracotta, blue_shulker_box, blue_stained_glass
- **Gravity:** blue_concrete_powder
- **Changes over time:** tube_coral_block (dies (turns dead coral, gray) without adjacent water)
- All 17 blocks: blue_bed*(N), blue_candle(N), blue_carpet(N), blue_concrete, blue_concrete_powder(G), blue_concrete_slab(N), blue_concrete_stairs(N), blue_glazed_terracotta, blue_shulker_box, blue_stained_glass, blue_wool, blue_wool_slab(N), blue_wool_stairs(N), tube_coral(N), tube_coral_block(V), tube_coral_fan(N), tube_coral_wall_fan(N)

### 26 COLOR_BROWN (#664C33)
- **Practical:** brown_concrete, brown_wool, dark_oak_planks, brown_glazed_terracotta, soul_soil, dark_oak_log, dark_oak_wood, brown_shulker_box (+3 more)
- **Full blocks, state-dependent:** spruce_log (axis=x/z -> COLOR_BROWN, axis=y -> PODZOL)
- **Gravity:** brown_concrete_powder
- All 36 blocks: brown_bed*(N), brown_candle(N), brown_carpet(N), brown_concrete, brown_concrete_powder(G), brown_concrete_slab(N), brown_concrete_stairs(N), brown_glazed_terracotta, brown_mushroom(N), brown_shulker_box, brown_stained_glass, brown_wool, brown_wool_slab(N), brown_wool_stairs(N), command_block(X), dark_oak_door(N), dark_oak_fence(N), dark_oak_fence_gate(N), dark_oak_hanging_sign(N), dark_oak_log, dark_oak_planks, dark_oak_pressure_plate(N), dark_oak_shelf(N), dark_oak_sign(N), dark_oak_slab(N), dark_oak_stairs(N), dark_oak_trapdoor(N), dark_oak_wall_hanging_sign(N), dark_oak_wall_sign(N), dark_oak_wood, leaf_litter(N), soul_sand(N), soul_soil, spruce_log*, stripped_dark_oak_log, stripped_dark_oak_wood

### 27 COLOR_GREEN (#667F33)
- **Practical:** green_concrete, green_wool, moss_block, dried_kelp_block, green_glazed_terracotta, green_shulker_box, green_stained_glass
- **Gravity:** green_concrete_powder
- All 19 blocks: chain_command_block(X), dried_kelp_block, end_portal_frame(N)(X), green_bed*(N), green_candle(N), green_carpet(N), green_concrete, green_concrete_powder(G), green_concrete_slab(N), green_concrete_stairs(N), green_glazed_terracotta, green_shulker_box, green_stained_glass, green_wool, green_wool_slab(N), green_wool_stairs(N), moss_block, moss_carpet(N), sea_pickle(N)

### 28 COLOR_RED (#993333)
- **Practical:** red_concrete, red_wool, mangrove_planks, nether_wart_block, red_mushroom_block, red_glazed_terracotta, bricks, cinnabar (+10 more)
- **Full blocks, state-dependent:** mangrove_log (axis=y -> COLOR_RED, axis=x/z -> PODZOL)
- **Gravity:** red_concrete_powder
- **Changes over time:** fire_coral_block (dies (turns dead coral, gray) without adjacent water)
- All 59 blocks: brick_slab(N), brick_stairs(N), brick_wall(N), bricks, chiseled_cinnabar, cinnabar, cinnabar_brick_slab(N), cinnabar_brick_stairs(N), cinnabar_brick_wall(N), cinnabar_bricks, cinnabar_slab(N), cinnabar_stairs(N), cinnabar_wall(N), enchanting_table(N), fire_coral(N), fire_coral_block(V), fire_coral_fan(N), fire_coral_wall_fan(N), mangrove_door(N), mangrove_fence(N), mangrove_fence_gate(N), mangrove_hanging_sign(N), mangrove_log*, mangrove_planks, mangrove_pressure_plate(N), mangrove_shelf(N), mangrove_sign(N), mangrove_slab(N), mangrove_stairs(N), mangrove_trapdoor(N), mangrove_wall_hanging_sign(N), mangrove_wall_sign(N), mangrove_wood, nether_wart(N), nether_wart_block, polished_cinnabar, polished_cinnabar_slab(N), polished_cinnabar_stairs(N), polished_cinnabar_wall(N), red_bed*(N), red_candle(N), red_carpet(N), red_concrete, red_concrete_powder(G), red_concrete_slab(N), red_concrete_stairs(N), red_glazed_terracotta, red_mushroom(N), red_mushroom_block, red_poplar_leaves, red_shulker_box, red_stained_glass, red_wool, red_wool_slab(N), red_wool_stairs(N), shroomlight, sniffer_egg(N), stripped_mangrove_log, stripped_mangrove_wood

### 29 COLOR_BLACK (#191919)
- **Practical:** black_concrete, black_wool, coal_block, netherite_block, blackstone, gilded_blackstone, polished_blackstone, black_glazed_terracotta (+14 more)
- **Gravity:** black_concrete_powder, dragon_egg
- All 45 blocks: ancient_debris, basalt, black_bed*(N), black_candle(N), black_carpet(N), black_concrete, black_concrete_powder(G), black_concrete_slab(N), black_concrete_stairs(N), black_glazed_terracotta, black_shulker_box, black_stained_glass, black_wool, black_wool_slab(N), black_wool_stairs(N), blackstone, blackstone_slab(N), blackstone_stairs(N), blackstone_wall(N), chiseled_polished_blackstone, coal_block, cracked_polished_blackstone_bricks, crying_obsidian, dragon_egg(G)(N), end_gateway(N)(X), end_portal(N)(X), gilded_blackstone, netherite_block, obsidian, polished_basalt, polished_blackstone, polished_blackstone_brick_slab(N), polished_blackstone_brick_stairs(N), polished_blackstone_brick_wall(N), polished_blackstone_bricks, polished_blackstone_pressure_plate(N), polished_blackstone_slab(N), polished_blackstone_stairs(N), polished_blackstone_wall(N), respawn_anchor, sculk, sculk_catalyst, sculk_shrieker(N), sculk_vein(N), smooth_basalt

### 30 GOLD (#FAEE4D)
- **Practical:** gold_block, raw_gold_block, potent_sulfur
- All 5 blocks: bell(N), gold_block, light_weighted_pressure_plate(N), potent_sulfur, raw_gold_block

### 31 DIAMOND (#5CDBD5)
- **Practical:** diamond_block, beacon, dark_prismarine, prismarine_bricks
- All 9 blocks: beacon, conduit(N), dark_prismarine, dark_prismarine_slab(N), dark_prismarine_stairs(N), diamond_block, prismarine_brick_slab(N), prismarine_brick_stairs(N), prismarine_bricks

### 32 LAPIS (#4A80FF)
- **Practical:** lapis_block
- All 1 blocks: lapis_block

### 33 EMERALD (#00D93A)
- **Practical:** emerald_block
- All 1 blocks: emerald_block

### 34 PODZOL (#815631)
- **Practical:** spruce_planks, podzol, poplar_wood, spruce_wood, mangrove_roots, muddy_mangrove_roots, stripped_spruce_log, stripped_spruce_wood
- **Full blocks, state-dependent:** jungle_log (axis=y -> DIRT, axis=x/z -> PODZOL), mangrove_log (axis=y -> COLOR_RED, axis=x/z -> PODZOL), oak_log (axis=y -> WOOD, axis=x/z -> PODZOL), poplar_log (axis=y -> COLOR_LIGHT_GRAY, axis=x/z -> PODZOL), spruce_log (axis=x/z -> COLOR_BROWN, axis=y -> PODZOL)
- All 26 blocks: campfire(N), jungle_log*, mangrove_log*, mangrove_roots, muddy_mangrove_roots, oak_log*, podzol, poplar_log*, poplar_wood, soul_campfire(N), spruce_door(N), spruce_fence(N), spruce_fence_gate(N), spruce_hanging_sign(N), spruce_log*, spruce_planks, spruce_pressure_plate(N), spruce_shelf(N), spruce_sign(N), spruce_slab(N), spruce_stairs(N), spruce_trapdoor(N), spruce_wall_sign(N), spruce_wood, stripped_spruce_log, stripped_spruce_wood

### 35 NETHER (#700200)
- **Practical:** magma_block, netherrack, nether_bricks, nether_gold_ore, nether_quartz_ore, red_nether_bricks, cracked_nether_bricks, chiseled_nether_bricks
- All 19 blocks: chiseled_nether_bricks, cracked_nether_bricks, crimson_fungus(N), crimson_roots(N), magma_block, nether_brick_fence(N), nether_brick_slab(N), nether_brick_stairs(N), nether_brick_wall(N), nether_bricks, nether_gold_ore, nether_quartz_ore, netherrack, red_nether_brick_slab(N), red_nether_brick_stairs(N), red_nether_brick_wall(N), red_nether_bricks, weeping_vines(N), weeping_vines_plant(N)(X)

### 36 TERRACOTTA_WHITE (#D1B1A1)
- **Practical:** white_terracotta, cherry_planks, calcite
- **Full blocks, state-dependent:** cherry_log (axis=y -> TERRACOTTA_WHITE, axis=x/z -> TERRACOTTA_GRAY), stripped_cherry_log (axis=y -> TERRACOTTA_WHITE, axis=x/z -> TERRACOTTA_PINK)
- All 15 blocks: calcite, cherry_door(N), cherry_fence(N), cherry_fence_gate(N), cherry_log*, cherry_planks, cherry_pressure_plate(N), cherry_shelf(N), cherry_sign(N), cherry_slab(N), cherry_stairs(N), cherry_trapdoor(N), cherry_wall_sign(N), stripped_cherry_log*, white_terracotta

### 37 TERRACOTTA_ORANGE (#9F5224)
- **Practical:** orange_terracotta, resin_block, redstone_lamp, resin_bricks, chiseled_resin_bricks
- All 9 blocks: chiseled_resin_bricks, orange_terracotta, redstone_lamp, resin_block, resin_brick_slab(N), resin_brick_stairs(N), resin_brick_wall(N), resin_bricks, resin_clump(N)

### 38 TERRACOTTA_MAGENTA (#95576C)
- **Practical:** magenta_terracotta
- All 1 blocks: magenta_terracotta

### 39 TERRACOTTA_LIGHT_BLUE (#706C8A)
- **Practical:** light_blue_terracotta
- All 1 blocks: light_blue_terracotta

### 40 TERRACOTTA_YELLOW (#BA8524)
- **Practical:** yellow_terracotta
- All 2 blocks: shelf_mushroom(N), yellow_terracotta

### 41 TERRACOTTA_LIGHT_GREEN (#677535)
- **Practical:** lime_terracotta
- All 1 blocks: lime_terracotta

### 42 TERRACOTTA_PINK (#A04D4E)
- **Practical:** pink_terracotta, stripped_cherry_wood
- **Full blocks, state-dependent:** stripped_cherry_log (axis=y -> TERRACOTTA_WHITE, axis=x/z -> TERRACOTTA_PINK)
- All 5 blocks: cherry_hanging_sign(N), cherry_wall_hanging_sign(N), pink_terracotta, stripped_cherry_log*, stripped_cherry_wood

### 43 TERRACOTTA_GRAY (#392923)
- **Practical:** gray_terracotta, tuff, cherry_wood, tuff_bricks, polished_tuff, chiseled_tuff, chiseled_tuff_bricks
- **Full blocks, state-dependent:** cherry_log (axis=y -> TERRACOTTA_WHITE, axis=x/z -> TERRACOTTA_GRAY)
- All 17 blocks: cherry_log*, cherry_wood, chiseled_tuff, chiseled_tuff_bricks, gray_terracotta, polished_tuff, polished_tuff_slab(N), polished_tuff_stairs(N), polished_tuff_wall(N), tuff, tuff_brick_slab(N), tuff_brick_stairs(N), tuff_brick_wall(N), tuff_bricks, tuff_slab(N), tuff_stairs(N), tuff_wall(N)

### 44 TERRACOTTA_LIGHT_GRAY (#876B62)
- **Practical:** light_gray_terracotta, mud_bricks, waxed_exposed_copper, waxed_exposed_cut_copper, waxed_exposed_copper_bulb, waxed_exposed_copper_grate, waxed_exposed_chiseled_copper
- **Changes over time:** exposed_chiseled_copper (oxidizes over time unless waxed (use waxed_ variant)), exposed_copper (oxidizes over time unless waxed (use waxed_ variant)), exposed_copper_bulb (oxidizes over time unless waxed (use waxed_ variant)), exposed_copper_grate (oxidizes over time unless waxed (use waxed_ variant)), exposed_cut_copper (oxidizes over time unless waxed (use waxed_ variant))
- All 29 blocks: exposed_chiseled_copper(V), exposed_copper(V), exposed_copper_bulb(V), exposed_copper_chest(N), exposed_copper_door(N), exposed_copper_golem_statue(N), exposed_copper_grate(V), exposed_copper_trapdoor(N), exposed_cut_copper(V), exposed_cut_copper_slab(N), exposed_cut_copper_stairs(N), exposed_lightning_rod(N), light_gray_terracotta, mud_brick_slab(N), mud_brick_stairs(N), mud_brick_wall(N), mud_bricks, waxed_exposed_chiseled_copper, waxed_exposed_copper, waxed_exposed_copper_bulb, waxed_exposed_copper_chest(N), waxed_exposed_copper_door(N), waxed_exposed_copper_golem_statue(N), waxed_exposed_copper_grate, waxed_exposed_copper_trapdoor(N), waxed_exposed_cut_copper, waxed_exposed_cut_copper_slab(N), waxed_exposed_cut_copper_stairs(N), waxed_exposed_lightning_rod(N)

### 45 TERRACOTTA_CYAN (#575C5C)
- **Practical:** cyan_terracotta
- All 2 blocks: cyan_terracotta, mud(N)

### 46 TERRACOTTA_PURPLE (#7A4958)
- **Practical:** purple_terracotta, purple_shulker_box
- All 2 blocks: purple_shulker_box, purple_terracotta

### 47 TERRACOTTA_BLUE (#4C3E5C)
- **Practical:** blue_terracotta
- All 1 blocks: blue_terracotta

### 48 TERRACOTTA_BROWN (#4C3223)
- **Practical:** brown_terracotta, dripstone_block
- **Gravity:** pointed_dripstone
- All 3 blocks: brown_terracotta, dripstone_block, pointed_dripstone(G)(N)

### 49 TERRACOTTA_GREEN (#4C522A)
- **Practical:** green_terracotta
- All 1 blocks: green_terracotta

### 50 TERRACOTTA_RED (#8E3C2E)
- **Practical:** red_terracotta
- All 2 blocks: decorated_pot(N), red_terracotta

### 51 TERRACOTTA_BLACK (#251610)
- **Practical:** black_terracotta
- All 1 blocks: black_terracotta

### 52 CRIMSON_NYLIUM (#BD3031)
- **Practical:** crimson_nylium
- All 2 blocks: crimson_nylium, red_shrub(N)

### 53 CRIMSON_STEM (#943F61)
- **Practical:** crimson_planks, crimson_stem, stripped_crimson_stem
- All 15 blocks: crimson_door(N), crimson_fence(N), crimson_fence_gate(N), crimson_hanging_sign(N), crimson_planks, crimson_pressure_plate(N), crimson_shelf(N), crimson_sign(N), crimson_slab(N), crimson_stairs(N), crimson_stem, crimson_trapdoor(N), crimson_wall_hanging_sign(N), crimson_wall_sign(N), stripped_crimson_stem

### 54 CRIMSON_HYPHAE (#5C191D)
- **Practical:** crimson_hyphae, stripped_crimson_hyphae
- All 2 blocks: crimson_hyphae, stripped_crimson_hyphae

### 55 WARPED_NYLIUM (#167E86)
- **Practical:** warped_nylium, oxidized_copper, oxidized_cut_copper, oxidized_copper_bulb, oxidized_copper_grate, oxidized_chiseled_copper, waxed_oxidized_copper, waxed_oxidized_cut_copper (+3 more)
- All 25 blocks: oxidized_chiseled_copper, oxidized_copper, oxidized_copper_bulb, oxidized_copper_chest(N), oxidized_copper_door(N), oxidized_copper_golem_statue(N), oxidized_copper_grate, oxidized_copper_trapdoor(N), oxidized_cut_copper, oxidized_cut_copper_slab(N), oxidized_cut_copper_stairs(N), oxidized_lightning_rod(N), warped_nylium, waxed_oxidized_chiseled_copper, waxed_oxidized_copper, waxed_oxidized_copper_bulb, waxed_oxidized_copper_chest(N), waxed_oxidized_copper_door(N), waxed_oxidized_copper_golem_statue(N), waxed_oxidized_copper_grate, waxed_oxidized_copper_trapdoor(N), waxed_oxidized_cut_copper, waxed_oxidized_cut_copper_slab(N), waxed_oxidized_cut_copper_stairs(N), waxed_oxidized_lightning_rod(N)

### 56 WARPED_STEM (#3A8E8C)
- **Practical:** warped_planks, warped_stem, stripped_warped_stem, waxed_weathered_copper, waxed_weathered_cut_copper, waxed_weathered_copper_bulb, waxed_weathered_copper_grate, waxed_weathered_chiseled_copper
- **Changes over time:** weathered_chiseled_copper (oxidizes over time unless waxed (use waxed_ variant)), weathered_copper (oxidizes over time unless waxed (use waxed_ variant)), weathered_copper_bulb (oxidizes over time unless waxed (use waxed_ variant)), weathered_copper_grate (oxidizes over time unless waxed (use waxed_ variant)), weathered_cut_copper (oxidizes over time unless waxed (use waxed_ variant))
- All 39 blocks: stripped_warped_stem, warped_door(N), warped_fence(N), warped_fence_gate(N), warped_hanging_sign(N), warped_planks, warped_pressure_plate(N), warped_shelf(N), warped_sign(N), warped_slab(N), warped_stairs(N), warped_stem, warped_trapdoor(N), warped_wall_hanging_sign(N), warped_wall_sign(N), waxed_weathered_chiseled_copper, waxed_weathered_copper, waxed_weathered_copper_bulb, waxed_weathered_copper_chest(N), waxed_weathered_copper_door(N), waxed_weathered_copper_golem_statue(N), waxed_weathered_copper_grate, waxed_weathered_copper_trapdoor(N), waxed_weathered_cut_copper, waxed_weathered_cut_copper_slab(N), waxed_weathered_cut_copper_stairs(N), waxed_weathered_lightning_rod(N), weathered_chiseled_copper(V), weathered_copper(V), weathered_copper_bulb(V), weathered_copper_chest(N), weathered_copper_door(N), weathered_copper_golem_statue(N), weathered_copper_grate(V), weathered_copper_trapdoor(N), weathered_cut_copper(V), weathered_cut_copper_slab(N), weathered_cut_copper_stairs(N), weathered_lightning_rod(N)

### 57 WARPED_HYPHAE (#562C3E)
- **Practical:** warped_hyphae, stripped_warped_hyphae
- All 2 blocks: stripped_warped_hyphae, warped_hyphae

### 58 WARPED_WART_BLOCK (#14B485)
- **Practical:** warped_wart_block
- All 1 blocks: warped_wart_block

### 59 DEEPSLATE (#646464)
- **Practical:** deepslate_redstone_ore, deepslate, deepslate_tiles, deepslate_bricks, cobbled_deepslate, deepslate_coal_ore, deepslate_gold_ore, deepslate_iron_ore (+8 more)
- All 30 blocks: chiseled_deepslate, cobbled_deepslate, cobbled_deepslate_slab(N), cobbled_deepslate_stairs(N), cobbled_deepslate_wall(N), cracked_deepslate_bricks, cracked_deepslate_tiles, deepslate, deepslate_brick_slab(N), deepslate_brick_stairs(N), deepslate_brick_wall(N), deepslate_bricks, deepslate_coal_ore, deepslate_copper_ore, deepslate_diamond_ore, deepslate_emerald_ore, deepslate_gold_ore, deepslate_iron_ore, deepslate_lapis_ore, deepslate_redstone_ore, deepslate_tile_slab(N), deepslate_tile_stairs(N), deepslate_tile_wall(N), deepslate_tiles, infested_deepslate(X), polished_deepslate, polished_deepslate_slab(N), polished_deepslate_stairs(N), polished_deepslate_wall(N), reinforced_deepslate(X)

### 60 RAW_IRON (#D8AF93)
- **Practical:** raw_iron_block
- All 1 blocks: raw_iron_block

### 61 GLOW_LICHEN (#7FA796)
- **Practical:** verdant_froglight
- All 2 blocks: glow_lichen(N), verdant_froglight

## 3. State-dependent map colours

Exactly 30 blocks in 26.3 have more than one map colour across their states. Rules come from `Blocks.java` and are confirmed by the dump.

| block | rule |
|---|---|
| acacia_log | axis=x/z -> STONE, axis=y -> COLOR_ORANGE |
| bamboo_block | axis=x/z -> PLANT, axis=y -> COLOR_YELLOW |
| barrier | waterlogged=false -> NONE, waterlogged=true -> WATER |
| birch_log | axis=y -> SAND, axis=x/z -> QUARTZ |
| black_bed | part=head -> WOOL, part=foot -> COLOR_BLACK |
| blue_bed | part=head -> WOOL, part=foot -> COLOR_BLUE |
| brown_bed | part=head -> WOOL, part=foot -> COLOR_BROWN |
| cherry_log | axis=y -> TERRACOTTA_WHITE, axis=x/z -> TERRACOTTA_GRAY |
| cyan_bed | part=head -> WOOL, part=foot -> COLOR_CYAN |
| gray_bed | part=head -> WOOL, part=foot -> COLOR_GRAY |
| green_bed | part=head -> WOOL, part=foot -> COLOR_GREEN |
| jungle_log | axis=y -> DIRT, axis=x/z -> PODZOL |
| light | waterlogged=false -> NONE, waterlogged=true -> WATER |
| light_blue_bed | part=head -> WOOL, part=foot -> COLOR_LIGHT_BLUE |
| light_gray_bed | part=head -> WOOL, part=foot -> COLOR_LIGHT_GRAY |
| lime_bed | part=head -> WOOL, part=foot -> COLOR_LIGHT_GREEN |
| magenta_bed | part=head -> WOOL, part=foot -> COLOR_MAGENTA |
| mangrove_log | axis=y -> COLOR_RED, axis=x/z -> PODZOL |
| oak_log | axis=y -> WOOD, axis=x/z -> PODZOL |
| orange_bed | part=head -> WOOL, part=foot -> COLOR_ORANGE |
| pale_oak_log | axis=x/z -> STONE, axis=y -> QUARTZ |
| pink_bed | part=head -> WOOL, part=foot -> COLOR_PINK |
| poplar_log | axis=y -> COLOR_LIGHT_GRAY, axis=x/z -> PODZOL |
| purple_bed | part=head -> WOOL, part=foot -> COLOR_PURPLE |
| red_bed | part=head -> WOOL, part=foot -> COLOR_RED |
| spruce_log | axis=x/z -> COLOR_BROWN, axis=y -> PODZOL |
| stripped_cherry_log | axis=y -> TERRACOTTA_WHITE, axis=x/z -> TERRACOTTA_PINK |
| wheat | age=0/1/2/3/4/5 -> PLANT, age=6/7 -> COLOR_YELLOW |
| white_bed | part=head -> WOOL, part=foot -> SNOW |
| yellow_bed | part=head -> WOOL, part=foot -> COLOR_YELLOW |

Source rules:
- Logs (`logProperties(top, side)`): `axis == Y ? topColor : sideColor`. Applies to oak, spruce, birch, jungle, acacia, cherry, pale_oak, mangrove, poplar logs, stripped_cherry_log and bamboo_block. Other stripped logs and all `_wood`/hyphae use one colour (for example, stripped_oak_log is WOOD on every axis). Nether stems use `netherStemProperties`, a single colour. **For map art, place logs vertically (axis=y) to get the "top" colour.**
- Beds (`BED` ColorCollection): `part == FOOT ? dye.getMapColor() : MapColor.WOOL`, so the head half is always WOOL (id 3). Beds are not full blocks anyway.
- Wheat: `age >= 6` is COLOR_YELLOW, otherwise PLANT.
- barrier, light: `waterloggedMapColor(NONE)`, which gives WATER when waterlogged.
- Other dye special cases (not state-dependent): purple shulker_box is TERRACOTTA_PURPLE instead of COLOR_PURPLE; undyed shulker_box is COLOR_PURPLE; white candle is WOOL instead of SNOW; undyed candle is SAND.
- Not shown as a state rule but matters on maps: any waterloggable non-full block becomes WATER on the map when waterlogged (see Key facts).

## 4. MapColor.NONE blocks (invisible; the renderer looks through them)

151 blocks have NONE in at least one state (barrier and light only when not waterlogged): acacia_button, activator_rail, air, bamboo_button, barrier, birch_button, black_candle_cake, black_stained_glass_pane, blue_candle_cake, blue_stained_glass_pane, brown_candle_cake, brown_stained_glass_pane, cake, candle_cake, cave_air, cherry_button, comparator, copper_bars, copper_chain, copper_torch, copper_wall_torch, creeper_head, creeper_wall_head, crimson_button, cyan_candle_cake, cyan_stained_glass_pane, dark_oak_button, detector_rail, dragon_head, dragon_wall_head, end_rod, exposed_copper_bars, exposed_copper_chain, flower_pot, glass, glass_pane, gray_candle_cake, gray_stained_glass_pane, green_candle_cake, green_stained_glass_pane, iron_bars, iron_chain, jungle_button, ladder, lever, light, light_blue_candle_cake, light_blue_stained_glass_pane, light_gray_candle_cake, light_gray_stained_glass_pane, lime_candle_cake, lime_stained_glass_pane, magenta_candle_cake, magenta_stained_glass_pane, mangrove_button, nether_portal, oak_button, orange_candle_cake, orange_stained_glass_pane, oxidized_copper_bars, oxidized_copper_chain, pale_oak_button, piglin_head, piglin_wall_head, pink_candle_cake, pink_stained_glass_pane, player_head, player_wall_head, polished_blackstone_button, poplar_button, potted_acacia_sapling, potted_allium, potted_azalea_bush, potted_azure_bluet, potted_bamboo, potted_birch_sapling, potted_blue_orchid, potted_brown_mushroom, potted_cactus, potted_cherry_sapling, potted_closed_eyeblossom, potted_cornflower, potted_crimson_fungus, potted_crimson_roots, potted_dandelion, potted_dark_oak_sapling, potted_dead_bush, potted_fern, potted_flowering_azalea_bush, potted_golden_dandelion, potted_jungle_sapling, potted_lily_of_the_valley, potted_mangrove_propagule, potted_oak_sapling, potted_open_eyeblossom, potted_orange_tulip, potted_oxeye_daisy, potted_pale_oak_sapling, potted_pink_tulip, potted_poplar_sapling, potted_poppy, potted_red_mushroom, potted_red_tulip, potted_spruce_sapling, potted_torchflower, potted_warped_fungus, potted_warped_roots, potted_white_tulip, potted_wither_rose, powered_rail, purple_candle_cake, purple_stained_glass_pane, rail, red_candle_cake, red_stained_glass_pane, redstone_torch, redstone_wall_torch, redstone_wire, repeater, skeleton_skull, skeleton_wall_skull, soul_torch, soul_wall_torch, spruce_button, stone_button, structure_void, test_instance_block, torch, tripwire, tripwire_hook, void_air, wall_torch, warped_button, waxed_copper_bars, waxed_copper_chain, waxed_exposed_copper_bars, waxed_exposed_copper_chain, waxed_oxidized_copper_bars, waxed_oxidized_copper_chain, waxed_weathered_copper_bars, waxed_weathered_copper_chain, weathered_copper_bars, weathered_copper_chain, white_candle_cake, white_stained_glass_pane, wither_skeleton_skull, wither_skeleton_wall_skull, yellow_candle_cake, yellow_stained_glass_pane, zombie_head, zombie_wall_head

## 5. Counts and unused ids

- 62 MapColor constants (ids 0-61), 61 visible.
- Visible ids with no block in vanilla 26.3: **none**. Every id 1-61 is produced by at least one block state.
- Visible ids with no single-colour, non-gravity, obtainable full block (see the per-colour notes for workarounds): 12 WATER
- 1286 blocks registered; 30 have state-dependent colours.
