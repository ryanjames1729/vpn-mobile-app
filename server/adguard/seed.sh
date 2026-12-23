#!/bin/sh
# Writes AdGuard Home's configuration once, before its first start, so the
# setup wizard never runs and nothing ever listens outside the tunnel.
# Runs in its own short-lived container with no network.
#
# Does nothing if a configuration already exists: after the first start,
# AdGuard Home owns the file. To start again from the template, stop the
# stack and delete the adguard-conf volume.
set -eu
umask 077

conf=/conf/AdGuardHome.yaml
template=/usr/share/homeshield/AdGuardHome.yaml.tmpl

die() {
  echo "adguard-seed: $*" >&2
  exit 1
}

# AdGuard Home wants its two folders private to its user. Docker creates the
# volumes from the image's folders, which are world-readable.
chmod 700 /conf /work 2>/dev/null || echo "adguard-seed: could not tighten folder permissions; continuing"

if [ -s "$conf" ]; then
  echo "adguard-seed: a configuration already exists; left as it is"
  exit 0
fi

password="${HS_ADGUARD_PASSWORD:-}"
days="${HS_RETENTION_DAYS:-90}"
upstreams="${HS_DNS_UPSTREAM:-}"
bootstrap="${HS_DNS_BOOTSTRAP:-}"
fallback="${HS_DNS_FALLBACK:-}"
blocklist="${HS_DNS_BLOCKLIST_URL:-}"

[ "${#password}" -ge 16 ] || die "HS_ADGUARD_PASSWORD is missing or shorter than 16 characters; run server/scripts/init.sh"
case "$days" in
  '' | *[!0-9]* | 0*) die "HS_RETENTION_DAYS must be a whole number of days, 1 or more" ;;
esac
# These values go into a YAML file. Allow only what an address or URL needs.
for value in "$upstreams" "$bootstrap" "$fallback" "$blocklist"; do
  case "$value" in
    *[!A-Za-z0-9:/._,\ \[\]-]*) die "a DNS setting holds a character that is not allowed: $value" ;;
  esac
done
[ -n "$upstreams" ] || die "HS_DNS_UPSTREAM is empty"
[ -n "$bootstrap" ] || die "HS_DNS_BOOTSTRAP is empty"
[ -n "$blocklist" ] || die "HS_DNS_BLOCKLIST_URL is empty"

# bcrypt, the format AdGuard Home expects. The password goes in on standard
# input, so it never appears in a process list.
hash="$(printf '%s\n' "$password" | htpasswd -niBC 10 owner | head -n 1 | cut -d: -f2)"
case "$hash" in
  \$2?\$10\$*) ;;
  *) die "could not hash the admin password" ;;
esac

awk -v hash="$hash" -v days="$days" -v blocklist="$blocklist" \
  -v upstreams="$upstreams" -v bootstrap="$bootstrap" -v fallback="$fallback" '
  function list(key, values,    n, parts, i, count) {
    n = split(values, parts, /[ ,]+/)
    count = 0
    for (i = 1; i <= n; i++) if (parts[i] != "") count++
    if (count == 0) { print "  " key ": []"; return }
    print "  " key ":"
    for (i = 1; i <= n; i++) if (parts[i] != "") print "    - " parts[i]
  }
  $1 == "@UPSTREAMS@" { list("upstream_dns", upstreams); next }
  $1 == "@BOOTSTRAP@" { list("bootstrap_dns", bootstrap); next }
  $1 == "@FALLBACK@" { list("fallback_dns", fallback); next }
  {
    gsub(/@PASSWORD_HASH@/, hash)
    gsub(/@RETENTION_DAYS@/, days)
    gsub(/@BLOCKLIST_URL@/, blocklist)
    print
  }
' "$template" >"$conf.new"

if grep -q '@[A-Z_]*@' "$conf.new"; then
  rm -f "$conf.new"
  die "the template still holds an unfilled placeholder"
fi
mv "$conf.new" "$conf"
echo "adguard-seed: wrote the first configuration (query log kept for $days days)"
