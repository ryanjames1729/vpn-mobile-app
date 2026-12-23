#!/usr/bin/env bash
# Creates server/.env from .env.example. Run once on the server, before the
# first "docker compose up".
#
# Usage: init.sh <public address or hostname>
#
# The address is what the phone will connect to from the internet: on the
# Oracle VM, the instance's public IP address.
#
# WireGuard keys are not made here. The wireguard container generates its key
# on first start, into a Docker volume. Secrets for later services (ntfy
# tokens, the AdGuard password) are added to .env by this script in the
# milestones that add those services; running it again keeps what is there.
set -euo pipefail
umask 077

server_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
env_file="$server_dir/.env"
example="$server_dir/.env.example"

if [[ -e "$env_file" ]]; then
  chmod 600 "$env_file"
  echo "init: $env_file already exists; left as it is."
  echo "init: to change the public address, edit HS_PUBLIC_ENDPOINT in that file."
  exit 0
fi

endpoint="${1:-}"
if [[ -z "$endpoint" ]]; then
  echo "usage: init.sh <public address or hostname>" >&2
  exit 2
fi
# An IPv4 address or a hostname. No port, no scheme, no IPv6 (the tunnel is
# IPv4-only in v1).
if [[ ! "$endpoint" =~ ^[A-Za-z0-9]([A-Za-z0-9.-]{0,251}[A-Za-z0-9])?$ ]]; then
  echo "init: \"$endpoint\" is not an IPv4 address or hostname. Give it without a port or https://" >&2
  exit 2
fi

sed "s|^HS_PUBLIC_ENDPOINT=.*|HS_PUBLIC_ENDPOINT=$endpoint|" "$example" >"$env_file"
chmod 600 "$env_file"
echo "init: wrote $env_file (readable by you only, ignored by git)."
echo "init: next: docker compose up -d --build   (from $server_dir)"
