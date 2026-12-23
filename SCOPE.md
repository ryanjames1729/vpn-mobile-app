# SCOPE: homeshield

Status: Phase 1 draft, awaiting approval. No code is written until this is approved and PLAN.md is approved after it.

## Problem

Stock Android protects a phone well but gives its owner no self-hosted view of whether those protections are on, no alerting when they drop, and no private network path home. homeshield adds a home server (WireGuard, AdGuard Home, a small API, ntfy) and a companion Android app that checks device posture, audits installed apps, and reports to infrastructure the owner controls.

## Who and where

| Item | Decision | Source |
|---|---|---|
| User | One person, one phone, one server. No multi-user, no Play Store, no iOS. | Kickoff prompt |
| Phone | Google Pixel on Android 17. Exact model still to confirm. | Answered 2026-12-23 |
| Home server | Apple Silicon MacBook staying on macOS, so Docker runs inside a Linux VM and all images must be arm64. Arrives in a few weeks. | Answered 2026-12-23 |
| Interim server | Oracle Cloud Always Free VM (Ampere A1, arm64) until the MacBook is ready. | Answered 2026-12-23 |
| Home ISP | Unknown whether public IP or carrier-grade NAT. Both paths stay open. | Answered 2026-12-23 |
| Device owner tier | Wanted later; a factory reset is acceptable then. v1 stays a normal app. | Answered 2026-12-23 |
| v1 must-haves | The proposed five, accepted unchanged. | Answered 2026-12-23 |

## Design principle

Layer on top of Android, do not duplicate it. The app (1) checks that native protections are on and deep-links to the setting when one is off, and (2) adds only what Android lacks: self-hosted logging and alerting, and home-network integration.

## v1 must-haves

1. **Server stack.** One `docker compose up` brings up WireGuard, AdGuard Home, the API (SQLite) and ntfy. A script generates the phone's WireGuard peer config as a QR code. AdGuard Home serves DNS through the tunnel. Only the WireGuard UDP port faces the internet; the API and ntfy listen only inside the tunnel. The same stack runs on the Oracle VM now and the MacBook later.
2. **Posture screen.** A scored checklist in the Android app: lock screen strength, patch level age, Advanced Protection status, Private DNS, always-on VPN and kill switch, developer options, USB debugging, install-unknown-apps grants, Play Protect, Play Integrity verdict, root indicators. Each failing item deep-links to its setting.
3. **App audit.** Lists apps holding high-risk access (accessibility, device admin, notification listener, overlay, usage access, all-files, install-packages), flags sideloaded apps, and raises an alert on any newly installed app.
4. **Check-in and alerting.** The app reports posture to the API on a schedule, authenticated with a per-device Android Keystore key against a pinned server certificate. The server sends an ntfy alert when posture drops, when a new risky app appears, or when check-ins stop for a set period.
5. **CI.** GitHub Actions runs lint, tests and a secret scan, and on a version tag builds a signed release APK and attaches it to a GitHub Release.

In v1 the tunnel itself is the official WireGuard app with always-on VPN and "block connections without VPN". homeshield does not embed a tunnel.

## Not in v1

These go to LATER.md (written in Phase 2) in the kickoff prompt's priority order. Nothing here gets built in v1.

- **Device owner tier:** configurable inactivity reboot, wipe after N failed unlocks, failed-unlock photo, USB data signaling off, 2G off by restriction, lockdown tile, signed remote lock and wipe, SIM change alert.
- **Self-hosted forensics:** security and network logs shipped to the home server.
- **Attestation:** hardware-backed key attestation verified by the server.
- **Network:** embedded WireGuard tunnel with per-network rules, Wi-Fi posture, DNS anomaly alerts, stalkerware indicators, share-sheet link checker.
- **Home side:** new-device-on-LAN alerts, CrowdSec or Suricata, canary tokens, breach checks.
- **Location-aware policy.**

