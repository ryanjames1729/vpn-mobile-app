#!/usr/bin/env bash
# Verifies an APK's signature and checks the signing certificate against the
# fingerprint recorded in android/signing-cert.sha256.
#
# If the recorded fingerprint is still empty (before the first release), the
# fingerprint is printed so it can be recorded, and the script succeeds.
#
# Usage: verify-apk-signature.sh <apk> [fingerprint-file]
set -euo pipefail

apk="${1:?usage: verify-apk-signature.sh <apk> [fingerprint-file]}"
repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
recorded_file="${2:-$repo_root/android/signing-cert.sha256}"

find_apksigner() {
  if command -v apksigner >/dev/null; then
    command -v apksigner
    return
  fi
  local sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
  [[ -n "$sdk" && -d "$sdk/build-tools" ]] || return 1
  find "$sdk/build-tools" -maxdepth 2 -name apksigner -type f | sort -V | tail -n 1
}
apksigner_bin="$(find_apksigner)" || true
[[ -n "${apksigner_bin:-}" ]] || { echo "verify-apk-signature: apksigner not found; set ANDROID_HOME" >&2; exit 2; }

# apksigner exits non-zero if the APK is unsigned or the signature is invalid.
output="$("$apksigner_bin" verify --print-certs "$apk")"

# Each signature scheme present (v2, v3, ...) prints its own line. They must
# all name the same single certificate.
mapfile -t digests < <(
  grep -oE 'certificate SHA-256 digest: [0-9a-f]{64}' <<<"$output" | awk '{print $NF}' | sort -u
)
if [[ "${#digests[@]}" -ne 1 ]]; then
  echo "verify-apk-signature: expected exactly one signing certificate, found ${#digests[@]}" >&2
  exit 1
fi
actual="${digests[0]}"

recorded=""
if [[ -f "$recorded_file" ]]; then
  # Ignore comments and blank lines; accept colons and upper case as keytool prints them.
  recorded="$(grep -vE '^\s*(#|$)' "$recorded_file" | head -n 1 | tr -d ':[:space:]' | tr 'A-F' 'a-f' || true)"
fi

echo "signing certificate SHA-256: $actual"
if [[ -z "$recorded" ]]; then
  echo "verify-apk-signature: no fingerprint recorded yet in ${recorded_file#"$repo_root"/}."
  echo "Record the value above there so future releases are checked against it."
  exit 0
fi
if [[ "$recorded" != "$actual" ]]; then
  echo "verify-apk-signature: SIGNING CERTIFICATE MISMATCH" >&2
  echo "  recorded: $recorded" >&2
  echo "  this APK: $actual" >&2
  exit 1
fi
echo "verify-apk-signature: matches the recorded fingerprint"
