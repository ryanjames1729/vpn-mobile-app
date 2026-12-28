# LATER: homeshield backlog

Nothing here is built in v1. Items are in rough priority order within each group. Anything that comes up during the build and is not in SCOPE.md gets added here instead of being built.

## 1. Attestation

- Hardware-backed key attestation verified by the home server (verified boot state, bootloader lock, patch level), in the style of GrapheneOS Auditor, so the phone's health is judged off-device and not by the app grading itself. First in line after v1 because it answers SCOPE.md risk 9.

- Play Integrity verdict as an optional posture item. Moved out of v1 on 2026-12-23: it needs a Google Cloud project, a service account on the server and a call to Google for every verdict, and returns only basic device integrity for an app that is not on Play. Build only if hardware attestation turns out not to be enough.

## 2. Lock and theft (needs device owner)

Requires provisioning the app as device owner over ADB, which normally means a factory reset. Ryan has agreed to do that later.

- Configurable inactivity reboot, shorter than Android's fixed 72 hours (GrapheneOS defaults to 18)
- Wipe after N failed unlocks; front-camera photo plus alert to the server on a failed unlock
- USB data signaling disabled by policy
- Enforce 2G off by user restriction
- Lockdown quick-settings tile: lock now and require PIN, biometrics disabled until next strong unlock
- Signed remote lock and remote wipe commands from the home server (command format is designed on paper in v1's ARCHITECTURE.md; wipe needs a second confirmation factor)
- SIM change alert

## 3. Self-hosted forensics (needs device owner)

- Security logs and network (DNS and connection) logs shipped to the home server instead of a Google account, with retention and search

## 4. Network

- Embedded WireGuard tunnel inside the app, with per-network rules (trusted home Wi-Fi vs everything else)
- Send DNS that tunnel clients address to other resolvers (port 53 to anywhere) to AdGuard instead of the internet, so an app with a hard-coded resolver is filtered too. Does not catch DNS-over-HTTPS. Came up in M4; not in ARCHITECTURE.md section 2.3
- Wi-Fi posture: warn on open or WEP networks, and on a saved network name appearing with an unfamiliar BSSID
- DNS anomaly alerts: first-seen domains, newly registered domains, known-bad lists, spikes in blocked queries
- Stalkerware and spyware indicators: match installed packages and DNS queries against public indicator lists
- Share-sheet link checker: share a URL to the app and get a verdict from blocklists before opening it

## 5. Home side

- New-device-on-LAN alerts (scan from the server, not the phone: Android 17 gates LAN access behind the Local Network permission)
- CrowdSec or Suricata on the server
- Canary tokens (decoy files and credentials) that alert when touched
- Scheduled breach checks for Ryan's email addresses against Have I Been Pwned

## 6. Location-aware policy

- Stricter settings automatically when away from home (shorter screen timeout, Bluetooth off, tighter reboot timer)

## Never (needs GrapheneOS, not an app)

If any of these are asked for, the answer is that they need OS-level changes.

- PIN-dependent profile switching, or a duress PIN handled at the lock screen
- Lock screen PIN scrambling
- Hardware-level USB-C port cutoff
- Memory-hardening and exploit mitigations
- Detection of zero-click or kernel-level spyware
- Any custom lock screen overlay that imitates the system one
- Any feature built on an accessibility service

## Added during planning and build

2026-12-23, Phase 2 verification (details in docs/VERIFICATION.md):

- The lockdown tile does not need device owner. `lockNow()` forces a strong-auth unlock and needs only a device admin with the force-lock policy, which needs no factory reset. It could be the first item built after v1.
- Remote wipe must use `wipeDevice(int)`, not `wipeData`.
- A device owner cannot evict encryption keys on lock; only `reboot()` does that. The configurable inactivity reboot is therefore the key-eviction feature.
- `setMaximumFailedPasswordsForWipe` wipes without calling back, so "photo then wipe" has to count failures itself in `onPasswordFailed`.
- Disabling USB data signaling also disables USB debugging, which is the only update route. Needs a signed remote command to turn it back on before this is safe to enable.
- Security and network logging fail if any other user or profile is unaffiliated. Do not create a Private Space on the phone before testing.
- Embedding the WireGuard tunnel library replaces the official WireGuard app as the VPN; Android allows one active VPN.
- Developer verification: consider a free limited-distribution account once Google publishes a US enforcement date.

2026-12-24, M8 (alerts):

- An alert when the server itself is down. Nothing outside the server watches it, so a dead server sends no alerts at all. Needs something off the server: an external uptime check, or the second receiver noticing that a daily heartbeat alert did not come.
- A command to change the AdGuard Home admin password. AdGuard Home has no page for it; today it means editing its configuration file by hand.
- Alerts on repeated authentication failures (many bad signatures for a known device). They are counted and listed, but do not page in v1.

2026-12-25, M11 (enrollment and check-in), from the review of the signer and the pinned connection:

- A longer fingerprint for the enrollment comparison. Today it is the first 8 bytes of the pin (four groups). Twelve bytes (six groups) would put a made-to-match certificate out of reach of anyone; it changes what `admin.sh pin`, `enroll.sh` and the app show, so it is one change on both sides.
- Verify the Keystore attestation chain on the server (already listed under the self-grading limit in the threat model). Until then the server cannot tell that the device key is in hardware, and the "StrongBox" the app shows is the phone's own statement.
- If the server's answer to an enrollment is lost on the way back, the server has a device the phone does not know about. The app says so and tells the owner to revoke it; an enrollment that could be safely repeated would remove the step.
- If a check-in is delivered but its answer is lost and Android resends the request by itself, the server counts the copy as a replay and the phone shows a refusal for a report that was stored. Harmless, and not seen in testing; a request ID the server remembers would let it answer the copy properly.


2026-12-28, Phase 4 review. Found by the reviewer, left as they are, for the owner to decide:

- Medium-severity posture items (Private DNS provider, Developer options, Play Protect) never raise an alert. Each moves the score by about 4 points, and the rule alerts on a critical or high item failing or a drop of 10 or more. A default-priority alert for a medium item turning to fail would close this; it was left out at M8 to keep alerts rare.
- An empty Private DNS setting counts as a pass, because that is what the phone reports when the setting was never touched and Android's default (automatic) applies. A phone where the value cannot be read looks the same.
- The Diagnostics tab and its hourly heartbeat job are still in release builds. They exist to read facts off the real phone (M3) and to measure how often Android runs background work. Once the full-day cadence has been read, both can go, along with one WorkManager job.
- Remove the `smoke` build type's need for the Local Network permission, or add the permission to the release build, once it is known from the Pixel whether the tunnel is exempt from Android 17's local network rule.
