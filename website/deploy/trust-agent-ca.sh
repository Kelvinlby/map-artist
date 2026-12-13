#!/usr/bin/env bash
# Run as root on the website host: trusts an agent's private CA (from plugin/deploy/expose-api.sh) for https agent
# links, through NODE_EXTRA_CA_CERTS on the mapbot service. Idempotent; restarts the website.
#   sudo ./trust-agent-ca.sh <ca.pem>
set -euo pipefail
[ "$(id -u)" = 0 ] || { echo "run with sudo" >&2; exit 1; }
[ $# = 1 ] && [ -f "$1" ] || { echo "usage: sudo $0 <ca.pem>" >&2; exit 2; }
BUNDLE=/etc/ssl/mapbot-agents.pem
openssl x509 -in "$1" -noout -ext basicConstraints | grep -q 'CA:TRUE' || { echo "$1 is not a CA certificate" >&2; exit 1; }
touch "$BUNDLE"; chmod 0644 "$BUNDLE"
FP=$(openssl x509 -in "$1" -noout -fingerprint -sha256)
if ! grep -qF "# $FP" "$BUNDLE"; then
  { echo "# $(openssl x509 -in "$1" -noout -subject)"; echo "# $FP"; openssl x509 -in "$1"; } >> "$BUNDLE"
fi
[ -f /etc/mapbot/env ] || install -m 0600 /dev/null /etc/mapbot/env
grep -q '^NODE_EXTRA_CA_CERTS=' /etc/mapbot/env || echo "NODE_EXTRA_CA_CERTS=$BUNDLE" >> /etc/mapbot/env
systemctl restart mapbot
sleep 2; systemctl is-active mapbot
grep -c 'BEGIN CERTIFICATE' "$BUNDLE" | sed 's/$/ agent CA(s) trusted/'
