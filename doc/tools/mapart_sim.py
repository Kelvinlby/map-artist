#!/usr/bin/env python3
"""Reference planner + faithful simulator for the "trailing-edge, 3-level" map-art paradigm.

See doc/build-paradigm.md. The simulator re-implements vanilla 26.3
`MapItem.update` for a 1:1 (scale 0) overworld map line by line, including
column stepping (`step & 15`), `foundConsecutiveChanges`, the dither ring,
`updateColor` write-on-change and the double-precision shading expression.

The world is modelled as one surface per column: (height, map color id).
Height is the Y of the top non-NONE block; ground (nothing placed) is G = 0.

Usage:  python3 -I mapart_sim.py [seed] [random|dither|smooth|flat] [adaptive|anchored]
"""
import random
import sys

R = 128            # update radius in pixels at scale 0, overworld
PX = 64            # player's map column (fixed; player walks straight south)
G = 0              # ground surface height (superflat top block, untouched)
A = 2              # anchor level for odd pixels (G+2)
GROUND_COLOR = 1   # GRASS
FILLER = 11        # STONE; any block works where only the height matters
LOW, NORMAL, HIGH = 0, 1, 2
HOLD_TICKS = 16    # update calls per standing position

# ---------------------------------------------------------------- geometry

def ring_bounds(x):
    """b = last dy (rows north of player) always written, c = last dy written on odd pixels."""
    dx2 = (x - PX) ** 2
    b = max(dy for dy in range(0, R + 2) if dx2 + dy * dy <= (R - 2) ** 2)
    c = max(dy for dy in range(0, R + 2) if dx2 + dy * dy < R * R)
    return b, c

B = [0] * 128
C = [0] * 128
for _x in range(128):
    B[_x], C[_x] = ring_bounds(_x)


def is_odd(x, y):
    return (x + y) & 1 == 1


def final_step(x, y):
    """Player row at which pixel (x, y) is written for the last time."""
    return y + (C[x] if is_odd(x, y) else B[x])

# ---------------------------------------------------------------- vanilla update

def shade_for(height, prev, x, y):
    diff = (height - prev) * 4.0 / (1 + 4) + (((x + y) & 1) - 0.5) * 0.4
    if diff > 0.6:
        return HIGH
    if diff < -0.6:
        return LOW
    return NORMAL


class Map:
    def __init__(self):
        self.colors = [[0] * 128 for _ in range(128)]   # colors[x][y]
        self.step = 0

    def update(self, world, py):
        """MapItem.update for scale 0, player at pixel (PX, py)."""
        self.step += 1
        found = False
        for x in range(PX - R + 1, PX + R):
            if (x & 15) == (self.step & 15) or found:
                found = False
                prev = 0.0
                for y in range(py - R - 1, py + R):
                    if 0 <= x < 128 and -1 <= y < 128:
                        d2 = (x - PX) ** 2 + (y - py) ** 2
                        dither_black = d2 > (R - 2) * (R - 2)
                        h, col = world.get((x, y), (G, GROUND_COLOR))
                        bright = shade_for(h, prev, x, y)
                        prev = float(h)
                        if y >= 0 and d2 < R * R and (not dither_black or (x + y) & 1 != 0):
                            packed = col * 4 + bright
                            if self.colors[x][y] != packed:
                                self.colors[x][y] = packed
                                found = True

# ---------------------------------------------------------------- planner

def own_height_even(shade):
    """Even pixel sits relative to its odd north neighbour, which is at A."""
    return {HIGH: A + 1, NORMAL: A, LOW: A - 1}[shade]


def ref_height_for_odd(shade):
    """Height of the (free) north neighbour that gives an odd pixel at A its shade."""
    return {HIGH: G, NORMAL: A, LOW: A + 1}[shade]


