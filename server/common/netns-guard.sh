#!/bin/sh
# Wrapper for a service that shares the wireguard container's network
# (network_mode: service:wireguard).
#
# If Docker restarts the wireguard container, that container gets a new
# network and this one is left attached to the old, empty one: running, but
# unreachable. This wrapper notices and exits, so Docker's restart policy
# starts the service again, attached to the new network.
#
# It also waits for the tunnel address before starting the service, so a
# service that starts early (after a reboot, say) does not fail and retry.
# The tunnel address exists only after the firewall has loaded.
#
# Usage: netns-guard.sh <command> [arguments...]
set -eu

TUNNEL_ADDR=10.8.0.1

log() {
  echo "homeshield-guard: $*"
}

# True while this network still has an interface from Docker. When the
# wireguard container goes away, Docker removes those; only "lo" (and
# sometimes a leftover tunnel interface) remain.
attached() {
  ip -o link show | awk -F': ' '{ print $2 }' | cut -d@ -f1 | grep -qvxE 'lo|wg0'
}

tunnel_ready() {
  ip -4 -o addr show | grep -q " $TUNNEL_ADDR/"
}

tries=0
until attached && tunnel_ready; do
  tries=$((tries + 1))
  if [ "$tries" -gt 60 ]; then
    log "the tunnel address did not appear within 60 seconds; exiting so Docker retries"
    exit 1
  fi
  sleep 1
done

"$@" &
child=$!

# On "docker stop": pass the signal on, then leave the loop below.
stopping=""
trap 'stopping=1; kill -TERM "$child" 2>/dev/null || true' TERM INT

while kill -0 "$child" 2>/dev/null; do
  if ! attached; then
    log "the wireguard container's network was replaced; stopping so Docker restarts this service on the new one"
    kill -TERM "$child" 2>/dev/null || true
    wait "$child" 2>/dev/null || true
    exit 1
  fi
  sleep 5 &
  wait $! || true
  [ -z "$stopping" ] || break
done

status=0
wait "$child" || status=$?
if [ -n "$stopping" ]; then
  exit 0
fi
log "the service exited with status $status"
exit "$status"
