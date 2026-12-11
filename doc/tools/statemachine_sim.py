#!/usr/bin/env python3
"""Executable simulation of the agent build state machine (doc/build-state-machine.md).

The bot is one sequential actor: every action takes time, has physical preconditions
(reach, standing block, nothing open while eating, faces it can see), and faults arrive
while actions run. The server side keeps the real map (the verified MapItem.update model
from mapart_sim, generalised to any player column), the world columns, chests, item
entities, autosave snapshots for crash rollback, and the player's saved selected slot.
Only task.json survives a ZenithProxy restart.

Usage:
  python3 -I statemachine_sim.py suite [--seeds N] [--blueprint dither]
  python3 -I statemachine_sim.py one <scenario> [seed]
  python3 -I statemachine_sim.py compare            # time optimisation experiments
"""
import copy
import importlib.util
import math
import os
import random
import sys

_here = os.path.dirname(os.path.abspath(__file__))
_spec = importlib.util.spec_from_file_location("mapart_sim", os.path.join(_here, "mapart_sim.py"))
M = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(M)

R, B, C = M.R, M.B, M.C
LOW, NORMAL, HIGH = M.LOW, M.NORMAL, M.HIGH
GRASS, DIRT_C = 1, 10
FILLER = "filler"          # inventory key: any non-NONE block (dirt from dug ground counts)
FILLER_C = 99              # world color of such a block (never a pixel color)
BLOCK_SLOTS = 33
EYE = 1.62
REACH = 4.5

# ---------------------------------------------------------------- settings

DEFAULTS = dict(
    ground_level=1,            # planner height of the untouched ground: 1 = layers G-1..G+2 (dig), 0 = G..G+3
    recycle="SCARCE",          # SCARCE | ALL | NONE
    coalesce=True,             # wait-able services at the depot stop (else: as soon as due)
    hold_ticks=20, hold_clock="server",   # server: convert with TPS estimate; wallclock: assume 20 TPS
    verify_per="trip",
    layout="A",                # A: stations beside the lane just south of the map; B: west of the map
    progress_from_map=True,    # on resume, derive the trip from the map bytes (else trust task.json)
    deselect_on_join=True,
    inplace_between_holds=True,  # between holds only in-place services (eat); travel services wait for VERIFY
    food_pause=3, food_eat_low=7,
    tool_mending=True, tool_max=2031, unbreaking=3, tool_reserve=10,
    spare_totem=False,
    stock="ample",             # ample | tight
    on_defect="CONTINUE",
    cost_aware=True,           # heights chosen to minimise edits against the actual world
)

# ---------------------------------------------------------------- timing model (seconds)

SPRINT, WALK = 5.6, 4.3
T_PLACE, T_BREAK, T_BREAK_SLOW = 0.15, 0.25, 3.0
T_OPEN, T_STACK = 0.6, 0.15
T_EAT = 1.6
MEND_RATE = 28.0            # durability per second while the lever is on (2 bottles/s x 7 xp x 2)
ITEM_LIFE = 300.0
AUTOSAVE = 300.0


class Interrupt(Exception):
    def __init__(self, kind, **data):
        super().__init__(kind)
        self.kind, self.data = kind, data


class Violation(Exception):
    pass

# ---------------------------------------------------------------- server

class Server:
    """Everything the game server owns. Survives agent restarts; crash rollback restores a snapshot."""

    def __init__(self, bp, s, rng):
        self.bp, self.s, self.rng = bp, s, rng
        self.t = 0.0
        self.tps = 20.0
        self.world = {}                    # (x, y) map pixel coords -> (h, top) ; default (ground_level, GRASS)
        self.maps = {}                     # map id -> mapart_sim-like Map (colors[x][y])
        self.next_map_id = 0
        self.items = []                    # dropped item entities: dict(x, y, inv, until)
        lay = layout(s["layout"])
        self.st = lay
        cols = sorted({c for col in bp for (c, _) in col})
        n = 4000 if s["stock"] == "ample" else 60
        self.chests = {("restock", c): n for c in cols}
        self.chests[("restock", FILLER)] = 4000
        self.chests[("restock", "map")] = 3
        self.chests[("restock", "glass_pane")] = 3
        self.chests["food"] = 10 ** 6
        self.chests["dump_tool"] = 4
        self.chests["dump_totem"] = 4
        self.chests["dump_own"] = 0
        self.product = []
        self.product_full = False
        self.table_present = True
        self.lever = {"present": True, "on": False}
        self.bath_empty = False
        self.online = True
        self.reconnect_at = None
        self.manual = False
        self.player = self.fresh_player(lay["spawn"])
        self.player["inv"] = {"own_stuff": 5}     # what the bot carried before the task
        self.controller = None                    # name of a controlling human, if any
        self.control_locked = False
        self.module_cfg = {"AutoMend": True, "AutoEat": (True, 10), "allowSpectator": False}
        self.snapshot = None
        self.autosave = s.get("autosave", AUTOSAVE)
        self.next_save = self.autosave
        self.update_log = []                      # (t, px, py, calls)
        self.spectators = 0

    def fresh_player(self, pos):
        return dict(x=pos[0] + 0.5, y=pos[1] + 0.5, alive=True, health=20.0, food=20, sat=5.0, exh=0.0,
                    sel=0, hotbar={}, offhand=None, inv={})

    # -- map
    def new_map(self, px, py):
        mid = self.next_map_id
        self.next_map_id += 1
        self.maps[mid] = SimMap()
        return mid

    def held_map_id(self):
        p = self.player
        it = p["hotbar"].get(p["sel"])
        if self.online and p["alive"] and isinstance(it, tuple) and it[0] == "map":
            return it[1]
        return None

    def tick_updates(self, dt):
        """Run MapItem.update for every server tick that passes with a map selected."""
        mid = self.held_map_id()
        if mid is None:
            return
        p = self.player
        calls = dt * self.tps
        frac = p.get("_frac", 0.0) + calls
        n = int(frac)
        p["_frac"] = frac - n
        if n <= 0:
            return
        px, py = int(math.floor(p["x"])), int(math.floor(p["y"]))
        m = self.maps[mid]
        for _ in range(n):
            m.update(self.world, px, py, self.s["ground_level"])
        self.update_log.append((self.t, px, py, n, mid))

    def save(self):
        self.snapshot = copy.deepcopy({k: getattr(self, k) for k in
                                       ("world", "maps", "items", "chests", "player", "lever", "next_map_id", "product")})

    def rollback(self):
        if self.snapshot is None:
            return
        for k, v in copy.deepcopy(self.snapshot).items():
            setattr(self, k, v)


class SimMap:
    """mapart_sim.Map with the player at any column (scale 0, overworld)."""

    def __init__(self):
        self.colors = [[0] * 128 for _ in range(128)]
        self.step = 0

    def update(self, world, px, py, ground):
        self.step += 1
        found = False
        for x in range(max(px - R + 1, 0), min(px + R, 128)):
            if (x & 15) == (self.step & 15) or found:
                found = False
                prev = 0.0
                for y in range(max(py - R - 1, -1), min(py + R, 128)):
                    d2 = (x - px) ** 2 + (y - py) ** 2
                    h, col = world.get((x, y), (ground, GRASS))
                    bright = M.shade_for(h, prev, x, y)
                    prev = float(h)
                    if y >= 0 and d2 < R * R and (not d2 > (R - 2) * (R - 2) or (x + y) & 1 != 0):
                        packed = col * 4 + bright
                        if self.colors[x][y] != packed:
                            self.colors[x][y] = packed
                            found = True


def layout(name):
    if name == "A":   # beside the lane, just south of the map (outside the sampled area)
        return dict(depot=(67, 131), dump=(60, 131), food=(61, 133), bath=(62, 135), product=(68, 135),
                    table=(69, 135), spawn=(64, 138), safe=(64, 148))
    return dict(depot=(-6, 64), dump=(-6, 58), food=(-6, 60), bath=(-6, 70), product=(-6, 72),
                table=(-6, 74), spawn=(-8, 64), safe=(-10, 64))

# ---------------------------------------------------------------- faults

FAULTS = ["disconnect", "server_restart", "crash_rollback", "zenith_restart", "death", "totem_pop",
          "mob_attack", "player_attack", "player_connect", "food_chest_empty", "restock_empty",
          "bath_empty", "lever_missing", "place_fail", "enderman", "setback", "autoeat_swap",
          "tps_drop", "cancel", "table_missing", "pane_missing", "product_full", "inventory_overflow",
          "nonmending_tool", "tight_stock", "slow_blocks"]


