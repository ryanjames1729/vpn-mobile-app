# Architecture: homeshield v1

Written 2026-12-23, before any code. This is the design the milestones in [PLAN.md](../PLAN.md) implement. Where a milestone finds the design wrong, this file is changed first and the code second.

Read [THREAT-MODEL.md](THREAT-MODEL.md) first; this document refers to its threats (T1 to T7) and assets (A1 to A9).

## 1. Overview

```mermaid
flowchart LR
  subgraph Phone["Pixel, Android 17"]
    HS["homeshield app"]
    WGA["WireGuard app<br/>always-on, kill switch"]
    NTA["ntfy app"]
  end
  subgraph Host["Server host: Oracle VM now, MacBook later"]
    subgraph NS["One network namespace, owned by the wireguard container"]
      WG["wireguard<br/>firewall + NAT"]
      AG["adguard<br/>10.8.0.1:53, :3000"]
      API["api<br/>10.8.0.1:8443 TLS"]
      NT["ntfy<br/>10.8.0.1:2586 TLS"]
    end
  end
  Internet(("Internet"))
  WGA -- "UDP 51820, the only public port" --> WG
  HS -. "signed check-ins, inside the tunnel" .-> API
  API -- "publish alert" --> NT
  NT -. "push, inside the tunnel" .-> NTA
  WG -- "NAT" --> Internet
  AG -- "encrypted upstream DNS" --> Internet
```

Two programs are written for this project: the Go API service and the Kotlin Android app. Everything else is an existing component, configured.

## 2. Server

### 2.1 Containers

| Service | Image | Role | Listens on |
|---|---|---|---|
| `wireguard` | Built here from Alpine: `wireguard-tools`, `nftables`, a QR encoder, and a userspace WireGuard fallback (`wireguard-go`) | Tunnel endpoint, firewall, NAT. Owns the network namespace the other three join | UDP 51820 on the public interface |
| `adguard` | `adguard/adguardhome`, pinned by digest | DNS for tunnel clients, blocklists, query log | `10.8.0.1:53` (DNS), `10.8.0.1:3000` (admin) |
| `api` | Built here from Go source, on the same Alpine base as `wireguard` (the restart wrapper below needs a shell) | Enrollment, check-ins, alert rules, retention | `10.8.0.1:8443` (TLS 1.3) |
| `ntfy` | `binwiederhier/ntfy`, pinned by digest | Push alerts | `10.8.0.1:2586` (TLS), `127.0.0.1:2587` (plain, for the API only) |

`adguard`, `api` and `ntfy` run with `network_mode: service:wireguard`. They have no network of their own and no published ports. They start only after `wireguard` reports healthy (tunnel interface up, firewall loaded).

**Following a restart.** If Docker restarts the `wireguard` container, that container gets a new network and anything sharing the old one is left running but unreachable. Each sharing service is therefore started through a small wrapper, `server/common/netns-guard.sh`: it waits for the tunnel address before starting the service, and exits when Docker's interfaces vanish from its network, so Docker's restart policy starts the service again on the new network. The same wrapper covers a reboot, where Docker starts containers in no particular order. Every service listens on `10.8.0.1` (or loopback) only, and that address exists only after the firewall has loaded, so nothing can listen before the firewall is in place.

