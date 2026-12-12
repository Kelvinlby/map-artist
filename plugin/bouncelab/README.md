# Bounce lab

Tests the elytra bounce (`navigate/bounce`) for speed and anticheat flags: a local offline **Folia 26.3** server with
**Grim** (latest), and ZenithProxy (`./gradlew run` in this checkout's `plugin/run`) with this plugin, driven through
the WalkLab endpoint's `/bounce` route.

It runs beside the map lab: its own ports (server 25740, proxy 25791, WalkLab 25792, agent API 8786), its own bot
(`BounceBot`), and it stops only processes whose working directory is its own `server/` or this checkout's `plugin/run`.
Two labs may not share one `plugin/run`: run this one from a checkout (or worktree) the map lab does not use.

```
lab.sh setup <folia.jar> <grim.jar>   # server/ with a flat world and Grim
lab.sh start                          # server + ZenithProxy; Grim's allow-sprint-jumping-when-using-elytra set true
lab.sh test [short mid long wall]     # courses; results in out/results.txt
lab.sh restart                        # after a plugin change
lab.sh stop
```

Folia and Grim are built from source: Folia's `ver/26.3.x` branch (`./gradlew applyAllPatches createPaperclipJar`,
jar in `folia-server/build/libs`), Grim's default branch (`./gradlew build -x test`, `bukkit/build/libs/grimac-bukkit-*.jar`).

Each course puts the bot at x 0 on its own row with an elytra on and saturation, and bounces east. The answer reports
the bounce's distance, average and best 2-second speed (b/s and km/h), the share of ticks gliding, how it parked, and
the walk's result; then the Grim alerts and server movement warnings the course caused. Expected: no flags, and a best
2-second speed over 100 km/h on the long course (the bounce accelerates for a few hundred blocks).
