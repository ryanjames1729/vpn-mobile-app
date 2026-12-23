#!/bin/sh
# Manages WireGuard peers. Runs inside the wireguard container; the scripts in
# server/scripts call it. See docs/ARCHITECTURE.md section 2.4.
#
#   hs-peer add <name> [--config-only|--qr-only]
#   hs-peer remove <name>
#   hs-peer list
#   hs-peer sync          apply the stored peers to the running interface
#
# A peer's private key is generated here, printed once, and never written to
# disk. The server keeps only the peer's public key and preshared key.
set -eu
umask 077

# shellcheck source-path=SCRIPTDIR
# shellcheck source=settings.sh
. /usr/local/lib/homeshield/settings.sh

die() {
  echo "hs-peer: $*" >&2
  exit 1
}

usage() {
  sed -n '5,8p' "$0" | sed 's/^# *//' >&2
  exit 2
}

valid_name() {
  case "$1" in
    '' | -* | *[!a-z0-9-]*) return 1 ;;
  esac
  [ "${#1}" -le 32 ]
}

require_name() {
  valid_name "${1:-}" || die "a peer name is 1 to 32 characters: lower-case letters, digits and hyphens, not starting with a hyphen"
}

# One change at a time: two adds at once could pick the same address.
lock() {
  exec 9>"$RUN_DIR/peer.lock"
  flock 9
}

# Builds the full interface configuration from the server key and the stored
# peers, and applies it without interrupting peers that have not changed.
sync_conf() {
  [ -s "$WG_KEY_FILE" ] || die "the server key is missing"
  conf="$RUN_DIR/sync.$$.conf"
  {
    printf '[Interface]\nPrivateKey = %s\nListenPort = %s\n' "$(cat "$WG_KEY_FILE")" "$WG_LISTEN_PORT"
    for f in "$WG_PEERS_DIR"/*.conf; do
      [ -e "$f" ] || continue
      printf '\n'
      cat "$f"
    done
  } >"$conf"
  if wg syncconf "$WG_IF" "$conf"; then
    rm -f "$conf"
  else
    rm -f "$conf"
    return 1
  fi
}

next_address() {
  n=2
  while [ "$n" -le 254 ]; do
    if ! grep -qsx "# address: $WG_PREFIX.$n" "$WG_PEERS_DIR"/*.conf; then
      echo "$WG_PREFIX.$n"
      return 0
    fi
    n=$((n + 1))
  done
  return 1
}

cmd_add() {
  name="${1:-}"
  output="${2:-}"
  require_name "$name"
  case "$output" in
    '' | --config-only | --qr-only) ;;
    *) usage ;;
  esac
  [ -n "${HS_PUBLIC_ENDPOINT:-}" ] || die "HS_PUBLIC_ENDPOINT is not set; run server/scripts/init.sh"

  lock
  file="$WG_PEERS_DIR/$name.conf"
  [ ! -e "$file" ] || die "a peer named \"$name\" already exists. Remove it first; its key cannot be shown again"
  address="$(next_address)" || die "no free addresses left in $WG_SUBNET"

  # Held in shell variables only. printf is a shell builtin, so the private
  # key never appears in a process list either.
  private_key="$(wg genkey)"
  public_key="$(printf '%s\n' "$private_key" | wg pubkey)"
  preshared_key="$(wg genpsk)"
  server_public_key="$(wg pubkey <"$WG_KEY_FILE")"

  cat >"$file.new" <<PEER
# name: $name
# address: $address
# added: $(date -u +%Y-%m-%dT%H:%M:%SZ)
[Peer]
PublicKey = $public_key
PresharedKey = $preshared_key
AllowedIPs = $address/32
PEER
  mv "$file.new" "$file"
  if ! sync_conf; then
    rm -f "$file"
    die "could not apply the new peer; nothing was changed"
  fi

  config="[Interface]
PrivateKey = $private_key
Address = $address/32
DNS = $WG_SERVER_ADDR

[Peer]
PublicKey = $server_public_key
PresharedKey = $preshared_key
Endpoint = $HS_PUBLIC_ENDPOINT:${HS_WG_PORT:-51820}
AllowedIPs = 0.0.0.0/0, ::/0
PersistentKeepalive = 25"

  if [ "$output" = "--config-only" ]; then
    printf '%s\n' "$config"
    return 0
  fi
  echo "Added peer \"$name\" at $address."
  echo "This is the only time its private key is shown. It is not stored on the server."
  echo "If you lose it, remove the peer and add it again."
  echo
  printf '%s\n' "$config" | qrencode -t ansiutf8
  if [ "$output" != "--qr-only" ]; then
    echo
    printf '%s\n' "$config"
  fi
}

cmd_remove() {
  name="${1:-}"
  require_name "$name"
  lock
  file="$WG_PEERS_DIR/$name.conf"
  [ -e "$file" ] || die "there is no peer named \"$name\""
  rm -f "$file"
  sync_conf || die "the peer file is deleted but the running interface could not be updated; restart the wireguard container"
  echo "Removed peer \"$name\". It can no longer connect."
}

cmd_list() {
  handshakes="$(wg show "$WG_IF" latest-handshakes 2>/dev/null || true)"
  echo "WireGuard mode: $(cat "$RUN_DIR/mode" 2>/dev/null || echo unknown)"
  printf '%-20s %-12s %-22s %s\n' NAME ADDRESS ADDED "LAST HANDSHAKE (UTC)"
  for f in "$WG_PEERS_DIR"/*.conf; do
    [ -e "$f" ] || continue
    name="$(sed -n 's/^# name: //p' "$f")"
    address="$(sed -n 's/^# address: //p' "$f")"
    added="$(sed -n 's/^# added: //p' "$f")"
    key="$(sed -n 's/^PublicKey = //p' "$f")"
    seen="$(printf '%s\n' "$handshakes" | awk -v k="$key" '$1 == k { print $2 }')"
    if [ -n "$seen" ] && [ "$seen" != 0 ]; then
      seen="$(date -u -d "@$seen" +%Y-%m-%dT%H:%M:%SZ)"
    else
      seen="never"
    fi
    printf '%-20s %-12s %-22s %s\n' "$name" "$address" "$added" "$seen"
  done
}

mkdir -p "$WG_PEERS_DIR" "$RUN_DIR"
case "${1:-}" in
  add) shift; cmd_add "$@" ;;
  remove) shift; cmd_remove "$@" ;;
  list) cmd_list ;;
  sync) lock; sync_conf ;;
  *) usage ;;
esac
