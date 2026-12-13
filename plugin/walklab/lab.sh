#!/bin/bash
# Walker lab: a local offline Paper 26.3 server plus ZenithProxy (./gradlew run) with this plugin, and test courses
# driven through the plugin's WalkLab endpoint. See README.md.
#
#   lab.sh setup <paper-dir|server.jar>   create server/ from a Paper 26.3 jar (a dir also copies its cache/libraries/versions)
#   lab.sh start                          start the server and ZenithProxy, wait until the bot is in game
#   lab.sh restart                        after a plugin change: rebuild and restart ZenithProxy (server keeps running)
#   lab.sh grim <plugins-dir>             install GrimAC (and GrimGuard) with the config.yml and punishments.yml of a
#                                         server's plugins dir (e.g. the production server's), then restart the server
#   lab.sh ping <ms> [jitter]             ZenithProxy reconnects through ../bouncelab/delay.py: that round trip, floating
#                                         within +-jitter ms (0: direct); kept across restart
#   lab.sh server-restart                 restart the Minecraft server only (ZenithProxy reconnects on its own)
#   lab.sh test [course...]               run courses (all when none); results in out/results.txt, traces in out/
#   lab.sh precise                        the precision courses only (where the bot comes to rest vs the goal block)
#   lab.sh mc "<command>"...              send server console commands
#   lab.sh stop                           stop both and put plugin/run back as it was
set -u
LAB=$(cd "$(dirname "$0")" && pwd)
PLUGIN=$(dirname "$LAB")
SRV=$LAB/server
OUT=$LAB/out
RUN=$PLUGIN/run
SERVER_PORT=25640
DELAY_PORT=25641
PROXY_PORT=25691
LAB_PORT=25692
BOT=WalkBot
mkdir -p "$OUT"

mc() { for c in "$@"; do echo "$c" >> "$SRV/console.in"; done; }
api() { curl -s "127.0.0.1:$LAB_PORT/$1"; }

setup() {
  local src=${1:?usage: lab.sh setup <paper-dir|server.jar>}
  mkdir -p "$SRV"
  if [ -d "$src" ]; then
    cp "$src/server.jar" "$SRV/"
    for d in cache libraries versions; do [ -d "$src/$d" ] && cp -r "$src/$d" "$SRV/"; done
  else
    cp "$src" "$SRV/server.jar"
  fi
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
view-distance=6
simulation-distance=4
generate-structures=false
max-players=4
motd=walklab
PROPS
  echo "server ready in $SRV"
}

start() {
  [ -f "$SRV/server.jar" ] || { echo "run lab.sh setup first"; exit 1; }
  # ZenithProxy's dev config: saved once, then pointed at the lab with an offline account
  mkdir -p "$RUN/plugins/map-artist"
  if [ -f "$RUN/config.json" ] && [ ! -f "$OUT/run-config.backup.json" ]; then cp "$RUN/config.json" "$OUT/run-config.backup.json"; fi
  [ -f "$RUN/config.json" ] || echo '{}' > "$RUN/config.json"
  python3 - "$RUN/config.json" <<PY
import json, sys
p = sys.argv[1]
c = json.load(open(p))
a = c.setdefault('authentication', {}); a['accountType'] = 'offline'; a['username'] = '$BOT'
cl = c.setdefault('client', {}); cl['server'] = {'address': '127.0.0.1', 'port': $SERVER_PORT}; cl['autoConnect'] = True
c.setdefault('server', {}).setdefault('bind', {})['port'] = $PROXY_PORT
json.dump(c, open(p, 'w'), indent=2)
PY
  echo $LAB_PORT > "$RUN/plugins/map-artist/walklab.port"

  start_server
  start_proxy
}

start_server() {
  : > "$SRV/console.in"
  (cd "$SRV" && nohup sh -c "tail -n0 -F console.in | java -Xmx1G -jar server.jar nogui" > "$OUT/server.out" 2>&1 &)
  for i in $(seq 1 60); do grep -q "Done (" "$OUT/server.out" 2>/dev/null && break; sleep 2; done
  mc "whitelist off" "gamerule advance_time false" "gamerule advance_weather false" "time set day"
}

stop_server() {
  mc "stop"
  for i in $(seq 1 30); do pgrep -f "^java -Xmx1G -jar server.jar nogui" >/dev/null || break; sleep 1; done
  pkill -f "tail -n0 -F console.in" 2>/dev/null
  sleep 1
}

