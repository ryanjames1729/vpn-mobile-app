#!/bin/sh
# The firewall for the network namespace that WireGuard, AdGuard, the API and
# ntfy share. This is the security boundary of the server: see
# docs/ARCHITECTURE.md section 2.3, which this file implements rule for rule.
#
#   hs-firewall load    replace our rules in one atomic step
#   hs-firewall check   exit 0 only if our rules are in place
#   hs-firewall print   show the rules without loading them
#
# Only tables named "homeshield*" are touched. Docker keeps rules of its own
# in this namespace (for its built-in DNS) and they must stay.
set -eu

# shellcheck source-path=SCRIPTDIR
# shellcheck source=settings.sh
. /usr/local/lib/homeshield/settings.sh

ruleset() {
  cat <<RULES
# "table X" then "delete table X" makes this file safe to load twice:
# the first line creates the table if it is missing, the second removes it.
table inet homeshield
delete table inet homeshield
table ip homeshield_nat
delete table ip homeshield_nat

table inet homeshield {
  # ---- Traffic addressed to the server itself ----
  chain input {
    type filter hook input priority filter; policy drop;

    iifname "lo" accept
    meta nfproto ipv6 drop
    ct state established,related accept
    ct state invalid drop

    # The one port open to the internet.
    iifname != "$WG_IF" udp dport $WG_LISTEN_PORT accept

    # Services reachable only from inside the tunnel, only on the tunnel address.
    iifname "$WG_IF" ip saddr $WG_SUBNET ip daddr $WG_SERVER_ADDR jump tunnel_services
  }

  chain tunnel_services {
    icmp type echo-request accept
    udp dport 53 accept
    tcp dport { 53, 3000, 8443, 2586 } accept
  }

  # ---- Traffic passing through the server ----
  chain forward {
    type filter hook forward priority filter; policy drop;

    meta nfproto ipv6 drop
    ct state established,related accept
    ct state invalid drop

    # Only tunnel clients may be routed. Nothing arriving on the public side is.
    iifname != "$WG_IF" drop
    ip saddr != $WG_SUBNET drop

    # Peers do not talk to each other. The private-range rule below covers
    # this too while the tunnel subnet sits inside 10.0.0.0/8; this rule makes
    # it hold wherever the subnet is.
    oifname "$WG_IF" drop

    # No path to private networks: the home LAN, Docker's networks, carrier
    # NAT space, or a cloud metadata service.
    ip daddr { 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16, 169.254.0.0/16, 100.64.0.0/10 } drop

    # Everything else is the internet.
    accept
  }
}

table ip homeshield_nat {
  chain postrouting {
    type nat hook postrouting priority srcnat; policy accept;
    ip saddr $WG_SUBNET oifname != "$WG_IF" masquerade
  }
}
RULES
}

check() {
  filter="$(nft list table inet homeshield 2>/dev/null)" || return 1
  nat="$(nft list table ip homeshield_nat 2>/dev/null)" || return 1
  printf '%s\n' "$filter" | grep -Eq 'hook input priority [a-z0-9]+; policy drop;' || return 1
  printf '%s\n' "$filter" | grep -Eq 'hook forward priority [a-z0-9]+; policy drop;' || return 1
  printf '%s\n' "$filter" | grep -q 'chain tunnel_services' || return 1
  printf '%s\n' "$nat" | grep -q 'masquerade' || return 1
}

case "${1:-}" in
  load) ruleset | nft -f - ;;
  check) check ;;
  print) ruleset ;;
  *) echo "usage: hs-firewall load|check|print" >&2; exit 2 ;;
esac
