#!/bin/sh
# Test helper: brings up a WireGuard client from a peer configuration on
# standard input, then routes the given networks into the tunnel.
#
# Usage: client-up <network>... < peer.conf
#
# The real phone routes everything into the tunnel. The test routes named
# networks instead, so the test container keeps its own way out and each
# assertion shows which path a connection took.
set -eu
umask 077

mkdir -p /run/wg
cat >/run/wg/full.conf
address="$(sed -n 's/^Address = //p' /run/wg/full.conf)"
grep -v -e '^Address' -e '^DNS' /run/wg/full.conf >/run/wg/wg0.conf

ip link del dev wg0 2>/dev/null || true
if [ "${HS_WG_USERSPACE:-auto}" = 1 ] || ! ip link add dev wg0 type wireguard 2>/dev/null; then
  LOG_LEVEL=error wireguard-go wg0
  tries=0
  until [ -S /var/run/wireguard/wg0.sock ]; do
    tries=$((tries + 1))
    [ "$tries" -le 50 ] || { echo "client-up: userspace WireGuard did not start" >&2; exit 1; }
    sleep 0.2
  done
fi
wg setconf wg0 /run/wg/wg0.conf
ip -4 addr add "$address" dev wg0
ip link set dev wg0 mtu 1420 up
for network in "$@"; do
  ip route add "$network" dev wg0
done
