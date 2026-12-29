# PLAN: homeshield v1

Status: approved 2026-12-23. Built one milestone at a time, with a stop after each.

Inputs: [SCOPE.md](SCOPE.md), [docs/VERIFICATION.md](docs/VERIFICATION.md), [LATER.md](LATER.md).

## Decisions

### Answered by Ryan, 2026-12-23

1. **Play Integrity moves to LATER.** SCOPE.md must-have 2 and LATER.md are amended.
2. **Android builds run in the Claude session.** `dl.google.com` is allowed in the session's environment so the Android SDK can be installed and the app compiled and unit-tested before pushing.

### Made by Claude, approved with the plan

3. **API in Go.** Standard library plus `modernc.org/sqlite`. One static binary, small image, few dependencies to pin.
4. **Self-built WireGuard image** (Alpine, `wireguard-tools`, `nftables`, QR tool, userspace fallback), a few hundred lines of shell that we own. The firewall in this container is the security boundary for the whole server, so I want it explicit and reviewed, not inherited. It also covers the case where the Mac's Docker VM has no WireGuard kernel module. Fallback if it proves fiddly: `linuxserver/wireguard`.
5. **Services share the WireGuard container's network namespace** and listen on the tunnel address `10.8.0.1`. Only UDP 51820 is published. Addresses: AdGuard DNS `:53`, AdGuard admin `:3000`, API `:8443` (TLS), ntfy `:2586` (TLS).
6. **Full tunnel on the Oracle VM**, same as the final design. Android's "block connections without VPN" only makes sense with all traffic routed, and I want the kill switch exercised from day one. Cost: your traffic exits from a datacenter address for a few weeks and some sites will add CAPTCHAs.
7. **TLS inside the tunnel uses a self-signed certificate** generated on the server. The app learns the certificate's public-key hash at enrollment and pins it. No domain, no public CA.
8. **Enrollment by deep link.** The server prints a QR code holding a `homeshield://enroll` link (server address, certificate pin, one-time token). You scan it with the system camera, which opens the app. The app needs no camera permission.
9. **Alerts reach you through the ntfy Android app** plus one more subscriber (a laptop on the tunnel), and the homeshield app raises local notifications for things it sees itself (VPN down, new app), which work even when the server is unreachable.
10. **No in-app updater.** Updates are `adb install -r` of the APK from the GitHub Release.
11. **`adb install`, no developer registration for now.** One stable signing key from the first release keeps registration possible later.
12. **SDK levels:** minSdk 34, compileSdk and targetSdk 37.
13. **Defaults:** check-in hourly, missed-check-in alert after 12 hours, retention 90 days. All configurable in `.env`.

## What I can and cannot verify myself

| Verified by | What |
|---|---|
| Me, in this session | Go unit tests, shell lint, Kotlin unit tests and lint |
| GitHub Actions | Everything above, secret scan, the server stack end to end with a test client inside a real WireGuard tunnel, signed APK build |
| You, on real hardware | Anything on the Pixel, the Oracle VM, your router and the MacBook. I cannot reach these. Milestones that need you say so under "Needs you" |

## Milestones

Order is chosen so the things only you can test (the phone, the cloud VM) start early, because those have the longest turnaround.

### M1. Threat model and architecture
- [x] Written 2026-12-23. Self-check below passed; awaiting Ryan's read.

**Trace, must-haves to design:** 1 server stack → ARCHITECTURE §2; 2 posture → §8.4; 3 app audit → §8.5; 4 check-in and alerting → §3 to §6; 5 CI and release → §10. **Security requirements:** secrets → THREAT-MODEL "Secrets" and §2.9; device key and pinned certificate → §2.5, §3, §4; remote commands on paper → §9; permissions → §8.2; pinning → §10; retention → §7. **Adversaries:** T1 thief, T2 hostile network, T3 malicious app, T4 lost device each list what v1 does and what it does not.

**Goal:** the design documents SCOPE.md requires before any code.

**Files:** `docs/THREAT-MODEL.md`, `docs/ARCHITECTURE.md`, `README.md`.

- THREAT-MODEL: assets, the four adversaries (opportunistic thief, hostile network, malicious app, lost device), what v1 does and does not defend, the trust placed in the interim cloud host, and the self-grading limit.
- ARCHITECTURE: network layout and firewall rules, enrollment, request signing (canonical string, timestamp window, nonce replay cache), data model, alert rules, retention, the Android permission table with a justification per permission, and the signed remote-command format designed on paper for LATER.

**Verify:** you read both. Each adversary maps to at least one mitigation or an explicit "not defended". Every v1 must-have traces to a section.

**Routing:** opus, high effort, main thread.

### M2. Repository scaffold and CI baseline
- [x] Done 2026-12-23. CI green on commit `f14edb5`.

**Goal:** hygiene in place before the first line of product code.

**Files:** `.gitignore`, `server/.env.example`, `.github/workflows/ci.yml`, `.github/dependabot.yml`, `.gitleaks.toml`, `scripts/check-pins.sh`, `scripts/test-check-pins.sh`, `scripts/install-gitleaks.sh`, `scripts/test-secret-scan.sh`.

- CI jobs: secret scan (gitleaks, pinned and checksum-verified, over the full history), shell lint, a check that every image and GitHub Action is pinned by digest or commit SHA.
- Dependabot for GitHub Actions now. Gradle, Docker, Compose and Go module entries are added in the milestone that creates each directory, so Dependabot never reports a missing manifest.

**Verify:** CI is green on the branch. Instead of a throwaway branch, every CI run first plants a freshly generated private key and access token in a temporary repository and fails unless the scanner catches them, including one left only in history. Ryan can still run acceptance check 14 by hand on a branch of his own.

**Left for Ryan:** turn on Dependabot alerts in the repository's security settings (the session's GitHub access cannot change that setting).

**Routing:** sonnet, low effort, main thread.

### M3. Android skeleton, signed release pipeline, device probe
- [x] Built and checked in CI (2026-12-23)
- [x] Hands-on steps done (2026-12-24). Acceptance checks 6 and 13 pass. Three probe questions stay open and are carried to the milestones that need them (below)

**Checked so far (commit 5d60c7e):** CI builds the release APK and passes 29 unit tests and lint with no findings. The permission check passes: all 9 permissions in the APK are in the ARCHITECTURE.md table. A separate CI job installs a release build, signed with a throwaway key, on an Android 17 emulator, taps Run checks, and sees all 14 probes finish with no crash. The signing check was tried with a throwaway key: it passes on a match and fails on a mismatch or an unsigned APK.

**Checked 2026-12-24:** the Release workflow with the real key. Release `v0.0.1` was published with the APK and its checksum, and the workflow's signature check matched the fingerprint recorded in `android/signing-cert.sha256` (the workflow half of acceptance check 13).

