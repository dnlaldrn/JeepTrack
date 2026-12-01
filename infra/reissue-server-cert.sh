#!/usr/bin/env bash
# Re-issue the broker's server cert for a new IP, signed by the EXISTING dev CA (so a CA already bundled in the
# driver app stays valid). Use when the laptop's IP changes, e.g. on a phone hotspot.
# Usage: bash infra/reissue-server-cert.sh <laptop-ipv4>      (SKIP_RESTART=1 leaves Mosquitto running)
set -euo pipefail
IP="${1:-}"
[[ "$IP" =~ ^([0-9]{1,3}\.){3}[0-9]{1,3}$ ]] || { echo "usage: $0 <ipv4>" >&2; exit 2; }
cd "$(dirname "$0")"
[ -f certs/ca.key ] && [ -f certs/ca.crt ] || { echo "no infra/certs/ca.key - run infra/gen-certs.sh first" >&2; exit 1; }
cd certs
export MSYS_NO_PATHCONV=1 # keep "/CN=..." intact on Git Bash
openssl req -newkey rsa:2048 -nodes -keyout server.key -out server.csr -subj "/CN=localhost"
printf "subjectAltName=DNS:localhost,IP:127.0.0.1,IP:%s\n" "$IP" > san.ext
openssl x509 -req -in server.csr -CA ca.crt -CAkey ca.key -CAcreateserial -days 825 -out server.crt -extfile san.ext
rm -f server.csr san.ext
chmod 644 server.key # mosquitto runs as uid 1883 in the container; dev only
echo "server cert re-issued for $IP (CA unchanged)"
if [ -z "${SKIP_RESTART:-}" ]; then
  cd ../..
  docker compose -f infra/docker-compose.yml --env-file .env restart mosquitto
fi
