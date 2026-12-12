/**
 * Minecraft map colors (MC 26.3), generated from doc/map-color-table.md: base RGB per color id and the practical
 * blocks that give it (full cube, no gravity, survival-obtainable, same color in every state). The first block is the
 * default. Shared by the converter (browser) and the server's validation.
 */

export interface MapColor {
  id: number;
  name: string;
  /** Base RGB (the HIGH shade). */
  rgb: [number, number, number];
  /** Item ids that give this color, without the minecraft: prefix. Empty: not buildable with a block item. */
  blocks: string[];
}

export const MAP_COLORS: MapColor[] = [
  { id: 1, name: 'GRASS', rgb: [127, 178, 56], blocks: ['grass_block', 'slime_block'] },
  { id: 2, name: 'SAND', rgb: [247, 233, 163], blocks: ['birch_planks', 'bone_block', 'end_stone', 'glowstone', 'sandstone', 'cut_sandstone', 'end_stone_bricks', 'smooth_sandstone'] },
  { id: 3, name: 'WOOL', rgb: [199, 199, 199], blocks: ['mushroom_stem'] },
  { id: 4, name: 'FIRE', rgb: [255, 0, 0], blocks: ['redstone_block', 'tnt'] },
  { id: 5, name: 'ICE', rgb: [160, 160, 255], blocks: ['blue_ice', 'packed_ice'] },
  { id: 6, name: 'METAL', rgb: [167, 167, 167], blocks: ['iron_block', 'lodestone', 'pale_oak_leaves'] },
  { id: 7, name: 'PLANT', rgb: [0, 124, 0], blocks: ['oak_leaves', 'birch_leaves', 'acacia_leaves', 'azalea_leaves', 'jungle_leaves', 'spruce_leaves', 'dark_oak_leaves', 'mangrove_leaves'] },
  { id: 8, name: 'SNOW', rgb: [255, 255, 255], blocks: ['white_concrete', 'white_wool', 'snow_block', 'white_glazed_terracotta', 'white_shulker_box', 'white_stained_glass'] },
  { id: 9, name: 'CLAY', rgb: [164, 168, 184], blocks: ['clay'] },
  { id: 10, name: 'DIRT', rgb: [151, 109, 77], blocks: ['jungle_planks', 'brown_mushroom_block', 'dirt', 'granite', 'jukebox', 'packed_mud', 'coarse_dirt', 'jungle_wood'] },
  { id: 11, name: 'STONE', rgb: [112, 112, 112], blocks: ['stone', 'cobblestone', 'redstone_ore', 'smooth_stone', 'stone_bricks', 'piston', 'smoker', 'crafter'] },
  { id: 12, name: 'WATER', rgb: [64, 64, 255], blocks: [] },
  { id: 13, name: 'WOOD', rgb: [143, 119, 72], blocks: ['oak_planks', 'note_block', 'loom', 'barrel', 'beehive', 'oak_wood', 'bookshelf', 'crafting_table'] },
  { id: 14, name: 'QUARTZ', rgb: [255, 252, 245], blocks: ['pale_oak_planks', 'quartz_block', 'chiseled_quartz_block', 'target', 'diorite', 'sea_lantern', 'quartz_bricks', 'quartz_pillar'] },
  { id: 15, name: 'COLOR_ORANGE', rgb: [216, 127, 51], blocks: ['orange_concrete', 'orange_wool', 'terracotta', 'acacia_planks', 'honeycomb_block', 'raw_copper_block', 'waxed_copper_block', 'red_sandstone'] },
  { id: 16, name: 'COLOR_MAGENTA', rgb: [178, 76, 216], blocks: ['magenta_concrete', 'magenta_wool', 'purpur_block', 'magenta_glazed_terracotta', 'purpur_pillar', 'magenta_shulker_box', 'magenta_stained_glass'] },
  { id: 17, name: 'COLOR_LIGHT_BLUE', rgb: [102, 153, 216], blocks: ['light_blue_concrete', 'light_blue_wool', 'light_blue_glazed_terracotta', 'light_blue_shulker_box', 'light_blue_stained_glass'] },
  { id: 18, name: 'COLOR_YELLOW', rgb: [229, 229, 51], blocks: ['yellow_concrete', 'yellow_wool', 'bamboo_planks', 'hay_block', 'yellow_glazed_terracotta', 'stripped_bamboo_block', 'sponge', 'sulfur'] },
  { id: 19, name: 'COLOR_LIGHT_GREEN', rgb: [127, 204, 25], blocks: ['lime_concrete', 'lime_wool', 'lime_glazed_terracotta', 'melon', 'lime_shulker_box', 'lime_stained_glass'] },
  { id: 20, name: 'COLOR_PINK', rgb: [242, 127, 165], blocks: ['pink_concrete', 'pink_wool', 'pink_glazed_terracotta', 'cherry_leaves', 'pink_shulker_box', 'pink_stained_glass', 'pearlescent_froglight'] },
  { id: 21, name: 'COLOR_GRAY', rgb: [76, 76, 76], blocks: ['gray_concrete', 'gray_wool', 'dead_fire_coral_block', 'dead_horn_coral_block', 'dead_tube_coral_block', 'dead_brain_coral_block', 'dead_bubble_coral_block', 'gray_glazed_terracotta'] },
  { id: 22, name: 'COLOR_LIGHT_GRAY', rgb: [153, 153, 153], blocks: ['light_gray_concrete', 'light_gray_wool', 'poplar_planks', 'pale_moss_block', 'light_gray_glazed_terracotta', 'light_gray_shulker_box', 'light_gray_stained_glass', 'stripped_poplar_log'] },
  { id: 23, name: 'COLOR_CYAN', rgb: [76, 127, 153], blocks: ['cyan_concrete', 'cyan_wool', 'cyan_glazed_terracotta', 'prismarine', 'cyan_shulker_box', 'cyan_stained_glass'] },
  { id: 24, name: 'COLOR_PURPLE', rgb: [127, 63, 178], blocks: ['purple_concrete', 'purple_wool', 'amethyst_block', 'purple_glazed_terracotta', 'mycelium', 'shulker_box', 'chorus_flower', 'purple_stained_glass'] },
  { id: 25, name: 'COLOR_BLUE', rgb: [51, 76, 178], blocks: ['blue_concrete', 'blue_wool', 'blue_glazed_terracotta', 'blue_shulker_box', 'blue_stained_glass'] },
  { id: 26, name: 'COLOR_BROWN', rgb: [102, 76, 51], blocks: ['brown_concrete', 'brown_wool', 'dark_oak_planks', 'brown_glazed_terracotta', 'soul_soil', 'dark_oak_log', 'dark_oak_wood', 'brown_shulker_box'] },
  { id: 27, name: 'COLOR_GREEN', rgb: [102, 127, 51], blocks: ['green_concrete', 'green_wool', 'moss_block', 'dried_kelp_block', 'green_glazed_terracotta', 'green_shulker_box', 'green_stained_glass'] },
  { id: 28, name: 'COLOR_RED', rgb: [153, 51, 51], blocks: ['red_concrete', 'red_wool', 'mangrove_planks', 'nether_wart_block', 'red_mushroom_block', 'red_glazed_terracotta', 'bricks', 'cinnabar'] },
  { id: 29, name: 'COLOR_BLACK', rgb: [25, 25, 25], blocks: ['black_concrete', 'black_wool', 'coal_block', 'netherite_block', 'blackstone', 'gilded_blackstone', 'polished_blackstone', 'black_glazed_terracotta'] },
  { id: 30, name: 'GOLD', rgb: [250, 238, 77], blocks: ['gold_block', 'raw_gold_block', 'potent_sulfur'] },
  { id: 31, name: 'DIAMOND', rgb: [92, 219, 213], blocks: ['diamond_block', 'beacon', 'dark_prismarine', 'prismarine_bricks'] },
  { id: 32, name: 'LAPIS', rgb: [74, 128, 255], blocks: ['lapis_block'] },
  { id: 33, name: 'EMERALD', rgb: [0, 217, 58], blocks: ['emerald_block'] },
  { id: 34, name: 'PODZOL', rgb: [129, 86, 49], blocks: ['spruce_planks', 'podzol', 'poplar_wood', 'spruce_wood', 'mangrove_roots', 'muddy_mangrove_roots', 'stripped_spruce_log', 'stripped_spruce_wood'] },
  { id: 35, name: 'NETHER', rgb: [112, 2, 0], blocks: ['magma_block', 'netherrack', 'nether_bricks', 'nether_gold_ore', 'nether_quartz_ore', 'red_nether_bricks', 'cracked_nether_bricks', 'chiseled_nether_bricks'] },
  { id: 36, name: 'TERRACOTTA_WHITE', rgb: [209, 177, 161], blocks: ['white_terracotta', 'cherry_planks', 'calcite'] },
  { id: 37, name: 'TERRACOTTA_ORANGE', rgb: [159, 82, 36], blocks: ['orange_terracotta', 'resin_block', 'redstone_lamp', 'resin_bricks', 'chiseled_resin_bricks'] },
  { id: 38, name: 'TERRACOTTA_MAGENTA', rgb: [149, 87, 108], blocks: ['magenta_terracotta'] },
  { id: 39, name: 'TERRACOTTA_LIGHT_BLUE', rgb: [112, 108, 138], blocks: ['light_blue_terracotta'] },
  { id: 40, name: 'TERRACOTTA_YELLOW', rgb: [186, 133, 36], blocks: ['yellow_terracotta'] },
  { id: 41, name: 'TERRACOTTA_LIGHT_GREEN', rgb: [103, 117, 53], blocks: ['lime_terracotta'] },
  { id: 42, name: 'TERRACOTTA_PINK', rgb: [160, 77, 78], blocks: ['pink_terracotta', 'stripped_cherry_wood'] },
  { id: 43, name: 'TERRACOTTA_GRAY', rgb: [57, 41, 35], blocks: ['gray_terracotta', 'tuff', 'cherry_wood', 'tuff_bricks', 'polished_tuff', 'chiseled_tuff', 'chiseled_tuff_bricks'] },
  { id: 44, name: 'TERRACOTTA_LIGHT_GRAY', rgb: [135, 107, 98], blocks: ['light_gray_terracotta', 'mud_bricks', 'waxed_exposed_copper', 'waxed_exposed_cut_copper', 'waxed_exposed_copper_bulb', 'waxed_exposed_copper_grate', 'waxed_exposed_chiseled_copper'] },
  { id: 45, name: 'TERRACOTTA_CYAN', rgb: [87, 92, 92], blocks: ['cyan_terracotta'] },
  { id: 46, name: 'TERRACOTTA_PURPLE', rgb: [122, 73, 88], blocks: ['purple_terracotta', 'purple_shulker_box'] },
  { id: 47, name: 'TERRACOTTA_BLUE', rgb: [76, 62, 92], blocks: ['blue_terracotta'] },
  { id: 48, name: 'TERRACOTTA_BROWN', rgb: [76, 50, 35], blocks: ['brown_terracotta', 'dripstone_block'] },
  { id: 49, name: 'TERRACOTTA_GREEN', rgb: [76, 82, 42], blocks: ['green_terracotta'] },
  { id: 50, name: 'TERRACOTTA_RED', rgb: [142, 60, 46], blocks: ['red_terracotta'] },
  { id: 51, name: 'TERRACOTTA_BLACK', rgb: [37, 22, 16], blocks: ['black_terracotta'] },
  { id: 52, name: 'CRIMSON_NYLIUM', rgb: [189, 48, 49], blocks: ['crimson_nylium'] },
  { id: 53, name: 'CRIMSON_STEM', rgb: [148, 63, 97], blocks: ['crimson_planks', 'crimson_stem', 'stripped_crimson_stem'] },
  { id: 54, name: 'CRIMSON_HYPHAE', rgb: [92, 25, 29], blocks: ['crimson_hyphae', 'stripped_crimson_hyphae'] },
  { id: 55, name: 'WARPED_NYLIUM', rgb: [22, 126, 134], blocks: ['warped_nylium', 'oxidized_copper', 'oxidized_cut_copper', 'oxidized_copper_bulb', 'oxidized_copper_grate', 'oxidized_chiseled_copper', 'waxed_oxidized_copper', 'waxed_oxidized_cut_copper'] },
  { id: 56, name: 'WARPED_STEM', rgb: [58, 142, 140], blocks: ['warped_planks', 'warped_stem', 'stripped_warped_stem', 'waxed_weathered_copper', 'waxed_weathered_cut_copper', 'waxed_weathered_copper_bulb', 'waxed_weathered_copper_grate', 'waxed_weathered_chiseled_copper'] },
  { id: 57, name: 'WARPED_HYPHAE', rgb: [86, 44, 62], blocks: ['warped_hyphae', 'stripped_warped_hyphae'] },
  { id: 58, name: 'WARPED_WART_BLOCK', rgb: [20, 180, 133], blocks: ['warped_wart_block'] },
  { id: 59, name: 'DEEPSLATE', rgb: [100, 100, 100], blocks: ['deepslate_redstone_ore', 'deepslate', 'deepslate_tiles', 'deepslate_bricks', 'cobbled_deepslate', 'deepslate_coal_ore', 'deepslate_gold_ore', 'deepslate_iron_ore'] },
  { id: 60, name: 'RAW_IRON', rgb: [216, 175, 147], blocks: ['raw_iron_block'] },
  { id: 61, name: 'GLOW_LICHEN', rgb: [127, 167, 150], blocks: ['verdant_froglight'] },
];

