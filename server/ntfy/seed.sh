#!/bin/sh
# Writes ntfy's configuration before ntfy starts: who may read and who may
# write the alert topic. Runs in its own short-lived container with no
# network.
#
# Unlike AdGuard Home's, this file is written again at every start, because
# ntfy never changes it: server/.env is the only place its values are set.
# After changing a value there, run "docker compose up -d" and then
# "docker compose restart ntfy".
set -eu
umask 077

conf=/conf/server.yml
template=/usr/share/homeshield/server.yml.tmpl

die() {
  echo "ntfy-seed: $*" >&2
  exit 1
}

chmod 700 /conf /data 2>/dev/null || echo "ntfy-seed: could not tighten folder permissions; continuing"
# ntfy keeps its message cache in /data, as this user.
[ -w /data ] || die "ntfy's data volume is not writable by uid $(id -u); remove the volume homeshield_ntfy-data and start again"

password="${HS_NTFY_OWNER_PASSWORD:-}"
token="${HS_NTFY_PUBLISH_TOKEN:-}"

[ "${#password}" -ge 16 ] || die "HS_NTFY_OWNER_PASSWORD is missing or shorter than 16 characters; run server/scripts/init.sh"
# ntfy's token format: "tk_" and 29 more characters. Letters and digits only,
# because the value goes into a YAML file.
[ "${#token}" -eq 32 ] || die "HS_NTFY_PUBLISH_TOKEN is missing or not 32 characters long; run server/scripts/init.sh"
case "$token" in
  tk_*) ;;
  *) die "HS_NTFY_PUBLISH_TOKEN must start with tk_; run server/scripts/init.sh" ;;
esac
case "${token#tk_}" in
  *[!A-Za-z0-9]*) die "HS_NTFY_PUBLISH_TOKEN may hold only letters and digits after tk_" ;;
esac

# bcrypt, the format ntfy expects. Passwords go in on standard input, so
# they never appear in a process list.
bcrypt() { # bcrypt <user>   (password on standard input)
  htpasswd -niBC 10 "$1" | head -n 1 | cut -d: -f2
}
owner_hash="$(printf '%s\n' "$password" | bcrypt owner)"
# The api user logs in with its token only. ntfy still wants a password for
# it, so it gets one nobody knows.
api_hash="$(head -c 32 /dev/urandom | od -An -tx1 | tr -d ' \n' | bcrypt api)"
for hash in "$owner_hash" "$api_hash"; do
  case "$hash" in
    \$2?\$10\$*) ;;
    *) die "could not hash a password" ;;
  esac
done

awk -v owner="$owner_hash" -v api="$api_hash" -v token="$token" '
  {
    gsub(/@OWNER_HASH@/, owner)
    gsub(/@API_HASH@/, api)
    gsub(/@PUBLISH_TOKEN@/, token)
    print
  }
' "$template" >"$conf.new"

if grep -q '@[A-Z_]*@' "$conf.new"; then
  rm -f "$conf.new"
  die "the template still holds an unfilled placeholder"
fi
mv "$conf.new" "$conf"
echo "ntfy-seed: wrote the configuration (topic hs-alerts: api may write, owner may read)"