**Checked 2026-12-24 on the Pixel 8 Pro (Android 17, patch 2026-12-05):** `adb install` of `v0.0.1` printed Success, the app opened, and all 14 probes finished with no error. The full answers are in VERIFICATION.md under "Device probe results". Short version: Advanced Protection state is readable, the app sees every installed package, other apps' special access is readable without refusal, and StrongBox key generation with attestation works.

**Acceptance check 6 passes:** the first install was done with Advanced Protection off, then Advanced Protection was switched on and `adb install -r` of `v0.0.2` succeeded, keeping the app's data. The app read the mode as off before and on after. Updates over `adb` therefore work with Advanced Protection on, which is what every later release needs.

**Still open, carried forward:**
- Ryan's comparison with Settings (2026-12-24): device admins, notification access and install-unknown-apps agree. **Accessibility may not agree**: the app saw no enabled service, Settings shows two entries as on. Display over other apps is not yet comparable (need the number allowed, not listed). Both wait on a second report.
- Background job cadence over a full day (M11 depends on it). First 2.3 hours: runs 63 and 75 minutes apart.
- The three probes that need the tunnel (reach `10.8.0.1`, Private DNS under the tunnel, the kill-switch setting). These move to M6.

**Fixed after the first device run, confirmed on the phone in `v0.0.2`:** the shared report included the phone's own Wi-Fi address inside one error message, which SETUP.md said it would not; that message is now reduced to the kind of failure. An `adb` install was labelled "unknown" because Android 17 records the shell as initiator, not installer; it is now labelled as an `adb` install.

**Added beyond the planned files:** `scripts/version-code.sh`, `scripts/verify-gradle-wrapper.sh`, `scripts/verify-apk-signature.sh`, `scripts/emulator-smoke-test.sh` and `.github/workflows/android-smoke.yml`. Two secrets are needed, not four.

**Goal:** a signed APK on your phone as early as possible, carrying a Diagnostics screen that answers the eleven untested questions in VERIFICATION.md from the real device.

**Files:** `android/` (Gradle project, version catalog with pinned versions, one Compose activity, `diagnostics/` package, unit tests), `.github/workflows/release.yml`, additions to `ci.yml`, `scripts/check-permissions.sh` (fails CI if the merged manifest and the ARCHITECTURE.md permission table differ), `docs/SETUP.md` (signing key and install sections).

- Diagnostics runs each probe, shows pass, fail or "blocked" with the raw result, and has a Share button that exports the results as JSON.
- Release workflow: on a `v*` tag, build the release APK, sign it with the keystore from GitHub secrets, verify the signature, attach it to a GitHub Release with its SHA-256.
- Manifest holds only the permissions the probes need; each one is already in the ARCHITECTURE.md table.

**Verify:** CI builds and unit tests pass. Tag `v0.0.1` produces a Release with a signed APK (acceptance checks 6 and 13).

**Needs you:**
1. Create the signing keystore with `keytool` on your own computer and add two GitHub secrets (SETUP.md gives exact commands). I never see the key.
2. `adb install` the APK with Advanced Protection **on**, and tell me whether it installed. This is the single most important unknown in the plan.
3. Open Diagnostics, tap Share, and send me the JSON.

**If `adb install` is blocked by Advanced Protection**, we stop and choose between: install with Advanced Protection off and switch it back on afterwards (updates then need the same dance); or a private Play internal-testing track, which needs a $25 developer account. I will not work around the block.

**Routing:** sonnet, medium effort, main thread. Opus if the probe results contradict the docs.

### M4. WireGuard container, firewall and peer script
- [x] Done (2026-12-23), checked in CI and by breaking the firewall on purpose

**Checked:** the integration test passes in CI with the kernel's WireGuard and with the userspace fallback: 49 checks each. It covers every item in "Verify" below, plus: services on the listed ports reachable only from the tunnel and only on the tunnel address, the server key and peers surviving a restart, and the container restarting itself when its firewall is deleted.

**Does the test really test the firewall?** Each rule was removed in turn and the test rerun. Removing the private-range rule, the tunnel-services rule, the public-side rule or the routing rule each made the test fail, as it should. Two things came out of this:
- The first version of the "outsider cannot route through the server" check could not fail, because Docker's own rules blocked that path in the test network. It was rewritten and now fails when the rule is removed.
- Removing only the peer-isolation rule does not fail the test, because the private-range rule also covers the tunnel's addresses (10.8.0.x is inside 10.0.0.0/8). With both removed the test fails. The explicit rule stays as a second layer.

**Not checked:** a real phone connecting over the internet (M6), IPv6 (the test hosts have none; the rule is one line, dropped before anything else), and Docker on macOS (M12).

**Changed from the plan:** nftables instead of iptables (one file, loaded in one atomic step, IPv4 and IPv6 together). `init.sh` creates `.env` but has no secrets to generate yet; those arrive with AdGuard (M5) and ntfy (M8). Files beyond the list: `server/wireguard/{settings,peer,health}.sh`, `server/scripts/list-peers.sh`, `server/test/{Dockerfile,client-up.sh}`.

**Decision for you:** Alpine packages inside the image are not pinned to exact versions (the base image is, by digest). Reason and trade-off are in ARCHITECTURE.md section 10.

**Goal:** the tunnel, and the firewall that keeps everything else private.

**Files:** `server/compose.yaml`, `server/wireguard/Dockerfile`, `server/wireguard/entrypoint.sh`, `server/wireguard/firewall.sh`, `server/scripts/init.sh`, `server/scripts/add-peer.sh`, `server/scripts/remove-peer.sh`, `server/test/integration.sh`, `server/test/compose.test.yaml`, CI job.

- Keys are generated on first start into a volume, never into the repo. `init.sh` creates `.env` with generated secrets.
- Firewall exactly as ARCHITECTURE.md §2.3: only UDP 51820 from outside; from the tunnel only the listed service ports; no forwarding to private ranges or between peers; IPv6 dropped.
- `add-peer.sh <name>` creates a peer and prints its config as a QR code, without keeping the peer's private key. `remove-peer.sh <name>` revokes one. Supports more than one peer (phone, laptop).

**Verify:** CI integration test brings the stack up on a runner, starts a client container with a generated peer config, and asserts: handshake completes, client reaches `10.8.0.1`, client reaches the internet through the tunnel, client cannot reach a private address through the tunnel, a removed peer can no longer connect, and a scan from outside the tunnel finds only UDP 51820.

**Routing:** sonnet, medium effort, main thread. Opus for a second read of `firewall.sh`.

### M5. AdGuard Home inside the tunnel
- [x] Done (2026-12-23), checked in CI

