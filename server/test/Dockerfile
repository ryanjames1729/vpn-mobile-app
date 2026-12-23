# Tools for the integration test only: a WireGuard client, a port scanner,
# DNS and HTTP clients, a small DNS server and simple listeners. Never deployed. See server/test/integration.sh.
FROM alpine:3.25.1@sha256:deacde40308b959536d03736c06b3d40e090189155a25fe244ec5c606cf9dc2e

RUN apk add --no-cache \
      bind-tools \
      curl \
      dnsmasq \
      iproute2 \
      nmap \
      nmap-ncat \
      wireguard-go \
      wireguard-tools-wg

COPY client-up.sh /usr/local/bin/client-up
RUN chmod 0755 /usr/local/bin/client-up

CMD ["sleep", "infinity"]
