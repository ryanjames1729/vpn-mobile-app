#!/usr/bin/env bash
# Starts the stack the way a real server does: init.sh, then "docker compose
# up" with the default settings and no test overlay. Then asks AdGuard Home
# real questions, which go to the real upstream resolver over the internet.
#
# integration.sh proves the firewall and uses fakes for everything outside.
# This proves the defaults themselves: that a fresh checkout starts, that the
# encrypted upstream answers, and that the real blocklist downloads and blocks.
#
# Usage: defaults.sh [--offline]
#   --offline  skip the checks that need the internet
#
# Works on a copy of server/, so a real .env in the checkout is never touched.
# Needs UDP port 51820 free on this machine. Leaves nothing behind.
# Set HS_TEST_SKIP_BUILD=1 to use images that are already built.
set -euo pipefail

offline=""
[[ "${1:-}" == "--offline" ]] && offline=1

source_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
work="$(mktemp -d)"
cp -R "$source_dir" "$work/server"
rm -f "$work/server/.env"
cd "$work/server"
export COMPOSE_PROJECT_NAME=homeshield-defaults
unset COMPOSE_FILE

passed=0
failed=0

cleanup() {
  status=$?
  if [[ $status -ne 0 || $failed -ne 0 ]]; then
    echo "--- container logs ---"
    docker compose logs --no-color --tail 30 2>/dev/null || true
  fi
  docker compose down --volumes --remove-orphans --timeout 2 >/dev/null 2>&1 || true
  rm -rf "$work"
}
trap cleanup EXIT

ok() {
  passed=$((passed + 1))
  echo "ok    $1"
}

bad() {
  failed=$((failed + 1))
  echo "FAIL  $1"
}

check() { # check <description> <command...>
  local what="$1"
  shift
  if "$@" >/dev/null 2>&1; then ok "$what"; else bad "$what"; fi
}

# The first address AdGuard Home returns for a name, asked from inside the
# shared network. Empty if there is no answer.
resolve() {
  docker compose exec -T adguard nslookup -type=a "$1" 10.8.0.1 2>/dev/null |
    awk '/^Name:/ { found = 1 } found && /^Address/ { print $NF; exit }' || true
}

# Retries a lookup until it gives the wanted kind of answer or time runs out.
resolve_until() { # resolve_until <name> <blocked|real> <seconds>
  local name="$1" want="$2" deadline=$((SECONDS + $3)) answer=""
  while ((SECONDS < deadline)); do
    answer="$(resolve "$name")"
    if [[ "$want" == blocked && "$answer" == "0.0.0.0" ]]; then break; fi
    if [[ "$want" == real && -n "$answer" && "$answer" != "0.0.0.0" ]]; then break; fi
    sleep 3
  done
  echo "$answer"
}

echo "== init and start, default settings"
scripts/init.sh 127.0.0.1 >/dev/null
check ".env is readable by its owner only" test "$(stat -c '%a' .env 2>/dev/null || stat -f '%Lp' .env)" = 600
check "init.sh generated the AdGuard password" grep -q '^HS_ADGUARD_PASSWORD=.\{32\}$' .env
check "init.sh generated the ntfy password" grep -q '^HS_NTFY_OWNER_PASSWORD=[0-9a-f]\{32\}$' .env
check "init.sh generated the ntfy publish token in ntfy's format" grep -q '^HS_NTFY_PUBLISH_TOKEN=tk_[0-9a-f]\{29\}$' .env
secrets_before="$(grep -c '^HS_[A-Z_]*=' .env)"
scripts/init.sh >/dev/null
check "running init.sh again keeps one password" test "$(grep -c '^HS_ADGUARD_PASSWORD=' .env)" = 1
check "running init.sh again adds nothing" test "$(grep -c '^HS_[A-Z_]*=' .env)" = "$secrets_before"
# An .env from before ntfy existed: init.sh adds what is missing and keeps the rest.
adguard_before="$(grep '^HS_ADGUARD_PASSWORD=' .env)"
grep -v '^HS_NTFY_' .env >.env.old && mv .env.old .env
scripts/init.sh >/dev/null
if grep -q '^HS_NTFY_OWNER_PASSWORD=.' .env && grep -q '^HS_NTFY_PUBLISH_TOKEN=tk_' .env && [[ "$(grep '^HS_ADGUARD_PASSWORD=' .env)" == "$adguard_before" ]]; then
  ok "init.sh adds the ntfy secrets to an older .env and keeps the others"
else
  bad "init.sh adds the ntfy secrets to an older .env and keeps the others"
fi
check ".env is still readable by its owner only" test "$(stat -c '%a' .env 2>/dev/null || stat -f '%Lp' .env)" = 600
if [[ -n "${HS_TEST_SKIP_BUILD:-}" ]]; then
  docker compose --progress quiet up --detach --wait
else
  docker compose --progress quiet up --detach --build --wait
