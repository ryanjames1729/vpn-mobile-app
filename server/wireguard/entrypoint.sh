#!/bin/sh
# Starts the tunnel endpoint. Order matters: the firewall is loaded first, and
# if it does not load, nothing else starts. The other services share this
# container's network and wait for its health check, so they never run without
# the firewall in place.
set -eu
umask 077

# shellcheck source-path=SCRIPTDIR
# shellcheck source=settings.sh
. /usr/local/lib/homeshield/settings.sh

log() {
  echo "homeshield-wireguard: $*"
}

userspace_pid=""

shutdown() {
  rm -f "$RUN_DIR/ready"
  if [ -n "$userspace_pid" ]; then
    kill "$userspace_pid" 2>/dev/null || true
  fi
  ip link del dev "$WG_IF" 2>/dev/null || true
}

stop() {
  log "stopping"
  shutdown
  exit 0
}

fail() {
  log "ERROR: $*"
  shutdown
  exit 1
}

mkdir -p "$RUN_DIR" "$WG_PEERS_DIR"
rm -f "$RUN_DIR/ready"
trap stop TERM INT

# 1. Firewall first.
hs-firewall load || fail "the firewall rules did not load; refusing to start the tunnel"
hs-firewall check || fail "the firewall rules are not in place after loading; refusing to start the tunnel"
log "firewall loaded"

[ "$(cat /proc/sys/net/ipv4/ip_forward)" = 1 ] || fail "IPv4 forwarding is off; the compose file sets it, so start this container with docker compose"

# 2. Server key, generated once into the volume. Never in the repository.
if [ ! -s "$WG_KEY_FILE" ]; then
  wg genkey >"$WG_KEY_FILE"
  log "generated a new server key"
fi

# 3. The interface: the kernel's WireGuard if the host has it, otherwise the
# userspace implementation shipped in this image (see ARCHITECTURE.md 11).
ip link del dev "$WG_IF" 2>/dev/null || true
mode=kernel
if [ "${HS_WG_USERSPACE:-auto}" = 1 ] || ! ip link add dev "$WG_IF" type wireguard 2>/dev/null; then
  mode=userspace
  [ -c /dev/net/tun ] || fail "no kernel WireGuard and no /dev/net/tun for the userspace fallback"
  LOG_LEVEL="${HS_WG_LOG_LEVEL:-error}" wireguard-go -f "$WG_IF" &
  userspace_pid=$!
  tries=0
  until ip link show dev "$WG_IF" >/dev/null 2>&1 && [ -S "/var/run/wireguard/$WG_IF.sock" ]; do
    tries=$((tries + 1))
    [ "$tries" -le 50 ] || fail "the userspace WireGuard interface did not appear"
    kill -0 "$userspace_pid" 2>/dev/null || fail "userspace WireGuard exited at start"
    sleep 0.2
  done
fi
echo "$mode" >"$RUN_DIR/mode"
log "WireGuard mode: $mode"

# 4. Peers, address, up.
hs-peer sync || fail "could not apply the WireGuard configuration"
ip -4 addr add "$WG_SERVER_ADDR/${WG_SUBNET#*/}" dev "$WG_IF"
ip link set dev "$WG_IF" mtu "$WG_MTU" up
touch "$RUN_DIR/ready"
log "tunnel is up on $WG_SERVER_ADDR, listening on UDP $WG_LISTEN_PORT"

# 5. Watch. If the firewall or the interface disappears, stop, so Docker
# restarts the container and the firewall is loaded again from scratch.
while :; do
  sleep 15 &
  wait $! || true
  hs-firewall check || fail "the firewall rules are no longer in place"
  ip link show dev "$WG_IF" >/dev/null 2>&1 || fail "the tunnel interface is gone"
  if [ -n "$userspace_pid" ]; then
    kill -0 "$userspace_pid" 2>/dev/null || fail "userspace WireGuard exited"
  fi
done
