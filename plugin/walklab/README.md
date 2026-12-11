# Walker lab

Tests the walking navigator end to end: a local offline Paper 26.3 server, ZenithProxy (`./gradlew run`) with this
plugin logged in as `WalkBot`, and test courses built through the server console and walked through the plugin's
`WalkLab` endpoint.

```
./lab.sh setup <paper-dir|server.jar>   # once: server/ from a Paper 26.3 jar (a server dir also copies its cache)
./lab.sh start                          # server on 127.0.0.1:25640, bot in game, endpoint on 127.0.0.1:25692
./lab.sh restart                        # after a plugin change: rebuild and restart ZenithProxy (server keeps running)
./lab.sh test [course...]               # all courses when none named
./lab.sh precise                        # only the precision courses
./lab.sh stop                           # stops both, restores plugin/run/config.json
```

`start` saves `plugin/run/config.json` and switches it to an offline account aimed at the lab; `stop` puts it back.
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
