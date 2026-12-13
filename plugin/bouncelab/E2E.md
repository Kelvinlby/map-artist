# End-to-end test of the elytra bounce

A hand-off for an agent on another machine: everything comes from GitHub, nothing from the author's machine. Budget:
about 3 hours (builds 30 to 45 min, bounce lab 1 h, full-task check 1 h, report 15 min). Stop and report when a phase
fails twice in the same way; do not redesign the feature.

## 0. What is under test

Branch `worktree-elytra-flight` of https://github.com/Kelvinlby/map-artist (the ZenithProxy plugin in `plugin/`).

* `navigate/bounce/ElytraBounce`: elytra sprint-jump "bouncing" on flat ground. Every tick: forward and sprint held; jump
  on the ground; in the air, not gliding, jump released for one tick and then pressed, which starts the glide
  (START_FALL_FLYING); while still gliding after a landing, jump alternates press / release, phased to the measured
  delay D of the server's glide end so the glide restarts on the tick it ends; pitch **fixed at 72.65**; yaw turned toward
  the goal at most 30 degrees a tick. Park = no keys, pitch 90. No rockets.
* `navigate/bounce/BounceLeg`: one straight bounce toward a goal. The runway is the straight line from the bot to the goal,
  minus 3 blocks; every column the bot's box (half-width 0.45) crosses needs a full plain floor block (stone-like friction
  and jump factor, no fluid) at the start's floor height and 3 blocks of air above. Unloaded chunks end the runway. It is
  re-read every tick; the bot parks once 3 blocks of runway are left (fixed, not from the speed). A bump, a drop below the floor
  or a stall parks it early. Shortest runway that starts a bounce: 12 blocks.
* `navigate/Walker`: `Walker.flight(hook)` is asked at the start of every walk and again every second on the way (on the ground, no block action for a second), and may return a leg run before the
  walk; the walk then finishes block-precise from wherever the leg ended.