server_restart() { stop_server; start_server; echo "server restarted"; }

grim() { # plugins-dir: GrimAC + GrimGuard jars and Grim's config.yml / punishments.yml from it, server restarted
  local src=${1:?usage: lab.sh grim <plugins-dir>}
  rm -f "$SRV"/plugins/GrimAC-*.jar "$SRV"/plugins/grimac-*.jar "$SRV"/plugins/GrimGuard-*.jar
  cp "$src"/GrimAC-*.jar "$SRV/plugins/"
  ls "$src"/GrimGuard-*.jar >/dev/null 2>&1 && cp "$src"/GrimGuard-*.jar "$SRV/plugins/"
  mkdir -p "$SRV/plugins/GrimAC"
  cp "$src/GrimAC/config.yml" "$src/GrimAC/punishments.yml" "$SRV/plugins/GrimAC/"
  ls "$SRV/plugins"
  server_restart
}

ping() { # ms [jitter]: ZenithProxy restarted, connected through delay.py (0: directly); remembered in out/ping
  local ms=${1:?usage: lab.sh ping <ms> [jitter]} jitter=${2:-0}
  stop_delay
  if [ "$ms" -gt 0 ]; then echo "$ms $jitter" > "$OUT/ping"; else rm -f "$OUT/ping"; fi
  restart
}

stop_delay() { # the delay proxy this lab started (by its pid file: a pattern could match other processes)
  [ -f "$OUT/delay.pid" ] && kill "$(cat "$OUT/delay.pid")" 2>/dev/null
  rm -f "$OUT/delay.pid"
}

route() { # ZenithProxy's server address: through delay.py while out/ping holds a round trip, else the server itself
  local port=$SERVER_PORT
  if [ -f "$OUT/ping" ]; then
    read -r ms jitter < "$OUT/ping"
    if ! { [ -f "$OUT/delay.pid" ] && kill -0 "$(cat "$OUT/delay.pid")" 2>/dev/null; }; then
      (cd "$PLUGIN/bouncelab" || exit; nohup python3 delay.py $DELAY_PORT $SERVER_PORT "$ms" "$jitter" > "$OUT/delay.out" 2>&1 & echo $! > "$OUT/delay.pid")
      sleep 1
    fi
    port=$DELAY_PORT
  fi
  python3 - "$RUN/config.json" "$port" <<'PY2'
import json, sys
p = sys.argv[1]
c = json.load(open(p))
c.setdefault('client', {})['server'] = {'address': '127.0.0.1', 'port': int(sys.argv[2])}
json.dump(c, open(p, 'w'), indent=2)
PY2
}

start_proxy() { # ZenithProxy with the freshly built plugin; waits until the bot is in game
  route
  (cd "$PLUGIN" && nohup ./gradlew run --console=plain > "$OUT/zenith.out" 2>&1 &)
  for i in $(seq 1 90); do api state 2>/dev/null | grep -q "hp 20" && break; sleep 2; done
  sleep 2
  echo "bot: $(api state)"
}

restart() { # after a plugin change: ZenithProxy rebuilt and restarted, the server left running
  pkill -f "ZenithProxy-.*SNAPSHOT.jar" 2>/dev/null
  sleep 4
  start_proxy
}

stop() {
  pkill -f "ZenithProxy-.*SNAPSHOT.jar" 2>/dev/null
  [ -f "$SRV/console.in" ] && mc "stop"
  sleep 6
  pkill -f "tail -n0 -F console.in" 2>/dev/null
  stop_delay
  rm -f "$RUN/plugins/map-artist/walklab.port"
  if [ -f "$OUT/run-config.backup.json" ]; then mv "$OUT/run-config.backup.json" "$RUN/config.json"; fi
  echo "stopped; plugin/run/config.json restored"
}

