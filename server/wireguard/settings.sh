#!/bin/sh
# Fixed settings shared by the scripts in this image. Sourced, not run.
# These match docs/ARCHITECTURE.md section 2.2; changing one means changing
# the document and the Android app's defaults too.
# shellcheck disable=SC2034 # every value is used by the scripts that source this

WG_IF=wg0
WG_SUBNET=10.8.0.0/24
WG_PREFIX=10.8.0
WG_SERVER_ADDR=10.8.0.1
# The port WireGuard listens on inside the container. The port the internet
# sees is HS_WG_PORT, mapped to this one by the compose file.
WG_LISTEN_PORT=51820
WG_MTU=1420

WG_DIR=/etc/wireguard
WG_KEY_FILE=$WG_DIR/server.key
WG_PEERS_DIR=$WG_DIR/peers
RUN_DIR=/run/homeshield
