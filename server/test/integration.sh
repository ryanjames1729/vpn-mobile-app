#!/usr/bin/env bash
# Integration test for the tunnel, its firewall and DNS. Builds the real
# images, puts the wireguard container between fake "internet", "clients" and
# "lan" networks (see compose.test.yaml), and checks docs/ARCHITECTURE.md
# section 2.3 from both sides: a client inside the tunnel and a scanner
# outside it. AdGuard Home is the real one, with a fake upstream and blocklist.
#
# Every "must fail" check has a matching "must work" check against the same
# target, so a pass cannot come from the target simply being down.
#
# Usage: integration.sh [kernel|userspace|any]
#   kernel     fail unless the server uses the kernel's WireGuard
#   userspace  force the userspace fallback on server and clients
#   any        use whichever the host supports (default)
#
# Needs Docker with the compose plugin. Leaves nothing behind.
# Set HS_TEST_SKIP_BUILD=1 to use images that are already built.
set -euo pipefail

want_mode="${1:-any}"
case "$want_mode" in
  kernel | any) export HS_WG_USERSPACE=auto ;;
  userspace) export HS_WG_USERSPACE=1 ;;
  *) echo "usage: integration.sh [kernel|userspace|any]" >&2; exit 2 ;;
esac

cd "$(dirname "${BASH_SOURCE[0]}")/.."
export COMPOSE_FILE=compose.yaml:test/compose.test.yaml
export COMPOSE_PROJECT_NAME=homeshield-test
export HS_PUBLIC_ENDPOINT=198.18.1.2
export HS_WG_PORT=51820
# AdGuard Home: a throwaway password, and a fake upstream and blocklist.
ADMIN_PASSWORD=test-only-admin-password
export HS_ADGUARD_PASSWORD="$ADMIN_PASSWORD"
export HS_RETENTION_DAYS=45
export HS_DNS_UPSTREAM=198.18.0.10
export HS_DNS_BOOTSTRAP=198.18.0.10
export HS_DNS_FALLBACK=
export HS_DNS_BLOCKLIST_URL=http://198.18.0.10:8081/blocklist.txt

SERVER_PUBLIC=198.18.1.2
SERVER_TUNNEL=10.8.0.1
INTERNET=198.18.0.10
SERVER_ON_INTERNET=198.18.0.2
LAN=10.99.0.10
SCANNER=198.18.1.20
# Addresses outside every Docker network, for the routing check further down.
FAR_TARGET=203.0.113.10
FAR_SCANNER=203.0.113.20

passed=0
failed=0
work="$(mktemp -d)"

cleanup() {
  status=$?
  if [[ $status -ne 0 || $failed -ne 0 ]]; then
    echo "--- wireguard container log ---"
    docker compose logs --no-color --tail 40 wireguard 2>/dev/null || true
    echo "--- adguard container log ---"
    docker compose logs --no-color --tail 40 adguard-seed adguard 2>/dev/null || true
  fi
  docker compose down --volumes --remove-orphans --timeout 2 >/dev/null 2>&1 || true
  rm -rf "$work"
}
trap cleanup EXIT

inside() { # inside <service> <command...>
  local service="$1"
  shift
  docker compose exec -T "$service" "$@"
}

ok() {
  passed=$((passed + 1))
  echo "ok    $1"
}

bad() {
  failed=$((failed + 1))
  echo "FAIL  $1"
}

must_work() { # must_work <description> <command...>
  local what="$1"
  shift
  if "$@" >/dev/null 2>&1; then ok "$what"; else bad "$what"; fi
}

must_fail() {
  local what="$1"
  shift
  if "$@" >/dev/null 2>&1; then bad "$what"; else ok "$what"; fi
}

# What a TCP listener answers, or nothing if the connection is refused or dropped.
tcp_reply() { # tcp_reply <service> <host> <port>
  inside "$1" ncat --recv-only -w 3 "$2" "$3" 2>/dev/null || true
}

# True if a TCP connection to host:port can be opened.
tcp_open() { # tcp_open <service> <host> <port>
  inside "$1" ncat -z -w 3 "$2" "$3" >/dev/null 2>&1
}