**Checked:**
- `integration.sh` (72 checks, kernel and userspace WireGuard): a tunnel client resolves a name through `10.8.0.1` over UDP and TCP; a domain on the blocklist gets a blocked answer while the upstream itself would answer it; no IPv6 addresses are handed out; the admin page loads from the tunnel, refuses requests without a login, accepts the seeded password and rejects a wrong one; the setup wizard is not running; the password is stored only as a hash; from outside, no DNS answer and no admin page, on either address. AdGuard runs as an unprivileged user with no capabilities.
- The item carried over from M4: after the `wireguard` container restarts by itself, DNS through the tunnel works again without anyone touching it. With the guard removed, this check fails, as it should. A restart of the Docker daemon (a reboot, in effect) was tried by hand in the build session: both containers came back and reconnected.
- `defaults.sh` (10 checks): a fresh copy started with `init.sh` and plain `docker compose up`, no test overlay. The default encrypted upstream (Quad9 over HTTPS) answers, and the real blocklist downloads and blocks an ad domain.

**Not checked:** DNS from a real phone (M6). The fallback resolver was not exercised (that needs the upstream to be down).

**Changed from the plan:** the admin password is kept in `.env` and hashed when the config is first written, instead of `.env` holding the hash. Files beyond the list: `server/adguard/Dockerfile` (the seed image), `server/common/netns-guard.sh`, `server/test/defaults.sh` and its CI job. `init.sh` now generates the password and can be run again safely.

**Decision for you:** the upstream resolver. Default is Quad9 (non-profit, Swiss, blocks known-malicious domains), with Cloudflare used only if Quad9 does not answer. Whoever runs the upstream sees every query, coming from the server's address. Say if you prefer another.

**Goal:** filtered DNS for tunnel clients, with no setup wizard and no public listener.

**Files:** `server/compose.yaml`, `server/adguard/seed.sh`, `server/adguard/AdGuardHome.yaml.tmpl`, `server/test/integration.sh`.

- Config template is generated from the pinned image version, then seeded on first start with the admin password hash from `.env`.
- Encrypted upstream resolvers, a default blocklist, query log retention matching the project retention setting.
- Carried over from M4: if Docker restarts the `wireguard` container by itself (it does when the firewall check fails), services that share its network are left attached to the old, dead network until they restart too. Nothing is exposed, but they are unreachable. M5 must make them follow a `wireguard` restart, and test it.

**Verify:** integration test: a tunnel client resolves a normal name through `10.8.0.1`, gets a blocked answer for a known ad domain, and port 53 is closed from outside the tunnel. Admin page loads only from inside.

**Routing:** sonnet, medium effort, main thread.

### M6. First deployment on Oracle Cloud
- [x] Guide and `doctor.sh` written and checked in CI (2026-12-24)
- [ ] Deployment and acceptance checks 1 to 4 on Ryan's side ("Needs you" below); the milestone is not closed until these are in
- Paused at the owner's request (2026-12-29). Oracle returned "Out of capacity" for the free ARM shape in every availability domain on two days running. The owner chose to wait for the MacBook, expected in about a week, instead of paying for a server in between. Until a server exists, everything that needs one stays open: acceptance checks 1 to 4, the two VPN posture items in check 7, the server half of check 9, and checks 10 to 12 on real hardware.

**Checked so far:** `doctor.sh` reports a healthy stack as clean and reports a stopped AdGuard and a deleted firewall as problems (in `defaults.sh`, 13 checks). All server tests now also run on arm64 runners, the VM's architecture: 72 checks with the kernel's WireGuard, 72 with the userspace fallback, 13 from a fresh copy with real DNS.

**Not checked:** anything on Oracle itself. The console steps in SETUP.md sections 8.2 and 8.3 come from Oracle's documentation and guides and are marked as such. Whether Docker's own rules are enough to pass the WireGuard port through the firewall on Oracle's Ubuntu image is expected but untested; SETUP.md section 13 says what to send me if the phone does not connect.

**Added beyond the planned files:** arm64 runners in CI, log size limits in `compose.yaml`, a test for `doctor.sh`.

**Goal:** your phone on your own VPN with your own DNS. This is the first milestone with everyday value.

**Files:** `docs/SETUP.md` (Oracle section: account, VM, network rule, host firewall, Docker, clone, `.env`, start, add peer; phone section: WireGuard app, always-on VPN, kill switch, Private DNS setting), `server/scripts/doctor.sh` (prints container health and what is listening where).

- Carried over from M5: with Private DNS on "Automatic", Android probes the resolver for encrypted DNS on port 853, which the firewall silently drops. Check on the phone that lookups are not slow to start after connecting; if they are, answer that port with a refusal instead of silence.

**Verify (you):** acceptance checks 1 to 4. `doctor.sh` output is clean. Record in SETUP.md what the Oracle console shows for outbound data allowance and idle policy.

**Needs you:** Oracle signup (credit card), about an hour following SETUP.md, and a second device or mobile data to scan from outside. I stay on hand for errors.

**Routing:** sonnet, low effort for the docs; opus, high effort if something fails on the VM for an unclear reason.

