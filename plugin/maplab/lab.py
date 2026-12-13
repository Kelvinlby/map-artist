#!/usr/bin/env python3
"""Map-art lab: the platform of doc/platform.md for cell (0, 0) on the walk lab's superflat world, and a test task.

    lab.py platform [kind]   print the server console commands that build and stock the platform
    lab.py config [kind]     print the plugin config's platform section for this platform
    lab.py task [kind]       print the task JSON (kind: patch (default), tiny, image, colors, aircolors, landscape, airpatch)
    lab.py preview [kind]    write out/<kind>.png, the blueprint as the map will show it
    landscape, airpatch (the patch, air placed) and aircolors (colors, air placed) are built on a glass platform in the air (lab.py platform landscape)
"""
import base64
import json
import sys

KIND = sys.argv[2] if len(sys.argv) > 2 else "patch"
GLASS_KINDS = {"landscape", "airpatch", "aircolors"}   # built on a glass floor in the air, with settings.airplace
GLASS = KIND in GLASS_KINDS
GLASS_Y = -30                    # the glass layer, 30 blocks above the superflat ground
A, B = 0, 0
G = GLASS_Y if GLASS else -61    # the floor block: the glass layer, or the superflat grass
CX, CZ = 128 * A, 128 * B
Y1 = GLASS_Y + 1 if GLASS else G + 1   # station blocks stand on the ground or on the glass
BOT = "WalkBot"

GRASS = 1
# palette of the lab blueprint: map color id -> item (doc/map-color-table.md)
PALETTE = {1: "minecraft:grass_block", 8: "minecraft:white_concrete", 25: "minecraft:blue_concrete",
           28: "minecraft:red_concrete", 29: "minecraft:black_concrete"}
# every map color but WATER (12, shaded by depth, not height): one practical block each (doc/map-color-table.md §2),
# picked to drop itself when mined where there is a choice
ALL_COLORS = {c: "minecraft:" + b for c, b in {
    1: "grass_block", 2: "birch_planks", 3: "mushroom_stem", 4: "redstone_block", 5: "packed_ice", 6: "iron_block",
    7: "oak_leaves", 8: "white_concrete", 9: "clay", 10: "coarse_dirt", 11: "stone_bricks", 13: "oak_planks", 14: "quartz_block",
    15: "orange_concrete", 16: "magenta_concrete", 17: "light_blue_concrete", 18: "yellow_concrete", 19: "lime_concrete",
    20: "pink_concrete", 21: "gray_concrete", 22: "light_gray_concrete", 23: "cyan_concrete", 24: "purple_concrete",
    25: "blue_concrete", 26: "brown_concrete", 27: "green_concrete", 28: "red_concrete", 29: "black_concrete",
    30: "gold_block", 31: "diamond_block", 32: "lapis_block", 33: "emerald_block", 34: "spruce_planks", 35: "netherrack",
    36: "white_terracotta", 37: "orange_terracotta", 38: "magenta_terracotta", 39: "light_blue_terracotta",
    40: "yellow_terracotta", 41: "lime_terracotta", 42: "pink_terracotta", 43: "gray_terracotta",
    44: "light_gray_terracotta", 45: "cyan_terracotta", 46: "purple_terracotta", 47: "blue_terracotta",
    48: "brown_terracotta", 49: "green_terracotta", 50: "red_terracotta", 51: "black_terracotta", 52: "crimson_nylium",
    53: "crimson_planks", 54: "crimson_hyphae", 55: "warped_nylium", 56: "warped_planks", 57: "warped_hyphae",
    58: "warped_wart_block", 59: "cobbled_deepslate", 60: "raw_iron_block", 61: "verdant_froglight"}.items()}
