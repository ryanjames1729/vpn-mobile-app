#!/usr/bin/env bash
# Integration test for the tunnel, its firewall, DNS, the API and alerts. Builds the
# real images, puts the wireguard container between fake "internet", "clients"
# and "lan" networks (see compose.test.yaml), and checks docs/ARCHITECTURE.md
# section 2.3 from both sides: a client inside the tunnel and a scanner
# outside it. AdGuard Home is the real one, with a fake upstream and blocklist.
# The API is the real one, driven by the hsctl test client through the tunnel.
# ntfy is the real one: alerts are read from its topic the way the phone's
# ntfy app reads them, through the tunnel, over TLS, with the owner's password.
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
# ntfy: throwaway credentials. The token is in ntfy's format (tk_ and 29 more).
NTFY_PASSWORD=test-only-ntfy-password
NTFY_TOKEN=tk_testonlytestonlytestonlytesto
export HS_NTFY_OWNER_PASSWORD="$NTFY_PASSWORD"
export HS_NTFY_PUBLISH_TOKEN="$NTFY_TOKEN"
# A device that says nothing for 20 seconds counts as silent, so the test
# does not have to wait 12 hours for a missed-check-in alert.
export HS_MISSED_CHECKIN_SECONDS=20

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
    echo "--- api container log ---"
    docker compose logs --no-color --tail 40 api 2>/dev/null || true
    echo "--- ntfy container log ---"
    docker compose logs --no-color --tail 40 ntfy-seed ntfy 2>/dev/null || true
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
expect_reply "tunnel client reaches the API (port 8443)" "200" "$(http_status client1 -k https://$SERVER_TUNNEL:8443/healthz)"
expect_reply "tunnel client reaches ntfy (port 2586)" "200" "$(http_status client1 -k https://$SERVER_TUNNEL:2586/v1/health)"
must_work "tunnel client reaches DNS over TCP (port 53)" tcp_open client1 $SERVER_TUNNEL 53
must_work "tunnel client reaches the AdGuard admin port (3000)" tcp_open client1 $SERVER_TUNNEL 3000
expect_silence "tunnel client cannot reach a TCP port that is not listed (9999)" "$(tcp_reply client1 $SERVER_TUNNEL 9999)"
expect_silence "tunnel client cannot reach ntfy's internal port (2587), even if something listened there" "$(tcp_reply client1 $SERVER_TUNNEL 2587)"
expect_reply "a listener is really there on 2587 (reached from the server itself)" "tcp-2587" "$(tcp_reply services $SERVER_TUNNEL 2587)"
expect_silence "tunnel client cannot reach a UDP port that is not listed (9999)" "$(udp_reply client1 $SERVER_TUNNEL 9999)"
expect_reply "the unlisted listeners are really there (reached from the server itself)" "tcp-9999" "$(tcp_reply services 127.0.0.1 9999)"
expect_silence "tunnel client cannot reach services on the server's public address" "$(tcp_reply client1 $SERVER_ON_INTERNET 2586)"
expect_reply "a listener is really there on that address (reached from the server itself)" "tcp-2586" "$(tcp_reply services $SERVER_ON_INTERNET 2586)"
must_fail "AdGuard does not listen on the server's public address" tcp_open client1 $SERVER_ON_INTERNET 53
# Asked from inside the server itself, where no firewall rule is in the way:
# this shows which addresses the API is bound to.
must_work "the API listens on the tunnel address" tcp_open services $SERVER_TUNNEL 8443
must_fail "the API does not listen on the server's public addresses" tcp_open services $SERVER_PUBLIC 8443
must_fail "the API does not listen on the server's internet-side address" tcp_open services $SERVER_ON_INTERNET 8443
must_work "ntfy's plain port answers on loopback, for the API" inside services curl -sf -m 5 -o /dev/null http://127.0.0.1:2587/v1/health
must_work "ntfy listens on loopback and the tunnel address, and nowhere else" \
  bash -c 'docker compose logs --no-color ntfy 2>&1 | grep -q "Listening on 127\.0\.0\.1:2587\[http\] 10\.8\.0\.1:2586\[https\]"'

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