def requirements(bp, k):
    """Block state needed at player row k: pos -> (height, color or None=any)."""
    req = {}

    def need(pos, h, col):
        old = req.get(pos)
        if old is not None:
            assert old[0] == h and (old[1] is None or col is None or old[1] == col), (pos, old, h, col)
            col = col if col is not None else old[1]
        req[pos] = (h, col)

    for x in range(128):
        y = k - B[x]                      # even pixel finalising (inner-disc edge)
        if 0 <= y < 128 and not is_odd(x, y):
            col, sh = bp[x][y]
            need((x, y), own_height_even(sh), col)
            need((x, y - 1), A, None)     # its odd north neighbour, at the anchor
        y = k - C[x]                      # odd pixel finalising (ring edge)
        if 0 <= y < 128 and is_odd(x, y):
            col, sh = bp[x][y]
            need((x, y), A, col)
            need((x, y - 1), ref_height_for_odd(sh), None)   # free reference
    return req


def merge(a, b):
    out = dict(a)
    for pos, (h, col) in b.items():
        if pos in out:
            h0, c0 = out[pos]
            if h0 != h or (c0 is not None and col is not None and c0 != col):
                return None
            out[pos] = (h, c0 if c0 is not None else col)
        else:
            out[pos] = (h, col)
    return out


def plan(bp, max_steps_per_trip=64):
    """Fixed-anchor planner: odd pixels at A, even pixels and references at A-1..A+1 / G."""
    finals = [final_step(x, y) for x in range(128) for y in range(128)]
    k0, k1 = min(finals), max(finals)
    trips, k = [], k0
    while k <= k1:
        steps, req = [k], requirements(bp, k)
        k += 1
        while k <= k1 and len(steps) < max_steps_per_trip:
            m = merge(req, requirements(bp, k))
            if m is None:
                break
            steps.append(k)
            req = m
            k += 1
        trips.append((steps, req))
    return trips


def ok(shade, dh):
    return dh >= 1 if shade == HIGH else dh <= -1 if shade == LOW else dh == 0


def solve_trip(bp, steps, top=A + 1):
    """Adaptive planner: one static world for all `steps`, heights chosen per column chain.

    In a static world each finalised pixel p constrains h(p) - h(north(p)). Within one
    column the finalised rows of a trip form chains; the top of each chain is a free
    reference (finalised in an earlier trip, or row -1). Heights: pixels G+1..top,
    references G..top. Returns pos -> (height, color or None) or None if infeasible.
    """
    by_col = {}
    for k in steps:
        for x in range(128):
            for y, odd in ((k - B[x], False), (k - C[x], True)):
                if 0 <= y < 128 and is_odd(x, y) == odd:
                    by_col.setdefault(x, set()).add(y)
    req = {}
    for x, rows in by_col.items():
        for y in sorted(rows):
            if y - 1 in rows:
                continue                                   # not a chain head
            chain = [y - 1]
            while chain[-1] + 1 in rows:
                chain.append(chain[-1] + 1)
            # forward DP over allowed heights
            sets = [set(range(G, top + 1))]
            for row in chain[1:]:
                sh = bp[x][row][1]
                nxt = {v for v in range(G + 1, top + 1) if any(ok(sh, v - u) for u in sets[-1])}
                if not nxt:
                    return None
                sets.append(nxt)
            # backtrack, preferring low stacks
            hs = [min(sets[-1])]
            for i in range(len(chain) - 2, -1, -1):
                sh = bp[x][chain[i + 1]][1]
                hs.append(min(u for u in sets[i] if ok(sh, hs[-1] - u)))
            hs.reverse()
            for row, h in zip(chain, hs):
                col = bp[x][row][0] if row in rows else None
                req[(x, row)] = (h, col)
    return req


def plan_adaptive(bp, max_steps_per_trip=64, top=A + 1):
    finals = [final_step(x, y) for x in range(128) for y in range(128)]
    k0, k1 = min(finals), max(finals)
    trips, k = [], k0
    while k <= k1:
        steps = [k]
        req = solve_trip(bp, steps, top)
        assert req is not None
        while k + 1 <= k1 and len(steps) < max_steps_per_trip:
            r2 = solve_trip(bp, steps + [k + 1], top)
            if r2 is None:
                break
            steps.append(k + 1)
            req = r2
            k += 1
        k += 1
        trips.append((steps, req))
    return trips

# ---------------------------------------------------------------- execution