# The answer AdGuard Home (or another resolver) gives, one value per line.
dns_answer() { # dns_answer <service> <resolver> <name> [type] [extra dig options...]
  local service="$1" resolver="$2" name="$3" type="${4:-A}"
  shift 3
  shift || true
  inside "$service" dig +short +time=2 +tries=1 "$@" "@$resolver" "$name" "$type" 2>/dev/null | grep -v '^;' || true
}

# HTTP status code, or 000 if there was no answer.
http_status() { # http_status <service> <curl arguments...>
  local service="$1"
  shift
  inside "$service" curl -s -o /dev/null -m 5 -w '%{http_code}' "$@" 2>/dev/null || true
}

udp_reply() {
  inside "$1" sh -c "{ echo probe; sleep 2; } | ncat -u -w 3 '$2' '$3' 2>/dev/null | head -n 1" || true
}

expect_reply() { # expect_reply <description> <expected> <actual>
  if [[ "$3" == "$2" ]]; then ok "$1"; else bad "$1 (expected \"$2\", got \"$3\")"; fi
}

expect_silence() { # expect_silence <description> <actual>
  if [[ -z "$2" ]]; then ok "$1"; else bad "$1 (got \"$2\")"; fi
}

echo "== build and start"
docker compose down --volumes --remove-orphans --timeout 2 >/dev/null 2>&1 || true
if [[ -z "${HS_TEST_SKIP_BUILD:-}" ]]; then
  docker compose --progress quiet build
fi
docker compose --progress quiet up --detach --wait

mode="$(inside wireguard cat /run/homeshield/mode)"
echo "server WireGuard mode: $mode"
if [[ "$want_mode" != any && "$mode" != "$want_mode" ]]; then
  bad "server runs in $want_mode mode (it runs in $mode mode)"
else
  ok "server is healthy in $mode mode"
fi

echo "== only the WireGuard port is published"
published="$(docker compose ps --format '{{.Service}} {{.Ports}}' | grep -o '[0-9.:\[\]]*->[0-9]*/[a-z]*' | sed 's/.*->//' | sort -u | tr '\n' ' ')"
expect_reply "the only published port is 51820/udp" "51820/udp " "$published"

echo "== peers"
(umask 077; scripts/add-peer.sh phone --config-only >"$work/phone.conf")
(umask 077; scripts/add-peer.sh laptop --config-only >"$work/laptop.conf")
must_work "add-peer prints a client configuration" grep -q '^PrivateKey = ' "$work/phone.conf"
expect_reply "first peer gets 10.8.0.2" "Address = 10.8.0.2/32" "$(grep '^Address' "$work/phone.conf")"
expect_reply "second peer gets 10.8.0.3" "Address = 10.8.0.3/32" "$(grep '^Address' "$work/laptop.conf")"
must_fail "a duplicate peer name is refused" scripts/add-peer.sh phone --config-only
must_fail "a peer name with odd characters is refused" scripts/add-peer.sh 'bad name;x' --config-only
must_work "QR output works" bash -c 'scripts/add-peer.sh qr-check --qr-only | grep -q "█"'
must_work "the QR-check peer is removed again" scripts/remove-peer.sh qr-check

phone_key="$(sed -n 's/^PrivateKey = //p' "$work/phone.conf")"
must_fail "the peer's private key is not stored on the server" \
  inside wireguard grep -rqF -- "$phone_key" /etc/wireguard /run /tmp

echo "== before the tunnel is up"
expect_silence "client cannot reach the internet target without the tunnel" "$(tcp_reply client1 $INTERNET 8080)"

echo "== tunnel"
inside client1 client-up 10.8.0.0/24 198.18.0.0/24 10.99.0.0/24 203.0.113.0/24 <"$work/phone.conf"
inside client2 client-up 10.8.0.0/24 198.18.0.0/24 10.99.0.0/24 203.0.113.0/24 <"$work/laptop.conf"
must_work "phone reaches the server through the tunnel" inside client1 ping -c 2 -W 3 $SERVER_TUNNEL
must_work "laptop reaches the server through the tunnel" inside client2 ping -c 2 -W 3 $SERVER_TUNNEL
handshake="$(inside client1 wg show wg0 latest-handshakes | awk '{ print $2 }')"
if [[ "${handshake:-0}" -gt 0 ]]; then ok "handshake completed"; else bad "handshake completed"; fi

