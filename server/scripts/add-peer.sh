#!/usr/bin/env bash
# Adds a WireGuard peer (a phone or laptop) and prints its configuration as a
# QR code and as text. The peer's private key is shown once and not stored.
#
# Usage: add-peer.sh <name> [--config-only|--qr-only]
#
# Scan the QR code with the WireGuard app. Anyone who sees the QR code or the
# text can connect as this peer, so do not screenshot or paste it anywhere.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
exec docker compose exec -T wireguard hs-peer add "$@"
