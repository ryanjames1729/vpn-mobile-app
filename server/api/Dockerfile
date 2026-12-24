# The homeshield API (docs/ARCHITECTURE.md section 2.6): one static Go binary
# on a small Alpine base. Alpine rather than an empty image because the
# container starts through common/netns-guard.sh, which needs a shell.
#
# Builds two images:
#   default target   the API server, as deployed
#   target "hsctl"   the test client, used only by server/test
FROM golang:1.27.5-alpine3.25@sha256:8a75a689dd0c842764e6df05ff6d8a06fd2c2824f3668352f747bef28e6b39fa AS build
WORKDIR /src
# Dependencies first, so they are cached until go.mod or go.sum changes.
# go.sum pins every module by hash; -mod=readonly refuses to change either file.
COPY go.mod go.sum ./
RUN go mod download && go mod verify
COPY . .
RUN CGO_ENABLED=0 go build -mod=readonly -trimpath -ldflags="-s -w" -o /out/ ./cmd/homeshield-api ./cmd/hsctl

FROM alpine:3.25.1@sha256:deacde40308b959536d03736c06b3d40e090189155a25fe244ec5c606cf9dc2e AS hsctl
COPY --from=build /out/hsctl /usr/local/bin/hsctl
USER 65534:65534
CMD ["sleep", "infinity"]

FROM alpine:3.25.1@sha256:deacde40308b959536d03736c06b3d40e090189155a25fe244ec5c606cf9dc2e
# /data holds the database, /tls the certificate and its key. Both are
# volumes; creating them here gives the volumes the right owner and mode.
RUN mkdir -p /data /tls \
 && chown 65534:65534 /data /tls \
 && chmod 700 /data /tls
COPY --from=build /out/homeshield-api /usr/local/bin/homeshield-api
USER 65534:65534
ENTRYPOINT ["/usr/local/bin/homeshield-api"]
CMD ["serve"]