# a second block of the same map color, mixed into the color's chest for kinds that ask by color (TOKEN_KINDS)
ALT = {c: "minecraft:" + b for c, b in {
    2: "sandstone", 8: "white_wool", 10: "granite", 13: "oak_wood", 14: "diorite", 15: "orange_wool", 16: "magenta_wool",
    17: "light_blue_wool", 18: "yellow_wool", 19: "lime_wool", 20: "pink_wool", 21: "gray_wool", 22: "light_gray_wool",
    23: "cyan_wool", 24: "purple_wool", 25: "blue_wool", 26: "brown_wool", 27: "green_wool", 28: "red_wool",
    29: "black_wool", 34: "spruce_wood", 35: "nether_bricks", 36: "calcite", 43: "tuff", 44: "mud_bricks",
    59: "deepslate_tiles"}.items()}
TOKEN_KINDS = {"landscape"}      # palette and restock chests by color ("color:N": any block of that color)

# blocks that do not drop themselves to a plain tool (only the shovel has Silk Touch): stocked fully, since mining eats them
NO_SELF_DROP = {"minecraft:" + b for b in ("mushroom_stem", "packed_ice", "oak_leaves", "crimson_nylium", "warped_nylium")}
FILLER = "minecraft:resin_block"   # supports and references (any block with a map color; resin drops itself)
MAP, PANE = "minecraft:map", "minecraft:glass_pane"

# stations (doc/platform.md §2)
DUMP, FOOD, PRODUCT, TABLE = (CX - 2, Y1, CZ + 66), (CX - 2, Y1, CZ + 68), (CX - 2, Y1, CZ + 70), (CX - 2, Y1, CZ + 72)
ANVIL = (CX - 2, Y1, CZ + 74)
BATH = (CX - 3, Y1, CZ + 76)
# The lab's xp bath is a machine built by hand on the glass platform that runs while its lever is OFF (inverted): its
# feet block is BATH, the lever one block above. A platform rebuild keeps it (copied aside before the area is cleared and
# back after) instead of building the bath() below; set KEEP_BATH = False to build bath() (lever on = running) instead.
KEEP_BATH = True
XP_LEVER_INVERTED = KEEP_BATH
BATH_BOX = (CX - 10, CX - 1, CZ + 73, CZ + 82)          # x0, x1, z0, z1 of the machine (clear of the restock chests at x = cx+2)
STASH = (CX + 400, CZ + 400)                             # where it waits while the platform is rebuilt
SPAWN = (CX - 2, Y1, CZ + 80)


def palette(kind):
    if kind in TOKEN_KINDS:
        return {c: f"color:{c}" for c in ALL_COLORS}
    return ALL_COLORS if kind in ("colors", "aircolors", "landscape") else PALETTE