fi
check "wireguard is healthy" test "$(docker inspect --format '{{.State.Health.Status}}' "$(docker compose ps -q wireguard)")" = healthy
check "adguard is healthy" test "$(docker inspect --format '{{.State.Health.Status}}' "$(docker compose ps -q adguard)")" = healthy
check "api is healthy" test "$(docker inspect --format '{{.State.Health.Status}}' "$(docker compose ps -q api)")" = healthy
link="$(scripts/enroll.sh phone --link-only 2>/dev/null || true)"
if [[ "$link" == "homeshield://enroll?"*"u=https%3A%2F%2F10.8.0.1%3A8443"* ]]; then
  ok "enroll.sh gives a link to the API's tunnel address"
else
  bad "enroll.sh gives a link to the API's tunnel address"
fi
check "admin.sh lists devices (none yet)" bash -c 'scripts/admin.sh devices | grep -q "^ID "'
check "ntfy is healthy" test "$(docker inspect --format '{{.State.Health.Status}}' "$(docker compose ps -q ntfy)")" = healthy
# With the generated secrets, an alert goes from the API's database to ntfy
# and can be read back with the owner's password, as the phone will read it.
check "admin.sh test-alert stores a test alert" scripts/admin.sh test-alert
owner_basic="$(printf 'owner:%s' "$(sed -n 's/^HS_NTFY_OWNER_PASSWORD=//p' .env)" | base64 | tr -d '\n')"
pushed=""
for _ in $(seq 1 15); do
  # Read inside the ntfy container, on its loopback port. (That the same
  # works over TLS through the tunnel is integration.sh's job.) The
  # credentials go in on standard input, so they are not in this machine's
  # process list.
  # shellcheck disable=SC2016 # this small script runs inside the container
  on_topic="$(printf '%s\n' "$owner_basic" |
    docker compose exec -T ntfy sh -c 'read -r auth; wget -q -O - --header "Authorization: Basic $auth" "http://127.0.0.1:2587/hs-alerts/json?poll=1"' 2>/dev/null || true)"
  if grep -q '"title":"homeshield test alert"' <<<"$on_topic"; then
    pushed=1
    break
  fi
  sleep 2
done
if [[ -n "$pushed" ]]; then ok "the test alert can be read from the ntfy topic with the owner's password"; else bad "the test alert can be read from the ntfy topic with the owner's password"; fi
check "admin.sh alerts shows it as pushed" bash -c 'scripts/admin.sh alerts | grep "homeshield test alert" | grep -vq waiting'
published="$(docker compose ps --format '{{.Ports}}' | grep -o '[0-9]*/[a-z]*' | sort -u | tr '\n' ' ')"
if [[ "$published" == "51820/udp " ]]; then ok "the only published port is 51820/udp"; else bad "the only published port is 51820/udp (got \"$published\")"; fi
check "the upstream in use is the encrypted default" \
  docker compose exec -T adguard grep -q 'https://dns.quad9.net/dns-query' /opt/adguardhome/conf/AdGuardHome.yaml

if [[ -n "$offline" ]]; then
  check "doctor.sh finds no problems (local checks)" scripts/doctor.sh --local
  echo "== internet checks skipped (--offline)"
else
  echo "== real DNS through the encrypted upstream"
  answer="$(resolve_until example.com real 60)"
  if [[ -n "$answer" && "$answer" != "0.0.0.0" ]]; then ok "example.com resolves ($answer)"; else bad "example.com resolves (got \"$answer\")"; fi
  # doubleclick.net has been on the AdGuard DNS filter for years. If this
  # check starts failing while the one above passes, look at the list first.
  answer="$(resolve_until doubleclick.net blocked 120)"
  if [[ "$answer" == "0.0.0.0" ]]; then ok "an ad domain on the real blocklist is blocked"; else bad "an ad domain on the real blocklist is blocked (got \"$answer\")"; fi
  # shellcheck disable=SC2016 # this small script runs inside the container
  check "the blocklist was downloaded" \
    docker compose exec -T adguard sh -c 'test "$(wc -l </opt/adguardhome/work/data/filters/1.txt)" -gt 1000'
fi

if [[ -z "$offline" ]]; then
  check "doctor.sh finds no problems" scripts/doctor.sh
fi

echo "== doctor.sh notices when something is wrong"
docker compose stop --timeout 2 adguard >/dev/null 2>&1
if scripts/doctor.sh --local >/dev/null 2>&1; then bad "doctor.sh reports a stopped AdGuard"; else ok "doctor.sh reports a stopped AdGuard"; fi
docker compose start adguard >/dev/null 2>&1
docker compose exec -T wireguard nft delete table inet homeshield
# Either doctor.sh sees the missing rules, or the container has already
# noticed and is restarting; both must count as a problem.
if scripts/doctor.sh --local >/dev/null 2>&1; then bad "doctor.sh reports a deleted firewall"; else ok "doctor.sh reports a deleted firewall"; fi

echo
echo "$passed passed, $failed failed"
[[ $failed -eq 0 ]]
