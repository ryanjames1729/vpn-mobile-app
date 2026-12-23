#!/usr/bin/env bash
# Checks that android/gradle/wrapper/gradle-wrapper.jar is the genuine wrapper
# for the Gradle version named in gradle-wrapper.properties, by comparing its
# SHA-256 with the one Gradle publishes. The wrapper jar is a binary committed
# to the repository and executed by every build, so it must not be trusted
# blindly.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
wrapper_dir="$repo_root/android/gradle/wrapper"
props="$wrapper_dir/gradle-wrapper.properties"
jar="$wrapper_dir/gradle-wrapper.jar"

url_line="$(grep -E '^distributionUrl=' "$props")"
if [[ ! "$url_line" =~ ^distributionUrl=https\\://services\.gradle\.org/distributions/gradle-([0-9.]+)-bin\.zip$ ]]; then
  echo "verify-gradle-wrapper: unexpected distributionUrl: $url_line" >&2
  exit 1
fi
version="${BASH_REMATCH[1]}"

grep -qE '^distributionSha256Sum=[0-9a-f]{64}$' "$props" || {
  echo "verify-gradle-wrapper: distributionSha256Sum is missing from gradle-wrapper.properties" >&2
  exit 1
}

expected="$(curl --fail --silent --show-error --location --max-time 60 \
  "https://services.gradle.org/distributions/gradle-${version}-wrapper.jar.sha256")"
actual="$(sha256sum "$jar" | cut -d' ' -f1)"

if [[ "$expected" != "$actual" ]]; then
  echo "verify-gradle-wrapper: gradle-wrapper.jar does not match Gradle $version" >&2
  echo "  published: $expected" >&2
  echo "  in repo:   $actual" >&2
  exit 1
fi
echo "verify-gradle-wrapper: wrapper jar matches Gradle $version"
