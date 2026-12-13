# Walker lab

Tests the walking navigator end to end: a local offline Paper 26.3 server, ZenithProxy (`./gradlew run`) with this
plugin logged in as `WalkBot`, and test courses built through the server console and walked through the plugin's
`WalkLab` endpoint.

```
./lab.sh setup <paper-dir|server.jar>   # once: server/ from a Paper 26.3 jar (a server dir also copies its cache)
./lab.sh start                          # server on 127.0.0.1:25640, bot in game, endpoint on 127.0.0.1:25692
./lab.sh restart                        # after a plugin change: rebuild and restart ZenithProxy (server keeps running)
./lab.sh grim <plugins-dir>             # GrimAC (+ GrimGuard) and Grim's config.yml / punishments.yml from a server's
                                        # plugins dir, then the server restarted (production: 2b2t-plus-deployment's
                                        # server-setup/folia/server/plugins)
./lab.sh ping <ms> [jitter]             # ZenithProxy reconnects through ../bouncelab/delay.py (127.0.0.1:25641): that
                                        # round trip, floating within +-jitter (e.g. ping 220 10); 0 = direct
./lab.sh server-restart                 # the Minecraft server only; ZenithProxy reconnects on its own
./lab.sh test [course...]               # all courses when none named
./lab.sh precise                        # only the precision courses
./lab.sh stop                           # stops both, restores plugin/run/config.json
```

`start` saves `plugin/run/config.json` and switches it to an offline account aimed at the lab; `stop` puts it back.
The round trip set by `ping` is kept in `out/ping` and used by every later `start` and `restart` until `ping 0`; the
delay proxy's pid is in `out/delay.pid` (`stop` ends it). The lab mirrors 2b2t.plus with production's Grim build, config
and punishments (alerts and logs only, no kicks) and `ping 220 10`; Grim's flags show in `out/server.out` as `Grim »`.
Rebuild and restart (`stop`, `start`) after changing the plugin.

Courses: `flat diag detour stepup stairs drop parkour parkour3 ladder door gate mine bridge pillar water minedown long
lava boxed cancel crawl`, and the precision courses `dirs edge ladderstop waterstop floors column` (ten approach
directions at sprint-jump speed, the end of a 1-wide platform, mid-ladder, the water surface, slab, soul sand, stair and
carpet floors, a column goal). Each prints its outcome, final position, health, the server's movement warnings and
`rest exact` when the bot, 2 s after the walk ended, stands in the exact goal block (`OFF` otherwise) to
`out/results.txt`; `out/trace-<course>.txt` holds the walker's per-tick trace of that walk. Every course should end
`ARRIVED` with health 20, no warnings and `rest exact`, except `boxed` (`FAILED`, no way out) and `cancel` (`CANCELLED`).

The server has no anti-cheat: passing here says nothing about Grim or 2b2t. While running, poke at it by hand:
`./lab.sh mc "tp WalkBot 0 -60 0"`, `curl '127.0.0.1:25692/walk?x=10&y=-60&z=0'`, `curl 127.0.0.1:25692/state`,
`curl 127.0.0.1:25692/trace`.
