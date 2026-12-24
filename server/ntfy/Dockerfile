# Writes ntfy's configuration. Runs at each start, with no network, and
# exits. See seed.sh. ntfy itself runs from its official image, pinned in
# compose.yaml.
#
# Package versions: see the note in server/wireguard/Dockerfile.
FROM alpine:3.25.1@sha256:deacde40308b959536d03736c06b3d40e090189155a25fe244ec5c606cf9dc2e

# apache2-utils provides htpasswd, used for the bcrypt hashes of the two
# ntfy users' passwords.
#
# /data is where ntfy's own volume is mounted while this container runs. The
# official ntfy image has no such folder, so Docker would create the volume
# owned by root, and ntfy, which does not run as root here, could not write
# to it. Mounted here first, the volume takes this folder's owner.
RUN apk add --no-cache apache2-utils \
 && mkdir -p /usr/share/homeshield /conf /data \
 && chown 65534:65534 /conf /data \
 && chmod 700 /conf /data \
 && apk info -v | sort >/usr/share/homeshield/packages.txt

COPY server.yml.tmpl /usr/share/homeshield/server.yml.tmpl
COPY seed.sh /usr/local/bin/hs-ntfy-seed
RUN chmod 0644 /usr/share/homeshield/server.yml.tmpl \
 && chmod 0755 /usr/local/bin/hs-ntfy-seed

# The same unprivileged user ntfy runs as, so it can read the file.
USER 65534:65534

ENTRYPOINT ["/usr/local/bin/hs-ntfy-seed"]