class Faults:
    def __init__(self, kinds, rng, horizon):
        self.rng = rng
        self.kinds = set(kinds)
        self.queue = []
        timed = ["disconnect", "server_restart", "crash_rollback", "zenith_restart", "death", "totem_pop",
                 "mob_attack", "player_attack", "player_connect", "food_chest_empty", "restock_empty",
                 "bath_empty", "enderman", "setback", "autoeat_swap", "tps_drop", "cancel", "inventory_overflow"]
        for k in sorted(self.kinds):
            if "@" in k:
                for _ in range(2):
                    self.queue.append((rng.uniform(0.05, 0.9) * horizon, k))
        for k in timed:
            if k in self.kinds:
                n = 1 if k in ("cancel", "crash_rollback", "server_restart", "death") else rng.randint(1, 3)
                for _ in range(n):
                    self.queue.append((rng.uniform(0.05, 0.95) * horizon, k))
        self.queue.sort()

    def due(self, t, ctx=None):
        out, keep = [], []
        for when, k in self.queue:
            if when <= t:
                kind, _, need = k.partition("@")
                if not need or (ctx and need in ctx):
                    out.append(kind)
                    continue
            keep.append((when, k))
        self.queue = keep
        return out

    def next_time(self, now=0.0):
        # overdue faults that wait for a context are checked every step; they must not shrink the step
        return min((w for w, k in self.queue if "@" not in k or w > now), default=float("inf"))

# ---------------------------------------------------------------- the agent (state machine)