def execute(bp, trips):
    world, mp = {}, Map()
    last_need = {}
    for steps, req in trips:
        for pos in req:
            last_need[pos] = max(last_need.get(pos, -10**9), steps[-1])
    placed = mined = 0
    peak_live = 0
    peak_stock = {}            # color id -> most blocks of it in the world at once (FILLER counts supports)
    for steps, req in trips:
        # 1. mine columns that are no longer needed (recycle blocks)
        for pos in [p for p in world if last_need.get(p, -10**9) < steps[0]]:
            mined += world[pos][0] - G
            del world[pos]
        # 2. build what this trip needs (lazy: keep anything that already fits)
        for pos, (h, col) in req.items():
            cur_h, cur_c = world.get(pos, (G, GROUND_COLOR))
            if cur_h == h and (col is None or cur_c == col):
                continue
            if col is None:                      # height-only reference: add or remove blocks
                mined += max(0, cur_h - h)
                placed += max(0, h - cur_h)
                top = FILLER
            elif cur_h >= h:                     # replace the block at level h (and anything above)
                mined += cur_h - h + 1
                placed += 1
                top = col
            else:                                # fillers up to h-1, then the color block
                placed += h - cur_h
                top = col
            if h == G:
                world.pop(pos, None)
            else:
                world[pos] = (h, top)
        peak_live = max(peak_live, sum(h - G for h, _ in world.values()))
        now = {}
        for h, top in world.values():
            now[top] = now.get(top, 0) + 1
            now[FILLER] = now.get(FILLER, 0) + (h - G - 1)
        for c, n in now.items():
            peak_stock[c] = max(peak_stock.get(c, 0), n)
        # 3. walk to each standing position, hold the map HOLD_TICKS ticks
        for k in steps:
            for _ in range(HOLD_TICKS):
                mp.update(world, k)
    mined += sum(h - G for h, _ in world.values())
    return mp, placed, mined, peak_live, peak_stock


# ---------------------------------------------------------------- inventory model

BLOCK_SLOTS = 33   # 36 slots - pickaxe - food - map (offhand holds a totem, so the map lives in the hotbar)