Out of scope entirely: iOS, multiple users, Play Store listing, encrypted messaging or calling, secondary numbers, commercial-VPN-style anonymity, anything needing root.

## Hard limits (never attempt, never fake)

These need OS changes and cannot be done by an app on stock Android. If asked for later, the answer is GrapheneOS.

- PIN-dependent profile switching or a lock-screen duress PIN
- Lock screen PIN scrambling
- Hardware USB-C port cutoff
- Memory hardening and exploit mitigations
- Detection of zero-click or kernel-level spyware
- Any custom overlay imitating the system lock screen
- Any feature built on an accessibility service

## Interim cloud host: rules

Running on Oracle for a few weeks is in tension with "no third-party cloud holding my data", so the interim host is treated as staging:

- The API and ntfy stay tunnel-only on the VM exactly as they will at home. The public surface is the WireGuard UDP port plus key-only SSH for administration.
- Nothing from the interim host is trusted after migration. Moving to the MacBook means new WireGuard keys, a new server certificate, a fresh device enrollment, and deleting the VM and its disk. SETUP.md carries a migration checklist.
- Posture data collected on the VM is either discarded or exported deliberately; it is not copied by default.
- If the home ISP turns out to be carrier-grade NAT, the VM may stay on as a WireGuard relay only (no data at rest). That is a Phase 2 decision.

## Acceptance checks (Ryan runs these)

Server:

1. On a clean arm64 host: copy `.env.example` to `.env`, run `docker compose up -d`, and every container reports healthy.
2. Run the peer script, scan the QR code in the WireGuard app, and the phone connects.
3. With the tunnel up, the AdGuard Home query log shows the phone's lookups and a known ad domain is blocked.
4. From a device outside the tunnel, a port scan of the server shows only the WireGuard UDP port (plus SSH on the interim VM), and requests to the API and ntfy fail.
5. Repeat checks 1 to 4 on the MacBook using the migration checklist, with no file changes beyond `.env`.

App:

6. `adb install` the release APK from the GitHub Release; it installs and opens on the Pixel.
7. The posture screen shows a score. Turning USB debugging on turns that item red and lowers the score; tapping it opens the matching settings page. Same for at least Private DNS and always-on VPN.
8. The app audit lists every app holding accessibility, device admin, notification listener, overlay, usage access, all-files or install-packages access, matching what Settings shows.
9. Sideload a harmless test app: it appears flagged as sideloaded, and an alert arrives.

Alerting:

10. A posture drop (for example enabling USB debugging) produces an ntfy notification after the next check-in.
11. With the phone in airplane mode past the missed-check-in threshold, the server records a missed-check-in alert, visible to a second ntfy subscriber (for example a laptop on the tunnel).
12. Records older than the retention period are gone from SQLite after the purge job runs.

CI and project hygiene:

13. Pushing a `v*` tag produces a GitHub Release with an APK whose `apksigner verify --print-certs` fingerprint matches the one recorded in SETUP.md.
14. CI fails on a branch with a planted fake secret, and passes without it.
15. `/docs/THREAT-MODEL.md` exists and predates the first code commit; ARCHITECTURE.md justifies every Android permission in the manifest.
16. Every container image in the compose file is pinned by digest, and Dependabot is enabled for Gradle, Docker, GitHub Actions and the API's language.

## Security requirements for the project itself

Treated as acceptance criteria, not nice-to-haves.

- THREAT-MODEL.md before any code: assets, adversaries (opportunistic thief, hostile network, malicious app, lost device), in and out of scope.
- No secrets in the repo. WireGuard keys, API tokens and the signing key live in GitHub secrets or a gitignored `.env`. Secret scanning runs in CI.
- Phone authenticates with a per-device Android Keystore key; the server with a pinned certificate.
- Remote lock and wipe are not built in v1, but the signed, time-limited, replay-protected command format (with a second factor for wipe) is designed on paper in ARCHITECTURE.md so the v1 API does not block it.
- Minimum Android permissions, each justified.
- Dependency versions and image digests pinned; Dependabot on.
- The server stores posture and logs only. Proposed retention: 90 days, configurable.