# Courses: each on its own row Z, cleared first; the bot walks east from x 200 unless said otherwise.
X=200
prep() { # Z: bot to the row (so its chunks load), clear it, restore flat ground, reset the bot
  local Z=$1
  api cancel >/dev/null; mc "tp $BOT 220 -60 $Z"; sleep 3
  mc "fill 190 -60 $((Z-12)) 250 -46 $((Z+12)) air" "fill 190 -45 $((Z-12)) 250 -31 $((Z+12)) air" \
     "fill 190 -63 $((Z-12)) 250 -62 $((Z+12)) dirt" "fill 190 -61 $((Z-12)) 250 -61 $((Z+12)) grass_block" \
     "clear $BOT" "effect clear $BOT" "kill @e[type=item]"
}
tpbot() { api cancel >/dev/null; mc "tp $BOT $1 $2 $3 -90 0"; sleep 3; }
walk() { # name query: walks, records outcome, position, health and new server movement warnings
  local name=$1 q=$2
  local before=$(grep -cE "moved too quickly|moved wrongly" "$OUT/server.out")
  local r=$(api "walk?$q")
  local after=$(grep -cE "moved too quickly|moved wrongly" "$OUT/server.out")
  api trace | awk '/start:/{b=""} {b=b $0 "\n"} END{printf "%s", b}' > "$OUT/trace-$name.txt"
  # Where the bot rests 2 s later, as a block, against the goal's block (y left out for a column goal)
  sleep 2
  local rest=$(api state | grep -oE 'pos [-0-9. ]+' | awk '{printf "%d %d %d", int($2 >= 0 ? $2 : $2 - (int($2) != $2)), int($3 >= 0 ? $3 : $3 - (int($3) != $3)), int($4 >= 0 ? $4 : $4 - (int($4) != $4))}')
  local gx=$(echo "$q" | grep -oE '(^|&)x=-?[0-9]+' | cut -d= -f2) gy=$(echo "$q" | grep -oE '(^|&)y=-?[0-9]+' | cut -d= -f2) gz=$(echo "$q" | grep -oE '(^|&)z=-?[0-9]+' | cut -d= -f2)
  local exact="-"
  if echo "$r" | grep -q ARRIVED; then
    set -- $rest
    if [ "$1" = "$gx" ] && [ "$3" = "$gz" ] && { [ -z "$gy" ] || [ "$2" = "$gy" ]; }; then exact="exact"; else exact="OFF ($rest vs $gx ${gy:-*} $gz)"; fi
  fi
  echo "$name | $(echo "$r" | cut -d'|' -f1)| $(echo "$r" | grep -oE 'pos [-0-9. ]+|hp [0-9.]+' | tr '\n' ' ')| server warnings $((after-before)) | rest $exact" | tee -a "$OUT/results.txt"
}

