#!/usr/bin/env bash
# Removes a WireGuard peer. It can no longer connect from that moment.
# This is the first step if the phone is lost.
#
# Usage: remove-peer.sh <name>
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
exec docker compose exec -T wireguard hs-peer remove "$@"