## Proposed defaults (confirm or change at the PLAN gate)

| Setting | Proposed |
|---|---|
| Check-in interval | Every 1 hour (WorkManager periodic work) |
| Missed check-in alert | After 12 hours of silence |
| Retention | 90 days |
| API language | Decided in PLAN.md (Go or Python FastAPI) |
| Package name | `dev.homeshield.app` (placeholder; depends on the developer-verification decision) |

## Open risks

1. **Alerts are only as available as the tunnel.** The API and ntfy are tunnel-only, so when the VPN is off the phone can neither report nor receive pushes. "VPN turned off" therefore surfaces as a local notification on the phone and as a missed check-in on the server, not as an instant push. And if the phone is lost, an alert sent only to that phone is useless: v1 needs a second ntfy subscriber.
2. **Play Integrity needs Google.** Getting a verdict requires a Google Cloud project and a server-side call to Google to decode it, and an app not distributed through Play gets a limited verdict. That cuts against "no third-party cloud". Phase 2 will confirm the current rules; the fallback is to show it as an optional item or defer it in favor of hardware key attestation from LATER.md.
3. **Docker on macOS is a Linux VM.** WireGuard in a container on an Apple Silicon Mac depends on UDP port publishing through the VM, on the VM's kernel supporting WireGuard (or a userspace fallback), and on the Mac never sleeping. This needs a spike early in the build, before the MacBook arrives, on any Apple Silicon Mac if one is available.
4. **Oracle Always Free has catches.** Signup needs a credit card and sometimes fails; ARM capacity can be unavailable in a region; the free ARM allowance was halved in mid-2026 to 2 OCPU / 12 GB (still far more than this stack needs); and Oracle may reclaim free instances it considers idle (under 20% CPU at the 95th percentile over 7 days), which a quiet VPN box will be. Fallback is the small AMD micro shape or a roughly $5/month VPS. I could not open Oracle's own documentation from this session, so these figures come from search results and should be confirmed at signup.
5. **Full tunnel through a datacenter IP.** While on Oracle, all phone traffic exits from a cloud address; some sites add CAPTCHAs or block those ranges. Phase 2 decides whether the interim setup routes everything or only DNS and the API.
6. **Unknown ISP.** If home is behind carrier-grade NAT, the home design changes (relay VM, or Tailscale/Headscale). SETUP.md gets a one-minute check; the plan keeps both paths open until it is run.
7. **Installing my own APK is getting harder.** Google's developer verification rollout and Advanced Protection may both restrict sideloading. Phase 2 verifies the current rules and decides between registering the package and documenting `adb install`.
8. **Android 17 API behavior is unverified.** Everything in the kickoff prompt's "verify against current docs" list is checked in Phase 2 before PLAN.md is written: package visibility for the audit, Advanced Protection status API, Local Network permission, device-owner APIs for the later tier, WireGuard library license.
9. **A checklist that grades itself.** A compromised phone can lie about its own posture. v1 accepts this and says so in the threat model; off-device attestation is the answer and is first in line after v1.
10. **CI cannot test a real phone.** Instrumented checks for settings state will be thin; acceptance relies on the manual checks above on the Pixel.

## Size: L

Multi-day, across several sessions. Two codebases (Android app, API service) plus a four-container stack, CI with release signing, three design documents that must precede code, a list of Android 17 behaviors to verify first, and two deployment targets (cloud VM now, Mac later). Expect roughly 8 to 12 milestones in PLAN.md.

## Phase 2 will produce

- Verification notes for every item in the kickoff prompt's "things to verify" list, with sources
- PLAN.md with independently testable milestones, files touched, verification, and model routing per milestone
- LATER.md with the backlog above
- A recommendation on API language, Docker runtime for the Mac, and full versus split tunnel on the interim host