t_flat() { local Z=1000; prep $Z; for m in performance balanced efficiency; do tpbot $X -60 $Z.5; walk flat-$m "x=$((X+25))&y=-60&z=$Z&mode=$m&timeout=30"; done; }
t_diag() { local Z=1040; prep $Z; tpbot $X -60 $Z.5; walk diagonal "x=$((X+15))&y=-60&z=$((Z+12))&timeout=30"; }
t_detour() { local Z=1080; prep $Z; mc "fill 210 -60 $((Z-6)) 210 -58 $((Z+6)) stone"; tpbot $X -60 $Z.5; walk detour "x=$((X+20))&y=-60&z=$Z&mine=false&place=false&timeout=30"; }
t_stepup() { local Z=1120; prep $Z; mc "fill 208 -60 $((Z-2)) 215 -60 $((Z+2)) stone" "fill 212 -59 $((Z-2)) 215 -59 $((Z+2)) stone" "setblock 210 -60 $Z stone_slab"; tpbot $X -60 $Z.5; walk stepup "x=214&y=-58&z=$Z&mine=false&place=false&timeout=30"; }
t_stairs() { local Z=1160; prep $Z; mc "setblock 206 -60 $Z oak_stairs[facing=east]" "setblock 207 -60 $Z stone" "setblock 207 -59 $Z oak_stairs[facing=east]" "fill 208 -60 $Z 212 -59 $Z stone" "setblock 208 -58 $Z oak_stairs[facing=east]" "fill 209 -60 $Z 212 -58 $Z stone" "fill 205 -60 $((Z-1)) 212 -57 $((Z-1)) glass" "fill 205 -60 $((Z+1)) 212 -57 $((Z+1)) glass"; tpbot $X -60 $Z.5; walk stairs "x=211&y=-57&z=$Z&mine=false&place=false&timeout=30"; }
t_drop() { local Z=1200; prep $Z; mc "fill 199 -60 $((Z-1)) 203 -58 $((Z+1)) stone"; tpbot 200 -57 $Z.5; walk drop "x=$((X+12))&y=-60&z=$Z&mine=false&place=false&timeout=30"; }
t_parkour() { local Z=1240; prep $Z; mc "fill 196 -51 $((Z-1)) 204 -51 $((Z+1)) stone" "fill 207 -51 $((Z-1)) 214 -51 $((Z+1)) stone"; tpbot 198 -50 $Z.5; walk parkour2 "x=212&y=-50&z=$Z&mine=false&place=false&timeout=30"; }
t_parkour3() { local Z=1280; prep $Z; mc "fill 196 -51 $Z 204 -51 $Z stone" "fill 208 -51 $Z 214 -51 $Z stone"; tpbot 198 -50 $Z.5; walk parkour3 "x=212&y=-50&z=$Z&mine=false&place=false&mode=performance&timeout=30"; }
t_ladder() { local Z=1320; prep $Z; mc "fill 206 -60 $((Z-3)) 210 -55 $((Z+3)) stone" "fill 205 -60 $Z 205 -55 $Z ladder[facing=west]"; tpbot $X -60 $Z.5; walk ladder "x=208&y=-54&z=$Z&mine=false&place=false&timeout=40"; }
t_door() { local Z=1360; prep $Z; mc "fill 210 -60 $((Z-10)) 210 -57 $((Z+10)) stone" "setblock 210 -60 $Z oak_door[facing=east,half=lower]" "setblock 210 -59 $Z oak_door[facing=east,half=upper]"; tpbot $X -60 $Z.5; walk door "x=$((X+18))&y=-60&z=$Z&mine=false&place=false&timeout=40"; }
t_gate() { local Z=1400; prep $Z; mc "fill 210 -60 $((Z-10)) 210 -60 $((Z+10)) oak_fence" "setblock 210 -60 $Z oak_fence_gate[facing=east]"; tpbot $X -60 $Z.5; walk gate "x=$((X+18))&y=-60&z=$Z&mine=false&place=false&timeout=40"; }
t_mine() { local Z=1440; prep $Z; mc "fill 208 -60 $((Z-10)) 209 -57 $((Z+10)) stone" "item replace entity $BOT hotbar.3 with diamond_pickaxe"; tpbot $X -60 $Z.5; walk mine "x=$((X+16))&y=-60&z=$Z&place=false&timeout=60"; }
t_bridge() { local Z=1480; prep $Z; mc "fill 196 -51 $Z 203 -51 $Z stone" "fill 210 -51 $Z 216 -51 $Z stone" "item replace entity $BOT inventory.5 with cobblestone 64"; tpbot 198 -50 $Z.5; walk bridge "x=214&y=-50&z=$Z&mine=false&timeout=60"; }
t_pillar() { local Z=1520; prep $Z; mc "fill 203 -57 $((Z-1)) 205 -57 $((Z+1)) stone" "item replace entity $BOT hotbar.1 with cobblestone 64"; tpbot $X -60 $Z.5; walk pillar "x=204&y=-56&z=$Z&mine=false&timeout=60"; }
t_water() { local Z=1560; prep $Z; mc "fill 205 -63 $((Z-3)) 211 -61 $((Z+3)) water"; tpbot $X -60 $Z.5; walk water "x=$((X+16))&y=-60&z=$Z&mine=false&place=false&timeout=40"; }
t_minedown() { local Z=1600; prep $Z; mc "item replace entity $BOT hotbar.0 with diamond_shovel"; tpbot $X -60 $Z.5; walk minedown "x=$((X+3))&y=-62&z=$Z&place=false&timeout=40"; }
t_long() { local Z=1640; prep $Z; tpbot $X -60 $Z.5; walk long "x=$((X+300))&y=-60&z=$((Z+40))&mine=false&place=false&timeout=120"; }
t_lava() { local Z=1680; prep $Z; mc "fill 205 -61 $((Z-1)) 207 -61 $((Z+1)) lava" "fill 205 -60 $((Z-3)) 207 -60 $((Z-2)) stone" "fill 205 -60 $((Z+2)) 207 -60 $((Z+3)) stone"; tpbot $X -60 $Z.5; walk lava "x=$((X+12))&y=-60&z=$Z&mine=false&place=false&timeout=40"; }
t_boxed() { local Z=1720; prep $Z; mc "fill 198 -61 $((Z-2)) 202 -57 $((Z+2)) bedrock" "fill 199 -60 $((Z-1)) 201 -58 $((Z+1)) air"; tpbot $X -60 $Z.5; walk boxed "x=$((X+12))&y=-60&z=$Z&timeout=40"; }
t_cancel() { local Z=1760; prep $Z; tpbot $X -60 $Z.5; (sleep 1.5; api cancel >/dev/null) & walk cancel "x=$((X+40))&y=-60&z=$Z&timeout=40"; sleep 1; echo "  after cancel: $(api state | cut -c1-80)" | tee -a "$OUT/results.txt"; }
t_crawl() { local Z=1800; prep $Z; mc "fill 204 -60 $((Z-40)) 212 -57 $((Z+40)) stone" "fill 205 -60 $Z 212 -60 $Z air" "setblock 205 -59 $Z oak_trapdoor[facing=west,half=bottom,open=true]" "setblock 204 -60 $Z air" "setblock 204 -59 $Z air"; tpbot $X -60 $Z.5; walk crawl "x=$((X+16))&y=-60&z=$Z&mine=false&place=false&timeout=60"; }
# Precision: goals the bot must come to rest in exactly
t_dirs() { local Z=1840; prep $Z; local i=0; for d in "12 0" "-12 0" "0 10" "0 -10" "9 9" "-9 9" "9 -9" "-9 -9" "11 4" "-5 11"; do set -- $d; tpbot 220 -60 $Z.5; walk dir$i "x=$((220+$1))&y=-60&z=$((Z+$2))&mode=performance&timeout=30"; i=$((i+1)); done; }
t_edge() { local Z=1880; prep $Z; mc "fill 196 -51 $Z 212 -51 $Z stone"; tpbot 198 -50 $Z.5; walk edge-end "x=212&y=-50&z=$Z&mode=performance&mine=false&place=false&timeout=30"; mc "fill 214 -51 $((Z+3)) 214 -51 $((Z+3)) stone" "fill 196 -51 $((Z+3)) 212 -51 $((Z+3)) stone"; tpbot 198 -50 $((Z+3)).5; walk edge-mid "x=205&y=-50&z=$((Z+3))&mode=performance&mine=false&place=false&timeout=30"; }
t_ladderstop() { local Z=1920; prep $Z; mc "fill 206 -60 $((Z-3)) 210 -52 $((Z+3)) stone" "fill 205 -60 $Z 205 -52 $Z ladder[facing=west]"; tpbot $X -60 $Z.5; walk ladder-mid "x=205&y=-56&z=$Z&mine=false&place=false&timeout=40"; }
t_waterstop() { local Z=1960; prep $Z; mc "fill 205 -63 $((Z-3)) 215 -61 $((Z+3)) water"; tpbot $X -60 $Z.5; walk water-surface "x=210&y=-61&z=$Z&mine=false&place=false&timeout=40"; }
t_floors() { local Z=2000; prep $Z; mc "setblock 210 -60 $Z stone_slab" "setblock 210 -61 $((Z+3)) soul_sand" "setblock 210 -60 $((Z+6)) oak_stairs[facing=east]" "setblock 210 -60 $((Z+9)) white_carpet"; tpbot $X -60 $Z.5; walk slab "x=210&y=-60&z=$Z&timeout=30"; tpbot $X -60 $Z.5; walk soulsand "x=210&y=-61&z=$((Z+3))&timeout=30"; tpbot $X -60 $Z.5; walk stair-top "x=210&y=-60&z=$((Z+6))&timeout=30"; tpbot $X -60 $Z.5; walk carpet "x=210&y=-60&z=$((Z+9))&timeout=30"; }
t_column() { local Z=2040; prep $Z; tpbot $X -60 $Z.5; walk column "x=$((X+20))&z=$((Z+5))&mode=performance&timeout=30"; }
PRECISE="dirs edge ladderstop waterstop floors column"
ALL="flat diag detour stepup stairs drop parkour parkour3 ladder door gate mine bridge pillar water minedown long lava boxed cancel crawl $PRECISE"

case "${1:-}" in
  setup) shift; setup "$@" ;;
  start) start ;;
  restart) restart ;;
  grim) shift; grim "$@" ;;
  ping) shift; ping "$@" ;;
  server-restart) server_restart ;;
  stop) stop ;;
  mc) shift; mc "$@" ;;
  precise) : > "$OUT/results.txt"; for t in $PRECISE; do t_$t; done ;;
  test) shift; : > "$OUT/results.txt"; for t in ${@:-$ALL}; do t_$t; done ;;
  *) sed -n 2,15p "$0"; exit 1 ;;
esac
