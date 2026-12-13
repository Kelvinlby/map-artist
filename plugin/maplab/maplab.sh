#!/bin/bash
# Map-art lab: the walk lab's server and bot (../walklab/lab.sh) plus the map-art platform of doc/platform.md and a
# test task sent through the agent API. See README.md.
#
#   maplab.sh start | restart | stop      as walklab/lab.sh (server + ZenithProxy with the plugin)
#   maplab.sh platform [kind]             build and stock the platform for cell (0, 0), write it into the plugin config
#                                         (ZenithProxy restarts to load it); resets the bot's inventory. ENGINE=printer
#                                         or ENGINE=manual also writes the config's engine section (else it is kept)
#   maplab.sh task [kind]                 enable the module and PUT the test task (same kind as the platform)
#   maplab.sh status                      the agent's status (task, inventory, player)
#   maplab.sh watch                       print state changes and task events until the task ends
#   maplab.sh cancel                      DELETE the task
#   maplab.sh mc "<command>"...           server console commands
set -u
LAB=$(cd "$(dirname "$0")" && pwd)
PLUGIN=$(dirname "$LAB")
WALKLAB=$PLUGIN/walklab
OUT=$LAB/out
CONF=$PLUGIN/run/plugins/map-artist/config.json
mkdir -p "$OUT"

token() { python3 -c "import json;print(json.load(open('$CONF'))['api']['token'])"; }
port() { python3 -c "import json;print(json.load(open('$CONF'))['api']['port'])"; }
api() { # method path [body-file]
  local m=$1 p=$2; shift 2
  curl -s -X "$m" -H "Authorization: Bearer $(token)" -H "Content-Type: application/json" "$@" "127.0.0.1:$(port)/v2/$p"
}

case "${1:-}" in
  start|restart|stop) "$WALKLAB/lab.sh" "$1" ;;
  mc) shift; "$WALKLAB/lab.sh" mc "$@" ;;
  platform)
    python3 -I "$LAB/lab.py" platform "${2:-patch}" > "$OUT/platform.mcfunction"
    while IFS= read -r c; do "$WALKLAB/lab.sh" mc "$c"; sleep 0.05; done < "$OUT/platform.mcfunction"
    sleep 2
    "$WALKLAB/lab.sh" mc "clear WalkBot" "effect clear WalkBot" "effect give WalkBot haste infinite 1 true" "$(tail -1 "$OUT/platform.mcfunction")"   # lab.py ends with the tp to the spawn; the bot keeps Haste II
    echo "platform built ($(wc -l < "$OUT/platform.mcfunction") commands)"
    # the platform lives in the plugin config, which ZenithProxy saves at shutdown: stop it, write, start it again
    pkill -f "ZenithProxy-.*SNAPSHOT.jar" 2>/dev/null; sleep 4
    python3 -I - "$CONF" "$(python3 -I "$LAB/lab.py" config "${2:-patch}")" <<'PY'
import json, os, sys
c = json.load(open(sys.argv[1])); c["platform"] = json.loads(sys.argv[2])
engine = os.environ.get("ENGINE")
if engine in ("printer", "manual"):
    c["engine"] = {**c.get("engine", {}), "rotationPlace": engine == "manual", "multiPlace": c.get("engine", {}).get("multiPlace", 9)}
json.dump(c, open(sys.argv[1], "w"), indent=2)
PY
    "$WALKLAB/lab.sh" restart ;;
  task)
    api PUT settings -d "$(api GET settings | python3 -c 'import json,sys; s=json.load(sys.stdin); s["enabled"]=True; print(json.dumps(s))')" >/dev/null
    python3 -I "$LAB/lab.py" task "${2:-patch}" > "$OUT/task.json"
    api PUT task --data-binary "@$OUT/task.json"; echo ;;
  status) api GET status | python3 -m json.tool ;;
  cancel) api DELETE task -w "%{http_code}\n" ;;
  watch)
    api GET events -N | python3 -u -c '
import json, sys, time
ev, last = None, None
for line in sys.stdin:
    line = line.strip()
    if line.startswith("event:"): ev = line[6:].strip()
    elif line.startswith("data:"):
        d = json.loads(line[5:])
        t = time.strftime("%H:%M:%S")
        if ev == "task": print(t, "EVENT", json.dumps(d), flush=True)
        elif ev == "status":
            task = d.get("task") or {}
            s = (task.get("state"), task.get("trip"), task.get("trips"), task.get("load"), task.get("holdRow"), json.dumps(task.get("paused")))
            if s != last:
                print(t, "state=%s trip=%s/%s load=%s holdRow=%s paused=%s" % s, "walked=%sm" % task.get("metersWalked"), flush=True)
                last = s
            if task.get("state") in ("DONE", "FAILED", "CANCELLED"): break
' | tee -a "$OUT/watch.log" ;;
  *) sed -n 2,12p "$0"; exit 1 ;;
esac
