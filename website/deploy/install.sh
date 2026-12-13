#!/usr/bin/env bash
# Run as root on racknerd: installs (or updates) the MapArtist website staged by deploy.sh in ~ubuntu/mapbot-stage.
# Idempotent. Keeps the database (/var/lib/mapbot) and /etc/mapbot/env.
set -euo pipefail
STAGE=${STAGE:-/home/ubuntu/mapbot-stage}
HERE=$(cd "$(dirname "$0")" && pwd)
[ "$(id -u)" = 0 ] || { echo "run with sudo" >&2; exit 1; }
[ -x "$STAGE/node/bin/node" ] && [ -f "$STAGE/app/dist/web/index.html" ] || { echo "nothing staged in $STAGE" >&2; exit 1; }

getent passwd mapbot >/dev/null || useradd --system --home-dir /nonexistent --shell /usr/sbin/nologin mapbot
install -d -m 0755 /opt/mapbot
install -d -m 0700 /etc/mapbot
[ -f /etc/mapbot/env ] || install -m 0600 /dev/null /etc/mapbot/env

# code and runtime: root-owned, read-only to the service
rsync -a --delete --chown=root:root "$STAGE/node/" /opt/mapbot/node/
rsync -a --delete --chown=root:root --exclude data "$STAGE/app/" /opt/mapbot/app/
chmod -R go+rX,go-w /opt/mapbot

install -m 0644 "$HERE/mapbot.service" /etc/systemd/system/mapbot.service
install -m 0644 "$HERE/nginx-mapbot.conf" /etc/nginx/sites-available/mapbot.reedlab.site
ln -sfn /etc/nginx/sites-available/mapbot.reedlab.site /etc/nginx/sites-enabled/mapbot.reedlab.site
nginx -t || { rm -f /etc/nginx/sites-enabled/mapbot.reedlab.site; echo "nginx config rejected; site disabled" >&2; exit 1; }
systemctl daemon-reload
systemctl enable mapbot >/dev/null 2>&1
systemctl restart mapbot
systemctl reload nginx
sleep 3
systemctl --no-pager --lines=5 status mapbot
