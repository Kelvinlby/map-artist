#!/bin/bash
# Bounce lab: a local offline Folia 26.3 server with Grim, and ZenithProxy (./gradlew run, this checkout's plugin/run)
# with this plugin, to test the elytra bounce (navigate/bounce) for speed and anticheat flags. Its own ports, bot and
# agent API port, so it runs beside the map lab; it stops only processes running in its own folders. See README.md.
#
#   lab.sh setup <folia.jar> <grim.jar>   create server/ (flat world, Grim with elytra sprint-jumping allowed)
#   lab.sh start                          start the server and ZenithProxy, wait until the bot is in game
#   lab.sh restart                        after a plugin change: rebuild and restart ZenithProxy (server keeps running)
#   lab.sh test [course...]               run courses (all when none); results in out/results.txt
#   lab.sh ping <ms>                      ZenithProxy reconnects through delay.py with that round trip (0: direct)
#   lab.sh mc "<command>"...              send server console commands
#   lab.sh stop                           stop both
set -u
LAB=$(cd "$(dirname "$0")" && pwd)
PLUGIN=$(dirname "$LAB")
SRV=$LAB/server
OUT=$LAB/out
RUN=$PLUGIN/run
SERVER_PORT=25740
PROXY_PORT=25791
LAB_PORT=25792
API_PORT=8786
DELAY_PORT=25741
BOT=BounceBot
mkdir -p "$OUT"

mc() { for c in "$@"; do echo "$c" >> "$SRV/console.in"; done; }
api() { curl -s "127.0.0.1:$LAB_PORT/$1"; }
# Processes whose working directory is $1 (never another lab's)
pids_in() { for p in $(pgrep -f "$2"); do [ "$(readlink /proc/$p/cwd 2>/dev/null)" = "$1" ] && echo $p; done; }

setup() {
  local folia=${1:?usage: lab.sh setup <folia.jar> <grim.jar>} grim=${2:?usage: lab.sh setup <folia.jar> <grim.jar>}
  mkdir -p "$SRV/plugins"
  cp "$folia" "$SRV/server.jar"
  rm -f "$SRV"/plugins/grimac-*.jar
  cp "$grim" "$SRV/plugins/"
  echo "eula=true" > "$SRV/eula.txt"
  cat > "$SRV/server.properties" <<PROPS
online-mode=false
server-ip=127.0.0.1
server-port=$SERVER_PORT
white-list=false
enforce-whitelist=false
level-type=minecraft\:flat
gamemode=survival
difficulty=peaceful
spawn-monsters=false
spawn-protection=0
view-distance=8
simulation-distance=4
generate-structures=false
max-players=4
motd=bouncelab
PROPS
  echo "server ready in $SRV"
}

grim_config() { # Grim's config: elytra sprint-jumping allowed (explicitly), alerts to the console
  local c="$SRV/plugins/GrimAC/config.yml"
  [ -f "$c" ] || return 0
  sed -i 's/^\( *allow-sprint-jumping-when-using-elytra:\).*/\1 true/; /^alerts:/,/^[a-z]/ s/^\( *print-to-console:\).*/\1 true/' "$c"
  grep -n 'allow-sprint-jumping-when-using-elytra' "$c"
}

start() {
  [ -f "$SRV/server.jar" ] || { echo "run lab.sh setup first"; exit 1; }
  [ -n "$(pids_in "$SRV" 'server.jar nogui')" ] && { echo "server already running"; } || {
    : > "$SRV/console.in"
    (cd "$SRV" && nohup sh -c "tail -n0 -F console.in | java -Xmx2G -jar server.jar nogui" > "$OUT/server.out" 2>&1 &)
    for i in $(seq 1 120); do grep -q "Done (" "$OUT/server.out" 2>/dev/null && break; sleep 2; done
    if grim_config | grep -q true; then mc "grim reload"; fi
    mc "whitelist off" "gamerule advance_time false" "gamerule advance_weather false" "time set day"
  }
  configure
  start_proxy
}