* Walks to pick up drops bounce only while far: `Collector`'s walks and the death-recovery walk use
  `Walker.walkTo(..., onFoot)` with `Collector.ON_FOOT` (8): the hook aims the bounce that far short of the drop, so the
  last 8 blocks (plus the bounce's own stop margin) are always walked.
* `build/service/ElytraTravel`: the build's hook. Bounces only while a task works (states FETCH_MAP to CLEANUP), with
  `engine.elytraBounce` on (agent config, default true), on the ground, food above 6, a **worn** elytra with durability
  for the trip (distance / 15 + 11), and 12+ blocks of runway.
* Kit (`build/io/Elytra`, `build/service/ServiceLayer`, `Mend`): the elytra is worn the whole task. EQUIP keeps an
  elytra the bot already wears; otherwise it takes the best one from the dump chest, and a chestplate the bot wears goes
  into the dump chest first (`task.json` `chestplate`). RESTORE puts that chestplate back on and returns the dump's
  elytra (`elytraFromDump`). The xp bath mends a damaged mending elytra after the tools; a worn-out one is swapped at
  the dump chest. ZenithProxy's AutoArmor is off for the task.
* Lab tooling: `plugin/bouncelab/lab.sh` (Folia + Grim server, its own ports) and the WalkLab route
  `GET /bounce?x=&z=[&timeout=]` (`navigate/WalkLab`), which runs one bounce outside a task and reports its speeds.

Design notes: `doc/build-state-machine.md` §3 (kit), §6.2 (needs), §6.4 (xp bath), §13 (bounce). Project rules:
`CLAUDE.md`. Two of its rules matter here: keep the pitch fixed (no pitch solving or other elytra techniques from
elsewhere), and never put another project's elytra internals into this repo, its history or its commit messages.

## 1. Machine

* Linux, 4+ cores, 8 GB RAM, 10 GB free disk; outbound network to GitHub, Maven repositories and Mojang (Folia's build
  downloads the vanilla server).
* JDK **25** (Temurin) as `java` and for Gradle; `git`, `python3`, `curl`, `ss` or `netstat`.
* No Minecraft account: the server is offline-mode and the bot uses an offline name.
* Free local ports 25740, 25791, 25792, 8786 (bounce lab); 25640, 25691, 25692, 8686 (map lab, phase 4).

## 2. Fetch and build (30 to 45 min, run the three builds in parallel)

```bash
mkdir -p ~/e2e && cd ~/e2e
git clone -b worktree-elytra-flight https://github.com/Kelvinlby/map-artist.git
git clone -b ver/26.3.x https://github.com/PaperMC/Folia.git folia
git clone https://github.com/GrimAnticheat/Grim.git grim
```

Record the three commit hashes (`git -C <dir> log --oneline -1`) for the report. Tested so far: Folia `4e39ccd`, Grim
`1b9b83152`. Use the latest of each; if a later Grim fails to build or load, fall back to `git -C grim checkout 1b9b83152`.

```bash
(cd map-artist/plugin && ./gradlew build)                       # plugin + its unit tests (BounceLegTest among them)
(cd folia && ./gradlew applyAllPatches && ./gradlew createPaperclipJar)
(cd grim && ./gradlew build -x test)
```

Artifacts:

* Folia: `folia/folia-server/build/libs/folia-paperclip-26.3.local-SNAPSHOT.jar`. On this branch the tasks are
  `applyAllPatches` and `createPaperclipJar`; `applyPatches` is ambiguous and `createMojmap*` does not exist.
* Grim: `grim/bukkit/build/libs/grimac-bukkit-<version>-HEAD-<sha>.jar` (the one starting `grimac-`, not `bukkit-`).
* Plugin: `./gradlew build` must end BUILD SUCCESSFUL. If it fails, stop and report: everything below needs it.

## 3. Bounce lab (about 1 hour)

```bash
cd ~/e2e/map-artist/plugin/bouncelab
./lab.sh setup ~/e2e/folia/folia-server/build/libs/folia-paperclip-26.3.local-SNAPSHOT.jar \
               ~/e2e/grim/bukkit/build/libs/grimac-bukkit-*-HEAD-*.jar
./lab.sh start          # 1 to 3 min: server, then ZenithProxy via ./gradlew run; ends printing "bot: pos ... hp 20 ..."
```

What `start` must show (already seen once on the author's machine; check it again):

* `out/server.out`: `This server is running Folia version 26.3-...`, `[GrimAC] Enabling GrimAC v...`, `Done (`,
  `BounceBot joined the game`.
* `server/plugins/GrimAC/config.yml`: `allow-sprint-jumping-when-using-elytra: true` (the script sets it after the
  first boot and runs `grim reload`; if the server did not have the file yet at that moment, set it by hand and run
  `./lab.sh mc "grim reload"`).
* `out/zenith.out`: `Walk lab listening on 127.0.0.1:25792` and `Connected to 127.0.0.1/127.0.0.1:25740`.
* Harmless noise: `ERROR: No key layers in MapLike[{}]` at boot, Grim's update check failing (403), ZenithProxy's
  Mojang session server errors (offline mode).

If the bot never reaches `hp 20`, read `out/zenith.out`; a common cause is a port in use (section 1).

### 3.1 Sanity before measuring

```bash
curl -s 127.0.0.1:25792/state      # pos, ground true, hp 20
./lab.sh mc "give BounceBot elytra" && sleep 2 && curl -s 127.0.0.1:25792/wear    # "chest elytra"
```

Folia registers no `/item` and no `/data` command (`Unknown or incomplete command`), so the lab gives the elytra with
`/give` and the bot shift-clicks it on itself (WalkLab `GET /wear`, retried until the chest holds it). `/fill` works,
but only in loaded chunks.

### 3.2 Courses

```bash
./lab.sh test            # short mid long wall; results in out/results.txt
```

Each course teleports the bot to x 0.5 on its own row z, puts an elytra on, gives saturation, and calls
`/bounce?x=<len>&z=<row>`: a walk to that column which starts with a bounce. The line in `out/results.txt` is:

```
<course> | ARRIVED in <s>s | bounce <ticks> ticks <m> m, avg <b/s> (<km/h>), best 2 s <b/s> (<km/h>), max tick <b/t>,
gliding <%> | <how the bounce ended> | pos ... | grim/server flags <n>
```

followed by the Grim alerts and server movement warnings the course caused, if any.

Also run the 1500-block course, so the speed can settle (the bounce keeps accelerating for a few hundred blocks):
`./lab.sh test far`. `curl -s 127.0.0.1:25792/bouncetrace` prints the last 80 ticks of the last bounce (ground,
gliding, sprint, pose, y, vertical and horizontal speed): use it to see where speed goes.

### 3.3 Pass criteria

| # | check | pass |
|---|---|---|
| B1 | speed | at a realistic ping (`./lab.sh ping 100`, also 50 and 200): `far` **best 2 s at least 100 km/h** (27.8 m/s, 1.39 blocks a tick). Report avg and best for every course and ping. Known: ~148 km/h best at 50-200 ms, ~79 km/h at 0 ms (see 3.5) |
| B2 | Grim | **0** Grim alerts and 0 `moved wrongly` / `moved too quickly` over all courses. Also no setback: `max tick` stays under about 3 b/t, and the trace (below) shows no position jumps back |
| B3 | glide | `gliding` share well above 50 % on long courses (the glide restarts every bounce) |
| B4 | precision | every course ends `ARRIVED`, at rest in the goal column (`pos` x within the goal block, z the row) |
| B5 | parking | the bounce ends `parking: runway end` short of the goal, not past it by more than a few blocks |
| B6 | wall | `wall` (a 3-high wall at x 150 across the row): the bounce parks before x 150 (`runway end`), `hp 20` after, the walk goes around |
| B7 | short | `short` (60 blocks, runway 57): it still bounces, parks, arrives |
| B8 | durability | `./lab.sh mc "data get entity BounceBot equipment"` after `long`: damage about 1 per second glided |

Folia note: `fill` may refuse to cross region borders. If `wall` reports no wall (`flags` and parking show nothing hit),
check the blocks (`./lab.sh mc "execute if block 150 -59 400 stone run say wall-ok"`) and use smaller `fill`s.

### 3.5 Known results (author's machine)

`./lab.sh ping <ms>` restarts ZenithProxy through `delay.py`, a fixed round trip between it and the server (0: direct).
Results on Folia + Grim `1b9b831`, all flagless (0 Grim alerts, 0 movement warnings), every walk ARRIVED, the wall
course parked before the wall:

| ping | far (1500 m) avg / best 2 s | gliding | long (600 m) |
|---|---|---|---|
| 0 ms | 76 / 79 km/h | 90 % | 72 / 80 km/h |
| 50 ms | 130 / 148 km/h | 99 % | |
| 100 ms | 130 / 148 km/h | 99 % | 110 / 144 km/h, 20 s |
| 200 ms | 126 / 147 km/h | 99 % | |

At 0 ms the server's glide end reaches the bot on the tick right after the jump, when jump must still be released, so
that tick is flown as a plain air tick (0.91 drag instead of 0.99), which halves the speed. With 2+ ticks of delay the
timed presses restart the glide on the tick it ends. Production always has some ping; test at 50-200 ms.

### 3.4 Debugging a failure

* `curl -s 127.0.0.1:25792/trace`: the walker's last 200 ticks; during a bounce each line is `leg: bouncing <b/s>,
  <m> clear` or `leg: parking: <why>`, then the walk's ticks.
* Grim's verbose for a flag: set `verbose.print-to-console: true` in `server/plugins/GrimAC/config.yml`,
  `./lab.sh mc "grim reload"`, rerun the course.
* Slow (B1 fails): check `gliding` (low means glide starts are failing, look for ElytraB/ElytraF/ElytraC alerts) and
  whether the sprint holds (`/state` shows `sprint true` mid-bounce). Do **not** change the pitch from 72.65 or add other
  elytra techniques; report the numbers instead.
* After changing plugin code: `./lab.sh restart` rebuilds and restarts ZenithProxy, keeping the server.
* `./lab.sh stop` when done. It stops only processes running in its own `server/` and this checkout's `plugin/run`.

## 4. Full task with the elytra kit (about 1 hour, optional if phase 3 failed)

Runs a real build task, so the hook, the kit and the anticheat-relevant inventory clicks are exercised together. Uses
`plugin/maplab` on its own Paper server (ports 25640 and up). Stop the bounce lab first: both use `plugin/run`.

```bash
cd ~/e2e/map-artist/plugin
./bouncelab/lab.sh stop
# maplab runs on walklab's server: set it up from a Paper 26.3 jar (download from papermc.io, or build Paper's 26.3
# branch like Folia above with createPaperclipJar); the Folia jar may work too (untested with the map lab)
./walklab/lab.sh setup <paper-or-folia-26.3.jar>
./maplab/maplab.sh start
./maplab/maplab.sh platform patch          # builds cell (0, 0)'s platform; clears WalkBot's inventory
```

The dump chest is at `(-2, -60, 66)` (`doc/platform.md` §2 with `cx = cz = 0`, floor -61). Put an elytra in it and a
chestplate on the bot, then start the task:

```bash
./maplab/maplab.sh mc "item replace block -2 -60 66 container.20 with elytra" \
                      "item replace entity WalkBot armor.chest with iron_chestplate"
./maplab/maplab.sh task patch
./maplab/maplab.sh watch                   # until DONE; about 30 min for "patch"
```

Watch `walklab/out/zenith.out` (the maplab writes ZenithProxy's log there) and `run/plugins/map-artist/task.json`.

| # | check | pass |
|---|---|---|
| K1 | EQUIP | the iron chestplate goes into the dump chest, `task.json` has `"chestplate": "minecraft:iron_chestplate"` and `"elytraFromDump": true`, the elytra is worn (`maplab.sh status`: `inventory.tools` lists `minecraft:elytra`) |
| K2 | bounces | the log shows `bouncing toward ...` lines (trips from the yard to the band over untouched grass) and `leg over (...)` lines; every bounced walk still ends ARRIVED |
| K3 | Grim | the walklab server runs no Grim by default: copy the Grim jar into `walklab/server/plugins/` before `maplab.sh start` to count flags (`walklab/out/server.out`); expected 0 |
| K4 | task | the task ends DONE with the usual result (all pixels verified, map delivered) |
| K5 | RESTORE | the iron chestplate is worn again, the elytra is back in the dump chest, `task.json` `chestplate` null, AutoArmor back to its value before the task (ZenithProxy `run/config.json`, `client.extra.autoArmor.enabled`) |
| K6 | own elytra | repeat with the bot wearing an elytra before the task and none in the dump chest: it keeps the elytra on through RESTORE, `elytraFromDump` false |
| K8 | no bounce up to a drop | every `bouncing toward` line while the task is in COLLECT (`maplab.sh watch` prints the states; match the log times) says `(the last N m on foot)` with N ≥ 8, and the bot lands at least 8 blocks short of the drop it walks to; drops nearer than ~23 blocks (8 on foot + 12 runway + 3) are walked all the way. The same on the way back to a death position (optional: `maplab.sh mc "kill WalkBot"` mid-task) |
| K7 | switch off | with `engine.elytraBounce: false` in `run/plugins/map-artist/config.json` (ZenithProxy stopped while editing), no `bouncing toward` lines and no elytra fetched |

If time is short, K1, K2, K4, K5 and K8 matter most.

## 5. Report

Send back:

1. The three commit hashes (map-artist, Folia, Grim) and the JDK version.
2. `bouncelab/out/results.txt` in full, plus the 1500-block course line.
3. B1 to B8 and K1 to K8, each pass / fail / not run, with the evidence line.
4. Every Grim alert verbatim, with the course it came from.
5. Any change made to the lab script or plugin code to get through, as a diff, each with the reason. Push nothing to
   the author's repository unless told to.