echo "== API through the tunnel"
api_as_phone() { # api_as_phone <hsctl arguments...>
  inside hsctl hsctl "$@"
}
link="$(scripts/enroll.sh phone --link-only)"
token="$(printf '%s' "$link" | sed -n 's/.*[?&]t=\([^&]*\).*/\1/p')"
if [[ "$link" == "homeshield://enroll?"* && ${#token} -eq 43 ]]; then ok "enroll.sh prints an enrollment link"; else bad "enroll.sh prints an enrollment link"; fi
qr_output="$(scripts/enroll.sh qr-check || true)"
if grep -q "█" <<<"$qr_output" && grep -Eq '^Server fingerprint: [0-9A-F]{4}(-[0-9A-F]{4}){3}$' <<<"$qr_output"; then
  ok "enroll.sh shows the link as a QR code with the fingerprint"
else
  bad "enroll.sh shows the link as a QR code with the fingerprint"
fi
must_fail "enroll.sh refuses a device name with odd characters" scripts/enroll.sh 'bad name;x' --link-only
must_work "the phone enrolls through the tunnel" api_as_phone enroll -state /state/phone -link "$link"
must_fail "the same enrollment link does not work twice" api_as_phone enroll -state /state/second -link "$link"
must_work "the phone checks in with a signed report" api_as_phone checkin -state /state/phone -score 86
must_work "a replayed check-in is refused" api_as_phone checkin -state /state/phone -replay
must_work "a check-in whose body was changed after signing is refused" api_as_phone checkin -state /state/phone -tamper
must_work "a check-in with a timestamp 10 minutes old is refused" api_as_phone checkin -state /state/phone -skew -600
devices="$(scripts/admin.sh devices)"
device_id="$(awk '$2 == "phone" { print $1 }' <<<"$devices")"
if [[ ${#device_id} -eq 32 ]] && grep -Eq "^$device_id +phone +active .* 10\.8\.0\.2 .* 100$" <<<"$devices"; then
  ok "the server lists the device with its tunnel address and latest score"
else
  bad "the server lists the device with its tunnel address and latest score (got: $devices)"
fi
# Another app on the phone, or another peer, sending rubbish must not be able
# to stop the phone's own check-ins. 40 unsigned requests from the phone's
# address use up that address's allowance of counted failures.
# shellcheck disable=SC2016 # this small script runs inside the container
junk="$(inside client1 sh -c 'for i in $(seq 1 40); do curl -sk -m 5 -o /dev/null -w "%{http_code}\n" -X POST -d x https://10.8.0.1:8443/v1/checkin; done | sort | uniq -c | tr -s " \n" " "')"
if [[ "$junk" == *" 401 "* && "$junk" == *" 429 "* ]]; then ok "rubbish from the phone's address is refused, then rate-limited"; else bad "rubbish from the phone's address is refused, then rate-limited (got:$junk)"; fi
must_work "the phone's signed check-in still gets through while rubbish is being limited" api_as_phone checkin -state /state/phone -score 100
failures="$(scripts/admin.sh failures)"
for reason in token_reused replayed_nonce bad_signature stale_timestamp; do
  if grep -q " $reason " <<<"$failures"; then ok "the refused request is counted ($reason)"; else bad "the refused request is counted ($reason)"; fi
done
must_fail "the enrollment token is not stored on the server" inside api grep -rqF -- "$token" /data /tls /tmp
must_fail "the enrollment token is not in the API's log" bash -c "docker compose logs --no-color api 2>&1 | grep -qF -- '$token'"
must_fail "the API's log holds no report contents" bash -c 'docker compose logs --no-color api 2>&1 | grep -q "usb_debugging\|security_patch"'
# shellcheck disable=SC2016 # this small script runs inside the container
process="$(inside api sh -c 'for p in /proc/[0-9]*; do [ "$(cat "$p/comm" 2>/dev/null)" = homeshield-api ] && grep -E "^(Uid|CapEff):" "$p/status"; done; true' | tr -s '[:space:]' ' ')"
expect_reply "the API runs as an unprivileged user with no capabilities" "Uid: 65534 65534 65534 65534 CapEff: 0000000000000000 " "$process"
expect_reply "the API's private key is readable by its owner only" "600" "$(inside api stat -c '%a' /tls/server.key)"
expect_reply "plain HTTP to the API port gets no API answer" "400" "$(http_status client1 http://$SERVER_TUNNEL:8443/healthz)"
must_fail "TLS 1.2 is refused" inside client1 curl -sk -m 5 --tls-max 1.2 -o /dev/null https://$SERVER_TUNNEL:8443/healthz
must_work "TLS 1.3 is accepted" inside client1 curl -sk -m 5 --tlsv1.3 -o /dev/null https://$SERVER_TUNNEL:8443/healthz

pin_before="$(scripts/admin.sh pin)"
docker compose restart --timeout 5 api >/dev/null 2>&1
docker compose up --detach --wait api >/dev/null 2>&1
expect_reply "the certificate is the same after the API restarts" "$pin_before" "$(scripts/admin.sh pin)"
must_work "the device is still enrolled after the API restarts" api_as_phone checkin -state /state/phone -score 90

echo "== alerts"
# Reading the alert topic as the phone's ntfy app does: through the tunnel,
# over TLS, accepting only the server's own key, with the owner's password.
pin="$(scripts/admin.sh pin | sed -n 's/^pin: //p')"
curl_pin="sha256//$(printf '%s' "$pin" | tr '_-' '/+')="
ntfy_url="https://$SERVER_TUNNEL:2586"
topic() {
  inside client1 curl -s -m 10 -k --pinnedpubkey "$curl_pin" -u "owner:$NTFY_PASSWORD" "$ntfy_url/hs-alerts/json?poll=1" 2>/dev/null || true
}
# True once a message matching the pattern is on the topic. One message is
# one line of JSON: ..."title":"...","message":"...","priority":N,...
on_topic() { # on_topic <seconds to wait> <grep -E pattern>
  local deadline=$((SECONDS + $1))
  while ((SECONDS < deadline)); do
    if grep -Eq -- "$2" <<<"$(topic)"; then return 0; fi
    sleep 2
  done
  return 1
}
ntfy_status() { # ntfy_status <curl arguments...>
  http_status client1 -k --pinnedpubkey "$curl_pin" "$@"
}

expect_reply "ntfy serves the key the phone has pinned for the API" "200" "$(ntfy_status "$ntfy_url/v1/health")"
expect_reply "a client pinned to another key refuses ntfy" "000" \
  "$(http_status client1 -k --pinnedpubkey "sha256//AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=" "$ntfy_url/v1/health")"
if grep -Eq '^certificate sha256: ([0-9A-F]{2}:){31}[0-9A-F]{2}$' <<<"$(scripts/admin.sh pin)"; then
  ok "admin.sh pin prints the certificate fingerprint the ntfy app shows"
else
  bad "admin.sh pin prints the certificate fingerprint the ntfy app shows"
fi

expect_reply "the owner can read the alert topic" "200" "$(ntfy_status -u "owner:$NTFY_PASSWORD" "$ntfy_url/hs-alerts/json?poll=1")"
expect_reply "reading the topic without a password is refused" "403" "$(ntfy_status "$ntfy_url/hs-alerts/json?poll=1")"
expect_reply "reading the topic with a wrong password is refused" "401" "$(ntfy_status -u "owner:wrong-password" "$ntfy_url/hs-alerts/json?poll=1")"
expect_reply "the owner cannot publish to the topic" "403" "$(ntfy_status -u "owner:$NTFY_PASSWORD" -d forged "$ntfy_url/hs-alerts")"
expect_reply "nobody can publish without credentials" "403" "$(ntfy_status -d forged "$ntfy_url/hs-alerts")"
expect_reply "the owner cannot read any other topic" "403" "$(ntfy_status -u "owner:$NTFY_PASSWORD" "$ntfy_url/other/json?poll=1")"
expect_reply "the API's token cannot read the topic" "403" "$(ntfy_status -H "Authorization: Bearer $NTFY_TOKEN" "$ntfy_url/hs-alerts/json?poll=1")"
expect_reply "the API's token cannot publish to any other topic" "403" "$(ntfy_status -H "Authorization: Bearer $NTFY_TOKEN" -d x "$ntfy_url/other")"
expect_reply "nothing forged reached the topic" "0" "$(topic | grep -c forged || true)"

if on_topic 20 '"title":"Device enrolled: phone","message":"A device named phone enrolled from 10\.8\.0\.2 at '; then
  ok "enrolling raised an alert that names the device and its tunnel address"
else
  bad "enrolling raised an alert that names the device and its tunnel address"
fi

# A healthy report, then one where the lock screen is gone and an app with
# accessibility access has appeared.
must_work "the phone sends a healthy report" \
  api_as_phone checkin -state /state/phone -score 100 -items screen_lock=pass:critical,usb_debugging=pass:high
degraded=(checkin -state /state/phone -score 55 -items "screen_lock=fail:critical,usb_debugging=pass:high" -risky com.example.spy=accessibility)
must_work "the phone sends a degraded report" api_as_phone "${degraded[@]}"
if on_topic 20 '"title":"phone: screen_lock now fails","message":"[^"]*Score: 55, was 100\.","priority":5'; then
  ok "the failed critical check arrives on the topic as an urgent alert"
else
  bad "the failed critical check arrives on the topic as an urgent alert"
fi
if on_topic 20 '"title":"phone: an app to review","message":"com\.example\.spy \(new, from sideload\) has: accessibility","priority":4'; then
  ok "the new app with accessibility access arrives on the topic"
else
  bad "the new app with accessibility access arrives on the topic"
fi
must_work "the phone sends the same degraded report again" api_as_phone "${degraded[@]}"
sleep 3
expect_reply "the alert is sent once, not once per check-in" "1" "$(topic | grep -c '"title":"phone: screen_lock now fails"' || true)"
expect_reply "the app alert is sent once too" "1" "$(topic | grep -c '"title":"phone: an app to review"' || true)"
must_work "the phone sends a healthy report again" \
  api_as_phone checkin -state /state/phone -score 100 -items screen_lock=pass:critical,usb_debugging=pass:high
if on_topic 20 '"title":"phone: screen_lock recovered","message":"[^"]*","priority":2'; then
  ok "the recovery arrives as a low-priority note"
else
  bad "the recovery arrives as a low-priority note"
fi

# A second device enrolls and then says nothing.
quiet_link="$(scripts/enroll.sh quiet --link-only)"
must_work "a second device enrolls" api_as_phone enroll -state /state/quiet -link "$quiet_link"
if on_topic 90 '"title":"quiet: no check-in for [0-9]+ seconds","message":"quiet enrolled at [^"]* and has not reported since\.'; then
  ok "a device that stays silent raises a missed-check-in alert"
else
  bad "a device that stays silent raises a missed-check-in alert"
fi
sleep 6
expect_reply "the missed-check-in alert is raised once, not on every pass of the watchdog" "1" "$(topic | grep -c '"title":"quiet: no check-in for' || true)"
must_work "the silent device reports" api_as_phone checkin -state /state/quiet -score 100
if on_topic 20 '"title":"quiet is back online"'; then ok "its return arrives as a note"; else bad "its return arrives as a note"; fi

# ntfy lets someone who knows the owner's password create an access token.
# Such a token must not outlive a restart of ntfy, or changing the password
# would not shut out whoever knew the old one.
minted="$(inside client1 curl -s -m 10 -k --pinnedpubkey "$curl_pin" -u "owner:$NTFY_PASSWORD" -X POST "$ntfy_url/v1/account/token" | sed -n 's/.*"token":"\(tk_[a-z0-9]*\)".*/\1/p')"
expect_reply "a token created with the owner's password works at first" "200" \
  "$(ntfy_status -H "Authorization: Bearer $minted" "$ntfy_url/hs-alerts/json?poll=1")"

# An alert is stored first and pushed second: with ntfy down it waits.
docker compose stop --timeout 2 ntfy >/dev/null 2>&1
must_work "with ntfy stopped, a test alert is still stored" scripts/admin.sh test-alert
waiting=""
for _ in $(seq 1 15); do
  if grep "homeshield test alert" <<<"$(scripts/admin.sh alerts)" | grep 'waiting ([1-9]' >/dev/null; then
    waiting=1
    break
  fi
  sleep 2
done
if [[ -n "$waiting" ]]; then ok "it is tried, fails, and stays waiting"; else bad "it is tried, fails, and stays waiting"; fi
docker compose up --detach --wait ntfy >/dev/null 2>&1
if on_topic 40 '"title":"homeshield test alert"'; then ok "it is pushed once ntfy is back"; else bad "it is pushed once ntfy is back"; fi
sleep 1
must_fail "nothing is left waiting" bash -c 'scripts/admin.sh alerts | grep -q "waiting ("'
expect_reply "the token created earlier stopped working when ntfy restarted" "401" \
  "$(ntfy_status -H "Authorization: Bearer $minted" "$ntfy_url/hs-alerts/json?poll=1")"
expect_reply "the owner's password still works after the restart" "200" "$(ntfy_status -u "owner:$NTFY_PASSWORD" "$ntfy_url/hs-alerts/json?poll=1")"
expect_reply "the owner cannot change the password through ntfy" "409" \
  "$(ntfy_status -u "owner:$NTFY_PASSWORD" -X POST -d "{\"password\":\"$NTFY_PASSWORD\",\"new_password\":\"changed-by-a-thief\"}" "$ntfy_url/v1/account/password")"
expect_reply "nobody can create an account" "400" \
  "$(ntfy_status -X POST -d '{"username":"intruder","password":"intruder-password"}' "$ntfy_url/v1/account")"
must_work "the alert history shows the open and the ended alerts" \
  bash -c 'scripts/admin.sh alerts | grep -Eq "posture_drop +5 .* ended .* phone: screen_lock now fails"'

# shellcheck disable=SC2016 # this small script runs inside the container
process="$(inside ntfy sh -c 'for p in /proc/[0-9]*; do [ "$(cat "$p/comm" 2>/dev/null)" = ntfy ] && grep -E "^(Uid|CapEff):" "$p/status"; done; true' | tr -s '[:space:]' ' ')"
expect_reply "ntfy runs as an unprivileged user with no capabilities" "Uid: 65534 65534 65534 65534 CapEff: 0000000000000000 " "$process"
must_work "ntfy's configuration denies by default" inside ntfy grep -q '^auth-default-access: "deny-all"$' /etc/ntfy/server.yml
must_fail "ntfy forwards nothing to an upstream server" inside ntfy grep -q '^upstream-base-url' /etc/ntfy/server.yml
must_fail "the owner's password is not stored in ntfy's files" inside ntfy grep -rqF -- "$NTFY_PASSWORD" /etc/ntfy /var/lib/ntfy /run/ntfy
must_fail "the publish token is not in the API's log" bash -c "docker compose logs --no-color api 2>&1 | grep -qF -- '$NTFY_TOKEN'"
must_fail "the API's log holds no alert text" bash -c 'docker compose logs --no-color api 2>&1 | grep -q "screen_lock\|com\.example\.spy"'
must_work "the API's log does say that alerts were pushed" bash -c 'docker compose logs --no-color api 2>&1 | grep -q "pushed alerts"'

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
expect_reply "outside cannot reach the API on the public address" "000" "$(http_status scanner -k https://$SERVER_PUBLIC:8443/healthz)"
expect_silence "outside cannot reach port 2586 on the public address, even with a listener there" "$(tcp_reply scanner $SERVER_PUBLIC 2586)"
expect_reply "that listener is really there (reached from the server itself)" "tcp-2586" "$(tcp_reply services $SERVER_PUBLIC 2586)"
inside scanner ip route add 10.8.0.0/24 via $SERVER_PUBLIC
must_fail "outside cannot open the API port on the tunnel address, even with a route to it" tcp_open scanner $SERVER_TUNNEL 8443
expect_reply "outside cannot reach the API on the tunnel address, even with a route to it" "000" "$(http_status scanner -k https://$SERVER_TUNNEL:8443/healthz)"
must_fail "outside cannot open the ntfy port on the tunnel address, even with a route to it" tcp_open scanner $SERVER_TUNNEL 2586
expect_reply "outside cannot read the alert topic, even with a route and the password" "000" \
  "$(http_status scanner -k -u "owner:$NTFY_PASSWORD" "https://$SERVER_TUNNEL:2586/hs-alerts/json?poll=1")"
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

echo "== revoking a device"
must_work "revoking the device succeeds" scripts/admin.sh revoke "$device_id"
must_fail "a revoked device's check-in is refused" api_as_phone checkin -state /state/phone -score 90
must_work "the server shows the device as revoked" bash -c "scripts/admin.sh devices | grep -Eq '^$device_id +phone +revoked '"
if on_topic 30 '"title":"Device revoked: phone"'; then ok "revoking is announced on the alert topic"; else bad "revoking is announced on the alert topic"; fi
must_work "the API still answers its health check" api_as_phone health -state /state/phone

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
api_back=""
for _ in $(seq 1 45); do
  if api_as_phone health -state /state/phone >/dev/null 2>&1; then
    api_back=1
    break
  fi
  sleep 2
done
if [[ -n "$api_back" ]]; then ok "the API answers through the tunnel again after the restart"; else bad "the API answers through the tunnel again after the restart"; fi
must_work "it was the guard that restarted the API" bash -c 'docker compose logs --no-color api 2>&1 | grep -q "network was replaced"'
must_work "the API kept its devices across the restart" bash -c "scripts/admin.sh devices | grep -q '^$device_id '"
ntfy_back=""
for _ in $(seq 1 45); do
  if [[ "$(ntfy_status "$ntfy_url/v1/health")" == 200 ]]; then
    ntfy_back=1
    break
  fi
  sleep 2
done
if [[ -n "$ntfy_back" ]]; then ok "ntfy answers through the tunnel again after the restart"; else bad "ntfy answers through the tunnel again after the restart"; fi
must_work "it was the guard that restarted ntfy" bash -c 'docker compose logs --no-color ntfy 2>&1 | grep -q "network was replaced"'
# And the path from the API to ntfy works on the new network: a new alert arrives.
quiet_id="$(scripts/admin.sh devices | awk '$2 == "quiet" { print $1 }')"
must_work "revoking the second device succeeds" scripts/admin.sh revoke "$quiet_id"
if on_topic 60 '"title":"Device revoked: quiet"'; then ok "alerts are pushed again after the restart"; else bad "alerts are pushed again after the restart"; fi

echo
echo "$passed passed, $failed failed (WireGuard mode: $mode)"
[[ $failed -eq 0 ]]
