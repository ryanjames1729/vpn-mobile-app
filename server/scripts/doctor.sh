#!/usr/bin/env bash
# Checks a running homeshield server and says, in plain lines, what is right
# and what is wrong: container health, the firewall, what is listening where,
# which ports face the internet, and whether DNS filtering works.
#
# Usage: doctor.sh [--local]
#   --local  skip the checks that need the internet (real DNS lookups)
#
# Changes nothing. Exits 0 if it found no problem, 1 otherwise.
set -uo pipefail

local_only=""
[[ "${1:-}" == "--local" ]] && local_only=1

cd "$(dirname "${BASH_SOURCE[0]}")/.." || exit 1
problems=0

ok() { echo "ok       $1"; }
note() { echo "note     $1"; }
problem() {
  problems=$((problems + 1))
  echo "PROBLEM  $1"
}

finish() {
  echo
  if [[ $problems -eq 0 ]]; then
    echo "No problems found."
    exit 0
  fi
  echo "$problems problem(s) found."
  exit 1
}

echo "== settings"
if ! docker compose version >/dev/null 2>&1; then
  problem "Docker with the compose plugin is not installed, or this user may not use it"
  finish
fi
if [[ ! -f .env ]]; then
  problem "server/.env is missing. Run scripts/init.sh <public address>"
  finish
fi
mode="$(stat -c '%a' .env 2>/dev/null || stat -f '%Lp' .env)"
if [[ "$mode" == 600 ]]; then ok ".env is readable by its owner only"; else problem ".env has mode $mode; run: chmod 600 server/.env"; fi
endpoint="$(sed -n 's/^HS_PUBLIC_ENDPOINT=//p' .env)"
wg_port="$(sed -n 's/^HS_WG_PORT=//p' .env)"
wg_port="${wg_port:-51820}"
if [[ -n "$endpoint" ]]; then ok "public address is set ($endpoint, UDP port $wg_port)"; else problem "HS_PUBLIC_ENDPOINT is empty in .env"; fi

echo "== containers"
rows="$(docker compose ps --all --format '{{.Service}}|{{.State}}|{{.Health}}|{{.ExitCode}}' 2>/dev/null)"
if [[ -z "$rows" ]]; then
  problem "nothing is running. Start with: docker compose up -d --build"
  finish
fi
wireguard_up=""
adguard_up=""
while IFS='|' read -r service state health exit_code; do
  case "$service" in
    *-seed)
      # A one-off job: it should have run and finished cleanly.
      if [[ "$state" == exited && "$exit_code" == 0 ]]; then ok "$service finished"; else problem "$service is $state (exit code $exit_code); see: docker compose logs $service"; fi
      ;;
    *)
      if [[ "$state" == running && ("$health" == healthy || -z "$health") ]]; then
        ok "$service is running${health:+ and $health}"
        [[ "$service" == wireguard ]] && wireguard_up=1
        [[ "$service" == adguard ]] && adguard_up=1
      else
        problem "$service is $state${health:+ ($health)}; see: docker compose logs $service"
      fi
      ;;
  esac
done <<<"$rows"

echo "== what faces the internet"
published="$(docker compose ps --format '{{.Ports}}' | grep -o '[0-9]*->[0-9]*/[a-z]*' | sort -u | tr '\n' ' ')"
if [[ "$published" == "$wg_port->51820/udp " ]]; then
  ok "the only published port is UDP $wg_port (WireGuard)"
else
  problem "published ports are not exactly UDP $wg_port: \"$published\""
fi

if [[ -z "$wireguard_up" ]]; then
  problem "the wireguard container is not up, so the remaining checks cannot run"
  finish
fi

echo "== tunnel and firewall"
if docker compose exec -T wireguard hs-firewall check >/dev/null 2>&1; then ok "firewall rules are loaded"; else problem "firewall rules are NOT in place"; fi
wg_mode="$(docker compose exec -T wireguard cat /run/homeshield/mode 2>/dev/null)"
case "$wg_mode" in
  kernel) ok "WireGuard runs in the kernel" ;;
  userspace) note "WireGuard runs in userspace (works, but slower). On Linux, load the kernel module: sudo modprobe wireguard, then restart the stack" ;;
  *) problem "could not read the WireGuard mode" ;;
esac
peers="$(docker compose exec -T wireguard hs-peer list 2>/dev/null | tail -n +3)"
if [[ -n "$peers" ]]; then
  ok "peers:"
  printf '%s\n' "$peers" | sed 's/^/           /'
else
  note "no peers yet. Add one with: scripts/add-peer.sh phone"
fi

echo "== what is listening inside the server"
# Everything must listen on the tunnel address (10.8.0.1) or on loopback.
# The one exception is WireGuard itself, on every address.
listeners="$(docker compose exec -T wireguard netstat -ltnu 2>/dev/null | awk '$1 == "tcp" || $1 == "udp" { print $1, $4 }')"
while read -r proto address; do
  [[ -z "$proto" ]] && continue
  case "$proto $address" in
    "udp 0.0.0.0:51820" | "udp :::51820") ok "$proto $address (WireGuard)" ;;
    *" 10.8.0.1:"*) ok "$proto $address (tunnel only)" ;;
    *" 127."*) ok "$proto $address (loopback only)" ;;
    *) problem "$proto $address listens beyond the tunnel address. The firewall still blocks it from outside, but nothing should listen there" ;;
  esac
done <<<"$listeners"

echo "== DNS"
resolve() {
  docker compose exec -T adguard nslookup -type=a "$1" 10.8.0.1 2>/dev/null |
    awk '/^Name:/ { found = 1 } found && /^Address/ { print $NF; exit }'
}
if [[ -z "$adguard_up" ]]; then
  problem "AdGuard Home is not up, so DNS was not checked"
elif [[ -n "$local_only" ]]; then
  note "DNS lookups skipped (--local)"
else
  answer="$(resolve example.com)"
  if [[ -n "$answer" && "$answer" != 0.0.0.0 ]]; then ok "example.com resolves through the upstream ($answer)"; else problem "example.com does not resolve. Check the server's internet connection and the upstream in AdGuard Home"; fi
  answer="$(resolve doubleclick.net)"
  if [[ "$answer" == 0.0.0.0 ]]; then ok "an ad domain (doubleclick.net) is blocked"; else problem "doubleclick.net is not blocked (got \"$answer\"). The blocklist may not have downloaded yet; try again in a minute"; fi
fi

echo "== alerts"
# An alert is stored first and pushed second. One that stays "waiting" means
# the API cannot hand it to ntfy.
alert_rows="$(docker compose exec -T api homeshield-api admin alerts 2>/dev/null || true)"
if [[ "$alert_rows" != RAISED* ]]; then
  problem "could not read the alert history from the API; see: docker compose logs api"
else
  waiting="$(grep -c ' waiting (' <<<"$alert_rows" || true)"
  if [[ "$waiting" -eq 0 ]]; then
    ok "no alert is waiting to be pushed"
  else
    problem "$waiting alert(s) are stored but not pushed yet. If this stays so for a minute, see: docker compose logs ntfy api"
  fi
fi

echo "== disk"
free_percent="$(df -P . | awk 'NR == 2 { gsub("%", "", $5); print 100 - $5 }')"
if [[ "${free_percent:-0}" -ge 15 ]]; then ok "$free_percent% of the disk is free"; else problem "only ${free_percent:-?}% of the disk is free"; fi

finish