def restock(kind):
    """Restock chests R0.. in columns of 20 (doc/platform.md §2): x = cx+2, cx+5, cx+8, ..., every other block in z."""
    pal = palette(kind)
    items = [FILLER, MAP, PANE] + [pal[c] for c in sorted(pal)]
    return {item: (CX + 2 + 3 * (i // 20), Y1, CZ + 66 + 2 * (i % 20)) for i, item in enumerate(items)}


def stacks(item, n=27, count=64, components=None):
    out = []
    for slot in range(n):
        s = {"Slot": slot, "id": item, "count": count}
        if components:
            s["components"] = components
        out.append(s)
    return out


def snbt(v):
    if isinstance(v, dict):
        return "{" + ",".join(f'{k if k.isidentifier() else json.dumps(k)}:{snbt(x)}' for k, x in v.items()) + "}"
    if isinstance(v, list):
        return "[" + ",".join(snbt(x) for x in v) + "]"
    if isinstance(v, str):
        return json.dumps(v)
    if isinstance(v, bool):
        return "1b" if v else "0b"
    return str(v)


def chest(pos, items, facing="west"):
    x, y, z = pos
    return f"setblock {x} {y} {z} chest[facing={facing}]{snbt({'Items': items})} replace"


def fill_boxes(x0, x1, y0, y1, z0, z1, block, limit=32768):
    """Split a fill into pieces under the command's volume limit."""
    cmds = []
    width = (x1 - x0 + 1) * (y1 - y0 + 1)
    step = max(1, limit // width)
    z = z0
    while z <= z1:
        ze = min(z1, z + step - 1)
        cmds.append(f"fill {x0} {y0} {z} {x1} {y1} {ze} {block}")
        z = ze + 1
    return cmds


def platform(kind):
    x0, x1 = CX - 72, CX + 72          # cell + margin
    z0, z1 = CZ - 72, CZ + 200         # north strip .. end of the lane
    bx0, bx1, bz0, bz1 = BATH_BOX
    by0, by1 = Y1 - 2, Y1 + 8
    sx, sz = STASH
    stash = [f"forceload add {sx} {sz} {sx + bx1 - bx0} {sz + bz1 - bz0}",
             f"clone {bx0} {by0} {bz0} {bx1} {by1} {bz1} {sx} {by0} {sz} replace force"] if KEEP_BATH else []
    c = stash + [f"forceload add {x0} {z0} {x1} {z1}", "difficulty peaceful", "gamerule spawn_mobs false", "gamerule spawn_monsters false",
         "gamerule keep_inventory false", "kill @e[type=!player,type=!experience_orb]"]
    # the superflat ground restored (a ground run's blocks would show through the glass) and the air above it cleared
    # (a glass platform left from an air-placed run would cover a ground run's map)
    ground = -61
    c += fill_boxes(x0, x1, ground + 1, ground + 12, z0, z1, "air")
    c += fill_boxes(x0, x1, GLASS_Y, GLASS_Y + 14, z0, z1, "air")
    c += fill_boxes(x0, x1, ground - 2, ground - 1, z0, z1, "dirt")
    c += fill_boxes(x0, x1, ground, ground, z0, z1, "grass_block")
    if GLASS:
        c += fill_boxes(x0, x1, GLASS_Y, GLASS_Y, z0, z1, "glass")
    # stations
    c.append(chest(DUMP, kit(), "east"))
    c.append(chest(FOOD, stacks("minecraft:golden_carrot", 9), "east"))
    c.append(f"setblock {PRODUCT[0]} {PRODUCT[1]} {PRODUCT[2]} chest[facing=east]{{Items:[]}} replace")
    c.append(f"setblock {TABLE[0]} {TABLE[1]} {TABLE[2]} cartography_table replace")
    c.append(f"setblock {ANVIL[0]} {ANVIL[1]} {ANVIL[2]} anvil[facing=north] replace")
    for item, pos in restock(kind).items():
        if item.startswith("color:"):
            col = int(item[6:])
            main, alt = ALL_COLORS[col], ALT.get(col)
            items = stacks(main, 14) + [{**x, "Slot": x["Slot"] + 14} for x in stacks(alt, 13)] if alt else stacks(main, 27)
            c.append(chest(pos, items, "west"))
            continue
        n = 4 if item in (MAP, PANE) else 27                     # every block chest full
        c.append(chest(pos, stacks(item, n), "west"))
    if KEEP_BATH:
        # the machine back where it was, after the area was cleared and the stations placed
        c.append(f"clone {sx} {by0} {sz} {sx + bx1 - bx0} {by1} {sz + bz1 - bz0} {bx0} {by0} {bz0} replace force")
    else:
        c += bath()
    sx, sy, sz = SPAWN
    c += [f"setworldspawn {sx} {sy} {sz}", f"spawnpoint {BOT} {sx} {sy} {sz}", f"tp {BOT} {sx} {sy} {sz}"]
    return c


def kit():
    """The dump chest: pickaxes, shovels and axes, all Silk Touch (every mined block drops itself: grass, clay, leaves,
    packed ice, mushroom stems, nylium...), mending and part worn so the xp bath gets used, and totems."""
    ench = {"minecraft:unbreaking": 3, "minecraft:efficiency": 5, "minecraft:mending": 1, "minecraft:silk_touch": 1}
    tools = [("diamond_pickaxe", ench)] * 3 + [("diamond_shovel", ench)] * 2 + [("diamond_axe", ench)] * 2
    items = [{"Slot": i, "id": "minecraft:" + t, "count": 1, "components": {"minecraft:enchantments": e, "minecraft:damage": TOOL_DAMAGE}}
             for i, (t, e) in enumerate(tools)]
    return items + [{"Slot": len(tools) + i, "id": "minecraft:totem_of_undying", "count": 1} for i in range(4)]


TOOL_DAMAGE = 1200                 # of 1561: 361 left, so tools wear down to the bath within a run


def bath():
    bx, y, bz = BATH
    g1, g2, g3 = y, y + 1, y + 2
    s = "stone"
    # Gated torch clock (doc/platform.md §3). Lever on -> ceiling C powered -> inverter torch I off -> block X unpowered ->
    # clock torch T toggles through repeaters R1, R2 (2 redstone ticks each: a 10-tick half period, 6 toggles per 60 ticks, under the burnout limit of 8) -> dust on top of
    # the dispenser pulses. Lever off -> I on -> X powered -> T held off. No dust touches C.
    x = bx - 3                                                         # block X
    bottles = snbt({'Items': stacks('minecraft:experience_bottle', 9)})
    return [
        f"fill {bx-5} {g1} {bz-2} {bx+1} {g3+1} {bz+3} air",
        f"setblock {bx} {g3} {bz} {s}",                                   # ceiling C
        f"setblock {bx-1} {g1} {bz} {s}", f"setblock {bx-1} {g2} {bz} {s}",  # west wall
        f"setblock {bx} {g1} {bz-1} {s}", f"setblock {bx} {g2} {bz-1} {s}",  # north wall
        f"setblock {bx} {g1} {bz+1} {s}",                                  # south wall (feet); head height open
        f"setblock {bx} {g1} {bz+2} {s}",                                  # under the dispenser
        f"setblock {bx} {g2} {bz+2} dispenser[facing=north]{bottles}",
        # supports at G+2
        f"setblock {bx-2} {g2} {bz} {s}", f"setblock {x-1} {g2} {bz+1} {s}", f"setblock {x-1} {g2} {bz+2} {s}",
        f"setblock {x} {g2} {bz+1} {s}", f"setblock {x} {g2} {bz+2} {s}",
        f"setblock {bx-2} {g2} {bz+2} {s}", f"setblock {bx-1} {g2} {bz+2} {s}",
        f"setblock {x} {g3} {bz} {s}",                                    # block X
        f"setblock {bx-1} {g3} {bz} redstone_wall_torch[facing=west]",     # I, on C's west face
        f"setblock {bx-2} {g3} {bz} redstone_wire",                       # I -> X
        f"setblock {x-1} {g3} {bz} redstone_wall_torch[facing=west]",      # T, on X's west face
        f"setblock {x-1} {g3} {bz+1} repeater[facing=north,delay=2]",      # R1: input T (north), output south
        f"setblock {x-1} {g3} {bz+2} redstone_wire",
        f"setblock {x} {g3} {bz+2} redstone_wire",
        f"setblock {x} {g3} {bz+1} repeater[facing=south,delay=2]",        # R2: input south, output north into X
        f"setblock {bx-2} {g3} {bz+2} redstone_wire", f"setblock {bx-1} {g3} {bz+2} redstone_wire",
        f"setblock {bx} {g3} {bz+2} redstone_wire",                       # on top of the dispenser
        f"setblock {bx} {g2} {bz} lever[face=ceiling,facing=east,powered=false]",
    ]


def image():
    """A whole 128x128 test picture: black border, blue ring, red disc, white checkered corners, shade gradients."""
    import math
    bp = bytearray([GRASS * 4 + 1] * 16384)
    for y in range(128):
        for x in range(128):
            r = math.hypot(x - 63.5, y - 63.5)
            ang = math.atan2(y - 63.5, x - 63.5)
            col, shade = GRASS, 1
            if x < 2 or y < 2 or x > 125 or y > 125:
                col, shade = 29, 1
            elif 24 <= r < 32:
                col, shade = 25, int((ang + math.pi) / (2 * math.pi) * 3) % 3   # three shade sectors
            elif r < 14:
                col, shade = 28, min(2, x * 3 // 128 + (y - 50) // 10 % 2)      # shade steps across the disc
            elif (x < 26 or x > 101) and (y < 26 or y > 101) and (x // 6 + y // 6) % 2 == 0 and x > 3 and y > 3 and x < 124 and y < 124:
                col, shade = 8, (x // 6) % 3                                     # checkered corners
            elif 60 <= y < 68 and (x < 22 or x > 105):
                col, shade = GRASS, 0 if y < 64 else 2                           # shaded grass bars
            bp[x + 128 * y] = col * 4 + shade
    return bp


def all_colors():
    """Every color in every shade: per color a tile of three 4x4 swatches (LOW, NORMAL, HIGH), 8 tiles a row
    (12 wide, 4 apart), 8 rows (4 tall, 4 apart) from row 4; the rest is untouched grass."""
    bp = bytearray([GRASS * 4 + 1] * 16384)
    for i, c in enumerate(sorted(ALL_COLORS)):
        tx, ty = 2 + 16 * (i % 8), 4 + 8 * (i // 8)
        for shade in range(3):
            for y in range(ty, ty + 4):
                for x in range(tx + 4 * shade, tx + 4 * shade + 4):
                    bp[x + 128 * y] = c * 4 + shade
    return bp


def map_rgb():
    """Map color id -> base RGB, from doc/map-color-table.md."""
    import os, re
    out = {}
    path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "doc", "map-color-table.md")
    for line in open(path):
        m = re.match(r"\| (\d+) \| \w+ \| #([0-9A-Fa-f]{6}) ", line)
        if m:
            h = m.group(2)
            out[int(m.group(1))] = tuple(int(h[i:i + 2], 16) for i in (0, 2, 4))
    return out


def landscape():
    """A painted landscape (sky, sun, two mountain ridges, a lake, a meadow) dithered (Floyd-Steinberg) over every
    color in all 3 shades: the dense, many-colors-per-area case of a real image map."""
    import math
    rgb = map_rgb()
    shades = []
    for c in sorted(ALL_COLORS):
        for sh, m in ((0, 180), (1, 220), (2, 255)):
            shades.append((c * 4 + sh, tuple(v * m // 255 for v in rgb[c])))

    def mix(a, b, t):
        return tuple(a[i] + (b[i] - a[i]) * t for i in range(3))

    img = [[(0.0, 0.0, 0.0)] * 128 for _ in range(128)]
    for y in range(128):
        for x in range(128):
            col = mix((70, 120, 210), (235, 205, 170), min(1, y / 62))                        # sky
            d = math.hypot(x - 92, y - 28)
            if d < 11:
                col = (255, 235, 140)                                                          # sun
            elif d < 22:
                col = mix((255, 220, 150), col, (d - 11) / 11)
            far = 52 + 9 * math.sin(x / 9.0) + 4 * math.sin(x / 3.7 + 1)
            near = 66 + 7 * math.sin(x / 13.0 + 2) + 3 * math.sin(x / 4.3)
            if y > far:
                col = mix((120, 125, 160), (90, 95, 130), min(1, (y - far) / 20))              # far ridge
                if y < far + 4:
                    col = mix((240, 240, 250), col, (y - far) / 4)                             # snow line
            if y > near:
                col = mix((125, 95, 60), (80, 60, 40), min(1, (y - near) / 18))                # near ridge
            if 86 <= y < 100:
                col = mix((70, 120, 185), (40, 80, 140), (y - 86) / 14)                        # lake
                if abs(x - 92) < 6 - (y - 86) / 3:
                    col = mix(col, (250, 220, 140), 0.6)                                       # sun reflection
            if y >= 100:
                col = mix((95, 160, 60), (45, 100, 35), (y - 100) / 28)                        # meadow
                if (x * 7 + y * 13) % 29 == 0:
                    col = (230, 80, 90) if x % 2 else (240, 230, 90)                           # flowers
            img[y][x] = col
    out = bytearray(16384)
    for y in range(128):
        for x in range(128):
            r, g, b = img[y][x]
            best = min(shades, key=lambda s: (s[1][0] - r) ** 2 * 2 + (s[1][1] - g) ** 2 * 4 + (s[1][2] - b) ** 2 * 3)
            out[x + 128 * y] = best[0]
            er, eg, eb = r - best[1][0], g - best[1][1], b - best[1][2]
            for dx, dy, w in ((1, 0, 7), (-1, 1, 3), (0, 1, 5), (1, 1, 1)):
                nx, ny = x + dx, y + dy
                if 0 <= nx < 128 and ny < 128:
                    p = img[ny][nx]
                    img[ny][nx] = (p[0] + er * w / 16, p[1] + eg * w / 16, p[2] + eb * w / 16)
    return out


def blueprint(kind):
    """All grass NORMAL (the untouched ground) plus a test patch, or the whole test image."""
    if kind == "landscape":
        return base64.b64encode(bytes(landscape())).decode()
    if kind == "image":
        return base64.b64encode(bytes(image())).decode()
    if kind in ("colors", "aircolors"):
        return base64.b64encode(bytes(all_colors())).decode()
    bp = bytearray([GRASS * 4 + 1] * 16384)
    colors = [8, 25, 28, 29]
    if kind == "tiny":
        x0, y0, n = 62, 40, 4
    else:
        x0, y0, n = 56, 40, 16
    for y in range(y0, y0 + n):
        for x in range(x0, x0 + n):
            col = colors[((x - x0) // 4 + (y - y0) // 4) % 4]
            shade = (x * 7 + y * 3) % 3                   # LOW / NORMAL / HIGH mixed
            bp[x + 128 * y] = col * 4 + shade
    return base64.b64encode(bytes(bp)).decode()


def platform_config(kind):
    """The plugin config's platform section: the agent derives every station and chest from it (build/Yard.java)."""
    return {"configured": True, "a": A, "b": B, "groundY": G, "airplace": GLASS, "xpBath": True,
            "xpLeverInverted": XP_LEVER_INVERTED, "filler": FILLER}


def task(kind):
    """The task as the website sends it: no coordinates, the agent's platform supplies the site."""
    pal = palette(kind)
    return {
        "taskId": f"lab-{kind}",
        "blueprint": blueprint(kind),
        "palette": {str(c): pal[c] for c in sorted(pal)},
    }


if __name__ == "__main__":
    what = sys.argv[1] if len(sys.argv) > 1 else ""
    if what == "platform":
        print("\n".join(platform(sys.argv[2] if len(sys.argv) > 2 else "patch")))
    elif what == "preview":
        import os, struct, zlib
        bp = base64.b64decode(blueprint(KIND))
        rgb = map_rgb()
        rows = b""
        for y in range(128):
            line = b"".join(bytes(v * (180, 220, 255, 135)[bp[x + 128 * y] & 3] // 255 for v in rgb.get(bp[x + 128 * y] >> 2, (0, 0, 0))) * 4
                            for x in range(128))
            rows += (b"\0" + line) * 4
        chunk = lambda k, d: struct.pack(">I", len(d)) + k + d + struct.pack(">I", zlib.crc32(k + d))
        png = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 512, 512, 8, 2, 0, 0, 0)) + chunk(b"IDAT", zlib.compress(rows)) + chunk(b"IEND", b"")
        os.makedirs(os.path.join(os.path.dirname(os.path.abspath(__file__)), "out"), exist_ok=True)
        path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "out", KIND + ".png")
        open(path, "wb").write(png)
        print(path)
    elif what == "counts":
        from collections import Counter
        print(Counter((v // 4, v % 4) for v in image()))
    elif what == "config":
        print(json.dumps(platform_config(sys.argv[2] if len(sys.argv) > 2 else "patch")))
    elif what == "task":
        print(json.dumps(task(sys.argv[2] if len(sys.argv) > 2 else "patch")))
    else:
        print(__doc__)
        sys.exit(1)