echo "== services inside the tunnel"
for port in 8443 2586; do
  expect_reply "tunnel client reaches TCP $port on the server" "tcp-$port" "$(tcp_reply client1 $SERVER_TUNNEL $port)"
done
must_work "tunnel client reaches DNS over TCP (port 53)" tcp_open client1 $SERVER_TUNNEL 53
must_work "tunnel client reaches the AdGuard admin port (3000)" tcp_open client1 $SERVER_TUNNEL 3000
expect_silence "tunnel client cannot reach a TCP port that is not listed (9999)" "$(tcp_reply client1 $SERVER_TUNNEL 9999)"
expect_silence "tunnel client cannot reach ntfy's internal port (2587)" "$(tcp_reply client1 $SERVER_TUNNEL 2587)"
expect_silence "tunnel client cannot reach a UDP port that is not listed (9999)" "$(udp_reply client1 $SERVER_TUNNEL 9999)"
expect_reply "the unlisted listeners are really there (reached from the server itself)" "tcp-9999" "$(tcp_reply services 127.0.0.1 9999)"
expect_silence "tunnel client cannot reach services on the server's public address" "$(tcp_reply client1 $SERVER_ON_INTERNET 8443)"
must_fail "AdGuard does not listen on the server's public address" tcp_open client1 $SERVER_ON_INTERNET 53

echo "== DNS through the tunnel"
expect_reply "a normal name resolves through AdGuard" "203.0.113.80" "$(dns_answer client1 $SERVER_TUNNEL normal.example.test)"
expect_reply "DNS over TCP works too" "203.0.113.80" "$(dns_answer client1 $SERVER_TUNNEL normal.example.test A +tcp)"
expect_reply "the upstream would answer the ad domain (asked directly, from the server)" "203.0.113.81" "$(dns_answer services $INTERNET ads.example.test)"
# AdGuard downloads its blocklist shortly after its first start.
blocked=""
for _ in $(seq 1 45); do
  blocked="$(dns_answer client1 $SERVER_TUNNEL ads.example.test)"
  [[ "$blocked" == "0.0.0.0" ]] && break
  sleep 2
done
expect_reply "a domain on the blocklist gets a blocked answer" "0.0.0.0" "$blocked"
expect_reply "the upstream has an IPv6 address for a name (asked directly)" "2001:db8::82" "$(dns_answer services $INTERNET six.example.test AAAA)"
expect_reply "AdGuard answers that name's IPv4 address" "203.0.113.82" "$(dns_answer client1 $SERVER_TUNNEL six.example.test)"
expect_silence "AdGuard does not hand out IPv6 addresses" "$(dns_answer client1 $SERVER_TUNNEL six.example.test AAAA)"

