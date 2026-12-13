#!/usr/bin/env bash
# Run as root on racknerd: user management against the live database, e.g. `sudo ./user.sh add kelvin --admin`.
set -euo pipefail
cd /opt/mapbot/app
exec runuser -u mapbot -- env DATA_DIR=/var/lib/mapbot PATH=/opt/mapbot/node/bin:/usr/bin:/bin \
  /opt/mapbot/node/bin/node --import tsx scripts/user.ts "$@"