class Agent:
    def __init__(self, sim, store):
        self.sim, self.sv, self.s = sim, sim.sv, sim.s
        self.store = store                     # task.json (dict persisted by the sim, survives restarts)
        self.st = self.sv.st
        self.trips = sim.trips
        self.state = store.get("state", "VALIDATE")
        self.needs = set()
        self.in_hold = False
        self.container_open = False
        self.log = sim.log
        self.tps_err = sim.rng.uniform(0.92, 1.0)   # TickClock under-estimates a little at worst: holds a bit long

    # ---------------- persistence
    def persist(self, **kw):
        self.store.update(kw)
        self.store["state"] = self.state

    def set_state(self, st):
        self.state = st
        self.persist()

    # ---------------- physical primitives (preconditions are checked here)
    def P(self):
        return self.sv.player

    def pos(self):
        return (self.P()["x"], self.P()["y"])

    def run_time(self, dt, activity="idle", meters=0.0, mined=0):
        self.sim.advance(dt, activity, meters, mined, self)

    def walk_to(self, xy, stand_row=None):
        if self.sv.held_map_id() is not None and not self.in_hold:
            raise Violation("walking with the map selected")
        p = self.P()
        tx, ty = xy[0] + 0.5, xy[1] + 0.5
        d = math.hypot(tx - p["x"], ty - p["y"]) * 1.15
        if d < 0.01:
            return
        sprint = p["food"] > 6
        jump = sprint and d > 20 and self.s.get("sprint_jump", False)
        speed = 7.1 if jump else (SPRINT if sprint else WALK)
        steps = max(1, int(d // 8))
        sx, sy = p["x"], p["y"]
        for i in range(1, steps + 1):
            f = i / steps
            self.run_time(d / steps / speed, "sprintjump" if jump else ("sprint" if sprint else "walk"), d / steps)
            p = self.P()
            p["x"], p["y"] = sx + (tx - sx) * f, sy + (ty - sy) * f
        self.sim.stats["walk_m"] += d

    def near(self, xy, r=4.5):
        p = self.P()
        return math.hypot(p["x"] - (xy[0] + 0.5), p["y"] - (xy[1] + 0.5)) <= r

    def select(self, slot):
        self.P()["sel"] = slot
        if slot == 8 and not self.in_hold and self.state not in ("CREATE_MAP",):
            raise Violation("map selected outside HOLD")

    def open_container(self, xy):
        if not self.near(xy):
            raise Violation(f"container out of reach at {xy}")
        if self.sv.held_map_id() is not None:
            raise Violation("container opened with the map selected")
        self.container_open = True
        self.run_time(T_OPEN, "container")

    def close_container(self):
        self.container_open = False

    def eat(self):
        p = self.P()
        if self.container_open:
            raise Violation("eating with a container open")
        if self.in_hold:
            raise Violation("eating during HOLD")
        food = p["hotbar"].get(7)
        if not food or food[1] <= 0:
            return False
        self.select(7)
        self.run_time(T_EAT, "eat")
        p = self.P()
        food = p["hotbar"].get(7)
        if not food:
            return False
        p["hotbar"][7] = ("food", food[1] - 1) if food[1] > 1 else None
        p["food"] = min(20, p["food"] + 6)
        p["sat"] = min(p["food"], p["sat"] + 14.4)
        self.select(0)
        self.sim.stats["eaten"] += 1
        return True

    # ---------------- inventory helpers
    def block_inv(self):
        return self.P()["inv"]

    def used_slots(self):
        return sum(-(-n // 64) for k, n in self.block_inv().items() if n > 0)

    def free_slots(self):
        res = 0 if not self.s["spare_totem"] else 1
        return BLOCK_SLOTS - res - self.used_slots() + 26 * self.s.get("shulkers", 0)

    def have_map(self):
        it = self.P()["hotbar"].get(8)
        return it if isinstance(it, tuple) and it[0] == "map" else None

    def tool(self):
        return self.P()["hotbar"].get(0)

    # ---------------- top level
    def run(self):
        """Runs the task from whatever state task.json says. Interrupts bubble to the sim loop."""
        if self.store.get("resume"):
            self.resume()
        while True:
            st = self.state
            if st == "VALIDATE":
                self.validate()
            elif st in ("PREPARE", "CREATE_MAP"):
                self.prepare()
            elif st == "BUILD":
                self.build()
            elif st == "FINAL_VERIFY":
                self.final_verify()
            elif st == "LOCK_MAP":
                self.lock_map()
            elif st == "DELIVER":
                self.deliver()
            elif st == "CLEANUP":
                self.set_state("RESTORE")
            elif st == "RESTORE":
                self.restore()
            elif st in ("DONE", "FAILED", "CANCELLED"):
                return st

    def validate(self):
        st = self.st
        for name, xy in st.items():
            if 0 <= xy[0] < 128 and -1 <= xy[1] < 128:
                self.persist(fail="station inside sampled area: " + name)
                self.set_state("FAILED")
                return
            if xy[0] == 64 and xy[1] < 256 and name not in ("spawn", "safe"):
                self.persist(fail="station on the lane: " + name)
                self.set_state("FAILED")
                return
        self.set_state("PREPARE")

    def lock_control(self):
        sv = self.sv
        sv.control_locked = True
        sv.module_saved = self.store.setdefault("modules", dict(sv.module_cfg))
        sv.module_cfg["allowSpectator"] = True
        sv.module_cfg["AutoMend"] = False
        sv.module_cfg["AutoEat"] = (True, 6)
        if sv.controller:
            sv.controller = None                      # transferToSpectator()
            sv.spectators += 1

    def prepare(self):
        self.lock_control()
        p = self.P()
        st = self.st
        # DUMP_INVENTORY + EQUIP (idempotent: check before acting)
        if not self.store.get("dumped"):
            self.walk_to(st["dump"])
            self.open_container(st["dump"])
            own = sum(n for k, n in p["inv"].items() if k == "own_stuff")
            self.sv.chests["dump_own"] += own
            p["inv"].pop("own_stuff", None)
            self.run_time(T_STACK, "container")
            self.close_container()
            self.persist(dumped=True, own=own)
        self.ensure_kit()
        if not self.have_map() and self.store.get("map_id") is None:
            self.walk_to(st["depot"])
            self.open_container(st["depot"])
            if self.sv.chests[("restock", "map")] <= 0:
                self.close_container()
                self.pause("supply: map")
                return
            self.sv.chests[("restock", "map")] -= 1
            p["hotbar"][8] = ("empty_map",)
            self.close_container()
        # PLAN (deterministic): stock check against the plan's peak need, supply requested up front
        if self.s.get("stock_check", True) and not self.store.get("stock_checked"):
            for c, n in self.sim.peak_need.items():
                have = self.sv.chests.get(("restock", c), 0)
                if have < n:
                    self.sim.request_supply(c, n - have + 32)
                    self.sim.stats["warnings"].add("stock below plan peak: supply requested at start")
            for item, key, n in (("totem", "dump_totem", 2), ("tool", "dump_tool", 2)):
                if self.sv.chests[key] < n:
                    self.sim.request_supply(item, n)
            self.persist(stock_checked=True)
        # CREATE_MAP
        if self.store.get("map_id") is None:
            k0 = self.trips[0][0][0]
            self.walk_to((64, k0))
            self.state = "CREATE_MAP"
            self.P()["sel"] = 8
            mid = self.sv.new_map(64, k0)
            self.P()["hotbar"][8] = ("map", mid)
            self.run_time(0.2, "idle")            # one or two junk updates: harmless before any final
            self.P()["sel"] = 0
            self.persist(map_id=mid, trip=0)
        self.state = "BUILD"
        self.persist()

    def ensure_kit(self):
        """Tool, totem, food. Called at PREPARE and whenever the kit is incomplete (after death)."""
        p, st, sv = self.P(), self.st, self.sv
        if not self.tool() or p["offhand"] is None:
            self.walk_to(st["dump"])
            self.open_container(st["dump"])
            if not self.tool():
                if sv.chests["dump_tool"] <= 0:
                    self.close_container()
                    self.pause("supply: tool")
                    return
                sv.chests["dump_tool"] -= 1
                p["hotbar"][0] = ("tool", self.s["tool_max"], self.s["tool_mending"])
            if p["offhand"] is None:
                if sv.chests["dump_totem"] <= 0:
                    self.close_container()
                    self.pause("supply: totem")
                    return
                sv.chests["dump_totem"] -= 1
                p["offhand"] = "totem"
            self.close_container()
        food = p["hotbar"].get(7)
        if not food or food[1] < 8:
            self.refill_food()

    def refill_food(self):
        p, st, sv = self.P(), self.st, self.sv
        self.walk_to(st["food"])
        self.open_container(st["food"])
        have = (p["hotbar"].get(7) or ("food", 0))[1]
        take = min(64 - have, sv.chests["food"])
        sv.chests["food"] -= take
        self.close_container()
        if have + take > 0:
            p["hotbar"][7] = ("food", have + take)
        if take == 0:
            self.sim.stats["warnings"].add("food chest empty")
            return False
        return True

    def pause(self, reason):
        """PAUSED: wait in place (AntiAFK may act), recheck every 30 s. Raises to restart the phase."""
        self.sim.stats["pauses"].append((round(self.sv.t), reason))
        self.sim.on_pause(reason)
        self.persist(paused=reason)
        self.run_time(30.0, "idle")
        self.sim.stats["paused_s"] += 30.0
        self.store.pop("paused", None)
        raise Interrupt("recheck")

    # ---------------- BUILD
    def build(self):
        while True:
            ti = self.store.get("trip", 0)
            if ti >= len(self.trips):
                self.set_state("FINAL_VERIFY")
                return
            self.do_trip(ti)

    def do_trip(self, ti):
        steps, _ = self.trips[ti]
        req = self.sim.trip_req(ti)
        req.update(self.sim.recycle_targets(ti, req))
        if self.store.get("trip_phase", "loads") == "loads":
            loads = self.sim.split_loads(ti, req)
            li = self.store.get("load", 0)
            while li < len(loads):
                self.do_load(ti, loads[li], req)
                li += 1
                self.persist(load=li)
            self.persist(trip_phase="holds", hold_from=steps[0], rounds=self.store.get("rounds", 0))
        # TO_LANE + HOLD
        k = self.store.get("hold_from", steps[0])
        while k <= steps[-1]:
            self.service_point(where="lane")
            self.hold(k)
            k += 1
            self.persist(hold_from=k)
        # VERIFY
        self.run_time(0.5, "idle")
        bad = self.sim.trip_mismatches(ti)
        if not bad:
            self.sim.stats["trips_ok"] += 1
            self.persist(trip=ti + 1, trip_phase="loads", load=0, hold_from=None, rounds=0)
            return
        rounds = self.store.get("rounds", 0) + 1
        self.sim.stats["reverify"] += 1
        if rounds >= 4:
            self.store.setdefault("defects", []).extend(bad)
            self.persist(trip=ti + 1, trip_phase="loads", load=0, hold_from=None, rounds=0)
            return
        if rounds == 1:     # world assumed fine: re-hold once
            self.persist(rounds=rounds, hold_from=steps[0])
        else:               # fix the band columns involved, then re-hold the whole trip
            self.persist(rounds=rounds, trip_phase="loads", load=0, hold_from=steps[0])

    def do_load(self, ti, load, req):
        cols, need = load
        self.service_point(where="depot")
        self.restock(need)
        seg = sorted(cols)
        start = min(seg, key=lambda p: (p[0], -p[1]))
        self.walk_to((start[0], self.sim.band_south(ti, start[0]) + 2))
        if self.sim.rng.random() < 0.05:
            self.run_time(self.sim.rng.uniform(0, 10), "idle")   # chunk not loaded yet: wait
        if self.s.get("shulkers", 0):
            self.run_time(4.0 * self.s["shulkers"], "container")   # place, open, take, break, pick up
        self.edit(ti, seg, req)
        self.audit(ti, seg, req)

    def edit(self, ti, seg, req, rounds=0):
        """North to south within slices of 4 columns, standing on unbuilt cells south of the work."""
        sv = self.sv
        by_slice = {}
        for pos in seg:
            by_slice.setdefault(pos[0] // 4, []).append(pos)
        for sl in sorted(by_slice, reverse=(ti % 2 == 1)):
            cells = sorted(by_slice[sl], key=lambda p: p[1])        # north first
            south = max(p[1] for p in cells)
            self.walk_to((sl * 4 + 2, self.sim.band_south(ti, sl * 4 + 2) + 2))
            self.walk_to((sl * 4 + 2, south + 2))
            for pos in cells:
                self.service_point(where="band")
                self.edit_column(pos, req[pos])

    def edit_column(self, pos, want):
        sv, s = self.sv, self.s
        h, col = want
        cur_h, cur_c = sv.world.get(pos, (s["ground_level"], GRASS))
        if cur_h == h and (col is None or cur_c == col):
            return
        # physics: the face clicked is the UP face of the block below, at relative Y = h - ground_level
        top_rel = h - s["ground_level"]
        if top_rel > 2 and (col is not None or h > cur_h):
            raise Violation(f"placement at Y=G+{top_rel} needs the top face of a block above eye level")
        mined = []
        if col is None:
            n_mine, n_place, top = max(0, cur_h - h), max(0, h - cur_h), None
        elif cur_h >= h:
            n_mine, n_place, top = cur_h - h + 1, 1, col
        else:
            n_mine, n_place, top = 0, h - cur_h, col
        for i in range(n_mine):
            self.mine_one(pos, cur_c if i == 0 else FILLER_C)
        need_items = []
        for i in range(n_place):
            last = (i == n_place - 1)
            need_items.append(top if (last and top is not None) else None)
        for item in need_items:
            got = self.take_block(item)
            if got is None:
                raise Interrupt("restock_needed", item=item)
            self.run_time(T_PLACE, "place")
            if "place_fail" in self.sim.faults.kinds and self.sim.rng.random() < 0.02:
                self.block_inv()[got] = self.block_inv().get(got, 0) + 1      # rejected: item kept
                if item is not None:
                    self.sim.load_need_left[got] = self.sim.load_need_left.get(got, 0) + 1
                self.sim.stats["place_fail"] += 1
                sv.world[pos] = (max(cur_h - n_mine, h - 1) if item is not None else cur_h - n_mine, FILLER_C)
                return                                                     # AUDIT will redo it
        sv.world[pos] = (h, top if top is not None else (FILLER_C if n_place else
                         (cur_c if n_mine == 0 else FILLER_C)))
        if h == s["ground_level"] and top is None and n_mine == 0 and n_place == 0:
            sv.world.pop(pos, None)

    def mine_one(self, pos, item):
        sv, p = self.sv, self.P()
        tool = self.tool()
        if not tool:
            raise Interrupt("tool_missing")
        if tool[1] <= self.s["tool_reserve"]:
            raise Interrupt("tool_critical")
        slow = self.sim.slow_item(item)
        self.run_time(T_BREAK_SLOW if slow else T_BREAK, "mine", mined=1)
        tool = self.tool()
        if tool and self.sim.rng.random() < 1.0 / (self.s["unbreaking"] + 1):
            p["hotbar"][0] = (tool[0], tool[1] - 1, tool[2])
        drop = DIRT_C if item == GRASS else item
        key = FILLER if drop in (FILLER_C, DIRT_C) else drop
        if self.free_slots() > 0 or self.block_inv().get(key, 0) % 64:
            self.block_inv()[key] = self.block_inv().get(key, 0) + 1
        else:
            sv.items.append(dict(x=pos[0], y=pos[1], inv={key: 1}, until=sv.t + ITEM_LIFE))
            self.sim.stats["lost_drops"] += 1
        self.sim.stats["mined"] += 1

    def take_block(self, item):
        inv = self.block_inv()
        if item is None:   # any support/reference block: filler (dug dirt) first, then colours with a surplus
            ti = self.store.get("trip", 0)
            dem = self.sim.demand[min(ti, len(self.sim.demand) - 1)]

            def surplus(k):
                return (not isinstance(k, int)) or \
                    self.sv.chests.get(("restock", k), 0) + inv.get(k, 0) > dem.get(k, 0) + 64
            spare = [k for k, n in inv.items() if n > 0 and k != FILLER and k not in self.sim.load_need_left
                     and surplus(k)]
            key = FILLER if inv.get(FILLER, 0) > 0 else (max(spare, key=lambda k: inv[k]) if spare else None)
            if key is None:
                key = max((k for k, n in inv.items() if n > 0 and k not in self.sim.load_need_left),
                          key=lambda k: inv[k], default=None)
        else:
            key = item if inv.get(item, 0) > 0 else None
        if key is None:
            return None
        inv[key] -= 1
        if inv[key] == 0:
            del inv[key]
        if key in self.sim.load_need_left:
            self.sim.load_need_left[key] -= 1
            if self.sim.load_need_left[key] <= 0:
                del self.sim.load_need_left[key]
        self.sim.stats["placed"] += 1
        return key

    def audit(self, ti, seg, req):
        for r in range(4):
            bad = [p for p in seg if not self.sim.column_ok(p, req[p])]
            if not bad:
                return
            if r == 3:
                break
            self.sim.stats["audit_fix"] += len(bad)
            for p in bad:
                self.edit_column(p, req[p])
        self.sim.stats["warnings"].add("audit left columns wrong")

    def restock(self, need):
        """Deposit surplus, withdraw this load's needs (+2 margin when slots allow)."""
        sv = self.sv
        inv = self.block_inv()
        self.walk_to(self.st["depot"])
        self.open_container(self.st["depot"])
        for k in list(inv):
            keep = need.get(k, 0) + (64 if k == FILLER else 0)
            if keep < inv[k]:
                extra = inv[k] - keep
                sv.chests[("restock", k)] = sv.chests.get(("restock", k), 0) + extra
                inv[k] -= extra
                if inv[k] == 0:
                    del inv[k]
        self.run_time(T_STACK * max(1, len(need)), "container")
        missing = None
        need = dict(need)
        for k in list(need):
            if k != FILLER and self.used_slots() + sum(-(-v // 64) for v in need.values()) < BLOCK_SLOTS - 2:
                need[k] += 2                                  # margin: an AUDIT fix seldom needs a depot trip
        for k, n in need.items():
            want = n - inv.get(k, 0)
            if want <= 0:
                continue
            avail = sv.chests.get(("restock", k), 0)
            take = min(want, avail)
            if take < want and k != FILLER:
                missing = k
            if take > 0 and (self.free_slots() > 0 or inv.get(k, 0) % 64):
                sv.chests[("restock", k)] = avail - take
                inv[k] = inv.get(k, 0) + take
        self.close_container()
        self.sim.load_need_left = dict(need)
        self.sim.stats["loads"] += 1
        if self.s.get("supply_lookahead", 4):          # ask the website before running out
            ti = self.store.get("trip", 0)
            soon = self.sim.demand_window(ti, self.s.get("supply_lookahead", 4))
            for c, n in soon.items():
                have = sv.chests.get(("restock", c), 0) + inv.get(c, 0)
                if have < n:
                    self.sim.request_supply(c, n - have + 64)
        if self.sim.track_peak:
            cnt = dict(inv)
            for (h, c) in sv.world.values():
                if isinstance(c, int) and c not in (GRASS, FILLER_C):
                    cnt[c] = cnt.get(c, 0) + 1
            for c, n in cnt.items():
                if isinstance(c, int):
                    self.sim.peak_seen[c] = max(self.sim.peak_seen.get(c, 0), n)
        if missing is not None:
            self.pause(f"supply: {missing}")

    # ---------------- HOLD
    def hold(self, k):
        sv = self.sv
        self.walk_to((64, k))
        p = self.P()
        if (int(math.floor(p["x"])), int(math.floor(p["y"]))) != (64, k):
            raise Violation("not on the standing block")
        if not self.have_map():
            raise Interrupt("map_missing")
        self.in_hold = True
        try:
            self.select(8)
            ticks = 0.0
            target = self.s["hold_ticks"]
            while ticks < target:
                est = sv.tps * self.tps_err if self.s["hold_clock"] == "server" else 20.0
                dt = 0.25
                self.run_time(dt, "hold")
                p = self.P()
                if (int(math.floor(p["x"])), int(math.floor(p["y"]))) != (64, k):   # setback
                    self.select(0)
                    self.in_hold = False
                    self.walk_to((64, k))
                    self.in_hold = True
                    self.select(8)
                    ticks = 0.0
                    continue
                if p["sel"] == 8:                 # count only ticks with the map really selected
                    ticks += dt * est
                else:
                    self.select(8)
        finally:
            if self.P()["sel"] == 8:
                self.P()["sel"] = 0
            self.in_hold = False
        self.sim.stats["holds"] += 1

    # ---------------- services (safe points)
    def service_point(self, where):
        p, s = self.P(), self.s
        food_item = p["hotbar"].get(7)
        # eat: in place, wherever we are (needs food in the hotbar)
        if p["food"] <= s["food_eat_low"] or (not s["coalesce"] and p["food"] <= 14) or \
                (where == "depot" and p["food"] <= 14):
            while p["food"] <= 20 - 6 and self.eat():
                pass
        if where == "lane" and s["inplace_between_holds"]:
            return                                   # travel services wait until VERIFY
        food_item = p["hotbar"].get(7)
        if (not food_item or food_item[1] < 8) and (where == "depot" or not s["coalesce"] or p["food"] <= 8):
            if not self.refill_food() and p["food"] <= s["food_pause"]:
                self.pause("supply: food")
        tool = self.tool()
        need = self.sim.next_load_mining(self) / (s["unbreaking"] + 1) * 1.5 + 20
        if tool and tool[1] - need < s["tool_reserve"] and (where == "depot" or not s["coalesce"]):
            self.tool_service()
        if self.store.get("lever_on") and (where == "depot"):
            self.lever_off()
        if self.P()["offhand"] is None:
            self.ensure_kit()

    def tool_service(self):
        p, sv, st = self.P(), self.sv, self.st
        tool = self.tool()
        if tool and tool[2]:          # mending: xp bath
            self.walk_to(st["bath"])
            if not sv.lever["present"]:
                self.sim.stats["warnings"].add("lever missing")
                return self.swap_tool()
            self.select(0)
            if not sv.lever["on"]:
                self.run_time(0.2, "idle")
                sv.lever["on"] = True
            self.persist(lever_on=True)
            last_gain = sv.t
            while self.tool()[1] < self.s["tool_max"]:
                before = self.tool()[1]
                self.run_time(1.0, "mend")
                if self.tool()[1] > before:
                    last_gain = sv.t
                elif sv.t - last_gain >= 5:
                    break
            self.lever_off()
            if self.tool()[1] < self.s["tool_max"] // 2:
                self.swap_tool()
        else:
            self.swap_tool()

    def lever_off(self):
        sv = self.sv
        if not self.near(self.st["bath"]):
            self.walk_to(self.st["bath"])
        if sv.lever["on"]:
            self.run_time(0.2, "idle")
            sv.lever["on"] = False
        self.persist(lever_on=False)

    def swap_tool(self):
        p, sv = self.P(), self.sv
        self.walk_to(self.st["dump"])
        self.open_container(self.st["dump"])
        if sv.chests["dump_tool"] > 0:
            sv.chests["dump_tool"] -= 1
            p["hotbar"][0] = ("tool", self.s["tool_max"], self.s["tool_mending"])
            self.close_container()
        else:
            self.close_container()
            self.pause("supply: tool")

    # ---------------- end phases
    def final_verify(self):
        bad = self.sim.all_mismatches()
        defects = set(map(tuple, self.store.get("defects", [])))
        if [b for b in bad if tuple(b) not in defects] and not self.s["progress_from_map"]:
            self.store.setdefault("defects", []).extend(b for b in bad if tuple(b) not in defects)
        elif [b for b in bad if tuple(b) not in defects]:
            # map bytes say an earlier trip is incomplete (e.g. rollback): go back there
            self.persist(trip=self.sim.first_bad_trip(), trip_phase="loads", load=0, hold_from=None)
            self.set_state("BUILD")
            return
        self.set_state("LOCK_MAP")

    def lock_map(self):
        sv, p, st = self.sv, self.P(), self.st
        it = p["hotbar"].get(8)
        if isinstance(it, tuple) and it[0] == "locked_map":
            self.persist(product_map=it[1])
            self.set_state("DELIVER")
            return
        if not self.have_map():
            raise Interrupt("map_missing")
        if not self.store.get("pane"):
            self.walk_to(st["depot"])
            self.open_container(st["depot"])
            ok = sv.chests[("restock", "glass_pane")] > 0
            if ok:
                sv.chests[("restock", "glass_pane")] -= 1
            self.close_container()
            if not ok:
                self.pause("supply: glass_pane")
            self.persist(pane=True)
        self.walk_to(st["table"])
        if not sv.table_present:
            self.pause("station: cartography table")
        self.open_container(st["table"])
        mid = self.have_map()[1]
        new = sv.next_map_id
        sv.next_map_id += 1
        sv.maps[new] = copy.deepcopy(sv.maps[mid])
        sv.maps[new].locked = True
        p["hotbar"][8] = ("locked_map", new)
        self.close_container()
        self.persist(product_map=new, pane=False)
        self.set_state("DELIVER")

    def deliver(self):
        sv, p = self.sv, self.P()
        it = p["hotbar"].get(8)
        if not (isinstance(it, tuple) and it[0] == "locked_map"):
            if any(x[0] == "locked_map" and x[1] == self.store.get("product_map") for x in sv.product):
                self.set_state("CLEANUP")
            else:
                self.set_state("FINAL_VERIFY")  # e.g. a rollback undid the lock: the map may be older too
            return
        self.walk_to(self.st["product"])
        self.open_container(self.st["product"])
        if sv.product_full:
            self.close_container()
            self.pause("product chest full")
        sv.product.append(p["hotbar"].pop(8))
        self.close_container()
        self.set_state("CLEANUP")

    def restore(self):
        sv, p = self.sv, self.P()
        if sv.lever["on"]:
            self.lever_off()
        self.walk_to(self.st["dump"])
        self.open_container(self.st["dump"])
        if p["hotbar"].get(0):
            p["hotbar"].pop(0)
            sv.chests["dump_tool"] += 1
        if self.s.get("restore_inventory", True):
            own = self.store.get("own", 0)
            if own:
                p["inv"]["own_stuff"] = own
                sv.chests["dump_own"] -= own
        self.close_container()
        sv.module_cfg = dict(self.store.get("modules", sv.module_cfg))
        sv.control_locked = False
        self.set_state("CANCELLED" if self.store.get("cancelled") else
                       ("FAILED" if self.store.get("fail") else "DONE"))

    # ---------------- resume
    def resume(self):
        """After reconnect, death, ZenithProxy restart or crash rollback."""
        sv, p = self.sv, self.P()
        self.store.pop("resume", None)
        if self.s["deselect_on_join"] and p["sel"] == 8:
            p["sel"] = 0
        self.in_hold = False
        self.container_open = False
        if self.state in ("VALIDATE", "PREPARE", "CREATE_MAP"):
            self.state = "PREPARE" if self.state == "CREATE_MAP" else self.state
            return
        if self.state in ("LOCK_MAP", "DELIVER") and self.have_map():
            self.state = "FINAL_VERIFY"                 # e.g. a rollback undid the lock: verify again first
            self.persist()
        if self.state in ("BUILD", "FINAL_VERIFY"):
            if not self.have_map():
                raise Interrupt("map_missing")
            if self.s["progress_from_map"]:
                t = self.sim.first_bad_trip()
                if t != self.store.get("trip", 0):
                    self.sim.stats["resume_rewind"] += 1
                if t < self.store.get("trip", 0) or t > self.store.get("trip", 0):
                    self.persist(trip=t, trip_phase="loads", load=0, hold_from=None, rounds=0)
                elif self.store.get("trip_phase") == "holds":
                    self.persist(hold_from=self.trips[t][0][0])
                else:
                    self.persist(load=0)
            self.state = "BUILD" if self.store.get("trip", 0) < len(self.trips) else "FINAL_VERIFY"
        if self.store.get("lever_on"):
            self.lever_off()

# ---------------------------------------------------------------- simulation driver

class Sim:
    def __init__(self, bp, settings, faults, seed, horizon=40000.0, window=None):
        self.rng = random.Random(seed)
        self.s = dict(DEFAULTS, **settings)
        if "nonmending_tool" in faults:
            self.s["tool_mending"] = False
        if "tight_stock" in faults:
            self.s["stock"] = "tight"
        self.bp = bp
        self.sv = Server(bp, self.s, self.rng)
        self.faults = Faults(faults, self.rng, window or horizon)
        self.slow = set(self.rng.sample(sorted({c for col in bp for c, _ in col}), 4)) if "slow_blocks" in faults else set()
        self.log = []
        self.stats = dict(walk_m=0.0, placed=0, mined=0, holds=0, loads=0, eaten=0, trips_ok=0, reverify=0,
                          audit_fix=0, place_fail=0, lost_drops=0, resume_rewind=0, pauses=[], warnings=set(),
                          violations=[], restarts=0, deaths=0, time_by={}, supplies=0, paused_s=0.0)
        self.trips = M.plan_adaptive(bp)
        self.trip_of = {}
        for ti, (steps, _) in enumerate(self.trips):
            for x in range(128):
                for y in range(128):
                    if steps[0] <= M.final_step(x, y) <= steps[-1]:
                        self.trip_of[(x, y)] = ti
        self.trip_pixels = {}
        for xy, ti in self.trip_of.items():
            self.trip_pixels.setdefault(ti, []).append(xy)
        self.req_cache = {}
        self.fixing = set()
        self.pending = []
        if "table_missing" in faults:
            self.sv.table_present = False
        if "pane_missing" in faults:
            self.sv.chests[("restock", "glass_pane")] = 0
        if "product_full" in faults:
            self.sv.product_full = True
        if "lever_missing" in faults:
            self.sv.lever["present"] = False
        self.demand = self.future_demand()
        self.peak_need = settings.get("_peak") if settings.get("_peak") is not None else {}
        self.track_peak = settings.get("_track_peak", False)
        self.peak_seen = {}
        self.load_need_left = {}
        self.store = {"state": "VALIDATE"}
        self.horizon = horizon
        self.offline_until = None

    def future_demand(self):
        per = []
        for steps, req in self.trips:
            d = {}
            for (h, c) in req.values():
                if c is not None:
                    d[c] = d.get(c, 0) + 1
            per.append(d)
        out, acc = [None] * len(per), {}
        for i in range(len(per) - 1, -1, -1):
            for c, n in per[i].items():
                acc[c] = acc.get(c, 0) + n
            out[i] = dict(acc)                 # demand of this trip and every later one
        return out

    def demand_window(self, ti, n):
        lo = self.demand[ti] if ti < len(self.demand) else {}
        hi = self.demand[ti + n] if ti + n < len(self.demand) else {}
        return {c: v - hi.get(c, 0) for c, v in lo.items() if v - hi.get(c, 0) > 0}

    def recycle_targets(self, ti, req):
        """Dead columns within reach of this trip's band (just north of it) worth mining back."""
        pol, g = self.s["recycle"], self.s["ground_level"]
        if pol == "NONE":
            return {}
        top = {}
        for (x, y) in req:
            top[x] = min(top.get(x, 999), y)
        out = {}
        for (x, y), (h, c) in self.sv.world.items():
            if (x, y) in req or h <= g or x not in top or not (top[x] - 9 <= y < top[x]):
                continue
            if pol == "ALL":
                out[(x, y)] = (g, None)
            elif c in self.demand[ti] and self.sv.chests.get(("restock", c), 0) + \
                    self.sv.player["inv"].get(c, 0) < self.demand[ti][c] + 64:
                out[(x, y)] = (g, None)
        return out

    # ---- planning helpers used by the agent (deterministic functions of the blueprint + world)
    def trip_req(self, ti):
        key = (ti, self.s["cost_aware"])
        steps, base = self.trips[ti]
        g = self.s["ground_level"]
        if not self.s["cost_aware"] and g == 0:
            return base
        req = solve_costaware(self.bp, steps, self.sv.world, g, self.s["cost_aware"])
        return req

    def split_loads(self, ti, req):
        """Loads of contiguous columns (west->east) whose withdrawals fit the block slots."""
        g = self.s["ground_level"]
        cols = sorted(req, key=lambda p: (p[0], p[1]))
        loads, cur, need = [], [], {}

        def slots_for(nd):
            return sum(-(-n // 64) for n in nd.values() if n > 0)
        for pos in cols:
            h, col = req[pos]
            cur_h, cur_c = self.sv.world.get(pos, (g, GRASS))
            if cur_h == h and (col is None or cur_c == col):
                continue
            nd = dict(need)
            if col is None:
                if h > cur_h:
                    nd[FILLER] = nd.get(FILLER, 0) + (h - cur_h)
            else:
                nd[col] = nd.get(col, 0) + 1
                if h - 1 > cur_h:
                    nd[FILLER] = nd.get(FILLER, 0) + (h - 1 - cur_h)
            cap = BLOCK_SLOTS + 26 * self.s.get("shulkers", 0)
            if slots_for(nd) + 4 > cap and cur:      # keep 4 slots for mined blocks
                loads.append((cur, need))
                cur, nd = [], {}
                if col is None:
                    nd[FILLER] = max(0, h - cur_h)
                else:
                    nd[col] = 1
                    if h - 1 > cur_h:
                        nd[FILLER] = h - 1 - cur_h
            cur.append(pos)
            need = nd
        if cur:
            loads.append((cur, need))
        # all required columns are audited in the load that covers their x
        all_cols = list(req)
        out = []
        bounds = [min(p[0] for p in L[0]) for L in loads] + [999]
        for i, (c, nd) in enumerate(loads):
            lo, hi = (bounds[i] if i else -1), bounds[i + 1]
            seg = [p for p in all_cols if lo <= p[0] < hi] if i else [p for p in all_cols if p[0] < hi]
            out.append((seg, nd))
        out = [L for L, l0 in zip(out, loads) if l0[0]] or []
        return out

    def band_south(self, ti, x):
        steps = self.trips[ti][0]
        return steps[-1] - B[max(0, min(127, x))]

    def next_load_mining(self, agent):
        return 300

    def slow_item(self, item):
        return item in self.slow

    def column_ok(self, pos, want):
        g = self.s["ground_level"]
        h, col = self.sv.world.get(pos, (g, GRASS))
        return h == want[0] and (want[1] is None or col == want[1])

    def map_obj(self):
        mid = self.store.get("map_id")
        return self.sv.maps.get(mid) if mid is not None else None

    def trip_mismatches(self, ti):
        m = self.map_obj()
        bad = []
        for (x, y) in self.trip_pixels.get(ti, []):
            c, sh = self.bp[x][y]
            if m.colors[x][y] != c * 4 + sh:
                bad.append((x, y))
        return bad

    def all_mismatches(self):
        m = self.map_obj()
        return [(x, y) for x in range(128) for y in range(128)
                if m.colors[x][y] != self.bp[x][y][0] * 4 + self.bp[x][y][1]]

    def first_bad_trip(self):
        m = self.map_obj()
        defects = set(map(tuple, self.store.get("defects", [])))
        for ti in range(len(self.trips)):
            for (x, y) in self.trip_pixels.get(ti, []):
                if (x, y) in defects:
                    continue
                c, sh = self.bp[x][y]
                if m.colors[x][y] != c * 4 + sh:
                    return ti
        return len(self.trips)

    # ---- time and physics
    def advance(self, dt, activity, meters, mined, agent):
        sv = self.sv
        self.stats["time_by"][activity] = self.stats["time_by"].get(activity, 0.0) + dt
        remaining = dt
        while remaining > 1e-9:
            step = min(remaining, max(1e-6, self.faults.next_time(sv.t) - sv.t), 1.0)
            if sv.t + step >= sv.next_save:
                step = max(1e-6, sv.next_save - sv.t)
            if sv.held_map_id() is not None and agent and not agent.in_hold and agent.state != "CREATE_MAP":
                self.stats["violations"].append(f"map updated outside HOLD at {sv.player['x']:.1f},{sv.player['y']:.1f}")
            self.physics(step, activity, meters * step / dt if dt else 0, mined * step / dt if dt else 0)
            sv.t += step
            remaining -= step
            if sv.t >= sv.next_save:
                sv.save()
                sv.next_save += sv.autosave
            for k in self.faults.due(sv.t, self.context(agent, activity)):
                self.fire(k, agent)
            p = sv.player
            if p["alive"] and p["health"] <= 0:
                self.die(agent)
        if sv.t > self.horizon:
            raise Interrupt("timeout")

    def context(self, agent, activity):
        c = {activity}
        if agent:
            if agent.in_hold:
                c.add("hold")
            if agent.container_open:
                c.add("container")
            c.add(agent.state)
        if activity in ("mine", "place"):
            c.add("edit")
        if activity in ("sprint", "walk"):
            c.add("walking")
        return c

    def physics(self, step, activity, meters, mined):
        sv, p = self.sv, self.sv.player
        if not sv.online or not p["alive"]:
            return
        exh = {"sprint": 0.1 * meters, "sprintjump": 0.15 * meters, "walk": 0.0}.get(activity, 0.0) + 0.005 * mined
        p["exh"] += exh
        while p["exh"] >= 4.0:
            p["exh"] -= 4.0
            if p["sat"] > 0:
                p["sat"] = max(0.0, p["sat"] - 1)
            else:
                p["food"] = max(0, p["food"] - 1)
        if p["food"] >= 18 and p["health"] < 20:
            p["health"] = min(20.0, p["health"] + step / 4.0)
            p["exh"] += 6.0 * step / 4.0
        if p["food"] == 0:
            p["health"] -= step / 4.0
            self.stats["warnings"].add("starving")
        if activity == "mend" and sv.lever["on"] and not sv.bath_empty:
            t = p["hotbar"].get(0)
            if t and t[2]:
                p["hotbar"][0] = (t[0], min(self.s["tool_max"], t[1] + int(MEND_RATE * step)), t[2])
        if p.get("mob_until", 0) > sv.t:
            p["health"] -= 3.0 * step
        sv.tick_updates(step)
        sv.items = [it for it in sv.items if it["until"] > sv.t]
        if sv.module_cfg.get("AutoMend") and p["hotbar"].get(0) and p["offhand"] == "totem":
            t = p["hotbar"][0]
            if t[2] and t[1] < self.s["tool_max"]:
                self.stats["violations"].append("AutoMend pushed the totem out of the offhand")
        ae = sv.module_cfg.get("AutoEat", (True, 6))
        if ae[0] and p["food"] <= ae[1] and p["hotbar"].get(7):
            if p["sel"] == 8:
                self.stats["warnings"].add("AutoEat deselected the map during HOLD")
            p["sel"] = 7
            f = p["hotbar"][7]
            p["hotbar"][7] = ("food", f[1] - 1) if f[1] > 1 else None
            p["food"] = min(20, p["food"] + 6)
            p["sat"] = min(p["food"], p["sat"] + 14.4)

    def fire(self, k, agent):
        sv, p, r = self.sv, self.sv.player, self.rng
        if k == "disconnect":
            self.go_offline(r.uniform(5, 120))
        elif k == "server_restart":
            # warning first: the machine deselects the map and stands still (wait in place)
            if p["sel"] == 8:
                p["sel"] = 0
            sv.save()                                  # graceful stop saves everything
            self.go_offline(r.uniform(120, 600))
        elif k == "crash_rollback":
            sv.rollback()
            self.go_offline(r.uniform(60, 300))
        elif k == "zenith_restart":
            self.go_offline(r.uniform(20, 60), restart=True)
        elif k == "death":
            p["health"] = 0
            p["offhand"] = None if r.random() < 1 else p["offhand"]
        elif k == "totem_pop":
            if p["offhand"] == "totem":
                p["offhand"] = None
                p["health"] = 1.0
                raise Interrupt("totem_gone")
        elif k == "mob_attack":
            p["mob_until"] = sv.t + 6
            raise Interrupt("attacked", by="mob")
        elif k == "player_attack":
            p["health"] -= 6
            raise Interrupt("attacked", by="player")
        elif k == "player_connect":
            if sv.control_locked:
                sv.spectators += 1
                if r.random() < 0.5:
                    pass                               # tries `swap`: mixin 2 refuses
            else:
                sv.controller = "human"
                self.stats["violations"].append("a player took control while the task ran")
        elif k == "food_chest_empty":
            sv.chests["food"] = 0
            self.later(r.uniform(300, 1500), lambda: sv.chests.__setitem__("food", 10 ** 6))
        elif k == "restock_empty":
            keys = [c for c in sv.chests if isinstance(c, tuple) and c[0] == "restock" and c[1] not in ("map", "glass_pane")]
            key = r.choice(keys)
            old = sv.chests[key]
            sv.chests[key] = 0
            self.later(r.uniform(200, 900), lambda: sv.chests.__setitem__(key, max(old, 200)))
        elif k == "bath_empty":
            sv.bath_empty = True
            self.later(r.uniform(300, 1200), lambda: setattr(sv, "bath_empty", False))
        elif k == "enderman":
            if sv.world:
                pos = r.choice(sorted(sv.world))
                h, c = sv.world[pos]
                sv.world[pos] = (h - 1, FILLER_C) if h - 1 != self.s["ground_level"] else (h - 1, GRASS)
                if sv.world[pos][0] == self.s["ground_level"]:
                    sv.world.pop(pos)
        elif k == "setback":
            if agent and agent.in_hold:
                p["y"] -= 1.0
        elif k == "autoeat_swap":
            if agent and agent.in_hold:
                p["sel"] = 7
        elif k == "tps_drop":
            sv.tps = 11.0
            self.later(r.uniform(200, 800), lambda: setattr(sv, "tps", 20.0))
        elif k == "cancel":
            raise Interrupt("cancel")
        elif k == "inventory_overflow":
            inv = p["inv"]
            while agent and agent.free_slots() > 0:
                inv["junk"] = inv.get("junk", 0) + 64

    def request_supply(self, item, amount):
        """The website schedules a supply task; it arrives 10-30 min later (none if supplier is off)."""
        if not self.s.get("supplier", True) or ("sup", item) in self.fixing:
            return
        self.fixing.add(("sup", item))
        sv = self.sv

        def deliver():
            self.fixing.discard(("sup", item))
            if item == "totem":
                sv.chests["dump_totem"] += 4
            elif item == "tool":
                sv.chests["dump_tool"] += 4
            elif item == "food":
                sv.chests["food"] = 10 ** 6
            else:
                key = ("restock", item)
                sv.chests[key] = sv.chests.get(key, 0) + amount
            self.stats["supplies"] += 1
        self.later(self.rng.uniform(600, 1800), deliver)

    def on_pause(self, reason):
        sv, r = self.sv, self.rng
        if reason.startswith("supply: ") and reason not in ("supply: glass_pane",):
            item = reason[len("supply: "):]
            try:
                item = int(item)
            except ValueError:
                pass
            self.request_supply(item, 200)
        fix = {"station: cartography table": lambda: setattr(sv, "table_present", True),
               "supply: glass_pane": lambda: sv.chests.__setitem__(("restock", "glass_pane"), 3),
               "product chest full": lambda: setattr(sv, "product_full", False)}.get(reason)
        if fix and reason not in self.fixing:
            self.fixing.add(reason)
            self.later(r.uniform(300, 900), fix)

    def later(self, dt, fn):
        self.pending.append((self.sv.t + dt, fn))

    def go_offline(self, dur, restart=False):
        sv = self.sv
        sv.online = False
        self.offline_until = sv.t + dur
        raise Interrupt("restart" if restart else "offline")

    def die(self, agent):
        sv, p = self.sv, self.sv.player
        if p["offhand"] == "totem":
            p["offhand"] = None
            p["health"] = 1.0
            raise Interrupt("totem_gone")
        self.stats["deaths"] += 1
        inv = {}
        for k, v in p["inv"].items():
            inv[k] = v
        for slot, it in p["hotbar"].items():
            if it:
                inv[("hotbar", slot)] = it
        sv.items.append(dict(x=p["x"], y=p["y"], inv=inv, until=sv.t + ITEM_LIFE, death=True))
        sv.player = sv.fresh_player(sv.st["spawn"])
        raise Interrupt("death", at=(p["x"], p["y"]))

    # ---- main loop: runs the agent, catches interrupts like the plugin's top level would
    def run(self):
        agent = Agent(self, self.store)
        self.store.setdefault("resume", False)
        result = None
        guard = 0
        while result is None:
            guard += 1
            if guard > 5000:
                result = "LIVELOCK"
                break
            try:
                self.run_pending()
                result = agent.run()
            except Violation as v:
                self.stats["violations"].append(str(v))
                result = "VIOLATION"
            except Interrupt as e:
                k = e.kind
                if k == "timeout":
                    result = "TIMEOUT"
                elif k in ("offline", "restart"):
                    if k == "restart":
                        self.stats["restarts"] += 1
                        agent = Agent(self, self.store)      # memory lost; task.json kept
                    self.wait_online(agent)
                    self.store["resume"] = True
                elif k == "death":
                    agent.in_hold = False
                    agent.container_open = False
                    try:
                        self.recover_death(agent, e.data["at"])
                    except Interrupt as e2:
                        if e2.kind not in ("recheck",):
                            self.store["resume"] = True
                    self.store["resume"] = True
                elif k == "totem_gone":
                    agent.in_hold = False
                    if self.sv.player["sel"] == 8:
                        self.sv.player["sel"] = 0
                    agent.container_open = False
                    self.store["resume"] = True
                    try:
                        agent.ensure_kit()
                    except Interrupt:
                        pass
                elif k == "attacked":
                    p = self.sv.player
                    agent.in_hold = False
                    agent.container_open = False
                    if p["sel"] == 8:
                        p["sel"] = 0
                    if e.data.get("by") == "player":
                        self.sv.online = False
                        self.offline_until = self.sv.t + 60
                        self.wait_online(agent)
                    else:
                        p["mob_until"] = 0                      # moved away: the mob loses us
                        try:
                            agent.walk_to(self.sv.st["safe"])
                            agent.run_time(10, "idle")
                            while p["health"] < 16 and p["food"] < 20 and agent.eat():
                                pass
                        except Interrupt:
                            pass
                    self.store["resume"] = True
                elif k == "cancel":
                    p = self.sv.player
                    if p["sel"] == 8:
                        p["sel"] = 0
                    agent.in_hold = False
                    agent.container_open = False
                    self.store["cancelled"] = True
                    agent.state = "RESTORE"
                    self.store["state"] = "RESTORE"
                elif k == "map_missing":
                    self.stats["warnings"].add("map lost: restart with a new map")
                    self.store.update(map_id=None, trip=0, trip_phase="loads", load=0, hold_from=None, state="PREPARE")
                    agent.state = "PREPARE"
                    self.sv.player["hotbar"].pop(8, None)
                elif k in ("restock_needed", "tool_critical", "tool_missing", "recheck"):
                    try:
                        if k == "tool_critical":
                            agent.tool_service()
                        elif k == "tool_missing":
                            agent.ensure_kit()
                    except Interrupt:
                        pass
                    self.store["resume"] = True
                    if k == "restock_needed":
                        self.store["load"] = self.store.get("load", 0)
                else:
                    raise
        return result

    def run_pending(self):
        now = self.sv.t
        keep = []
        for t, fn in self.pending:
            if t <= now:
                fn()
            else:
                keep.append((t, fn))
        self.pending = keep

    def wait_online(self, agent):
        sv = self.sv
        while not sv.online:
            sv.t = max(sv.t, self.offline_until)
            self.run_pending()
            for k in self.faults.due(sv.t):
                if k == "cancel":          # the agent API still works while the game is offline
                    self.faults.queue.insert(0, (sv.t, k))
                    break
            sv.online = True
            p = sv.player
            # the server applies the saved selected slot for a few ticks before the plugin reacts
            if p["sel"] == 8 and sv.held_map_id() is not None:
                sv.tick_updates(0.15)
                self.stats["warnings"].add("joined with the map selected")
            if self.s["deselect_on_join"]:
                if p["sel"] == 8:
                    p["sel"] = 0

    def recover_death(self, agent, at):
        """RECOVER_DROPS: re-equip, walk back, pick up the drops (map first) before they despawn."""
        sv = self.sv
        agent.state = agent.store.get("state", "BUILD")
        agent.ensure_kit()
        agent.walk_to((int(at[0]), int(at[1])))
        got_map = False
        for it in list(sv.items):
            if it.get("death") and math.hypot(it["x"] - at[0], it["y"] - at[1]) < 2 and it["until"] > sv.t:
                for k, v in it["inv"].items():
                    if isinstance(k, tuple) and k[0] == "hotbar":
                        slot = k[1]
                        if slot == 8:
                            got_map = True
                            sv.player["hotbar"][8] = v
                        elif slot == 0 and agent.tool():
                            sv.chests["dump_tool"] += 0
                        elif slot == 7:
                            pass
                        elif not sv.player["hotbar"].get(slot):
                            sv.player["hotbar"][slot] = v
                    else:
                        sv.player["inv"][k] = sv.player["inv"].get(k, 0) + v
                sv.items.remove(it)
        if not got_map:
            raise Interrupt("map_missing")


def solve_costaware(bp, steps, world, ground, cost_aware=True):
    """mapart_sim.solve_trip with heights {0..3} (pixels >= 1) chosen to minimise edits against the world."""
    by_col = {}
    for k in steps:
        for x in range(128):
            for y, odd in ((k - B[x], False), (k - C[x], True)):
                if 0 <= y < 128 and M.is_odd(x, y) == odd:
                    by_col.setdefault(x, set()).add(y)
    req = {}

    def cost(pos, v, col):
        h0, c0 = world.get(pos, (ground, GRASS))
        if not cost_aware:
            return v
        if v == h0 and (col is None or c0 == col):
            return 0.0
        if col is None:
            return abs(v - h0) * 1.0
        if h0 >= v:
            return (h0 - v + 1) * 1.0 + 1.0
        return (v - h0) * 1.0
    for x, rows in by_col.items():
        for y in sorted(rows):
            if y - 1 in rows:
                continue
            chain = [y - 1]
            while chain[-1] + 1 in rows:
                chain.append(chain[-1] + 1)
            INF = float("inf")
            best = [{} for _ in chain]
            for v in range(0, 4):
                best[0][v] = (cost((x, chain[0]), v, None), None)
            for i in range(1, len(chain)):
                row = chain[i]
                col, sh = bp[x][row]
                for v in range(1, 4):
                    cands = [(best[i - 1][u][0] + cost((x, row), v, col), u)
                             for u in best[i - 1] if M.ok(sh, v - u)]
                    if cands:
                        best[i][v] = min(cands)
                if not best[i]:
                    raise ValueError("infeasible trip")
            v = min(best[-1], key=lambda u: best[-1][u][0])
            hs = [v]
            for i in range(len(chain) - 1, 0, -1):
                v = best[i][v][1]
                hs.append(v)
            hs.reverse()
            for row, h in zip(chain, hs):
                col = bp[x][row][0] if row in rows else None
                req[(x, row)] = (h, col)
    return req

# ---------------------------------------------------------------- checks and reporting

def check(sim, result):
    sv, st = sim.sv, sim.store
    problems = list(sim.stats["violations"])
    if result in ("DONE",):
        m = sv.maps.get(st.get("product_map"))
        if m is None:
            problems.append("no locked map")
        else:
            wrong = sum(1 for x in range(128) for y in range(128)
                        if m.colors[x][y] != sim.bp[x][y][0] * 4 + sim.bp[x][y][1])
            if wrong:
                problems.append(f"locked map has {wrong} wrong pixels (defects recorded: {len(st.get('defects', []))})")
        if not any(it[0] == "locked_map" for it in sv.product):
            problems.append("product chest has no locked map")
    if result not in ("DONE", "CANCELLED"):
        problems.append(f"ended {result}")
    if sv.lever["on"]:
        problems.append("lever left on")
    if sv.control_locked:
        problems.append("control still locked")
    if result in ("DONE", "CANCELLED") and sv.module_cfg.get("AutoMend") is not True:
        problems.append("module settings not restored")
    return problems


_PEAK = {}


def plan_peak(bp):
    """PLAN's stock estimate: a dry run of this executor with full recycling, peak blocks per colour."""
    key = id(bp)
    if key not in _PEAK:
        sim = Sim(bp, dict(recycle="ALL", stock_check=False, _track_peak=True, _peak={}), [], 0, window=WINDOW)
        sim.run()
        _PEAK[key] = {c: int(n * 1.1) + 8 for c, n in sim.peak_seen.items()}
    return _PEAK[key]


def run_one(bp, scenario, seed, settings=None, quiet=True):
    faults = FAULT_SETS[scenario]
    settings = dict(settings or {})
    settings.setdefault("_peak", plan_peak(bp))
    sim = Sim(bp, settings, faults, seed, window=WINDOW)
    result = sim.run()
    probs = check(sim, result)
    return sim, result, probs


FAULT_SETS = {"baseline": []}
for _f in FAULTS:
    FAULT_SETS[_f] = [_f]
TARGETED = ["disconnect@hold", "zenith_restart@hold", "crash_rollback@hold", "server_restart@hold",
            "setback@hold", "autoeat_swap@hold", "death@hold", "totem_pop@hold", "mob_attack@hold",
            "disconnect@container", "zenith_restart@container", "death@container", "zenith_restart@mend",
            "disconnect@mend", "death@edit", "zenith_restart@edit", "crash_rollback@edit",
            "cancel@hold", "cancel@mend", "zenith_restart@LOCK_MAP", "crash_rollback@DELIVER",
            "zenith_restart@CREATE_MAP", "disconnect@CREATE_MAP", "player_attack@hold",
            "enderman@hold", "tps_drop@hold"]
for _f in TARGETED:
    FAULT_SETS[_f] = [_f]
FAULT_SETS["all_recoverable"] = [f for f in FAULTS if f not in ("cancel", "nonmending_tool", "tight_stock")]
FAULT_SETS["everything"] = list(FAULTS)


WINDOW = 13000.0     # faults fire within the first ~3.6 h (the baseline build time)


def _suite_job(job):
    kind, name, seed = job
    bp = M.blueprint(kind, random.Random(7))
    sim, result, probs = run_one(bp, name, seed)
    extra = set(sim.stats["warnings"])
    if sim.stats["resume_rewind"]:
        extra.add(f"rewinds {sim.stats['resume_rewind']}")
    if sim.stats["deaths"]:
        extra.add("died+recovered")
    if sim.stats["supplies"]:
        extra.add(f"supplied x{sim.stats['supplies']}")
    return name, seed, sim.sv.t, probs, extra


def fmt_time(t):
    return f"{t / 3600:.2f} h"


def main():
    args = sys.argv[1:]
    kind = "dither"
    if "--blueprint" in args:
        kind = args[args.index("--blueprint") + 1]
    bp = M.blueprint(kind, random.Random(7))
    if not args or args[0] == "suite":
        import multiprocessing as mp
        seeds = int(args[args.index("--seeds") + 1]) if "--seeds" in args else 3
        jobs = [(kind, name, seed) for name in FAULT_SETS for seed in range(seeds)]
        with mp.Pool() as pool:
            out = pool.map(_suite_job, jobs)
        res = {}
        for (name, seed, t_, probs, extra) in out:
            res.setdefault(name, []).append((seed, t_, probs, extra))
        print(f"{'scenario':26} {'ok':>5} {'avg time':>9}  notes / problems")
        for name in FAULT_SETS:
            rows = res[name]
            oks = sum(1 for r in rows if not r[2])
            probs_all = [f"s{s}: {p}" for s, _, pr, _ in rows for p in pr]
            notes = sorted({w for r in rows for w in r[3]})
            print(f"{name:26} {oks:>2}/{len(rows):<2} {fmt_time(sum(r[1] for r in rows) / len(rows)):>9}  "
                  f"{'; '.join(probs_all[:2]) or ', '.join(notes)[:110]}", flush=True)
    elif args[0] == "one":
        name = args[1]
        seed = int(args[2]) if len(args) > 2 else 0
        sim, result, probs = run_one(bp, name, seed)
        st = dict(sim.stats)
        st["warnings"] = sorted(st["warnings"])
        print(result, fmt_time(sim.sv.t), probs)
        for k, v in st.items():
            print(f"  {k}: {v}")
    elif args[0] == "regress":
        for label, scen, st in REGRESSIONS:
            for on in (False, True):
                sets = {} if on else st
                sims = [run_one(bp, scen, sd, sets) for sd in range(2)]
                res = [(r, pr) for _, r, pr in sims]
                print(f"{'fixed ' if on else 'broken'} | {label:52} | " +
                      " ; ".join(f"{r} {fmt_time(s.sv.t)} {pr[:1]}" for (s, r, pr) in sims))
    elif args[0] == "compare":
        base = run_one(bp, "baseline", 0)[0]
        print(f"baseline: {fmt_time(base.sv.t)}  walk {base.stats['walk_m']:.0f} m, placed {base.stats['placed']}, "
              f"mined {base.stats['mined']}, loads {base.stats['loads']}")
        for label, st in COMPARISONS:
            sim, result, probs = run_one(bp, "baseline", 0, st)
            print(f"{label:46} {fmt_time(sim.sv.t):>8}  ({(sim.sv.t / base.sv.t - 1) * 100:+.0f}%)  "
                  f"walk {sim.stats['walk_m']:.0f} m, placed {sim.stats['placed']}, mined {sim.stats['mined']}, "
                  f"{result} {probs[:1]}")


REGRESSIONS = [
    ("placing at G+3 from the ground (old layering G..G+3)", "baseline", dict(ground_level=0, cost_aware=False)),
    ("trust task.json after a crash rollback (autosave 20 min)", "crash_rollback@edit", dict(progress_from_map=False, autosave=1200)),
    ("hold by wall clock (assume 20 TPS) while TPS drops", "tps_drop@hold", dict(hold_clock="wallclock")),
    ("no up-front stock check, tight stock", "tight_stock", dict(stock_check=False)),
    ("no supply look-ahead, tight stock", "tight_stock", dict(supply_lookahead=0)),
]

COMPARISONS = [
    ("2 shulker palettes (fewer depot loads)", dict(shulkers=2)),
    ("4 shulker palettes", dict(shulkers=4)),
    ("sprint-jump on walks over 20 m", dict(sprint_jump=True)),
    ("sprint-jump + 2 shulker palettes", dict(sprint_jump=True, shulkers=2)),
    ("recycle ALL (mine every dead column)", dict(recycle="ALL")),
    ("no service coalescing", dict(coalesce=False)),
    ("stations west of the map (layout B)", dict(layout="B")),
    ("heights not cost-aware (lowest first)", dict(cost_aware=False)),
    ("old layering G..G+3 (no digging)", dict(ground_level=0)),
]

if __name__ == "__main__":
    main()