def slots(inv):
    return sum(-(-n // 64) for n in inv.values() if n > 0)


def column_ops(stack, h, col):
    """Edit a column (list of block types, bottom->top) to surface height h with top color col
    (None = any block). Returns (mined types, placements) where a placement is a type or None (any)."""
    want = h - G
    mined = []
    if col is not None and len(stack) >= want and want > 0 and stack[want - 1] != col:
        keep = want - 1                     # the block at level h must be replaced
    elif col is not None and len(stack) == want and stack[-1] == col:
        keep = want
    else:
        keep = min(len(stack), want)
    while len(stack) > keep:
        mined.append(stack.pop())
    places = []
    while len(stack) < want:
        t = col if (col is not None and len(stack) == want - 1) else None
        places.append(t)
        stack.append(t)
    return mined, places


def inventory_plan(trips, block_slots=BLOCK_SLOTS):
    """Split every trip's edits into depot round trips that fit the inventory.

    Edits are done column by column from west to east along the band. Mined blocks are
    kept and reused as hidden supports / references (any block works there); color tops
    come from their own type. Returns the number of depot visits per trip."""
    world, last_need = {}, {}
    for steps, req in trips:
        for pos in req:
            last_need[pos] = max(last_need.get(pos, -10**9), steps[-1])
    visits = []
    for steps, req in trips:
        ops = []
        for pos in sorted([p for p in world if last_need.get(p, -10**9) < steps[0]]):
            ops.append((list(reversed(world.pop(pos))), []))
        for pos in sorted(req):
            h, col = req[pos]
            st = world.setdefault(pos, [])
            if (len(st) == h - G) and (col is None or (st and st[-1] == col) or h == G):
                continue
            ops.append(column_ops(st, h, col))
            if not st:
                world.pop(pos, None)
        batches, i = 0, 0
        while i < len(ops):
            batches += 1
            j = i
            while j < len(ops) and fits(ops[i:j + 1], block_slots):
                j += 1
            i = max(j, i + 1)
        visits.append(batches)
        # resolve "any" placements in the world model as FILLER-typed (identity only matters for slots)
        for pos, st in world.items():
            for n, b in enumerate(st):
                if b is None:
                    st[n] = FILLER
    return visits


def fits(ops, block_slots):
    """Can this sequence of column edits run on one load? Withdraw exactly the deficit up front."""
    def run(start):
        inv = dict(start)
        peak = slots(inv)
        short = {}
        for mined, places in ops:
            for b in mined:
                inv[b if b is not None else FILLER] = inv.get(b if b is not None else FILLER, 0) + 1
            peak = max(peak, slots(inv))
            for t in places:
                if t is None:      # any block: use the biggest pile to free slots
                    t = max(inv, key=lambda k: inv[k]) if any(v > 0 for v in inv.values()) else FILLER
                inv[t] = inv.get(t, 0) - 1
                if inv[t] < 0:
                    short[t] = max(short.get(t, 0), -inv[t])
        return peak, short
    _, short = run({})
    peak, _ = run(short)
    return peak <= block_slots


def blueprint(kind, rng):
    cols = [c for c in range(2, 62) if c != 12]          # any visible color except WATER
    if kind == "flat":
        return [[(rng.choice(cols), NORMAL) for _ in range(128)] for _ in range(128)]
    if kind == "dither":                                   # dithered image: each 16x16 tile has a 4-color palette
        pal = {(i, j): rng.sample(cols, 4) for i in range(8) for j in range(8)}
        return [[(rng.choice(pal[(x // 16, y // 16)]), rng.choice((LOW, NORMAL, HIGH)))
                 for y in range(128)] for x in range(128)]
    if kind == "smooth":                                   # image-like: shades follow a gentle surface
        bp = []
        for x in range(128):
            col = []
            for y in range(128):
                s = HIGH if (x // 16 + y // 9) % 3 == 0 else NORMAL if (x // 16 + y // 9) % 3 == 1 else LOW
                col.append((cols[(x // 8 + y // 8) % len(cols)], s))
            bp.append(col)
        return bp
    return [[(rng.choice(cols), rng.choice((LOW, NORMAL, HIGH))) for _ in range(128)] for _ in range(128)]


def main():
    seed = int(sys.argv[1]) if len(sys.argv) > 1 else 1
    kind = sys.argv[2] if len(sys.argv) > 2 else "random"
    rng = random.Random(seed)
    bp = blueprint(kind, rng)
    planner = sys.argv[3] if len(sys.argv) > 3 else "adaptive"
    trips = plan_adaptive(bp) if planner == "adaptive" else plan(bp)
    mp, placed, mined, peak, stock = execute(bp, trips)
    bad = sum(1 for x in range(128) for y in range(128)
              if mp.colors[x][y] != bp[x][y][0] * 4 + bp[x][y][1])
    nsteps = sum(len(s) for s, _ in trips)
    heights = {h for _, req in trips for (h, _) in req.values()}
    print(f"blueprint={kind} seed={seed} planner={planner}")
    print(f"wrong pixels: {bad} / 16384")
    print(f"standing positions: {nsteps}, round trips: {len(trips)}, "
          f"steps per trip: min {min(len(s) for s, _ in trips)} max {max(len(s) for s, _ in trips)}")
    print(f"heights used above ground: {sorted(heights)}")
    print(f"blocks placed: {placed}, mined: {mined}, peak blocks in world: {peak}")
    colored = {c: n for c, n in stock.items() if c != FILLER}
    print(f"stock needed: filler {stock.get(FILLER, 0)}, per color max {max(colored.values())}, "
          f"sum over colors {sum(colored.values())}")
    v = inventory_plan(trips)
    print(f"depot loads with {BLOCK_SLOTS} block slots: total {sum(v)}, per trip min {min(v)} max {max(v)}")
    print(f"b(x) range {min(B)}..{max(B)}, c(x) range {min(C)}..{max(C)}, "
          f"ring width w=c-b in {sorted(set(c - b for b, c in zip(B, C)))}")


if __name__ == "__main__":
    main()
