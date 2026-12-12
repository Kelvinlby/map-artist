# Map-art lab

Runs a whole build task end to end in game: the walk lab's local offline Paper 26.3 server and bot (`../walklab`), the
map-art platform of [doc/platform.md](../../doc/platform.md) for cell `(0, 0)`, and a test task sent through the agent
API.

```
./maplab.sh start                 # server on 127.0.0.1:25640 + ZenithProxy with the plugin (as walklab/lab.sh start)
./maplab.sh platform [kind]       # build and stock the platform, write it into the plugin config and restart ZenithProxy;
                                  # clears the bot's inventory, kills mobs, no mob spawning; ENGINE=printer|manual sets
                                  # the config's engine.rotationPlace too
./maplab.sh task [kind]           # enable the module and PUT the task (tiny: a 4x4 patch, patch: 16x16, airpatch: the patch
                                  # air placed on a glass floor; same kind as the platform)
./maplab.sh watch                 # state changes and task events until DONE / FAILED / CANCELLED
./maplab.sh status | cancel       # GET /v2/status, DELETE /v2/task
./maplab.sh restart | stop        # rebuild and restart ZenithProxy (a stored task resumes) | stop both
```

The blueprint is the untouched grass (`GRASS`, NORMAL) everywhere plus a patch of four concretes with mixed shades, so
the trips are few but every phase runs: VALIDATE, PREPARE (lock, guard, dump, equip, fetch and create the map, plan),
the trip loop (restock, edit, collect, audit, hold, verify), FINAL_VERIFY, LOCK_MAP, DELIVER, RESTORE.

Join to watch: any 26.3 client at `127.0.0.1:25640` with a name other than `WalkBot`, then
`./maplab.sh mc "gamemode spectator <name>"`. Through ZenithProxy (`127.0.0.1:25691`) a login is forced to spectator while
a task runs.

`lab.py` generates the platform's console commands, the plugin config's `platform` section (`lab.py config`) and the
task JSON, which like the website's carries no coordinates; edit it to change the cell, palette or blueprint. Runs so far, all with 16 384 pixels verified, 0 defects and the locked map delivered: `tiny` 3 trips in about 25 minutes; `patch` 7 trips, 880 blocks placed, 200 mined, 147 holds, no supply request, in about 31 minutes.
