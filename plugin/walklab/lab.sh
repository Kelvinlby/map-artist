#!/bin/bash
# Walker lab: a local offline Paper 26.3 server plus ZenithProxy (./gradlew run) with this plugin, and test courses
# driven through the plugin's WalkLab endpoint. See README.md.
#
#   lab.sh setup <paper-dir|server.jar>   create server/ from a Paper 26.3 jar (a dir also copies its cache/libraries/versions)
#   lab.sh start                          start the server and ZenithProxy, wait until the bot is in game
#   lab.sh test [course...]               run courses (all when none); results in out/results.txt, traces in out/
#   lab.sh mc "<command>"...              send server console commands
#   lab.sh stop                           stop both and put plugin/run back as it was
set -u
LAB=$(cd "$(dirname "$0")" && pwd)
PLUGIN=$(dirname "$LAB")
SRV=$LAB/server
OUT=$LAB/out
RUN=$PLUGIN/run
SERVER_PORT=25640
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

  : > "$SRV/console.in"
  (cd "$SRV" && nohup sh -c "tail -n0 -F console.in | java -Xmx1G -jar server.jar nogui" > "$OUT/server.out" 2>&1 &)
  for i in $(seq 1 60); do grep -q "Done (" "$OUT/server.out" 2>/dev/null && break; sleep 2; done
  mc "whitelist off" "gamerule advance_time false" "gamerule advance_weather false" "time set day"
  (cd "$PLUGIN" && nohup ./gradlew run --console=plain > "$OUT/zenith.out" 2>&1 &)
  for i in $(seq 1 90); do api state 2>/dev/null | grep -q "hp 20" && break; sleep 2; done
  sleep 2
  echo "bot: $(api state)"
}

stop() {
  pkill -f "ZenithProxy-.*SNAPSHOT.jar" 2>/dev/null
  [ -f "$SRV/console.in" ] && mc "stop"
  sleep 6
  pkill -f "tail -n0 -F console.in" 2>/dev/null
  rm -f "$RUN/plugins/map-artist/walklab.port"
  if [ -f "$OUT/run-config.backup.json" ]; then mv "$OUT/run-config.backup.json" "$RUN/config.json"; fi
  echo "stopped; plugin/run/config.json restored"
}

# Courses: each on its own row Z, cleared first; the bot walks east from x 200 unless said otherwise.
X=200
prep() { # Z: bot to the row (so its chunks load), clear it, restore flat ground, reset the bot
  local Z=$1
  mc "tp $BOT 220 -60 $Z"; sleep 3
  mc "fill 190 -60 $((Z-12)) 250 -46 $((Z+12)) air" "fill 190 -45 $((Z-12)) 250 -31 $((Z+12)) air" \
     "fill 190 -63 $((Z-12)) 250 -62 $((Z+12)) dirt" "fill 190 -61 $((Z-12)) 250 -61 $((Z+12)) grass_block" \
     "clear $BOT" "effect clear $BOT" "kill @e[type=item]"
}
tpbot() { mc "tp $BOT $1 $2 $3 -90 0"; sleep 3; }
walk() { # name query: walks, records outcome, position, health and new server movement warnings
  local name=$1 q=$2
  local before=$(grep -cE "moved too quickly|moved wrongly" "$OUT/server.out")
  local r=$(api "walk?$q")
  local after=$(grep -cE "moved too quickly|moved wrongly" "$OUT/server.out")
  api trace | awk '/start:/{b=""} {b=b $0 "\n"} END{printf "%s", b}' > "$OUT/trace-$name.txt"
  echo "$name | $(echo "$r" | cut -d'|' -f1)| $(echo "$r" | grep -oE 'pos [-0-9. ]+|hp [0-9.]+' | tr '\n' ' ')| server warnings $((after-before))" | tee -a "$OUT/results.txt"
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
ALL="flat diag detour stepup stairs drop parkour parkour3 ladder door gate mine bridge pillar water minedown long lava boxed cancel crawl"

case "${1:-}" in
  setup) shift; setup "$@" ;;
  start) start ;;
  stop) stop ;;
  mc) shift; mc "$@" ;;
  test) shift; : > "$OUT/results.txt"; for t in ${@:-$ALL}; do t_$t; done ;;
  *) sed -n 2,10p "$0"; exit 1 ;;
esac
