#!/usr/bin/env python3
"""Map-art lab: the platform of doc/platform.md for cell (0, 0) on the walk lab's superflat world, and a test task.

    lab.py platform          print the server console commands that build and stock the platform
    lab.py task [kind]       print the task JSON (kind: patch (default), tiny)
"""
import base64
import json
import sys

A, B, G = 0, 0, -61              # cell and ground Y (superflat grass)
CX, CZ = 128 * A, 128 * B
Y1 = G + 1                       # station blocks stand on the ground
BOT = "WalkBot"

GRASS = 1
# palette of the lab blueprint: map color id -> item (doc/map-color-table.md)
PALETTE = {1: "minecraft:grass_block", 8: "minecraft:white_concrete", 25: "minecraft:blue_concrete",
           28: "minecraft:red_concrete", 29: "minecraft:black_concrete"}
FILLER = "minecraft:cobblestone"
MAP, PANE = "minecraft:map", "minecraft:glass_pane"

# stations (doc/platform.md §2)
DUMP, FOOD, PRODUCT, TABLE = (CX - 2, Y1, CZ + 66), (CX - 2, Y1, CZ + 68), (CX - 2, Y1, CZ + 70), (CX - 2, Y1, CZ + 72)
BATH = (CX - 3, Y1, CZ + 76)
SPAWN = (CX - 2, Y1, CZ + 80)
RESTOCK_ITEMS = [FILLER, MAP, PANE] + [PALETTE[c] for c in sorted(PALETTE)]
RESTOCK = {item: (CX + 2, Y1, CZ + 66 + 2 * i) for i, item in enumerate(RESTOCK_ITEMS)}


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


def platform():
    x0, x1 = CX - 72, CX + 72          # cell + margin
    z0, z1 = CZ - 72, CZ + 200         # north strip .. end of the lane
    c = [f"forceload add {x0} {z0} {x1} {z1}", "difficulty peaceful", "gamerule spawn_mobs false", "gamerule spawn_monsters false",
         "gamerule keep_inventory false", "kill @e[type=!player,type=!experience_orb]"]
    c += fill_boxes(x0, x1, G + 1, G + 12, z0, z1, "air")
    c += fill_boxes(x0, x1, G - 2, G - 1, z0, z1, "dirt")
    c += fill_boxes(x0, x1, G, G, z0, z1, "grass_block")
    # stations
    pick = {"minecraft:enchantments": {"minecraft:unbreaking": 3, "minecraft:efficiency": 5}}
    c.append(chest(DUMP, [{"Slot": i, "id": "minecraft:diamond_pickaxe", "count": 1, "components": pick} for i in range(6)]
                   + [{"Slot": 6 + i, "id": "minecraft:totem_of_undying", "count": 1} for i in range(4)], "east"))
    c.append(chest(FOOD, stacks("minecraft:golden_carrot", 9), "east"))
    c.append(f"setblock {PRODUCT[0]} {PRODUCT[1]} {PRODUCT[2]} chest[facing=east]{{Items:[]}} replace")
    c.append(f"setblock {TABLE[0]} {TABLE[1]} {TABLE[2]} cartography_table replace")
    for item, pos in RESTOCK.items():
        n = 4 if item in (MAP, PANE) else 27
        c.append(chest(pos, stacks(item, n), "west"))
    c += bath()
    sx, sy, sz = SPAWN
    c += [f"setworldspawn {sx} {sy} {sz}", f"spawnpoint {BOT} {sx} {sy} {sz}"]
    return c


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


def blueprint(kind):
    """All grass NORMAL (the untouched ground) plus a test patch."""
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


def task(kind):
    pos = lambda p: {"x": p[0], "y": p[1], "z": p[2]}
    used = {GRASS} | {8, 25, 28, 29}
    return {
        "taskId": f"lab-{kind}",
        "blueprint": blueprint(kind),
        "palette": {str(c): PALETTE[c] for c in sorted(used)},
        "platform": {"a": A, "b": B, "groundY": G},
        "restockChests": {item: pos(p) for item, p in RESTOCK.items()},
        "filler": FILLER,
        "dumpChest": pos(DUMP), "foodChest": pos(FOOD), "productChest": pos(PRODUCT),
        "cartographyTable": pos(TABLE), "xpBath": pos(BATH), "spawnPoint": pos(SPAWN),
        "settings": {},
    }


if __name__ == "__main__":
    what = sys.argv[1] if len(sys.argv) > 1 else ""
    if what == "platform":
        print("\n".join(platform()))
    elif what == "task":
        print(json.dumps(task(sys.argv[2] if len(sys.argv) > 2 else "patch")))
    else:
        print(__doc__)
        sys.exit(1)
