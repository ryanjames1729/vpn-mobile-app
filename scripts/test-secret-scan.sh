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

if [[ "$failures" -gt 0 ]]; then
  echo "secret scan self-test: $failures failure(s)" >&2
  exit 1
fi
echo "secret scan self-test passed"
