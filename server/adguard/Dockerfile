# Writes AdGuard Home's first configuration. Runs once per start, with no
# network, and exits. See seed.sh. AdGuard Home itself runs from its official
# image, pinned in compose.yaml.
#
# Package versions: see the note in server/wireguard/Dockerfile.
FROM alpine:3.25.1@sha256:deacde40308b959536d03736c06b3d40e090189155a25fe244ec5c606cf9dc2e

# apache2-utils provides htpasswd, used for the bcrypt hash of the admin password.
RUN apk add --no-cache apache2-utils \
 && mkdir -p /usr/share/homeshield /conf /work \
 && chown 65534:65534 /conf /work \
 && chmod 700 /conf /work \
 && apk info -v | sort >/usr/share/homeshield/packages.txt

COPY AdGuardHome.yaml.tmpl /usr/share/homeshield/AdGuardHome.yaml.tmpl
COPY seed.sh /usr/local/bin/hs-adguard-seed
RUN chmod 0644 /usr/share/homeshield/AdGuardHome.yaml.tmpl \
 && chmod 0755 /usr/local/bin/hs-adguard-seed

# The same unprivileged user AdGuard Home runs as, so it can read the file.
USER 65534:65534

ENTRYPOINT ["/usr/local/bin/hs-adguard-seed"]
