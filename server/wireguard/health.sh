#!/bin/sh
# Container health check. Healthy means: the firewall is loaded, the tunnel
# interface is up with the server address, and WireGuard is listening.
# The other services start only once this passes.
set -eu

# shellcheck source-path=SCRIPTDIR
# shellcheck source=settings.sh
. /usr/local/lib/homeshield/settings.sh

[ -e "$RUN_DIR/ready" ]
hs-firewall check
ip link show dev "$WG_IF" | grep -Eq '[<,]UP[,>]'
ip -4 -o addr show dev "$WG_IF" | grep -q " $WG_SERVER_ADDR/"
# Either WireGuard reports the port, or the socket is visibly bound. The second
# test is for userspace WireGuard on a host without IPv6, which listens on the
# port but reports it as 0.
[ "$(wg show "$WG_IF" listen-port)" = "$WG_LISTEN_PORT" ] ||
  netstat -lun | grep -q "^udp .* 0\.0\.0\.0:$WG_LISTEN_PORT "
