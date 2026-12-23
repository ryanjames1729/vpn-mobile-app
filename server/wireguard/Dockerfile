# The tunnel endpoint and firewall. See docs/ARCHITECTURE.md sections 2.1-2.4.
#
# The base image is pinned by digest and kept current by Dependabot. The apk
# packages come from that Alpine release's signed repositories and are not
# pinned to exact versions: Alpine deletes a package version when it publishes
# a fix, so an exact pin would break the build on every security update. The
# versions that went into an image are recorded in it, in
# /usr/share/homeshield/packages.txt.
FROM alpine:3.25.1@sha256:deacde40308b959536d03736c06b3d40e090189155a25fe244ec5c606cf9dc2e

RUN apk add --no-cache \
      iproute2 \
      libqrencode-tools \
      nftables \
      wireguard-go \
      wireguard-tools-wg \
 && mkdir -p /usr/share/homeshield /usr/local/lib/homeshield \
 && mkdir -m 700 /etc/wireguard \
 && apk info -v | sort >/usr/share/homeshield/packages.txt

COPY settings.sh /usr/local/lib/homeshield/settings.sh
COPY entrypoint.sh /usr/local/bin/hs-entrypoint
COPY firewall.sh /usr/local/bin/hs-firewall
COPY health.sh /usr/local/bin/hs-health
COPY peer.sh /usr/local/bin/hs-peer
RUN chmod 0644 /usr/local/lib/homeshield/settings.sh \
 && chmod 0755 /usr/local/bin/hs-entrypoint /usr/local/bin/hs-firewall /usr/local/bin/hs-health /usr/local/bin/hs-peer

ENTRYPOINT ["/usr/local/bin/hs-entrypoint"]
