#!/usr/bin/env bash
# Installs a pinned gitleaks release into the given directory after checking
# its SHA-256. Used by CI; also works on a developer machine.
#
# Dependabot does not see this pin. To update: change VERSION, download the
# new release's checksums file from the gitleaks GitHub releases page, and
# replace the checksums below.
set -euo pipefail

VERSION="8.30.1"
SHA256_LINUX_X64="551f6fc83ea457d62a0d98237cbad105af8d557003051f41f3e7ca7b3f2470eb"

dest="${1:?usage: install-gitleaks.sh <install-dir>}"

os="$(uname -s)"
arch="$(uname -m)"
if [[ "$os" != "Linux" || "$arch" != "x86_64" ]]; then
  echo "install-gitleaks.sh: only Linux x86_64 is pinned here (found $os $arch)." >&2
  echo "Install gitleaks $VERSION another way, or add a checksum for this platform." >&2
  exit 1
fi

asset="gitleaks_${VERSION}_linux_x64.tar.gz"
url="https://github.com/gitleaks/gitleaks/releases/download/v${VERSION}/${asset}"

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

curl --fail --silent --show-error --location --max-time 120 --output "$tmp/$asset" "$url"
echo "${SHA256_LINUX_X64}  $tmp/$asset" | sha256sum --check --quiet

mkdir -p "$dest"
tar -xzf "$tmp/$asset" -C "$dest" gitleaks
chmod 755 "$dest/gitleaks"
echo "gitleaks $("$dest/gitleaks" version) installed in $dest"
