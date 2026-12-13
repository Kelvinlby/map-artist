#!/usr/bin/env bash
# Run as root on an agent host: publishes the agent API (127.0.0.1:8686) on <public-ip>:<port> over TLS, reachable
# only from the website's address. Everyone else's packets are dropped by the firewall (ufw, default incoming deny),
# so to them the port looks like any other closed port: no handshake, no certificate, no byte.
#
#   sudo ./expose-api.sh <public-ip> <port> <website-ip>       e.g. sudo ./expose-api.sh 206.187.201.196 41877 104.168.46.41
#
# TLS uses a private CA made here: its key signs this host's certificate once and is then deleted. Only the CA
# certificate leaves the host: give it to the website (website/deploy/trust-agent-ca.sh). Idempotent: an existing
# certificate is kept. Needs nginx and ufw.
set -euo pipefail
[ "$(id -u)" = 0 ] || { echo "run with sudo" >&2; exit 1; }
[ $# = 3 ] || { sed -n '6p' "$0" >&2; exit 2; }
IP=$1 PORT=$2 WEB=$3
UPSTREAM=${UPSTREAM:-127.0.0.1:8686}
DIR=/etc/nginx/mapartist-agent
SITE=/etc/nginx/sites-available/mapartist-agent
OUT=${SUDO_USER:+$(getent passwd "$SUDO_USER" | cut -d: -f6)/}mapartist-agent-ca.pem

# 1. the firewall must already drop unsolicited traffic, or the listener would be visible to everyone
ufw status verbose | grep -q '^Status: active' || { echo "ufw is not active" >&2; exit 1; }
ufw status verbose | grep -qE '^Default: deny \(incoming\)' || { echo "ufw default incoming policy is not deny" >&2; exit 1; }
ufw allow proto tcp from "$WEB" to "$IP" port "$PORT" comment 'MapArtist agent API (website only)' >/dev/null

# 2. private CA and server certificate (IP SAN)
install -d -m 0700 "$DIR"
if [ ! -f "$DIR/server.pem" ]; then
  T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
  openssl req -x509 -new -nodes -newkey ec -pkeyopt ec_paramgen_curve:P-256 -days 3650 \
    -subj "/CN=MapArtist agent CA $IP" -addext basicConstraints=critical,CA:TRUE,pathlen:0 \
    -addext keyUsage=critical,keyCertSign -keyout "$T/ca.key" -out "$DIR/ca.pem" 2>/dev/null
  openssl req -new -nodes -newkey ec -pkeyopt ec_paramgen_curve:P-256 -subj "/CN=$IP" \
    -keyout "$DIR/server.key" -out "$T/server.csr" 2>/dev/null
  printf 'basicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature\nextendedKeyUsage=serverAuth\nsubjectAltName=IP:%s\n' "$IP" > "$T/ext"
  openssl x509 -req -in "$T/server.csr" -CA "$DIR/ca.pem" -CAkey "$T/ca.key" -CAcreateserial -days 3650 \
    -extfile "$T/ext" -out "$DIR/server.pem" 2>/dev/null
  shred -u "$T/ca.key"                                  # nothing can sign another certificate for this CA
  chmod 0600 "$DIR/server.key"; chmod 0644 "$DIR/ca.pem" "$DIR/server.pem"
fi

# 3. nginx: TLS on the public address only (no IPv6 listener), proxied to the loopback API
cat > "$SITE" <<NGINX
# MapArtist agent API, published for the website at $WEB only (made by plugin/deploy/expose-api.sh).
# The firewall drops every other source before nginx sees it; allow/deny below is a second line.
server {
    listen $IP:$PORT ssl;
    http2 off;
    server_name _;
    server_tokens off;
    ssl_certificate     $DIR/server.pem;
    ssl_certificate_key $DIR/server.key;
    ssl_protocols TLSv1.3;
    ssl_session_tickets off;
    allow $WEB;
    deny all;
    access_log /var/log/nginx/mapartist-agent.access.log;
    client_max_body_size 8m;                 # a BuildTask: blueprint and palette
    location / {
        proxy_pass http://$UPSTREAM;
        proxy_http_version 1.1;
        proxy_set_header Connection "";
        proxy_buffering off;                 # /v2/events is Server-Sent Events
        proxy_read_timeout 1h;
        proxy_send_timeout 1h;
    }
}
NGINX
ln -sfn "$SITE" /etc/nginx/sites-enabled/mapartist-agent
nginx -t 2>&1 | grep -v '\[warn\]' || true
nginx -t >/dev/null 2>&1 || { rm -f /etc/nginx/sites-enabled/mapartist-agent; echo "nginx config rejected; site disabled" >&2; exit 1; }
systemctl reload nginx

install -m 0644 "$DIR/ca.pem" "$OUT"
echo "Agent API: https://$IP:$PORT  (only from $WEB)"
echo "CA certificate for the website: $OUT"
ufw status | grep -E "^Status|$PORT"