configure() { # ZenithProxy's dev config pointed at this lab with an offline account; the agent API on its own port
  mkdir -p "$RUN/plugins/map-artist"
  [ -f "$RUN/config.json" ] || echo '{}' > "$RUN/config.json"
  python3 - "$RUN/config.json" "$RUN/plugins/map-artist/config.json" <<PY
import json, os, sys
p = sys.argv[1]
c = json.load(open(p))
a = c.setdefault('authentication', {}); a['accountType'] = 'offline'; a['username'] = '$BOT'
cl = c.setdefault('client', {}); cl['server'] = {'address': '127.0.0.1', 'port': ${CONNECT_PORT:-$SERVER_PORT}}; cl['autoConnect'] = True
c.setdefault('server', {}).setdefault('bind', {})['port'] = $PROXY_PORT
json.dump(c, open(p, 'w'), indent=2)
m = sys.argv[2]
mc = json.load(open(m)) if os.path.exists(m) else {}
mc.setdefault('api', {})['port'] = $API_PORT
json.dump(mc, open(m, 'w'), indent=2)
PY
  echo $LAB_PORT > "$RUN/plugins/map-artist/walklab.port"
}

start_proxy() { # ZenithProxy with the freshly built plugin; waits until the bot is in game
  (cd "$PLUGIN" && nohup ./gradlew run --console=plain > "$OUT/zenith.out" 2>&1 &)
  for i in $(seq 1 120); do api state 2>/dev/null | grep -q "hp 20" && break; sleep 2; done
  sleep 2
  echo "bot: $(api state)"
}

stop_proxy() {
  for p in $(pids_in "$RUN" 'ZenithProxy'); do kill $p; done
  sleep 4
}

restart() { stop_proxy; start_proxy; }

stop() {
  stop_proxy
  [ -f "$SRV/console.in" ] && mc "stop"
  sleep 8
  for p in $(pids_in "$SRV" 'tail -n0 -F console.in'); do kill $p; done
  for p in $(pids_in "$LAB" 'delay.py'); do kill $p; done
  rm -f "$RUN/plugins/map-artist/walklab.port"
  echo "stopped"
}

ping() { # ms: ZenithProxy restarted and connected through delay.py (that round trip), or directly for 0
  local ms=${1:?usage: lab.sh ping <ms>}
  for p in $(pids_in "$LAB" 'delay.py'); do kill $p; done
  stop_proxy
  if [ "$ms" -gt 0 ]; then
    (cd "$LAB" && nohup python3 delay.py $DELAY_PORT $SERVER_PORT "$ms" > "$OUT/delay.out" 2>&1 &)
    sleep 1
    CONNECT_PORT=$DELAY_PORT configure
  else
    configure
  fi
  start_proxy
}

flags() { grep -cE "\[GrimAC\]|Grim.*failed|moved too quickly|moved wrongly" "$OUT/server.out"; }

# A course: the bot on a fresh row Z at x 0, elytra on, fed, then a bounce east to x = X0 + LEN
prep() { # Z
  api cancel >/dev/null
  # Folia has no /item: the elytra is given, then the bot shift-clicks it on (WalkLab /wear)
  mc "tp $BOT 0.5 -60 $1.5 -90 0" "clear $BOT" "effect clear $BOT" \
     "give $BOT elytra" "effect give $BOT saturation infinite 255 true" "kill @e[type=item]"
  sleep 4
  local w
  for i in 1 2 3 4 5; do w=$(api wear); echo "$w" | grep -q "chest elytra" && break; sleep 1; done
  echo "  $w"
}
bounce() { # name Z length
  local name=$1 Z=$2 len=$3
  prep "$Z"
  local before=$(flags)
  local r=$(api "bounce?x=$len&z=$Z&timeout=120")
  sleep 2
  local after=$(flags)
  echo "$name | $r | grim/server flags $((after-before))" | tee -a "$OUT/results.txt"
  grep -E "\[GrimAC\]|Grim.*failed|moved too quickly|moved wrongly" "$OUT/server.out" | tail -n $((after-before)) | sed 's/^/    /' | tee -a "$OUT/results.txt"
}

t_short() { bounce short 100 60; }
t_mid() { bounce mid 200 200; }
t_long() { bounce long 300 600; }
t_far() { bounce far 500 1500; }
t_wall() { # the wall's chunk loaded first (fill does nothing in unloaded chunks)
  api cancel >/dev/null; mc "tp $BOT 150.5 -60 395.5"; sleep 4; mc "fill 150 -60 398 150 -58 402 stone"; sleep 1; bounce wall 400 300; }
ALL="short mid long wall"

case "${1:-}" in
  setup) shift; setup "$@" ;;
  start) start ;;
  restart) restart ;;
  stop) stop ;;
  mc) shift; mc "$@" ;;
  ping) shift; ping "$@" ;;
  test) shift; : > "$OUT/results.txt"; for t in ${@:-$ALL}; do t_$t; done ;;
  *) sed -n 2,12p "$0"; exit 1 ;;
esac
