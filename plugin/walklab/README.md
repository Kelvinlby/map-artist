# Walker lab

Tests the walking navigator end to end: a local offline Paper 26.3 server, ZenithProxy (`./gradlew run`) with this
plugin logged in as `WalkBot`, and test courses built through the server console and walked through the plugin's
`WalkLab` endpoint.

```
./lab.sh setup <paper-dir|server.jar>   # once: server/ from a Paper 26.3 jar (a server dir also copies its cache)
./lab.sh start                          # server on 127.0.0.1:25640, bot in game, endpoint on 127.0.0.1:25692
./lab.sh test [course...]               # all courses when none named
./lab.sh stop                           # stops both, restores plugin/run/config.json
```

`start` saves `plugin/run/config.json` and switches it to an offline account aimed at the lab; `stop` puts it back.
Rebuild and restart (`stop`, `start`) after changing the plugin.

Courses: `flat diag detour stepup stairs drop parkour parkour3 ladder door gate mine bridge pillar water minedown long
lava boxed cancel crawl`. Each prints its outcome, final position, health and the server's movement warnings to
`out/results.txt`; `out/trace-<course>.txt` holds the walker's per-tick trace of that walk. Every course should end
`ARRIVED` with health 20 and no warnings, except `boxed` (`FAILED`, no way out) and `cancel` (`CANCELLED`).

The server has no anti-cheat: passing here says nothing about Grim or 2b2t. While running, poke at it by hand:
`./lab.sh mc "tp WalkBot 0 -60 0"`, `curl '127.0.0.1:25692/walk?x=10&y=-60&z=0'`, `curl 127.0.0.1:25692/state`,
`curl 127.0.0.1:25692/trace`.
