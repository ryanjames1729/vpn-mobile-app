#!/usr/bin/env bash
# Creates a one-time enrollment link for a phone and shows it as a QR code.
# The link is valid for 15 minutes and works once.
#
# Usage: enroll.sh <device-name> [--link-only]
#
# In the homeshield app, tap "Enroll", then scan the QR code with the phone's
# camera. Compare the fingerprint the app shows with the one printed here.
#
# Anyone who gets the link within those 15 minutes, and can reach the server
# through the tunnel, could enroll in the phone's place. Do not screenshot or
# paste it anywhere. --link-only prints the link as text, for the app's paste
# field or for tests.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

name="${1:-}"
mode="${2:-}"
if [[ -z "$name" || ( -n "$mode" && "$mode" != "--link-only" ) ]]; then
  echo "usage: enroll.sh <device-name> [--link-only]" >&2
  exit 2
fi

link="$(docker compose exec -T api homeshield-api admin enroll-link "$name")"
if [[ "$mode" == "--link-only" ]]; then
  printf '%s\n' "$link"
  exit 0
fi

fingerprint="$(docker compose exec -T api homeshield-api admin pin | sed -n 's/^fingerprint: //p')"
echo "Enrollment link for \"$name\". Valid for 15 minutes, usable once."
echo
# The wireguard container has the QR encoder. The link goes to it on standard
# input, never on a command line.
printf '%s' "$link" | docker compose exec -T wireguard qrencode -t ansiutf8
echo
echo "Server fingerprint: $fingerprint"
echo "The app must show the same fingerprint before you confirm."
