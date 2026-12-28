#!/usr/bin/env bash
# Proves the secret scan actually catches secrets, using this repository's
# gitleaks configuration. A scanner that silently finds nothing is worse than
# no scanner, so CI runs this before trusting a clean scan.
#
# The planted secrets are generated at run time. Nothing that looks like a
# secret is stored in this repository.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
config="$repo_root/.gitleaks.toml"

command -v gitleaks >/dev/null || { echo "gitleaks is not installed" >&2; exit 2; }
command -v openssl >/dev/null || { echo "openssl is not installed" >&2; exit 2; }

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

scan() {
  gitleaks git --config "$config" --no-banner --redact --log-level error "$1" >/dev/null 2>&1
}

new_repo() {
  local dir="$1"
  git init --quiet "$dir"
  git -C "$dir" config user.email "test@example.invalid"
  git -C "$dir" config user.name "secret scan self-test"
  git -C "$dir" config commit.gpgsign false
  echo "nothing secret here" >"$dir/README"
  git -C "$dir" add README
  git -C "$dir" commit --quiet -m "clean commit"
}

failures=0

# 1. A clean repository must pass.
new_repo "$work/clean"
if scan "$work/clean"; then
  echo "ok: clean repository passes"
else
  echo "FAIL: clean repository was flagged" >&2
  failures=$((failures + 1))
fi

# 2. A committed private key must be caught.
new_repo "$work/key"
openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out "$work/key/server.pem" 2>/dev/null
git -C "$work/key" add server.pem
git -C "$work/key" commit --quiet -m "add key"
if scan "$work/key"; then
  echo "FAIL: a committed private key was not detected" >&2
  failures=$((failures + 1))
else
  echo "ok: committed private key is detected"
fi

# 3. A committed access token must be caught. The token is random and built
#    from two parts so this script itself never contains a matching string.
new_repo "$work/token"
prefix="ghp"
body="$(openssl rand -hex 32 | cut -c1-36)"
printf 'GITHUB_TOKEN=%s_%s\n' "$prefix" "$body" >"$work/token/settings.env"
git -C "$work/token" add -f settings.env
git -C "$work/token" commit --quiet -m "add token"
if scan "$work/token"; then
  echo "FAIL: a committed access token was not detected" >&2
  failures=$((failures + 1))
else
  echo "ok: committed access token is detected"
fi

# 4. A secret that was committed and then deleted must still be caught,
#    because it remains in history.
new_repo "$work/history"
openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out "$work/history/old.pem" 2>/dev/null
git -C "$work/history" add old.pem
git -C "$work/history" commit --quiet -m "add key"
git -C "$work/history" rm --quiet old.pem
git -C "$work/history" commit --quiet -m "remove key"
if scan "$work/history"; then
  echo "FAIL: a secret removed in a later commit was not detected in history" >&2
  failures=$((failures + 1))
else
  echo "ok: secret left in history is detected"
fi

# 5 to 7. The secrets this project itself produces. Each is made up at run
#    time in the same shape the real one has, and each must be caught, so a
#    peer file, a filled-in .env or a notification token cannot be committed
#    by mistake. (All three are also gitignored; this is the second line.)

# expect_caught <directory> <file> <what it is>
expect_caught() {
  git -C "$1" add -f "$2"
  git -C "$1" commit --quiet -m "add $2"
  if scan "$1"; then
    echo "FAIL: $3 was not detected" >&2
    failures=$((failures + 1))
  else
    echo "ok: $3 is detected"
  fi
}

# 5. A WireGuard peer file: 32 random bytes in base64, as `wg genkey` and
#    `wg genpsk` print. Each key is tried alone, so one cannot hide a miss
#    of the other.
for field in PrivateKey PresharedKey; do
  new_repo "$work/wg-$field"
  printf '[Interface]\nAddress = 10.8.0.2/32\n%s = %s\n' "$field" "$(openssl rand -base64 32)" >"$work/wg-$field/phone.conf"
  expect_caught "$work/wg-$field" phone.conf "a WireGuard $field in a peer file"
done

# 6. A filled-in .env: each password as init.sh generates it (32 hex
#    characters), again one at a time.
for name in HS_ADGUARD_PASSWORD HS_NTFY_OWNER_PASSWORD; do
  new_repo "$work/env-$name"
  printf '%s=%s\n' "$name" "$(openssl rand -hex 16)" >"$work/env-$name/.env"
  expect_caught "$work/env-$name" .env "$name in a filled-in .env"
done

# 7. The ntfy token as init.sh generates it: "tk_" and 29 hex characters.
new_repo "$work/ntfy"
ntfy_prefix="tk"
printf 'HS_NTFY_PUBLISH_TOKEN=%s_%s\n' "$ntfy_prefix" "$(openssl rand -hex 16 | cut -c1-29)" >"$work/ntfy/.env"
expect_caught "$work/ntfy" .env "the ntfy publish token"

if [[ "$failures" -gt 0 ]]; then
  echo "secret scan self-test: $failures failure(s)" >&2
  exit 1
fi
echo "secret scan self-test passed"