### M7. API core: enrollment, signed check-ins, storage
- [x] Built, reviewed and checked in CI (2026-12-24)
- [ ] Deployed on Oracle (waits on M6's deployment; nothing new to do there except `git pull` and `docker compose up -d --build`)

**Checked:**
- Go tests (34 tests across 5 packages, run with the race detector) cover every item in "Verify" below, plus: a second device's key, a body or path changed after signing, non-P-256 keys, duplicated headers, the body cap, invalid reports, a revoked device, and that logs hold no report contents or tokens.
- **Do the tests really test it?** 28 security checks were removed one at a time in a scratch copy (signature not verified, replay accepted, token reusable, expiry ignored, pin not checked, and so on). The tests failed for all 28.
- The integration test now enrolls and checks in through the real tunnel with `hsctl`: 110 checks, passing locally (userspace WireGuard). It also confirms the API cannot be reached from outside the tunnel, even by an outsider who has a route to the tunnel address, that it listens on the tunnel address only, that TLS 1.2 is refused, and that the API follows the `wireguard` container through a restart. Two deliberate breakages (API listening on every address; restart guard removed) each made it fail.
- CI on the first push of this milestone: all jobs green on x86 and arm64, kernel and userspace WireGuard.

**Independent review** (a separate reviewer with no view of how the code was written, reading `internal/auth` and the code that uses it): no critical or high findings; no way found to get a request accepted without the enrolled key, or to enroll without a valid unused token. Two medium and five low findings, all fixed:
- Medium: the rate limit was applied per address before authentication, so any app on the phone could have blocked every check-in with rubbish. Now only refused requests are limited; a signed request always gets through. Tested.
- Medium (a gap in the design, not the code): someone who sees the enrollment QR code in time could enroll in the phone's place without the owner noticing. The link cannot prevent that, so it is now visible: reuse of a token is counted separately, devices are listed with the address they enrolled from, and a link for an already enrolled name prints a note. The enrollment alert in M8 closes the rest. Written up in ARCHITECTURE.md section 3.
- Low: nonces were forgotten one second after their window closed (now an hour); database commits could be lost on power failure (now durable); the clock hint in a refusal went to anyone who knew a device ID (now only after the signature verifies); a non-JSON enrollment body was answered before any check (now the generic refusal); one sentence of the spec did not match the code (spec corrected).

**Different from the plan:** the API creates its own certificate at first start, so there is no `gen-cert.sh`. `scripts/admin.sh` was added beside `enroll.sh`. The signing vectors hold a public key and signatures only; no private key is in the repository.

**Not tested:** the Android side of any of this (M11). Whether the Go client's idea of "pinned TLS" matches what the Android HTTP stack does is an M11 question; the server side is the same either way.

**Goal:** the server accepts authenticated posture reports and stores them.

**Files:** `server/api/` (Go module: `cmd/homeshield-api`, `cmd/hsctl`, `internal/auth`, `internal/store`, `internal/httpapi`, `internal/retention`), `server/api/Dockerfile`, `server/scripts/gen-cert.sh`, `server/scripts/enroll.sh`, `testdata/signing-vectors.json`, `server/compose.yaml`.

- Endpoints: enroll (one-time token plus device public key), check-in (signed), health.
- Every request after enrollment is signed with the device key over method, path, timestamp, nonce and body hash. The server rejects stale timestamps and reused nonces.
- `hsctl` is a small command-line test client that enrolls and checks in with a software key. It lets the server be tested end to end before the app can do it, and is what CI uses.
- `signing-vectors.json` holds fixed test cases that both the Go server and, later, the Kotlin client must reproduce, so the two implementations cannot drift apart.
- Retention purge job on a timer.

**Verify:** Go tests cover valid signature, wrong key, stale timestamp, replayed nonce, reused enrollment token, and retention purge with a fake clock. Integration test enrolls and checks in through the tunnel with `hsctl`, and confirms the API is unreachable from outside it.

**Routing:** sonnet, medium effort, main thread. Then a fresh-context opus subagent reviews `internal/auth` only.

### M8. ntfy and alert rules
- [x] Built and checked locally (2026-12-24)
- [ ] Deployed on Oracle, phone and laptop subscribed (your steps: SETUP.md section 14, and "What to report back for M8")

**Checked:**
- Go tests (63 across 9 packages now, run with the race detector) for every rule, with made-up clocks: baseline on the first report, each state change of a check (14 cases), score drop at 9, 10 and more, new apps and gained access, missed check-in at the threshold, just past it, and its 24-hour repeat, the return note, enrollment and revocation alerts. Also the delivery loop (ntfy down, order kept, retry, nothing sent twice), the watchdog (grace period after start), and the upgrade of a milestone 7 database to schema version 2 with its data kept.
- **Do the tests really test it?** 60 rules and safeguards were broken one at a time in a scratch copy (a failed check alerting on every report, the enrollment alert leaving out the address, a failed push marked as delivered, and so on). The first pass missed two: one check recovering could have closed another check's alert unnoticed, and a refused token could have been mistaken for a refused message. Both now have tests, and the tests fail for all 60.
- Integration test, 167 checks, passing locally (userspace WireGuard). New in this milestone: alerts are read from the ntfy topic the way the phone will read them (through the tunnel, over TLS, pinned to the server's key, with the owner's password). A degraded report produces an urgent alert and an app alert, once and not once per check-in; recovery produces a note; a device that stays silent produces a missed-check-in alert, once; with ntfy stopped an alert waits and is pushed when ntfy returns; revoking is announced. Access rules: no reading without the password, the owner cannot publish, the API's token cannot read, nothing reaches any other topic, and ntfy is unreachable from outside the tunnel even with a route and the password.
- The same integration test run against a deliberately weakened ntfy (open by default, and without the wrapper that restarts it): exactly 9 checks failed, the 6 access checks and the 3 restart checks, and nothing else.
- The default-settings test (22 checks): `init.sh` generates the ntfy secrets, also into an `.env` from before this milestone, and a test alert goes from the API through ntfy and is read back.
- The documented way to change the ntfy password, run on a throwaway stack: the old password stops working, the new one works.

**Found while checking, and fixed:**
- ntfy lets anyone who knows the owner's password create an access token for that user, and the token kept working after the password was changed and ntfy restarted. So "change the ntfy password" in the lost-phone steps would not have shut out someone who knew the old one. ntfy's user database now lives in memory-backed storage and is rebuilt from the configuration at every start; the integration test creates such a token and checks it is dead after a restart.
- If ntfy refused one message outright, that message would have been retried for ever and held back every alert behind it. A plain stand-in is now pushed in its place.
- The secret scanner flagged a made-up token in a test file. The test builds it at run time instead; no allowlist entry was added.

**Different from the plan:**
- The owner reads alerts with a password, not a token, because a password is what the ntfy app asks for. The API still publishes with a token.
- `server/ntfy/` holds a template and a small seed container instead of a fixed `server.yml`: ntfy wants bcrypt hashes of the passwords in its configuration, and the passwords are generated on the server, so the file has to be written there.
- A third package, `internal/notify` (the delivery loop), beside `alerts` and `watchdog`.
- Added `scripts/admin.sh alerts` and `test-alert`, and a "certificate sha256" line in `admin.sh pin` to compare with what the ntfy app shows.
- Several new apps in one report make one alert, not one each.
- Size: 9 files added and 27 changed, against 6 files or folders planned. Most of the extra is tests and documentation; the three additions above are the code that was not planned. Said here because it is past double the plan.

**Not tested:** the ntfy app itself (its steps in SETUP.md come from ntfy's documentation), a browser as second receiver, delivery to a phone that is idle or dozing, and anything on Oracle. ntfy's own rate limits were left at their defaults and not exercised.

**Carried forward:**
- M9: alerts name a check by its ID (`screen_lock`). The app should use the same IDs and show the readable name beside them.
- M11: the app's enrollment screen should tell the owner to expect the "Device enrolled" alert.
- M12: a MacBook that sleeps looks, to the watchdog, like a server that was off. The grace period after start covers a restart; sleep needs checking.

**Goal:** the server tells you when something is wrong.

**Files:** `server/compose.yaml`, `server/ntfy/server.yml`, `server/api/internal/alerts/`, `server/api/internal/watchdog/`, `server/test/integration.sh`, `docs/SETUP.md` (ntfy app and second subscriber).

- ntfy: deny by default, one publish token for the API, one read token for you.
- Carried over from M7: the "device enrolled" alert is the main defence against a leaked enrollment link (ARCHITECTURE.md section 3). It must say the device's name and the address it enrolled from. M8 also adds the `item_state`, `known_risky_apps` and `alerts` tables as schema version 2, so it needs the first real migration.
- Rules as ARCHITECTURE.md §6: posture drop, new risky app, missed check-in, device enrolled or revoked. Each alert fires once per event, not once per check-in.
- SETUP.md gains the lost-phone runbook: remove the peer, revoke the device.

**Verify:** Go tests with a fake clock for each rule and for de-duplication. Integration test: `hsctl` sends a healthy check-in then a degraded one and the test reads the alert from the ntfy topic; a silent device triggers the missed-check-in alert. You redeploy on Oracle and subscribe the phone and a laptop.

**Routing:** sonnet, medium effort, main thread.

### M9. Posture screen
- [x] Built and checked in CI (2026-12-25)
- [x] Acceptance check 7 on the Pixel, the parts that need no server (2026-12-28, release `0.3.0`): score 49, "would be 86", with 11 passing, "VPN connected" needing attention and "Block connections without VPN" to check by hand, all as expected with no VPN yet. USB debugging and Private DNS pass once put right, and no item opened a wrong Settings page. The owner did not say in so many words that the two items showed Fail while switched on
- [ ] The VPN part of check 7 (step 3) waits on M6's deployment

**Checked:**
- Unit tests: 40 new ones (71 in the app now). Every check is run against a made-up phone for each value it can meet: the passing value, the failing value, no value, an unrecognised value and a refused read. Scoring: the weights, rounding down, unknown items left out, the cap at 49, and no score when nothing is readable.
- **An item the app cannot read is never a pass.** A phone that refuses every read gives 13 items of "check manually", no score, and no pass. Refusing one read at a time leaves exactly the items that depend on it as "check manually". A check that crashes is reported as "check manually" and the rest still run.
- Acceptance check 7 in miniature, against the made-up phone: turning USB debugging on fails that item and lowers the score; a Private DNS provider does the same; a dropped VPN fails its item and holds the score at 49.
- **Do the tests really test it?** 64 rules were broken one at a time in a scratch copy (a refused read counted as a pass, a weak lock passing, the 60-day limit off by one, the cap applied to the wrong severity, app names leaking into the sentence that may later be sent, and so on). The tests failed for all 64.
- A test reads the table in ARCHITECTURE.md section 8.4 and fails if the checks, their order, their severities or the weights in the code differ from it. Another holds the names and words sent to the server to what the server accepts.
- On an Android 17 emulator in CI, with the minified release build: the Posture screen appears with 13 items and a score. The test then sets a Private DNS provider behind the app's back; after "Check again" the item shows Fail, one more item is failing and the score is lower. It taps the item; the test image has no Settings app, so the app shows the path to the setting in a message. The test leaves through the home screen, restores the setting and comes back; the item shows Pass without any tap. Then the Diagnostics tab runs all 14 probes as before.
- Lint: no findings. The APK's permissions are unchanged; the screen needed no new one.

**Found while checking, and fixed:**
- With no VPN the score is held at 49, so on a phone without the tunnel (yours, today) switching another item on or off did not move the number at all. The card now also says what the score would be without that limit.
- The emulator image reports USB debugging as off while `adb` is connected, and has no value at all for developer options. Neither is how your phone behaves (both read `0` there), but it showed the test could not lean on USB debugging, and it is why a missing value is "check manually" and not a pass.

**Different from the plan:**
- `unknown_sources` counts every app that Settings would show as "Allowed", system apps included. The plan said "no non-system app". On your phone both rules give the same answer (none allowed); matching Settings is the easier rule to check by eye.
- The kill-switch item shows "check manually", not Fail, while Android has no value for it. That is what your phone reported before any VPN was set up; M6 will show whether it becomes `1` once always-on VPN is configured.
- The app has two tabs now, Posture and Diagnostics. Each card shows the name the server's alerts use for it (carried over from M8).
- Size: 19 files added and 7 changed. The plan named a folder and one screen without a count: 11 of the new files are the `posture` package, 4 are its tests, 4 are screen code.

**Not tested:**
- Anything on the Pixel. In particular, **the three debugging settings have only ever been seen reading `0` on your phone**; step 1 of the check below is the first time they are read while on.
- Opening Settings from an item. The emulator image has no Settings app, so CI covers only the message shown when nothing opens. The page each item opens is listed in ARCHITECTURE.md section 8.4; the ones for Screen lock, Play Protect and Security update come from documentation.
- TalkBack and large font sizes were considered in the layout (states are words, not only colours; each card is one item) but not tried.

**Carried forward:**
- M10: the accessibility question from M3 is still open and belongs to the app audit. (M10 built the steps that settle it; it stays open until they are run on the Pixel.)
- M11: a report needs a score from 0 to 100, and the app has none when nothing is readable. Decide what to send then. The checks run only while the app is open; the 15-minute audit worker arrives with check-ins.
- M6: once always-on VPN is set up, note what the kill-switch item shows.

**Goal:** must-have 2, built only on APIs that M3's probe proved work on your phone.

**Files:** `android/app/src/main/.../posture/` (one small class per check behind a common interface, scoring, deep links), `.../ui/PostureScreen.kt`, unit tests.

- Three result states per item: pass, fail, and "cannot verify, check manually" with the Settings path. An item the app cannot read is never shown as a pass.
- Private DNS is judged for this setup: a provider hostname is a warning, because it bypasses AdGuard.
- From M3's device run: `private_dns_mode` reads as empty when the setting was never changed, so empty means the default (Automatic). `package_verifier_user_consent` is readable and read `1`; it can back a "Play Protect scanning: on" hint, labelled as a hint. The lock strength came back as one of four buckets, as expected. The kill-switch setting did not refuse the read but was empty with no VPN set up; confirm it in M6 before relying on it.

**Verify:** unit tests for scoring and each check against fakes. On the Pixel: acceptance check 7 for USB debugging, Private DNS and VPN.

**Needs you:** install the new release and run check 7.

**Routing:** sonnet, medium effort, main thread.

### M10. App audit
- [x] Built and checked in CI (2026-12-25)
- [x] Acceptance check 8 and the local half of check 9 on the Pixel (2026-12-28, release `0.3.0`): all seven cards match Settings; an accessibility service switched on appeared in its card and left it when switched off, so that reading works; an app installed with `adb` raised the notification, was marked as sideloaded, and the notification opened the Apps tab. The app installed by Chrome is a home-screen shortcut the owner made
- [ ] The background new-app test (step 5 of the M10 section: app closed, notification within about 15 minutes) was not reported

**Checked:**
- Unit tests: 37 new ones (108 in the app now), all against a made-up phone. For each of the four app-op kinds: an app is listed when its mode is "allowed" or "default with the permission granted", and not when it only asked or was switched off. Accessibility is read two ways and joined. Where an app came from: Play, preinstalled, a file, `adb`, another installer (named), and no record.
- **What cannot be read is never shown as "none".** One refused mode turns that kind into "N asked" and lists every app that asked. A kind that cannot be read at all says "could not be read". An app whose source is refused counts as "no record", not as from Play. If the list of apps itself is refused there is no audit, not an empty one.
- New apps: the first look reports nothing; an update is not new; a removal is not new; a reinstall is; a list less than half as long as the last one is not believed. The wording of the notification is tested, including the order (sideloaded first) and the cut at five apps.
- **Do the tests really test it?** 89 rules were broken one at a time in a scratch copy (a refused read shown as "none", an app that only asked shown as holding access, preinstalled apps counted as sideloaded, the first look announcing every app, the same app announced after removal, and so on). The tests failed for all 89.
- A test holds the words sent to the server later (`accessibility`, `adb` and so on) to the pattern the server accepts, and the list of what a check-in may name to ARCHITECTURE.md section 5.1.
- On an Android 17 emulator in CI, with the minified release build: the Apps tab shows 141 apps, with homeshield itself (installed there with `adb`) under "Not from the Play Store" as sideloaded. The red "Notifications are off" card shows until notifications are allowed and then goes. The test installs a second app with `adb` while homeshield is open: within seconds the log shows one new app and a notification raised, Android holds a notification titled "New app installed", the app is on the screen marked "Sideloaded: installed from a computer over adb", and the count of apps from outside Play goes from 1 to 2. Reading the list again does not announce it twice. Removing the app takes it off the list. Starting the app the way the notification does, from the Diagnostics tab, shows the Apps tab. The Posture and Diagnostics steps pass as before.
- Lint: no findings. The APK now has 10 permissions, all documented; the new one is `POST_NOTIFICATIONS`.

**Found while checking, and fixed:**
- An app chooses its own name, and the notification puts that name next to homeshield's own words. A name with a line break in it could have posed as a second line ("From the Play Store"). Names are now cut to one line of 40 characters with line breaks and invisible characters removed, and the package name is always shown beside them.
- My first version of the list for the server left out preinstalled apps even when they hold access. The architecture says to name any app that holds access, and the server's baseline already keeps those quiet, so it now follows the document.

**Different from the plan:**
- The package list is kept in `SharedPreferences`, not DataStore. It is one set of names that a background job must have on disk before it ends; a synchronous write does that without another library. ARCHITECTURE.md section 8.1 says so.
- The `notify` package was planned for M11. The new-app notification needs it now, so it was created here with one channel.
- Two things the posture checks and the audit both need (a value-or-refusal type and the app-op rule) moved to a small shared package, `device`. The install-source rules moved from `diagnostics` to `audit`. The Diagnostics screen is unchanged.
- A notification is raised for every new app, including ones from the Play Store, as must-have 3 says ("any newly installed app"). If that proves noisy it can be narrowed, but that would be a scope change.
- The server's alert text will print the source word as sent (for example "new, from local_file"). The words are listed in ARCHITECTURE.md section 5.1; the server accepts them as they are.
- Size: 16 files added, 2 moved and 17 changed, plus documents. The plan named the `audit` folder (four parts), one screen, one worker and tests, roughly 9 files. The extra ones are the shared `device` type, the notification code and its icon, a view model, a made-up phone for the tests, and the split of the audit into the part that reads the phone and the part that judges. Under double, but close to it.

**Not tested:**
- Anything on the Pixel. In particular, **whether the accessibility and device admin lists show another app's entry on your phone** is still not known (both were empty in M3 while Settings showed two accessibility entries as on). The screen says so on those two cards; the steps in SETUP.md settle it.
- Whether the app-op rule gives the same counts as Settings on your phone. In M3 it gave 5 "allowed" plus 7 "granted" for Display over other apps against "roughly 25" seen in Settings, which is why check 8 asks for both numbers.
- The background job finding a new app while homeshield is closed. The comparison it runs is the same code the emulator test exercises with the app open, but the 15-minute job itself was not waited for in CI.
- The notification as a person sees it: its look, the lock screen version, and a tap on it. CI checks that Android holds the notification and that starting the app the way the notification does shows the Apps tab.
- Opening an app's page or a "Compare with Settings" page: the emulator image has no Settings app.
- Android's own permission prompt for notifications; CI grants the permission with `adb`.

**Carried forward:**
- M11: the check-in sends `riskyApps` (already built and tested) and the total count. The 15-minute job then also recomputes posture and asks for an immediate check-in on a change. Local notifications for "VPN down" and "kill switch off" use the `notify` package.
- M11: decide whether Play Store installs should keep raising a local notification once server alerts exist.
- If check 8 shows the accessibility or device admin reading does not see other apps, those two cards change to "cannot be read on this phone, check in Settings", and the limit goes into THREAT-MODEL.md.

**Goal:** must-have 3.

**Files:** `android/app/src/main/.../audit/` (inventory, high-risk access detectors, install source, snapshot diff), `.../ui/AuditScreen.kt`, `.../work/AuditWorker.kt`, unit tests.

- Where M3 showed real grant state is readable, show "has access". Where it is not, show "requests access" and say so.
- From M3's device run: reading other apps' access modes was not refused. An app counts as having access when its mode is "allowed", or when its mode is "default" and Android reports the permission as granted (most preinstalled apps are in the second group, and the M3 list missed them). Confirm against Settings before trusting this rule.
- From M3's device run: one app on the phone was installed by Chrome, which the M3 build files under "other store" and does not name. The audit must name every app that is not from Play or the system image, with its installer.
- New-app detection: snapshot diff on a periodic job, plus a live receiver while the app is open. A new app raises a local notification immediately.

**Verify:** unit tests for the diff and classification logic. On the Pixel: acceptance check 8, and the local half of check 9.

**Needs you:** install, compare the list against Settings, sideload one harmless test app.

**Routing:** sonnet, medium effort, main thread.

### M11. Enrollment and check-in, end to end
- [x] Built and checked in CI, including the app and the real server program together on an emulator (2026-12-25)
- [ ] On the Pixel with the Oracle server: enrollment, and acceptance checks 9 (server half), 10, 11 and 12 ("Needs you" below; SETUP.md section 16)

**Checked:**
- Unit tests: 76 new ones (184 in the app now). The enrollment link: every part required once, nothing extra, the server a private address in plain form over https, pin and code of the right size. The 5-minute window: nothing is taken before "Enroll", after the time, or once enrolled; the first link closes it; a link is handed over once. The signer: the shared vectors give the same strings and verdicts as the server, and 400 signed requests pass the server's header rules and verify. The pinned connection, against real TLS servers started inside the test: the pinned key is accepted; any other key is refused **and the other server receives nothing**; an expired certificate or one for another address is accepted if the key is right; a server that only speaks TLS 1.2 is refused; plain http is refused; redirects are not followed. Reading the server's answers, the report, the change digest, the interval limits and the phone's own warnings.
- **Three files now hold both sides to the same rules.** `testdata/header-cases.json` (33 header sets, each marked good or bad: the server's parser agreed with every one), `testdata/pin-example.json` (one certificate with its pin and fingerprint, computed by both) and `testdata/report-example.json` (a report written by the app's builder, which the server's validator must accept). Three new Go tests read them; the server program itself did not change in this milestone.
- **Do the tests really test it?** 134 rules were broken one at a time in a scratch copy (a public address accepted, the window never closing, any certificate trusted, an older TLS allowed, the body left out of the signature, an unreadable score sent as 100, and so on). The first pass missed 10, all now covered by new tests: an empty certificate list, the second check on the finished connection, a clock before 1970, the cap on named apps, three parts of the change digest, an over-long link, and the 3-hour rule on a phone enrolled long ago. One is still not caught and does not need to be: a pattern check on base64 text that two later checks repeat.
- **Independent review of the signer and the pinned connection** (a separate reviewer with no knowledge of my reasoning, as the plan asked). No path was found by which the app connects, or sends anything, to a server without the pinned key, and no disagreement between the app's signer and the server's verifier. It found four smaller things, all fixed: see below.
- **The app and the server together, on an Android 17 emulator in CI,** with the minified build and the real `homeshield-api` program: a link sent before "Enroll" is ignored and enrolls nothing; after "Enroll" the app shows the server's address, the name, and **the same fingerprint the server prints**; the device key is made in the emulator's keystore and the server accepts the enrollment; the first report follows by itself and the server holds the score the phone shows (39). With no VPN the phone raises its own "VPN is not connected" warning. Switching the kill-switch setting off reaches the server without a tap and raises `smoke-phone: vpn_lockdown now fails`; installing an app with `adb` raises `smoke-phone: an app to review`; "Check in now" is accepted. **A server with a different certificate at the same address is refused, the app says so, and that server's log shows no request.** After `admin revoke` the next check-in is refused and the app says what to do. "Reset enrollment" asks first, then returns the app to "Not enrolled". The run that passed is the fifth; the first four each stopped at something recorded below or at a fault in the test script itself.
- Lint: no findings. The released APK still has 10 permissions, all documented; this milestone added none.

**Found while checking, and fixed:**
- From the review: an address written with leading zeros (`010.8.0.1`) passed as private here, while Android might read it as a public address or a name. Only the plain form is accepted now.
- From the review: if the phone could not make its key, the app said the server did not answer. It now says the phone could not make its key, and that nothing was sent.
- From the review: an error while scheduling, after the server had accepted the enrollment, would have deleted the key of an enrolled phone. And some phones that claim a security chip fail to make a key there with an error the fallback did not catch. Both fixed.
- From the review: a damaged stored enrollment left the app neither working nor willing to enroll again. It now reads as not enrolled.
- A refused request's answer (which can carry the server's time, for the clock message) was thrown away by the way the request was first sent. Found by a test against a real server.
- **Android 17's local-network rule is real and silent.** On the emulator the release build could not reach the test server at a private address: connections timed out, with nothing on the phone saying why. A second app without the permission was blocked the same way; the emulator's shell was not. With the Local Network permission the same build worked at once. Details in VERIFICATION.md section 4. See "Not tested" for what this means for your phone.

**Different from the plan:**
- **No OkHttp.** Android's own HTTPS connection does the app's two requests, with a trust check of ours that accepts one key. One library fewer to keep patched. ARCHITECTURE.md sections 2.5 and 8.1.
- **A link must name a private address,** and the first link closes the window. Neither was in the design; both narrow what another app can do in the 5 minutes after "Enroll" (ARCHITECTURE.md section 3).
- The header cases went into their own file, not into `signing-vectors.json`, so the M7 vectors stay as they were reviewed.
- The app got a fourth tab, **Server**, for enrollment and check-in status. The plan did not name a screen.
- The emulator test now starts the real server and enrolls with it. Because of the local-network rule it needs a test-only build, `smoke`: the release build plus that one permission. It is never released, and the permission check runs on the release APK.
- **Size: well over double the plan.** 30 files added and 15 changed, about 4,500 lines, against roughly 12 files planned. 15 are app code (the plan's `enroll`, `net`, worker and notifications, plus the report builder, the check-in rules, stored state, and the Server screen with its view model), 8 are unit tests, 3 are the shared test files, 3 are Go tests that read them, 1 is the test-only manifest. I should have stopped and said so when it passed double, at about the point the Server screen and the shared test files were added; I am saying it here instead.

**Not tested:**
- **Anything on the Pixel, or against the deployed server.** The server is not deployed yet (M6 is still your hands-on step).
- **Whether the app reaches `10.8.0.1` through the WireGuard tunnel without the Local Network permission.** Android's documentation says VPN connections are exempt; the emulator has no VPN and cannot show it. If enrollment on your phone ends in "The server did not answer (SocketTimeoutException)" with the tunnel up, this is the cause and the fix is to add the permission, with its reason, and release again.
- StrongBox for the device key. The emulator has none, so the test used the fallback. Your phone made a StrongBox key in the M3 probe.
- Scanning the QR code with the camera. The test sends the link the way the camera would, without a camera.
- The periodic check-in on its hourly schedule, and anything overnight. The test exercises the immediate ones.
- The "Check-ins are failing" warning on a device (unit tested only), and the look of any notification.
- Alerts arriving through ntfy. The emulator test has no ntfy; it reads the alerts from the server's own list. ntfy delivery was tested in M8 with a stand-in for the phone.
- Acceptance checks 11 (missed check-in) and 12 (retention) with a real phone. Both rules are tested on the server with made-up clocks (M7, M8).

**Carried forward:**
- If your phone needs the Local Network permission after all: add it, document it, ask for it on the Server tab.
- LATER.md has four items from the review: a longer fingerprint, verifying the key's attestation on the server, and two cases where a lost answer leaves the two sides briefly disagreeing.
- Still open from M10: whether Play Store installs should keep raising a local notification now that the server alerts on apps worth a look.

**Goal:** must-have 4. The phone and server finally talk.

**Files:** `android/app/src/main/.../enroll/`, `.../net/` (pinned TLS client, request signer), `.../work/CheckInWorker.kt`, `.../notify/`, unit tests, `docs/SETUP.md` (enrollment).

- Enrollment as ARCHITECTURE.md §3: links are accepted only for 5 minutes after tapping "Enroll", and only after the server address and certificate fingerprint are confirmed on screen.
- Device key generated in the Keystore, StrongBox when available, never exportable. The attestation chain is sent at enrollment and stored unverified.
- Request signer passes the same `signing-vectors.json` cases as the Go server.
- Carried over from M7: the server is strict about header syntax (no base64 padding, device ID in lower-case hex, no leading zero in the timestamp, signature at most 72 bytes). Add header-level cases to the shared vectors so the Kotlin client is pinned to the same rules. The timestamp must be checked after the signature on the server; the app should show the server's time when a refusal carries it.
- Check-in payload: posture items, score, app audit summary. No location, no identifiers beyond the enrolled device ID.
- Local notification when the tunnel is down or lockdown is off, since the server cannot be reached to say so.

**Verify:** unit tests including the shared vectors. On the Pixel with the Oracle server: acceptance checks 9 (server half), 10, 11 and 12.

**Needs you:** enroll the phone, toggle USB debugging to trigger an alert, leave the phone in airplane mode past the threshold.

**Routing:** sonnet, medium effort, main thread. Then a fresh-context opus subagent reviews the signer and TLS pinning only.

### M12. Move to the MacBook
- [ ] Done
- Paused at the owner's request (2026-12-28) until the MacBook is available.
- 2026-12-29: the Oracle deployment (M6) is paused too, so the MacBook will probably be the first server, not the second. To settle when M12 starts: acceptance check 5 asks for checks 1 to 4 to be repeated on the MacBook from a migration checklist. With no Oracle server to migrate from, it becomes checks 1 to 4 done once, on the MacBook, and the migration checklist is not needed. That is a change to SCOPE.md and needs the owner's yes.

**Goal:** the same stack at home, and the cloud VM gone. Starts when the MacBook arrives; everything before it is usable without it.

**Files:** `docs/SETUP.md` (Mac section, router and CGNAT check, migration checklist), `server/scripts/doctor.sh` (macOS checks), fixes to compose if the Mac's Docker VM needs them.

- Spike first: WireGuard kernel module or userspace fallback in the Docker VM, inbound UDP through the VM, staying awake.
- Decide with you: FileVault on (someone must log in after a power cut) or automatic login (starts unattended, disk unencrypted).
- CGNAT check. If you are behind it, we stop and choose between keeping a cloud relay, IPv6, or Tailscale/Headscale.
- Carried over from M4: at home, a tunnel client can address the router by its public address, and some routers answer their admin page there for traffic that comes from inside the house. The firewall blocks private ranges, not this. Test it on the real router and, if it answers, add a rule for the home's public address.
- Migration: new server keys, new certificate, re-enroll the phone, delete the Oracle VM and its disk.

**Verify (you):** acceptance check 5, which is checks 1 to 4 again on the Mac, then checks 10 and 11 again after re-enrollment.

**Routing:** opus, high effort, main thread. This is the milestone most likely to need debugging with an unclear cause.

## Phase 4: Review

One fresh-context opus reviewer gets SCOPE.md and the full diff, nothing else. It reports bugs, missed acceptance checks and scope creep. I fix what it finds and summarize against SCOPE.md, including acceptance checks 15 and 16 (documents predate code, permissions justified, everything pinned).

### Record (2026-12-28)

Run early, at the owner's request, while M6 waits for Oracle capacity and M12 waits for the MacBook. The reviewer read SCOPE.md and the repository, not this plan. It ran the Go tests and shellcheck; it did not run the app's tests.

**Its verdict:** no critical or high defect. Nothing built from "Not in v1", "Out of scope" or the hard limits; no accessibility service, no lock-screen overlay, no remote lock or wipe.

**Found and fixed:**

- With the kill switch on and the tunnel down, the app read "no network" and said nothing: no failing item, no "VPN is not connected" notice, and no check-in to complain about either. It now reads that state as a failing VPN. Not yet seen on the phone (VERIFICATION.md).
- The release workflow gave its repository-write token to every step, including the Gradle build. Only the two steps that talk to GitHub get it now.
- The purge deleted alerts that were still open once they passed retention, so a long-standing problem dropped off the list and its "back to normal" note was lost. The newest open alert of each kind is now kept until resolved. Two new tests, both shown to fail against the old query.
- `admin purge` did not print alerts or app records. SETUP check 12 said the purge runs daily and told the owner to read a command that prints zeros after a restart; it now says hourly and at start-up, and reads the API log.
- The threat model said everything is deleted after retention. Device records, open alerts and container logs are not; it now says so. `.env.example` implied the DNS log follows `HS_RETENTION_DAYS` for good; it does only at first start.
- The permission check compared only the last part of a name, so `com.example.INTERNET` would have passed as `INTERNET`. It now drops only Android's prefix and the app's own.
- The new-app snapshot was saved before the notification was raised, so a notification that failed was never retried. Saved after, now.
- A reset could run while a check-in was in flight, which could then write its result back. Reset now waits for it.
- ARCHITECTURE said the Oracle VM gets a host firewall rule; SETUP adds none (Docker opens the port). The table now matches SETUP.
- Acceptance check 14 planted a generic key and token, not this project's secrets. Adding ours showed the scanner missing the `.env` passwords about one run in five. Two project rules added; 100 consecutive runs pass.

**Found and decided by the owner (2026-12-29):** medium-severity items (Developer options, Private DNS) never alerted, because one moves the score by a few points only. They now raise a default-priority alert when they start to fail, with the usual "recovered" note.

**Found, not changed (in LATER.md):** an empty Private DNS setting counts as a pass; the Diagnostics tab and its hourly heartbeat are still in release builds.

**Against SCOPE.md's acceptance checks:**

| Check | State |
|---|---|
| 1 to 4 (tunnel, DNS, nothing else exposed, kill switch) | Passing in CI on x86 and arm64. Not yet on a real server: Oracle has no capacity |
| 5 (repeat on the MacBook) | Not met. M12 is paused and the migration checklist is not written |
| 6 (signed APK installs under Advanced Protection) | Met on the Pixel |
| 7 (posture items change and deep-link) | Mostly met on the Pixel: USB debugging and Private DNS read as passing once put right, and every item opened a fitting Settings page. Not reported: that the two showed Fail beforehand. The two VPN items need the server |
| 8 (app audit matches Settings) | Met on the Pixel |
| 9 (new app noticed) | App half met on the Pixel with the app open; with the app closed not reported. Server half met on the emulator only |
| 10 to 12 (alert on drop, missed check-in, purge) | Met in the server's tests and on the emulator. Not yet on a real server and phone |
| 13 (tag produces a verifiable signed release) | Met; releases 0.0.1, 0.0.2 and 0.3.0 |
| 14 (CI fails on a planted secret) | Met by the self-test on every run, now including this project's own secrets |
| 15 (threat model predates code; permissions justified) | Met: THREAT-MODEL.md was committed at 82c3534, five minutes before the first code commit f14edb5. The release APK asks for 10 permissions, all in ARCHITECTURE section 8.2, checked by CI |
| 16 (everything pinned; Dependabot) | Met: `scripts/check-pins.sh` passes; Dependabot covers GitHub Actions, Gradle, Docker, Compose and Go |

## Session and model notes

- This plan and M1 suit the current model. From M2 on, `/model opusplan` puts implementation on Sonnet and is the cheaper choice.
- `/clear` after every milestone. Each one starts from PLAN.md, SCOPE.md and the docs, so no earlier conversation is needed.
- If a milestone grows past roughly double its listed files, I stop and say so.

## Risks carried from planning

| Risk | Where it is resolved |
|---|---|
| `adb install` blocked under Advanced Protection | M3, first hands-on step |
| Grant state of other apps not readable | M3 probe; M10 falls back to "requests access" |
| Oracle signup fails or no ARM capacity | M6; fallback is a roughly $5 a month VPS, same steps |
| Oracle reclaims an idle free VM | M6; accepted for a few weeks. Rebuilding takes about 15 minutes with the same compose file, plus re-adding peers |
| AdGuard Home 1.0 config schema differs from older guides | M5 generates the template from the pinned image |
| Docker VM on the Mac cannot run or expose WireGuard | M12 spike; userspace fallback is already in the image |
| Home ISP uses carrier-grade NAT | M12 check |
| GitHub Actions minutes on a private repo | Integration test runs only when `server/` changes; no emulator tests in v1 |
