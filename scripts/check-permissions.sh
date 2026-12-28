#!/usr/bin/env bash
# Fails if the built APK requests a permission that is not listed, with its
# reason, in the table in docs/ARCHITECTURE.md section 8.2.
#
# The APK is checked, not the source manifest, because libraries add their own
# permissions when the manifests are merged.
#
# Usage: check-permissions.sh <apk> [path-to-ARCHITECTURE.md]
set -euo pipefail

apk="${1:?usage: check-permissions.sh <apk> [ARCHITECTURE.md]}"
repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
doc="${2:-$repo_root/docs/ARCHITECTURE.md}"

[[ -f "$apk" ]] || { echo "check-permissions: no such APK: $apk" >&2; exit 2; }
[[ -f "$doc" ]] || { echo "check-permissions: no such document: $doc" >&2; exit 2; }

find_aapt2() {
  if command -v aapt2 >/dev/null; then
    command -v aapt2
    return
  fi
  local sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
  [[ -n "$sdk" && -d "$sdk/build-tools" ]] || return 1
  find "$sdk/build-tools" -maxdepth 2 -name aapt2 -type f | sort -V | tail -n 1
}
aapt2_bin="$(find_aapt2)" || true
[[ -n "${aapt2_bin:-}" && -x "$aapt2_bin" ]] || { echo "check-permissions: aapt2 not found; set ANDROID_HOME" >&2; exit 2; }

dump="$("$aapt2_bin" dump permissions "$apk")"
package="$(sed -n -E 's/^package: ([A-Za-z0-9_.]+).*/\1/p' <<<"$dump" | head -n 1)"
[[ -n "$package" ]] || { echo "check-permissions: could not read the package name from $apk" >&2; exit 2; }

# Permissions the APK asks for or defines. Only two prefixes are dropped:
# Android's own (android.permission.INTERNET -> INTERNET) and this app's own
# package. A permission from any other namespace keeps its full name, so
# com.example.INTERNET cannot pass as the documented INTERNET.
mapfile -t in_apk < <(
  sed -n -E "s/^uses-permission: name='([^']+)'.*/\1/p; s/^permission: ([^ ]+).*/\1/p" <<<"$dump" |
    awk -v pkg="$package." '
      index($0, "android.permission.") == 1 { print substr($0, length("android.permission.") + 1); next }
      index($0, pkg) == 1 { print substr($0, length(pkg) + 1); next }
      { print }' | sort -u
)

# Names in the first column of the section 8.2 table. A permission from
# another namespace has to be written there in full.
mapfile -t documented < <(
  awk '/^### 8\.2 /{on=1; next} /^### /{on=0} on && /^\| *`/' "$doc" |
    cut -d'|' -f2 | grep -oE "\`[A-Za-z0-9_.]+\`" | tr -d "\`" | sort -u
)

if [[ "${#documented[@]}" -eq 0 ]]; then
  echo "check-permissions: could not read the permission table in $doc" >&2
  exit 2
fi

# contains <needle> <items...>
contains() {
  local needle="$1" item
  shift
  for item in "$@"; do
    [[ "$item" == "$needle" ]] && return 0
  done
  return 1
}

fail=0
for p in "${in_apk[@]}"; do
  if ! contains "$p" "${documented[@]}"; then
    echo "UNDOCUMENTED: the APK requests $p, which is not in the table in ARCHITECTURE.md section 8.2"
    fail=1
  fi
done

for p in "${documented[@]}"; do
  if ! contains "$p" "${in_apk[@]}"; then
    echo "note: $p is documented but this build does not request it (fine if a later milestone adds it)"
  fi
done

if [[ "$fail" -ne 0 ]]; then
  echo "check-permissions: add the permission and its justification to the table, or remove it from the app" >&2
  exit 1
fi
echo "check-permissions: all ${#in_apk[@]} permissions in the APK are documented"
