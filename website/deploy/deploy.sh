#!/usr/bin/env bash
# Run locally from anywhere: builds the website on racknerd and installs it at https://mapbot.reedlab.site.
# Needs ssh host `racknerd`; asks for the sudo password once (install step).
set -euo pipefail
WEB=$(cd "$(dirname "$0")/.." && pwd)
HOST=${HOST:-racknerd}
NODE_MAJOR=24
ssh "$HOST" "set -e; mkdir -p ~/mapbot-stage; cd ~/mapbot-stage
  V=\$(curl -fsSL https://nodejs.org/dist/index.json | python3 -c 'import json,sys;print(next(r[\"version\"] for r in json.load(sys.stdin) if r[\"version\"].startswith(\"v$NODE_MAJOR.\")))')
  if [ \"\$(node/bin/node -v 2>/dev/null)\" != \"\$V\" ]; then
    curl -fsSLO https://nodejs.org/dist/\$V/node-\$V-linux-x64.tar.xz
    curl -fsSL https://nodejs.org/dist/\$V/SHASUMS256.txt | grep \" node-\$V-linux-x64.tar.xz\$\" | sha256sum -c
    rm -rf node; mkdir node; tar -xJf node-\$V-linux-x64.tar.xz -C node --strip-components=1; rm node-\$V-linux-x64.tar.xz
  fi"
rsync -a --delete --exclude node_modules --exclude data --exclude dist "$WEB/" "$HOST:mapbot-stage/app/"
ssh "$HOST" 'set -e; cd ~/mapbot-stage/app; export PATH=$HOME/mapbot-stage/node/bin:$PATH
  npm ci --no-audit --no-fund --loglevel=error; npm run build >/dev/null; chmod +x deploy/*.sh'
ssh -t "$HOST" 'sudo ~/mapbot-stage/app/deploy/install.sh'