**Privileges.** `wireguard` runs as root with the single capability `NET_ADMIN`. `api`, `ntfy` and `adguard` run as an unprivileged user with no capabilities (the ntfy image's own default is root; the compose file overrides it); `adguard` it can listen on port 53 because the shared network allows unprivileged processes to bind low ports (`net.ipv4.ip_unprivileged_port_start=0`, set on the `wireguard` service). All containers have a read-only root filesystem and `no-new-privileges`.

### 2.2 Addressing

| Thing | Address |
|---|---|
| Tunnel subnet | `10.8.0.0/24` |
| Server | `10.8.0.1` |
| Phone | `10.8.0.2` |
| Further peers (laptop) | `10.8.0.3` onward |

The tunnel is IPv4-only in v1. Peer configs still route `::/0` into the tunnel, where it is dropped, so IPv6 cannot leak around the VPN. AdGuard is set not to return AAAA records.

### 2.3 Firewall

Implemented in `server/wireguard/firewall.sh` as one nftables ruleset, loaded in a single atomic step by the `wireguard` container before the tunnel comes up. If the rules do not load, the container exits without creating the tunnel. While it runs it checks every 15 seconds that the rules are still in place, and its health check does the same; if they are gone it stops, and Docker restarts it with the rules loaded again. Default policy on every chain below is drop.

"Public interface" below means every interface that is not the tunnel, so the rules do not depend on how Docker names or numbers its networks.

**Inbound to the server:**

| From | Allowed |
|---|---|
| Loopback | Everything |
| Any interface | Replies to connections the server opened |
| Public interface | UDP 51820 only |
| Tunnel interface, source in `10.8.0.0/24` | To `10.8.0.1`: DNS (53 TCP and UDP), 3000, 8443, 2586 TCP, and ping |

**Forwarded (tunnel clients going somewhere else):**

| Traffic | Verdict |
|---|---|
| Replies to established flows | Allow |
| Tunnel to another tunnel peer | Drop. Peers do not talk to each other |
| Tunnel to `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, `169.254.0.0/16`, `100.64.0.0/10` | Drop. No path to the home LAN, the Docker networks, or a cloud metadata service (T3) |
| Tunnel to anything else | Allow, source-NATed to the public interface |

**IPv6:** all inbound and forwarded traffic dropped by the firewall. (IPv6 is not switched off with a kernel setting, because that setting is missing on hosts without IPv6 and the container would then fail to start.)

**Outbound from the server:** allowed. AdGuard needs its upstream resolvers and blocklist downloads; nothing else needs the internet. Tightening this to an allowlist is a hardening item for the Phase 4 review.

The CI integration test asserts these rules from both sides: a client inside the tunnel, and a scanner outside it.

### 2.4 WireGuard peers

`add-peer.sh <name>` generates a key pair and a preshared key, stores the peer's public key and preshared key in its own file in the WireGuard volume, applies the change without interrupting other peers, and prints the client config as a QR code and as text (`--qr-only` leaves the text out). The peer gets the lowest free address. **The peer's private key is held in memory only, shown once, and not stored on the server.** If the QR code is lost, remove the peer and add it again.

`list-peers.sh` shows each peer's name, address and last handshake time, and whether the server is using the kernel's WireGuard or the userspace fallback.

`remove-peer.sh <name>` deletes the peer and reloads. This is the first step of the lost-phone runbook.

Client config:

```
[Interface]
PrivateKey = <generated, shown once>
Address = 10.8.0.2/32
DNS = 10.8.0.1

[Peer]
PublicKey = <server public key>
PresharedKey = <per-peer>
Endpoint = <server public address>:51820
AllowedIPs = 0.0.0.0/0, ::/0
PersistentKeepalive = 25
```

On the phone: import into the official WireGuard app, then in Android settings turn on Always-on VPN and "Block connections without VPN" for it, and set Private DNS to Automatic or Off (a provider hostname would bypass AdGuard).

### 2.5 TLS

The API creates one self-signed EC P-256 certificate the first time it starts, with the subject alternative name `IP:10.8.0.1`, valid for ten years, used by both the API and ntfy. The certificate and its private key live in the `tls` volume, the key readable by the service user only. An existing pair is never replaced: if one of the two files is missing the API refuses to start, because the phone is pinned to the old key. (The plan had a `gen-cert.sh` script for this. Doing it in the API removes a container and a dependency on `openssl`, and lets the certificate's properties be unit tested.)

The **pin** is the base64url SHA-256 of the certificate's public key (SPKI). It is not secret. Its **fingerprint**, for a person to compare by eye, is the first 8 bytes of that hash as four groups of hex, for example `3FA9-01C2-77B0-E4D1`. The homeshield app receives it in the enrollment link and from then on accepts only a server certificate with that public key. System certificate authorities are not consulted.

How the app does that (built in M11, `net/PinnedHttps.kt`): the pin is the whole of the trust decision. The app hashes the public key of the certificate the server presents and compares it with the pin, during the handshake and again on the finished session before any request is sent. Certificate authorities are not asked, so no authority, and no certificate installed on the phone, can stand in for the server. The certificate's name and dates are not checked either: it is self-signed for an address, and a wrong clock on the phone must not cut the phone off from its server. The app speaks TLS 1.3 only, as the server does, ignores any proxy set on the phone, and follows no redirects. `testdata/pin-example.json` holds one certificate with its pin and fingerprint; the server's tests and the app's tests both compute them from it, so the two cannot come to disagree about what a pin is.

The ntfy app is a separate program with its own trust settings. When it first meets the server it shows the certificate and asks whether to trust it; what it shows is the SHA-256 of the whole certificate, not our pin. `scripts/admin.sh pin` prints that value too ("certificate sha256"), so it can be compared before accepting. A browser on the second subscriber shows the same value.

Changing the certificate means re-enrolling. That is deliberate: the only planned change is the migration to the MacBook, which re-enrolls anyway.

Why TLS at all inside an encrypted tunnel: any app on the phone can reach the tunnel address (T3), and the design should not silently depend on the tunnel forever. The cost is one script.

### 2.6 API

Go, standard library HTTP server, `modernc.org/sqlite` for storage. No web framework, no ORM. TLS 1.3 only.

| Endpoint | Auth | Purpose |
|---|---|---|
| `GET /healthz` | None | Returns `ok`. No data |
| `POST /v1/enroll` | One-time token, plus a signature by the key being enrolled | Register a device |
| `POST /v1/checkin` | Device signature | Submit a posture report |

There is no administrative HTTP API. Administration is a command-line tool inside the container that works on the database directly (`docker compose exec api homeshield-api admin ...`): create an enrollment link, show the pin, list devices, revoke a device, list alerts and whether each was pushed, raise a test alert, show counts of refused requests, purge now. `server/scripts/enroll.sh` and `server/scripts/admin.sh` wrap these. Anyone who can run that command already has the server.

Request bodies are capped at 256 KB. Two rate limits apply, and neither can be used to silence the phone:

- **Refused requests, per source address** (a burst of 30, then one every 10 seconds). Up to the limit a refusal is counted in the database; beyond it the sender gets a 429 and nothing is written. A request that authenticates is never held back by this limit. That matters because every app on the phone shares the phone's tunnel address: a limit applied before authentication would let any of them block the real check-ins with rubbish (T3).
- **Stored reports, per device** (a burst of 20, then one a minute), so a client stuck in a loop cannot fill the disk.

Logs record device ID, endpoint, status, failure reason and source address, never bodies. Binary values in JSON bodies (public key, attestation certificates) are base64url without padding, the same encoding as the signing headers.

`hsctl`, in the same Go module, is a test client: it enrolls and checks in like the app, with a software key in a file. The integration test drives the API with it through the tunnel. It is built into a separate test image and is not part of the deployed server.

### 2.7 ntfy

The official image, pinned by digest, run as an unprivileged user with a read-only root filesystem, started through the same restart wrapper as the other services.

- Two listeners. `10.8.0.1:2586` is TLS with the API's certificate and key, for the phone and the second subscriber. `127.0.0.1:2587` is plain HTTP for the API, which shares the network; nothing outside the server's own containers can reach loopback.
- `auth-default-access: deny-all`. Nobody reads or writes anything unless a rule allows it.
- User `api`: write-only on the topic `hs-alerts`, authenticated by a token (`HS_NTFY_PUBLISH_TOKEN`). The token cannot read the topic or touch any other. ntfy requires every user to have a password; this one's is random, made new at every start and kept nowhere.
- User `owner`: read-only on `hs-alerts`, authenticated by a password (`HS_NTFY_OWNER_PASSWORD`). Used by the ntfy app on the phone and by the second subscriber. A password, not a token, because that is what the ntfy app asks for. It cannot publish: a stolen phone, or another app that learned the password, can read alerts but cannot forge one (A7).
- No sign-up, no admin user. The web page stays on, so that a laptop on the tunnel can subscribe in a browser; it asks for the user and password when the topic is added. The page's own account screens are off.
- **The user database is not kept.** ntfy lets anyone who knows a user's password create an access token for that user, and such a token is separate from the password. Kept on disk, it would go on working after the password was changed. So the database lives in memory-backed storage and is rebuilt from the configuration every time ntfy starts: changing the password and restarting ntfy shuts out everyone who knew the old one. ntfy itself refuses to change or delete these two users over its API.
- No upstream server configured, so nothing is ever forwarded to ntfy.sh. Attachments, web push, e-mail and phone calls are not configured. Message cache 12 hours.
- The configuration is written by a short-lived container with no network (`ntfy-seed`, built from `server/ntfy/`), from a template and the two values in `.env`. It hashes the passwords with bcrypt; the file holds the hashes and the token. Unlike AdGuard Home's, this file is written again at every start, because ntfy never changes it. After changing either value in `.env`: `docker compose up -d`, then `docker compose restart ntfy`.
- The same seed container prepares ntfy's data volume (the 12-hour message cache). The official image has no folder for it, so Docker would create the volume owned by root, where the unprivileged ntfy could not write.

What a push contains: the device's name, the ID of the check that changed, package names of apps to review, times. A phone shows that on its lock screen unless Android is told to hide notification content.

### 2.8 AdGuard Home

- First start is seeded. A short-lived container with no network (`adguard-seed`, built from `server/adguard/`) writes the configuration from a template before AdGuard Home starts, so the setup wizard never runs and AdGuard Home never listens anywhere but the tunnel address. The template is the file the pinned AdGuard Home version writes after its own wizard, with our changes marked in it. The seed hashes the admin password from `.env` with bcrypt; the config holds only the hash. After the first start AdGuard Home owns its config, and changes made in its admin page are kept.
- Admin user `owner`. The password is generated by `init.sh` and kept in `.env`.
- It does not check its vendor for new versions (the image is pinned and moved by Dependabot), and its safe-browsing and parental lookups, which go to AdGuard's servers, are off. It does not probe the network to name clients.
- It does not return IPv6 addresses (the tunnel is IPv4-only) and has no query rate limit (only tunnel peers can reach it).
- The upstream is encrypted (DNS-over-HTTPS), so the server's own ISP does not see queries in the clear. Default: Quad9. A second resolver (Cloudflare, addressed by IP) is used only if the upstream does not answer. Whoever runs the upstream sees the queries, coming from the server's address. All four DNS settings below are read once, at seeding.
- One blocklist to start with (the AdGuard DNS filter); more can be added in the admin page.
- Query log retention matches the project retention setting.
- The admin page is plain HTTP on the tunnel address. The tunnel provides confidentiality; the password and AdGuard's login rate limit provide access control against other apps on the phone.

### 2.9 Configuration and secrets

`server/scripts/init.sh` creates `.env` from `.env.example` and generates the random values in it (the AdGuard admin password, the ntfy password alerts are read with, and the ntfy token the API publishes with). Run again, it keeps what is there and adds only what is missing. `.env` is gitignored and mode 600. Keys and databases live in named Docker volumes.

| Setting | Default |
|---|---|
| `HS_PUBLIC_ENDPOINT` | none; the server's public address or hostname |
| `HS_WG_PORT` | `51820` |
| `HS_CHECKIN_INTERVAL_SECONDS` | `3600` |
| `HS_MISSED_CHECKIN_SECONDS` | `43200` (12 hours) |
| `HS_RETENTION_DAYS` | `90` |
| `HS_DNS_UPSTREAM` | `https://dns.quad9.net/dns-query` |
| `HS_DNS_BOOTSTRAP` | `9.9.9.9,149.112.112.112` (plain DNS, used only to look up the upstream's hostname) |
| `HS_DNS_FALLBACK` | `https://1.1.1.1/dns-query` (empty for none) |
| `HS_DNS_BLOCKLIST_URL` | the AdGuard DNS filter |
| `HS_ADGUARD_PASSWORD` | generated by `init.sh` |
| `HS_NTFY_OWNER_PASSWORD` | generated by `init.sh`; typed into the ntfy app once |
| `HS_NTFY_PUBLISH_TOKEN` | generated by `init.sh`; used by the server only |

## 3. Enrollment

Enrollment binds one phone to one server and happens once per server.

1. **Server.** `enroll.sh <device-name>` creates a random 32-byte token, stores only its hash with a 15-minute expiry, and prints the server's fingerprint and a QR code containing:
   `homeshield://enroll?u=https://10.8.0.1:8443&p=<pin>&t=<token>&n=<device-name>`
2. **Phone, arm.** Ryan opens homeshield and taps "Enroll" on the Server tab. The app accepts an enrollment link for the next 5 minutes only. Outside that window, and whenever the app is already enrolled, enrollment links are ignored (T3). The first usable link closes the window: a second link, from anywhere, is refused until the first is confirmed or cancelled.
3. **Phone, scan.** Ryan scans the QR code with the system camera, which opens the link in homeshield. The app needs no camera permission. A manual paste field does the same job. The link is checked before it is shown: it must have exactly the four parts above, each once; the server must be `https://` followed by a private IPv4 address (10.x, 172.16 to 172.31, 192.168.x) and an optional port, with nothing else; the pin and the token must each decode to 32 bytes; the name must be a device name. A name instead of an address, a public address, and the phone's own address (127.x) are refused, so a link cannot point the app at a server on the internet or at another app on the phone.
4. **Phone, confirm.** The app shows the server address, the pin as a short fingerprint, and the device name. `enroll.sh` prints the same fingerprint. Ryan compares and confirms. A link that is not confirmed lapses 5 minutes after it arrived. The token is held in memory only until then: it is never written to storage or to the log.
5. **Phone, key.** The app generates an EC P-256 key pair in the Android Keystore: StrongBox if available, signing only, non-exportable, usable without user presence (the background worker must sign), with the attestation challenge set to the SHA-256 of the token.
6. **Phone to server.** `POST /v1/enroll` over TLS pinned to `p`, signed with the new key (section 4), with the JSON body `{"token", "public_key", "attestation": [...]}`: the token, the public key (DER SubjectPublicKeyInfo) and the attestation certificate chain, leaf first. The device name is not sent; the server uses the name the token was created with.
7. **Server.** Checks that the token is known, unexpired and unused (it is looked up by its SHA-256, so the token itself is never compared or stored), accepts only an EC P-256 public key, verifies the request signature against the submitted public key, then in one database transaction marks the token used and stores the device with a random ID, the attestation chain and the tunnel address the request came from, so two requests racing with one token cannot both succeed. A refused attempt does not use the token up. It raises a "device enrolled" alert (from M8). Returns the device ID, server time and check-in interval.
8. **Phone.** Stores server address, pin, device ID and device name, schedules check-ins, and sends the first report at once. If the server does not accept the enrollment, the new key is deleted and nothing is stored.

The attestation chain is stored and not verified in v1. See "The self-grading limit" in the threat model.

Re-enrollment: "Reset enrollment" in the app deletes the key and stored server details. On the server, the old device is revoked.

**If an enrollment link leaks.** Someone who sees the QR code within its 15 minutes, and can reach the API (another tunnel peer, or an app on the phone), could use the token first, with their own key. The phone's own attempt then fails, and the server ends up with a device the owner did not enroll, able to send made-up reports under the phone's name. The link cannot prevent this by itself, so the server makes it visible: an attempt to use an already used token is counted under its own reason (`token_reused` in `admin.sh failures`), `admin.sh devices` shows every device with the tunnel address it enrolled from, and creating a link for a name that is already enrolled prints a note. From M8, every enrollment also raises an alert. If an enrollment fails on the phone for no clear reason, look at `admin.sh devices` and revoke anything that is not yours.

## 4. Request signing

Every request after the TLS handshake proves it came from the enrolled key, cannot be replayed, and cannot be altered.

**Headers:**

| Header | Value |
|---|---|
| `X-HS-Device` | Device ID. Omitted on enroll |
| `X-HS-Timestamp` | Unix time in seconds |
| `X-HS-Nonce` | 16 random bytes, base64url |
| `X-HS-Signature` | ECDSA P-256 with SHA-256 over the canonical string, DER, base64url |

**Canonical string**, UTF-8, fields joined by a single line feed, no trailing line feed:

```
HS1
<METHOD, upper case>
<path and query exactly as sent>
<timestamp>
<nonce>
<device ID, or empty on enroll>
<lower-case hex SHA-256 of the request body>
```

`HS1` is the scheme version. Any change to the format gets a new version string.

**Server checks, in order.** The first failure ends the request with a generic 401.

1. All headers present exactly once and well-formed: the device ID is 32 lower-case hex characters, the timestamp is plain digits, the nonce decodes to exactly 16 bytes, and base64url values carry no padding.
2. Device exists and is not revoked.
3. Signature valid for the stored public key.
4. Timestamp within 300 seconds of server time.
5. Nonce not seen before for this device. Nonces are stored in SQLite, with commits that survive power loss, for an hour longer than their timestamp stays acceptable, so neither a restart, nor a purge that runs while a request is in flight, nor a small backward step of the server's clock reopens a replay window. The nonce is recorded in the same transaction that stores the report.

Between steps 4 and 5 the body is validated as a report. A report that fails validation gets a 400 with a reason, since by then the sender is known to be the enrolled phone; nothing is stored for it, its nonce included, so sending it again gets the same 400.

Enrollment runs the same checks with two differences: there is no device yet, so the key is the one in the body and the device line of the canonical string is empty; and the one-time token takes the place of the nonce record.

A 401 caused by clock skew includes the server time so the app can tell Ryan his clock is wrong. That is why the signature is checked before the timestamp: only a sender whose signature verified is told the time, and a stranger learns nothing, not even whether a device ID exists. Nothing else is disclosed.

**Shared test vectors.** `testdata/signing-vectors.json` holds fixed inputs with their expected canonical strings, signatures over them, the public key that verifies those signatures, and whether each must be accepted or refused. The Go server and the Kotlin client both run them, so the two implementations cannot drift. ECDSA signatures differ on every run, so a client is checked by building the same canonical strings and reaching the same accept or refuse verdicts, not by reproducing the signatures. The private key that made them was thrown away; no private key is in the repository.

`testdata/header-cases.json` does the same for step 1 of the server's checks: sets of headers, each marked well-formed or not. The server's parser must agree with every verdict, and the app's tests hold the headers its signer produces to the same rules, over several hundred signed requests.

Responses are not signed. Their authenticity rests on the pinned TLS connection.

## 5. Check-in

### 5.1 Payload

```json
{
  "schema": 1,
  "sent_at": 1798000000,
  "app_version": "0.1.0",
  "android": { "sdk": 37, "security_patch": "2026-12-05" },
  "posture": {
    "score": 86,
    "items": [
      { "id": "usb_debugging", "state": "fail", "severity": "high" },
      { "id": "play_protect", "state": "unknown", "severity": "medium" }
    ]
  },
  "apps": {
    "total": 142,
    "risky": [
      {
        "package": "com.example.app",
        "access": ["accessibility", "overlay"],
        "access_basis": "granted",
        "source": "local_file"
      }
    ]
  }
}
```

**Data minimization.** The phone sends the names of apps only when they hold high-risk access or came from outside Play. The full inventory stays on the phone; only its count is sent. No location, no network names, no phone number, no hardware identifiers, no device model.

`access_basis` is `granted` when the phone could read the real grant state and `requested` when it could only see the manifest. It is required whenever `access` is not empty. An entry has one basis: if any of an app's kinds could only be read as "requested", the whole entry says `requested`.

The words the phone uses, fixed by a unit test in the app:

| Field | Values |
|---|---|
| `access` | `accessibility`, `device_admin`, `notification_listener`, `overlay`, `usage_access`, `all_files`, `install_packages` |
| `source` | `play`, `other_installer` (another store, a browser, a management tool), `local_file`, `adb`, `preinstalled`, `unknown` (Android has no record) |

What the phone sends when it cannot read something (built in M11, `checkin/Report.kt`): if no posture item could be judged there is no score, and `score` is sent as 0, since the server needs a number and a phone on which nothing can be read should look bad, not fine. If the list of apps could not be read, `total` is 0 and no app is named; nothing is made up. A version or patch level in an unexpected form is sent as `unknown`.

`testdata/report-example.json` is a report written by the app's own builder from a fixed phone state. The app's tests fail if the builder's output changes, and the server's tests feed the same file to the server's validator, so a report the app can produce is one the server accepts.

An app is named when its source is anything but `play` or `preinstalled`, or when it holds any of the seven kinds of access. A preinstalled app that holds access is therefore named. The server treats the first report as a baseline, so the ones that come with the phone raise no alert; one that gains access later does.

### 5.2 Response

```json
{ "server_time": 1798000003, "interval_seconds": 3600, "commands": [] }
```

`commands` is always empty in v1. It is in the format now so that adding remote commands later (section 9) does not change the protocol.

### 5.3 Scheduling on the phone

| Worker | Period | Network | Does |
|---|---|---|---|
| Audit | 15 minutes (the Android minimum), and once whenever the app comes to the front or an app is installed or removed while it is open | None | Compares the installed apps with the last list and raises a local notification for new ones (M10). On an enrolled phone it then recomputes the report, and asks for an immediate check-in if it differs from the last one sent (M11) |
| Check-in | `interval_seconds`, default 1 hour | Connected | Sends the current report |
| Check-in, once | When asked for: after enrollment, after a change, and from "Check in now" | Connected | The same, as soon as Android allows |

Built in M11 (`checkin/`, `work/CheckInWorker.kt`):

- **The interval is the server's,** within limits: the phone follows `interval_seconds` between 15 minutes (Android runs periodic work no more often) and 24 hours. A new value takes effect from the next period.
- **"Differs" means differs in what the alert rules look at:** the score, each item's state, and the apps named with their access. The time and the app version are left out of the comparison, so an unchanged phone does not send early.
- **A failed check-in is tried again** a few times, with growing waits, when trying again could help (no answer, a server error, "slow down"). A refusal, a rejected report and a wrong certificate are not retried until the next period: nothing would change.
- **A wrong certificate ends the attempt before anything is sent.** The screen and the log say so (`check-in: pin_mismatch`).
- **A clock more than 5 minutes off** is reported with the size and direction of the difference, from the server's time in the refusal (section 4).
- **The phone's log** records one line per attempt with the outcome as a single word. It never carries the server's address, the device ID, a token or the server's message.

Android may delay background work for apps that are rarely opened. The M3 probe measures the real cadence, and the missed-check-in threshold (12 hours) is deliberately loose for that reason.

## 6. Alert rules

Evaluated on the server at each check-in, plus a watchdog timer for silence. The rules are one Go package with no clock and no database of its own (`internal/alerts`); the store calls it inside the transaction that records the report, so an alert and its cause are saved together or not at all. A refused or replayed request raises nothing.

| Rule | Fires when | Priority | Repeats |
|---|---|---|---|
| `posture_drop` | An item of severity critical, high or medium goes from pass (or unknown) to fail, or the score falls by 10 or more since the previous report with no such item behind it | Urgent for a critical item, high for a high one, default for a medium one (added after the Phase 4 review: a medium item moves the score by a few points only, so it used to fail without a word); high for the score alone | Once per transition. A low-priority "recovered" note when it passes again |
| `risky_app_new` | A package appears in `risky` that was not there before, or gains a new kind of access | High | Once per package and access set |
| `missed_checkin` | No report for longer than `HS_MISSED_CHECKIN_SECONDS` | High | Once, then every 24 hours while silent. A "back online" note on return |
| `device_event` | A device is enrolled or revoked | Default | Once |

Details that the table leaves open:

- **The first report is a baseline.** It raises no posture or app alert: there is nothing to compare it with, and the owner is looking at the app at that moment. The same holds for a check the server has not seen from this device before (an app update adds one): its first value is recorded, not alerted.
- **One failure, one alert.** A check that stays failed, report after report, alerts once. So does one that goes fail, unknown, fail. The alert stays open until the check passes, which closes it with the "recovered" note.
- **Item and score together make one push.** When a serious item fails, its alert says the old and new score. The separate score alert is for a fall with no serious item behind it (several smaller checks, or checks that can no longer be read).
- **Apps are remembered with every kind of access they have ever had.** An app that loses an access and regains it, or leaves the list and returns, is not news. An app not listed for the whole retention period is forgotten, and would be news again.
- **Many apps at once make one push.** A phone restore that brings fifty apps back sends one alert that names the first ten and counts the rest.
- **The enrollment alert names the device, its ID, and the tunnel address it enrolled from,** and says how to revoke it. This is the owner's defence against a leaked enrollment link (section 3).
- **Silence is measured from the last report,** or from enrollment for a device that never reported. Revoked devices are not watched. For a while after the server starts (twice the check-in interval) the watchdog raises nothing: while the server was off no phone could report, and it must not blame the phone for its own silence.
- **Revoking a device closes its open alerts.**

Authentication failures (bad signature, replayed nonce, unknown device) are counted and visible through the admin tool. They do not page in v1.

**Delivery.** An alert is a row in the database first and a push second. A loop in the API sends the waiting rows to ntfy oldest first, at once when a request raises one and every 10 seconds otherwise, and marks each row when ntfy accepts it. If ntfy is down the rows wait and are tried again; sending stops at the first failure, so alerts arrive in the order they were raised. A push delivered more than 10 minutes late says when it was raised. If ntfy refuses one message outright (too long, malformed), a plain stand-in is pushed in its place that points to the history, so one bad message cannot hold back every alert behind it. Delivery is at-least-once: if the server stops between ntfy accepting a push and the row being marked, that one alert arrives twice. `scripts/admin.sh alerts` shows the history and what is still waiting; `scripts/admin.sh test-alert` sends one by hand.

Alert text is built on the server from values that were validated when the report was accepted (identifiers, package names, the device name the owner chose). The server knows a check only by its ID, so a push says `screen_lock`, not "Screen lock"; the app has the readable names.

Local notifications raised by the app itself, with no server involved: VPN not active, kill switch off, new app installed, check-in failing for more than 3 hours. The first two and the last exist because the server cannot say them: with the tunnel down, no report arrives and no push can be trusted to. They are raised only on an enrolled phone, only for a clear "fail" (an item that cannot be read raises nothing), once each, and are taken down when the cause is gone. "Failing" means the last attempt failed and more than 3 hours have passed since the last accepted report, or since enrollment if there has been none.

## 7. Data model and retention

SQLite, one file, in a volume.

| Table | Holds | Purged |
|---|---|---|
| `devices` | ID, name, public key, attestation chain, enrolled and revoked times, the tunnel address it enrolled from, last seen, last score | Never; revoked devices are kept as history. This is the one table that keeps something about a phone for good: its name, its key and its last score |
| `enroll_tokens` | Token hash, device name, expiry, used time | After 24 hours |
| `checkins` | Device, received time, score, payload JSON | After the retention period |
| `item_state` | Current state of each posture item per device, and since when | Overwritten in place |
| `known_risky_apps` | Package, every kind of access seen so far, first and last seen, per device | When not listed in a report for the retention period |
| `alerts` | Device, rule, key, priority, title and text, created, delivered (and how many tries), resolved | After the retention period. One exception: the newest alert of each device, rule and key that is still open stays until it is resolved. It is the current state ("this is wrong and has not been put right"), and without it the server could not say "back to normal" later |
| `nonces` | Device, nonce, expiry | After expiry (minutes) |
| `auth_failures` | Count of refused requests per day, reason and device. The device is left empty when it is unknown, so a stranger cannot fill the table with made-up IDs; the per-address limit bounds how fast it is written | After the retention period |
| `meta` | Schema version | Never |

A purge job runs hourly and at start-up. The schema has a version number, stored in `meta`. The tables `item_state`, `known_risky_apps` and `alerts` are version 2; a version 1 database (milestone 7) is upgraded in one transaction when the API first opens it, and a database from a newer version than the program is refused rather than touched. Retention is 90 days unless `HS_RETENTION_DAYS` says otherwise. AdGuard's query log is set to the same period when its configuration is first written; after that it is changed in AdGuard Home's admin page, not through `.env` (section 2.8). ntfy keeps messages 12 hours. Container logs are capped by size (three files of 10 MB per service), not by age; they hold no report bodies.

## 8. Android app

### 8.1 Shape

One Gradle module. Kotlin, Jetpack Compose, Material 3. minSdk 34, compileSdk and targetSdk 37.

| Package | Contents |
|---|---|
| `diagnostics` | The M3 device probes and their JSON export |
| `posture` | One class per check behind a common interface; scoring |
| `device` | The types shared by everything that reads the phone: a value or the reason it was refused, and the rule for app-op permissions |
| `audit` | App inventory, high-risk access detection, install source, the stored package list and its comparison |
| `enroll` | Enrollment link checks, the 5-minute window, the activity that receives a link |
| `net` | Pinned TLS client, request signer, the device key in the Keystore, the two server calls |
| `checkin` | The report, the rules around a check-in, the phone's own warnings |
| `work` | Audit and check-in workers |
| `notify` | Notification channels and local alerts |
| `ui` | Screens: Posture, Apps, Server, Diagnostics |
| `data` | What the app remembers about its server |

Stored state is kept in Android's `SharedPreferences`, in the app's private storage, with no database: the audit's list of package names, and for the server its address, pin, device ID, device name, check-in interval, and when the last attempts were made and how they ended. None of it is secret; the one secret, the device key, is in the Keystore. The plan named DataStore; what is stored is small, and a background job must have it on disk before its process ends, which a synchronous `commit` does without another library.

Libraries, kept deliberately few: AndroidX core and lifecycle, Compose, WorkManager, kotlinx.serialization. The plan named OkHttp for the pinned connection. Android's own `HttpsURLConnection` does the two requests the app makes, with a trust check of our own that accepts one key (section 2.5), so the app carries no HTTP library and one less dependency to keep patched. No dependency-injection framework, no analytics, no crash reporter, no WebView, no Google Play services.

### 8.2 Permissions

Every permission in the merged manifest must appear in this table. CI compares the two and fails on a mismatch. Names are written without Android's prefix (`android.permission.`) or the app's own package; a permission from any other namespace would have to be written in full, so it cannot pass under a familiar short name.

| Permission | Kind | Why it is needed |
|---|---|---|
| `INTERNET` | Normal | Check-ins to the server |
| `ACCESS_NETWORK_STATE` | Normal | Detect an active VPN and read Private DNS state |
| `QUERY_ALL_PACKAGES` | Normal | The app audit must see every installed app, not only those that interact with this one |
| `REQUEST_PASSWORD_COMPLEXITY` | Normal | Read the lock screen strength bucket |
| `QUERY_ADVANCED_PROTECTION_MODE` | Normal (to be confirmed in M3) | Read whether Advanced Protection is on |
| `POST_NOTIFICATIONS` | Runtime | Local alerts, the first being "new app installed". Asked for only when the owner taps "Allow notifications" on the Apps screen; without it the app works and the Apps screen says notifications are off |
| `RECEIVE_BOOT_COMPLETED`, `WAKE_LOCK`, `FOREGROUND_SERVICE` | Normal | Not requested by homeshield directly. Merged in by WorkManager so scheduled work survives a reboot |
| `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` | Signature, defined by the app itself | Not requested by homeshield directly. Added by AndroidX core as `dev.homeshield.app.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` so the app's own runtime-registered receivers cannot be reached by other apps. It grants nothing outside the app |

Deliberately **not** requested: camera, location, contacts, storage, phone state, usage access, local network access, overlay, accessibility, device admin, VPN service. M11 added no permission. Android 17 keeps apps that target it off the local network unless they hold the Local Network permission, and its documentation leaves VPN connections out of that rule, so reaching `10.8.0.1` through the tunnel should need nothing. The first half is confirmed: on an Android 17 emulator, where the test server is on the ordinary network, the app's connection attempts time out without the permission and succeed with it (VERIFICATION.md section 4). The second half, the tunnel, is not confirmed until the app is enrolled on the phone with the server deployed (SETUP.md section 16). If it turns out to be needed, the permission is added here with its reason before it is added to the manifest.

### 8.3 Hardening

- `allowBackup="false"` and no data extraction rules that include app data.
- homeshield's own exported components: the launcher activity and the enrollment link activity (`EnrollLinkActivity`, which any app or web page can start with a `homeshield://enroll` link). The second does one thing: it hands the link's text to the window described in section 3 and opens the Server tab. It draws nothing, keeps nothing, and a link sent outside the window changes nothing but a line on that tab saying a link was ignored. Nothing else is exported. Libraries add three more exported components, each guarded by a permission only the system holds: WorkManager's job service (`BIND_JOB_SERVICE`) and two diagnostic receivers from WorkManager and the AndroidX profile installer (`DUMP`).
- Cleartext traffic disabled. The TLS client trusts exactly one public key, speaks TLS 1.3 only, uses no proxy and follows no redirects.
- Release builds are minified, not debuggable, and signed only in CI.
- The device key never leaves the Keystore; the app stores no other secret.

### 8.4 Posture checks and scoring

Each item is `pass`, `fail` or `unknown`. `unknown` shows as "Check manually" with the path to the setting. A read that Android refuses, a value the app does not recognise and a check that crashes all become `unknown`. None of them can become `pass`.

| Item | Severity | Passes when | Unknown when |
|---|---|---|---|
| `lock_screen_set` | Critical | A secure lock screen is set | The read is refused |
| `lock_strength` | High | Android's strength bucket is medium or high | The read is refused |
| `vpn_active` | Critical | The active network is a VPN. Fails when it is not, and also when Android gives the app no network although Wi-Fi or mobile data is there and no VPN is up: that is what a dropped tunnel looks like with "Block connections without VPN" on (found in the Phase 4 review; to be confirmed on the phone) | The phone has no connection at all, for example airplane mode |
| `vpn_lockdown` | High | `always_on_vpn_lockdown` reads `1` ("Block connections without VPN") | Android holds no value for it, which is what the phone reported before any VPN was set up |
| `root_indicators` | Critical | No `su` binary in the usual places and no test-keys build | The read is refused |
| `patch_age` | High | The security patch is 60 days old or less | The patch level is not a date, or is dated more than 31 days after the phone's own date (a wrong clock) |
| `advanced_protection` | High | Advanced Protection is on | Android is older than 16, or the read is refused |
| `usb_debugging` | High | `adb_enabled` reads `0` | Any value other than `0` or `1`, including none |
| `wireless_debugging` | High | `adb_wifi_enabled` reads `0` | As above |
| `unknown_sources` | High | No app is allowed to install other apps | Android refuses to say for any one app |
| `developer_options` | Medium | `development_settings_enabled` reads `0` | As for `usb_debugging` |
| `private_dns` | Medium | Automatic or Off. Android stores nothing until the setting is first changed, and that reads as Automatic | A mode other than off, automatic or hostname |
| `play_protect` | Medium | Advanced Protection is on, because it keeps scanning on | Always, without Advanced Protection: no API exposes the switch |
| Theft Detection Lock, Offline Device Lock, Intrusion Logging, the always-on VPN app being WireGuard | Not scored | Listed under "Not scored: check these yourself"; no API exposes them | |

Notes on single items:

- `unknown_sources` uses the rule Android applies itself: an app may install other apps when its app-op is "allowed", or is "default" and the permission is granted. System apps are judged the same way, so the result should match Settings > Apps > Special app access > Install unknown apps. The names of the apps appear on screen only.
- `private_dns` is judged for this setup. A Private DNS provider is a sound choice in general, but here it sends lookups past AdGuard Home, so it fails.
- `play_protect` shows a hint when it is unknown: `package_verifier_user_consent` read `1` on the owner's phone with scanning on. The hint never changes the state.
- `root_indicators` is weak evidence, and the screen says so when it passes. The screen also carries a standing note that this list cannot detect spyware or a system that has been taken over (THREAT-MODEL.md).

Weights: critical 25, high 15, medium 8. Score = 100 × (weight of passing items) ÷ (weight of items that are pass or fail), rounded down. Unknown items are left out of both. If any critical item fails, the score is capped at 49, and the screen also shows what it would be without the cap, so the effect of each other item stays visible. If no item could be read there is no score at all, and the screen says so.

USB debugging and developer options are needed to update homeshield over ADB. Turning them on will lower the score and raise an alert. That is intended: it shows the alert path works, and it is a reminder to turn them off again.

**The screen.** The checks run every time the app comes to the front, so a change made in Settings shows on return, and again on "Check again". Items are grouped: failing first, then "check manually", then passing. The posture checks do not run in the background yet; that arrives with check-ins (section 5.3).

**Deep links.** Tapping an item opens the most specific Settings page Android offers, then falls back to a broader one, then to the main Settings page. If nothing opens, the app shows the path in a message. Android has no public page for Private DNS or Advanced Protection, so those open the page that contains them.

| Items | Opens | Then tries |
|---|---|---|
| `lock_screen_set`, `lock_strength` | The screen lock chooser (`ACTION_SET_NEW_PASSWORD`) | Security settings |
| `vpn_active`, `vpn_lockdown`, the always-on VPN reminder | VPN settings | |
| `usb_debugging`, `wireless_debugging`, `developer_options` | Developer options (exists only while they are on) | |
| `unknown_sources` | Install unknown apps | |
| `patch_age` | System update | |
| `private_dns` | Network & internet | |
| `advanced_protection`, the theft and intrusion-logging reminders | Security settings | |
| `play_protect` | Play Protect's page in Google Play services (`com.google.android.gms.settings.VERIFY_APPS_SETTINGS`, not a public Android API) | Security settings |
| `root_indicators` | Nothing: there is no setting to change | |

### 8.5 App audit

**What is read.** Seven kinds of access, each from the call the M3 device probe tried on the owner's phone.

| Access | Read from | Should match in Settings |
|---|---|---|
| `accessibility` | `AccessibilityManager.getEnabledAccessibilityServiceList` and the `enabled_accessibility_services` setting. Both are read and the results joined, so a service missing from one still shows | Accessibility: services that are switched on |
| `device_admin` | `DevicePolicyManager.getActiveAdmins()` | Security & privacy > More security & privacy > Device admin apps: the ones switched on |
| `notification_listener` | `NotificationManagerCompat.getEnabledListenerPackages` | Notifications > Notification read, reply and control: "Allowed" |
| `overlay` | App-op `SYSTEM_ALERT_WINDOW` | Apps > Special app access > Display over other apps: "Allowed" |
| `usage_access` | App-op `GET_USAGE_STATS` | Special app access > Usage access: "Allowed" |
| `all_files` | App-op `MANAGE_EXTERNAL_STORAGE` | Special app access > All files access: "Allowed" |
| `install_packages` | App-op `REQUEST_INSTALL_PACKAGES` | Special app access > Install unknown apps: "Allowed" |

**The rule for the four app-op kinds.** For every app whose manifest asks for the permission, the app reads the app-op mode. The app holds the access when the mode is "allowed", or when the mode is "default" and the package manager reports the permission as granted. Most preinstalled apps are in the second group. This is the rule Android applies itself, so the count should equal the number of "Allowed" entries in Settings.

**What cannot be read is never shown as "none".**

- If Android refuses the mode of even one app, there is no telling who holds that kind. The card then lists every app that has asked for it, headed "N asked" and saying that Android would not say which are allowed (`access_basis` `requested`).
- If a whole kind cannot be read, its card says "could not be read" and "Check this one in Settings".
- If only one of the two accessibility readings works, the card says the list may be short.
- The accessibility and device admin readings have not yet been seen to list another app on the owner's phone (docs/VERIFICATION.md, device probe item 4). Until they have, an empty list for either says "None found. This reading has not yet been confirmed on this phone, so compare it with Settings." Every card has a "Compare with Settings" button that opens the matching page.

**Where an app came from.** From `PackageManager.getInstallSourceInfo`, in this order: the installer of record (Play, the shell, the system's file installer, any other app), then the declared package source, then whether it is part of the system image. An `adb install` on Android 17 leaves no installer of record and shows only as initiated by the shell. An app whose source Android refuses to give is treated as "no record", never as from Play.

| Shown as | Source words | Meaning |
|---|---|---|
| From the Play Store | `play` | |
| Preinstalled | `preinstalled` | Part of the system image |
| Sideloaded | `local_file`, `adb`, `unknown` | Put on the phone by hand from a file or over a cable, or with no record of how |
| Not from Play: installed by *name (package)* | `other_installer` | Another store, a browser (a web app, for one), a management tool |

Every app that is not from Play and not preinstalled is listed under "Not from the Play Store" with its installer, sideloaded ones first and marked in words and colour.

**New apps.** The app keeps the list of installed package names from its last look. A package in the current list and not in the stored one is new.

- The first look stores the list and reports nothing.
- An update keeps its package name, so it is not new. An app removed and installed again is.
- If the current list is less than half as long as the stored one, the read is taken as broken: it is neither compared nor stored, so one bad read cannot make every app look new on the next good one.
- The comparison runs in the background job every 15 minutes (Android may run it later on an idle phone) and at once when Android reports an app added or removed while homeshield is open. The second needs a receiver registered only while the app is on screen; it is not exported, and nothing is declared in the manifest for it.
- Apps installed within the last 7 days are also listed at the top of the Apps screen, from the install time Android records, whether or not a notification was shown.

**The notification.** One notification for each look that finds new apps, on its own channel ("New apps", high importance). It names each new app, up to five: its name, its package name, where it came from, and any high-risk access it already holds. Sideloaded apps come first. Tapping it opens the Apps screen. On a locked screen it shows the app names unless the phone is set to hide sensitive notification content, in which case it shows only "homeshield: a new app was installed". The notification is raised by the phone itself; no server is involved, so it works before enrollment and without the tunnel.

**App names are not trusted.** An app chooses its own name, and that name appears next to homeshield's own words. Before it is shown anywhere it is cut to one line of at most 40 characters, with line breaks and invisible or direction-changing characters removed, so a name cannot pose as a second line of a notification. The package name is always shown with it.

**What stays on the phone.** The full list of apps, the names of apps, install times and the stored package list never leave the phone. A check-in (from M11) carries only what section 5.1 allows. The line the app writes to the system log holds counts only.

**What this does not do.** It shows what Android reports. It cannot find an app that hides from Android, and it does not judge whether an app misuses access it was given for a good reason. See "Out of scope, stated outright" and "The self-grading limit" in docs/THREAT-MODEL.md.

## 9. Remote commands: design on paper, not built in v1

SCOPE.md requires remote lock and wipe to be designed before they are built. This section is that design. Nothing here exists in v1 except the empty `commands` array in the check-in response.

**Principles**

1. **The server relays; it does not command.** The key that signs commands is not on the server. Compromising the server (T5, T7) must not be enough to lock or wipe the phone.
2. **The phone pulls.** Commands are collected at check-in. The phone opens no listening port. A push may be used as a hint to check in sooner, and carries no authority.
3. **Wipe needs two things held in two places.**

**Keys**

- *Command key:* an Ed25519 key pair generated on Ryan's laptop by the `hsctl` tool. The private key stays on the laptop, encrypted with a passphrase. The public key is installed on the phone in a one-time ceremony: shown as a fingerprint on both, confirmed by hand.
- *Wipe secret:* a random secret generated on the phone and shown once as a QR code for Ryan's authenticator app. The phone keeps it encrypted under a Keystore key. The server never sees it.

**Command envelope**

```json
{
  "v": 1,
  "id": "<random 128-bit>",
  "device": "<device ID>",
  "type": "lock",
  "counter": 17,
  "issued_at": 1798000000,
  "expires_at": 1798000600,
  "wipe_code": null
}
```

Signed as a whole with the command key. `hsctl` uploads the signed blob to the server over the tunnel; the server stores it and hands it out at the phone's next check-in.

**Phone checks, in order.** Any failure discards the command and reports the reason.

1. Signature valid for the installed command key.
2. `device` is this device.
3. Current time is between `issued_at` and `expires_at`, and the lifetime is at most 10 minutes.
4. `counter` is greater than the highest counter this phone has ever accepted. The phone stores that value durably; this is the replay protection, and it also makes the order of commands unambiguous.
5. For `wipe` only: `wipe_code` is a valid time-based one-time code for the wipe secret at `issued_at`, give or take one 30-second step.

Five bad wipe codes disable wipe commands for 24 hours and raise an alert. A failed check never triggers a wipe.

**Execution and acknowledgement.** `lock` calls `lockNow()` (device admin). `wipe` calls `wipeDevice()` (device owner). The phone posts a signed acknowledgement for `lock`; for `wipe` it posts "accepted" first, then wipes.

**Open questions to settle when this is built**

- A lost phone that has rebooted is locked before first unlock. Whether the app can run, the VPN can connect and a check-in can happen in that state decides whether remote wipe works when it matters most.
- Expiry of 10 minutes against an hourly check-in means a command usually expires before it is collected. The command needs either a much longer lifetime, with the risks that brings, or a push-triggered early check-in.
- Whether a wipe that also clears factory reset protection is ever wanted.

**What v1 does so this is not blocked:** a versioned signing scheme, a check-in response with a `commands` field, a device table with room for a counter, and nothing else.

## 10. Build and supply chain

| Control | How |
|---|---|
| Container images | Pinned by digest in the compose file and Dockerfiles; a CI script fails on any unpinned image |
| Alpine packages inside our images | Installed from the pinned Alpine release's signed repositories, **not** pinned to exact versions: Alpine deletes a package version when it publishes a fix, so an exact pin would break the build on every security update. Each image records the versions it was built with in `/usr/share/homeshield/packages.txt` |
| GitHub Actions | Pinned by commit SHA; same script checks |
| Gradle | Version catalog with exact versions, no dynamic versions; wrapper checksum verified |
| Go | Modules pinned by hash in `go.sum`; built with `-mod=readonly` after `go mod verify`, in a Go image pinned by digest |
| Updates | Dependabot for Gradle, Go modules, Docker, Compose and GitHub Actions. It does not cover Alpine packages; rebuilding the image picks up their fixes |
| Secrets | gitleaks in CI on every push, with its built-in rules and two of our own for the secrets this project produces (the passwords and token in `.env`, WireGuard keys); CI first proves the scanner catches a made-up example of each. `.env`, peer files and keystores gitignored |
| Release | Tag-triggered workflow only. Builds, signs with the keystore from secrets, verifies with `apksigner`, publishes the APK and its SHA-256 |
| Install | `adb install`. SETUP.md records the signing certificate fingerprint to compare against |
| Test-only build | A third build type, `smoke`, is the release build plus the Local Network permission (`android/app/src/smoke`). The emulator test installs it to enroll with a server on the emulator's ordinary network, which Android 17 closes to apps without that permission. The release workflow never builds it, and the permission check in CI runs on the release APK |

## 11. Deployment targets

| | Oracle VM (interim) | MacBook (final) |
|---|---|---|
| Architecture | arm64 | arm64 |
| Docker | Native on Ubuntu | Inside a Linux VM (OrbStack, or Colima) |
| WireGuard | Kernel module | Kernel module if the VM has it, otherwise the userspace fallback in the image |
| Public port | Cloud network rule (Oracle's security list). On the VM itself Docker opens the published port; no separate host rule is added, and `ufw` stays off | Router port forward, if the ISP allows inbound |
| Differences in the repo | `.env` only | `.env` only |

Moving from one to the other is a fresh install, not a copy: new keys, new certificate, new enrollment. See the migration checklist in SETUP.md (written in M12).
