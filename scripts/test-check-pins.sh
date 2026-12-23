#!/usr/bin/env bash
# Tests check-pins.sh against small fixtures built in a temporary directory.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
checker="$here/check-pins.sh"

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

sha="0123456789abcdef0123456789abcdef01234567"
digest="sha256:$(printf '%064d' 0 | tr 0 a)"
failures=0
case_n=0

# expect <pass|fail> <description> [text the output must contain]
# Reads nothing; the fixture is whatever is in $dir when it is called.
expect() {
  local want="$1" desc="$2" needle="${3:-}" out status
  set +e
  out="$("$checker" "$dir" 2>&1)"
  status=$?
  set -e
  if [[ "$want" == "pass" && "$status" -ne 0 ]]; then
    echo "FAIL: $desc: expected pass, got:" >&2
    echo "$out" >&2
    failures=$((failures + 1))
  elif [[ "$want" == "fail" && "$status" -eq 0 ]]; then
    echo "FAIL: $desc: expected a failure, but it passed" >&2
    failures=$((failures + 1))
  elif [[ -n "$needle" && "$out" != *"$needle"* ]]; then
    echo "FAIL: $desc: output did not mention '$needle':" >&2
    echo "$out" >&2
    failures=$((failures + 1))
  else
    echo "ok: $desc"
  fi
}

fresh() {
  case_n=$((case_n + 1))
  dir="$work/case$case_n"
  mkdir -p "$dir/.github/workflows" "$dir/server/app"
}

# --- everything pinned ------------------------------------------------------
fresh
cat >"$dir/.github/workflows/ci.yml" <<EOF
jobs:
  a:
    steps:
      - uses: actions/checkout@$sha # v7.0.1
      - uses: ./.github/actions/local
      - name: quoted
        uses: "owner/repo/path@$sha"
      - uses: docker://ghcr.io/owner/image@$digest
EOF
cat >"$dir/server/compose.yaml" <<EOF
services:
  dns:
    image: adguard/adguardhome:v1.0.3@$digest
  api:
    image: homeshield/api:dev
    build: ./app
EOF
cat >"$dir/server/app/Dockerfile" <<EOF
# comment
FROM --platform=\$BUILDPLATFORM golang:1.27@$digest AS build
RUN --mount=type=cache,target=/root/.cache true
FROM scratch
COPY --from=build /out/app /app
COPY --from=0 /etc/passwd /etc/passwd
COPY --from=alpine:3.22@$digest /etc/ssl/certs /etc/ssl/certs
EOF
expect pass "fully pinned repository"

# --- empty repository -------------------------------------------------------
fresh
rm -rf "$dir/.github" "$dir/server"
expect pass "repository with nothing to check"

# --- actions ----------------------------------------------------------------
fresh
echo "      - uses: actions/checkout@v7" >"$dir/.github/workflows/ci.yml"
expect fail "action pinned to a tag" "actions/checkout@v7"

fresh
echo "      - uses: actions/checkout@main" >"$dir/.github/workflows/ci.yml"
expect fail "action pinned to a branch" "not pinned to a commit SHA"

fresh
echo "      - uses: actions/checkout@0123456" >"$dir/.github/workflows/ci.yml"
expect fail "action pinned to a short SHA" "not pinned to a commit SHA"

fresh
echo "      - uses: docker://alpine:3.22" >"$dir/.github/workflows/ci.yml"
expect fail "container action without digest" "not pinned by digest"

# --- compose ----------------------------------------------------------------
fresh
printf 'services:\n  n:\n    image: binwiederhier/ntfy:v2.39.0\n' >"$dir/server/compose.yaml"
expect fail "compose image with tag only" "binwiederhier/ntfy:v2.39.0"

fresh
printf 'services:\n  n:\n    image: "binwiederhier/ntfy"\n' >"$dir/server/docker-compose.yml"
expect fail "compose image with no tag" "not pinned by digest"

# --- dockerfiles ------------------------------------------------------------
fresh
echo "FROM alpine:3.22" >"$dir/server/app/Dockerfile"
expect fail "Dockerfile base with tag only" "alpine:3.22"

fresh
# The literal text ${BASE} is the fixture; it must not be expanded here.
# shellcheck disable=SC2016
printf 'ARG BASE=alpine\nFROM ${BASE}\n' >"$dir/server/app/Dockerfile"
expect fail "Dockerfile base from a variable" "set by a variable"

fresh
printf 'FROM scratch\nCOPY --from=busybox:latest /bin/sh /bin/sh\n' >"$dir/server/app/Dockerfile"
expect fail "COPY --from an unpinned image" "busybox:latest"

fresh
printf 'from alpine:3.22 as base\n' >"$dir/server/app/api.Dockerfile"
expect fail "lower-case FROM in a named Dockerfile" "alpine:3.22"

# --- ignored directories ----------------------------------------------------
fresh
mkdir -p "$dir/android/build"
echo "FROM alpine:3.22" >"$dir/android/build/Dockerfile"
rm -rf "$dir/.github" "$dir/server"
expect pass "unpinned file inside a build directory is ignored"

if [[ "$failures" -gt 0 ]]; then
  echo "check-pins self-test: $failures failure(s)" >&2
  exit 1
fi
echo "check-pins self-test passed"
