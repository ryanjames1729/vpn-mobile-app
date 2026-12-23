#!/usr/bin/env bash
# Turns a release version such as 1.4.2 into the Android versionCode 10402.
# The code must rise with every release or `adb install -r` refuses the update,
# so it is derived from the version, never chosen by hand.
#
# Usage: version-code.sh <major.minor.patch>
#        version-code.sh --self-test
set -euo pipefail

version_code() {
  local v="$1"
  if [[ ! "$v" =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]?)\.(0|[1-9][0-9]?)$ ]]; then
    echo "version-code: '$v' is not major.minor.patch with minor and patch below 100" >&2
    return 1
  fi
  local code=$((BASH_REMATCH[1] * 10000 + BASH_REMATCH[2] * 100 + BASH_REMATCH[3]))
  if [[ "$code" -lt 1 ]]; then
    echo "version-code: 0.0.0 is not a releasable version" >&2
    return 1
  fi
  echo "$code"
}

self_test() {
  local failures=0 got
  expect() {
    got="$(version_code "$1" 2>/dev/null || echo "error")"
    if [[ "$got" != "$2" ]]; then
      echo "FAIL: $1 -> $got, expected $2" >&2
      failures=$((failures + 1))
    fi
  }
  expect 0.0.1 1
  expect 0.1.0 100
  expect 1.0.0 10000
  expect 1.4.2 10402
  expect 12.34.56 123456
  expect 0.0.0 error
  expect 1.2 error
  expect v1.2.3 error
  expect 1.2.3-rc1 error
  expect 1.100.0 error
  expect 1.02.3 error
  expect "1.2.3; rm -rf /" error
  if [[ "$failures" -gt 0 ]]; then
    echo "version-code self-test: $failures failure(s)" >&2
    return 1
  fi
  echo "version-code self-test passed"
}

case "${1:-}" in
  --self-test) self_test ;;
  "") echo "usage: version-code.sh <major.minor.patch> | --self-test" >&2; exit 2 ;;
  *) version_code "$1" ;;
esac
