#!/usr/bin/env bash
# Lists WireGuard peers with their tunnel address and last connection time.
#
# Usage: list-peers.sh
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
exec docker compose exec -T wireguard hs-peer list