echo "== AdGuard admin page"
expect_reply "the login page loads from inside the tunnel" "200" "$(http_status client1 http://$SERVER_TUNNEL:3000/login.html)"
wizard="$(http_status client1 http://$SERVER_TUNNEL:3000/control/install/get_addresses)"
if [[ "$wizard" != 200 && "$wizard" != 000 ]]; then ok "the setup wizard is not running"; else bad "the setup wizard is not running (its API answered HTTP $wizard)"; fi
unauth="$(http_status client1 http://$SERVER_TUNNEL:3000/control/status)"
if [[ "$unauth" == 401 || "$unauth" == 403 ]]; then ok "the admin API refuses requests without a login"; else bad "the admin API refuses requests without a login (got HTTP $unauth)"; fi
expect_reply "the seeded password logs in" "200" \
  "$(http_status client1 -H 'Content-Type: application/json' -d "{\"name\":\"owner\",\"password\":\"$ADMIN_PASSWORD\"}" http://$SERVER_TUNNEL:3000/control/login)"
wrong="$(http_status client1 -H 'Content-Type: application/json' -d '{"name":"owner","password":"not-the-password"}' http://$SERVER_TUNNEL:3000/control/login)"
if [[ "$wrong" != 200 && "$wrong" != 000 ]]; then ok "a wrong password does not log in"; else bad "a wrong password does not log in (got HTTP $wrong)"; fi
# shellcheck disable=SC2016 # this small script runs inside the container
process="$(inside adguard sh -c 'for p in /proc/[0-9]*; do [ "$(cat "$p/comm" 2>/dev/null)" = AdGuardHome ] && grep -E "^(Uid|CapEff):" "$p/status"; done; true' | tr -s '[:space:]' ' ')"
expect_reply "AdGuard runs as an unprivileged user with no capabilities" "Uid: 65534 65534 65534 65534 CapEff: 0000000000000000 " "$process"
must_fail "AdGuard reports no problem with its file permissions" bash -c 'docker compose logs --no-color adguard 2>&1 | grep -q "unexpected permissions"'
must_fail "the admin password is not stored in readable form" \
  inside adguard grep -rqF -- "$ADMIN_PASSWORD" /opt/adguardhome/conf /opt/adguardhome/work
expect_reply "query log and statistics use the retention setting (45 days in this test)" "2" \
  "$(inside adguard grep -c '^  interval: 45d$' /opt/adguardhome/conf/AdGuardHome.yaml || true)"


echo "== internet through the tunnel"
expect_reply "tunnel client reaches the internet, source-NATed to the server" "from-$SERVER_ON_INTERNET" "$(tcp_reply client1 $INTERNET 8080)"

echo "== no path to private networks"
expect_reply "the LAN target is up (reached from the server itself)" "lan" "$(tcp_reply services $LAN 8080)"
expect_silence "tunnel client cannot reach the LAN target" "$(tcp_reply client1 $LAN 8080)"
must_fail "tunnel client cannot ping the LAN target" inside client1 ping -c 1 -W 2 $LAN

echo "== peers are isolated from each other"
must_fail "phone cannot ping laptop" inside client1 ping -c 1 -W 2 10.8.0.3
must_fail "laptop cannot ping phone" inside client2 ping -c 1 -W 2 10.8.0.2

echo "== from outside the tunnel"
open_tcp="$(inside scanner nmap -Pn -n -sT -p- --min-rate 3000 --max-retries 1 --open -oG - $SERVER_PUBLIC | grep -o '[0-9]*/open/tcp' | tr '\n' ' ' || true)"
expect_silence "a full TCP scan of the server finds no open port" "$open_tcp"
expect_silence "outside gets no DNS answer over UDP" "$(dns_answer scanner $SERVER_PUBLIC normal.example.test)"
expect_silence "outside gets no DNS answer over TCP" "$(dns_answer scanner $SERVER_PUBLIC normal.example.test A +tcp)"
expect_reply "outside cannot load the AdGuard admin page" "000" "$(http_status scanner http://$SERVER_PUBLIC:3000/login.html)"
expect_silence "outside cannot reach UDP 9999" "$(udp_reply scanner $SERVER_PUBLIC 9999)"
inside scanner ip route add 10.8.0.0/24 via $SERVER_PUBLIC
expect_silence "outside cannot reach the tunnel address, even with a route to it" "$(tcp_reply scanner $SERVER_TUNNEL 8443)"
expect_silence "outside gets no DNS answer from the tunnel address, even with a route to it" "$(dns_answer scanner $SERVER_TUNNEL normal.example.test)"
expect_reply "outside cannot load the admin page on the tunnel address, even with a route to it" "000" "$(http_status scanner http://$SERVER_TUNNEL:3000/login.html)"

# Can an outsider use the server as a router? Docker's own host rules block
# traffic between its networks when it is addressed to a container's Docker
# address, which would make this check pass whatever our firewall did. So both
# ends use an extra address Docker knows nothing about, with routes through
# the server in both directions. The only thing left in the way is our
# firewall. (Checked by removing the rule: this check then fails.)
inside internet ip addr add $FAR_TARGET/32 dev lo
inside internet ip route add $FAR_SCANNER/32 via $SERVER_ON_INTERNET
inside scanner ip addr add $FAR_SCANNER/32 dev lo
inside scanner ip route add $FAR_TARGET/32 via $SERVER_PUBLIC
inside wireguard ip route add $FAR_TARGET/32 via $INTERNET
inside wireguard ip route add $FAR_SCANNER/32 via $SCANNER
expect_reply "the far target is routable through the server (reached from the tunnel)" "from-$SERVER_ON_INTERNET" "$(tcp_reply client1 $FAR_TARGET 8080)"
expect_silence "outside cannot use the server as a router" \
  "$(inside scanner ncat --recv-only -w 3 -s $FAR_SCANNER $FAR_TARGET 8080 2>/dev/null || true)"
must_work "the tunnel still works after the scan" inside client1 ping -c 1 -W 3 $SERVER_TUNNEL

echo "== removing a peer"
must_work "remove-peer succeeds" scripts/remove-peer.sh laptop
must_fail "the removed peer can no longer reach the server" inside client2 ping -c 2 -W 2 $SERVER_TUNNEL
must_work "the other peer is unaffected" inside client1 ping -c 1 -W 3 $SERVER_TUNNEL
must_fail "list-peers no longer shows the removed peer" bash -c 'scripts/list-peers.sh | grep -q "^laptop "'
must_work "list-peers shows the remaining peer" bash -c 'scripts/list-peers.sh | grep -q "^phone  *10\.8\.0\.2 "'
must_fail "removing a peer that does not exist fails" scripts/remove-peer.sh laptop
(umask 077; scripts/add-peer.sh tablet --config-only >"$work/tablet.conf")
expect_reply "a new peer reuses the freed address" "Address = 10.8.0.3/32" "$(grep '^Address' "$work/tablet.conf")"

echo "== the server key survives a restart"
key_before="$(inside wireguard wg show wg0 public-key)"
docker compose restart --timeout 5 wireguard >/dev/null 2>&1
docker compose up --detach --wait wireguard >/dev/null 2>&1
expect_reply "same server public key after a restart" "$key_before" "$(inside wireguard wg show wg0 public-key)"
must_work "peers are restored after a restart" bash -c 'scripts/list-peers.sh | grep -q "^phone "'

echo "== the container does not stay up without its firewall"
inside wireguard nft delete table inet homeshield
must_fail "health check fails as soon as the firewall is gone" inside wireguard hs-health
recovered=""
for _ in $(seq 1 30); do
  sleep 2
  if inside wireguard hs-health >/dev/null 2>&1; then
    recovered=1
    break
  fi
done
if [[ -n "$recovered" ]]; then ok "the container restarted and loaded the firewall again"; else bad "the container restarted and loaded the firewall again"; fi
restarts="$(docker inspect --format '{{.RestartCount}}' "$(docker compose ps -q wireguard)")"
if [[ "$restarts" -ge 1 ]]; then ok "recovery was a restart, not rules left missing"; else bad "recovery was a restart, not rules left missing (restart count $restarts)"; fi

echo "== services follow the wireguard container onto its new network"
# The restart above gave the wireguard container a new network. AdGuard was
# attached to the old one; its guard must notice and restart it.
answer=""
for _ in $(seq 1 45); do
  answer="$(dns_answer client1 $SERVER_TUNNEL normal.example.test)"
  [[ "$answer" == "203.0.113.80" ]] && break
  sleep 2
done
expect_reply "DNS through the tunnel works again after the restart" "203.0.113.80" "$answer"
must_work "it was the guard that restarted AdGuard" bash -c 'docker compose logs --no-color adguard 2>&1 | grep -q "network was replaced"'
expect_reply "blocking still works after the restart" "0.0.0.0" "$(dns_answer client1 $SERVER_TUNNEL ads.example.test)"

echo
echo "$passed passed, $failed failed (WireGuard mode: $mode)"
[[ $failed -eq 0 ]]