/** Brightness multipliers by shade id: 0 LOW, 1 NORMAL, 2 HIGH (3 LOWEST cannot be built). */
export const SHADE_MULTIPLIERS = [180, 220, 255, 135] as const;
/** Shades a staircase build can produce. */
export const BUILD_SHADES = [0, 1, 2] as const;

export const COLOR_BY_ID: ReadonlyMap<number, MapColor> = new Map(MAP_COLORS.map((c) => [c.id, c]));

/** Colors a map art can use: every color with a practical block (WATER has none). */
export const BUILDABLE_COLORS: MapColor[] = MAP_COLORS.filter((c) => c.blocks.length > 0);

/** Restock chests in one station yard (doc/platform.md §2: R0..R39) minus filler, map and glass pane. */
export const MAX_COLORS_PER_MAP = 37;

/** RGB of a packed map byte (colorId * 4 + shade), as the client draws it; null for transparent. */
export function packedToRgb(packed: number): [number, number, number] | null {
  const color = COLOR_BY_ID.get(packed >> 2);
  if (!color) return null;
  const m = SHADE_MULTIPLIERS[packed & 3]!;
  return [Math.floor((color.rgb[0] * m) / 255), Math.floor((color.rgb[1] * m) / 255), Math.floor((color.rgb[2] * m) / 255)];
}

/** A lookup table of 256 packed bytes to RGBA (0 alpha for transparent), for fast drawing. */
export function packedRgbaTable(): Uint8ClampedArray {
  const table = new Uint8ClampedArray(256 * 4);
  for (let p = 0; p < 256; p++) {
    const rgb = packedToRgb(p);
    if (!rgb) continue;
    table.set([rgb[0], rgb[1], rgb[2], 255], p * 4);
  }
  return table;
}

/** True when the byte is a buildable blueprint pixel: a buildable color with shade LOW, NORMAL or HIGH. */
export function isBuildablePixel(packed: number): boolean {
  const color = COLOR_BY_ID.get(packed >> 2);
  return color !== undefined && color.blocks.length > 0 && (packed & 3) <= 2;
}

