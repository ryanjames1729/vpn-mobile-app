# Threat model: homeshield v1

Written 2026-12-23, before any code. Revisit at every milestone gate and whenever a LATER.md item is pulled into scope.

homeshield is a security tool for one person, one phone and one server. This document says what it protects, from whom, and where it stops. A claim the system cannot back up is worse than no claim, so the limits are stated as plainly as the protections.

## What is being protected

| ID | Asset | Where it lives |
|---|---|---|
| A1 | The phone's network traffic and DNS history | In transit; DNS query log in AdGuard Home on the server |
| A2 | Posture reports and the list of risky apps | SQLite on the server; in transit from the phone |
| A3 | WireGuard keys (server private key, peer preshared keys) | Server volume. Peer private keys exist only on the peer |
| A4 | The device signing key | Android Keystore on the phone, non-exportable |
| A5 | Server secrets: TLS private key, ntfy password and publish token, AdGuard admin password | Server volume and a gitignored `.env` |
| A6 | The APK signing key | Ryan's computer and GitHub Actions secrets |
| A7 | The alert channel: that a real alert arrives, and a fake one does not | ntfy on the server, the ntfy app, a second subscriber |
| A8 | The home network behind the server | Reachable from the server once it runs at home |
| A9 | The repository and build pipeline | GitHub |

The phone's own contents (photos, messages, accounts) are protected by Android, not by homeshield. homeshield's job is to tell Ryan when Android's protections are off.

## Who is attacking

### T1. Opportunistic thief

Takes the phone, wants to resell it or get into it quickly. May grab it while it is unlocked.

- **What Android does:** lock screen, Theft Detection Lock, Offline Device Lock, Find My Device, factory reset protection.
- **What v1 adds:** the posture screen shows whether those are on *before* the theft. After it, the server raises a missed-check-in alert, and Ryan can revoke the phone's VPN peer and device key from the server (the lost-phone runbook in SETUP.md).
- **Not defended in v1:** remote lock or wipe from the home server, wipe on failed unlocks, a shorter inactivity reboot. These need device admin or device owner and are in LATER.md. Use Google's Find My Device meanwhile.

### T2. Hostile network

Public Wi-Fi, a compromised router, an ISP that logs or tampers, and anyone scanning the server's public address.

- **What v1 does for the phone:** all traffic goes through WireGuard with Android's "block connections without VPN" on, so a local network sees only encrypted packets to one address. DNS goes to AdGuard Home inside the tunnel. IPv6 is routed into the tunnel and dropped there so it cannot leak around it.
- **What v1 does for the server:** one UDP port is exposed. WireGuard does not answer packets that lack a valid key, so the port looks closed to a scanner. Every other service listens only on the tunnel address, and a firewall inside the WireGuard container enforces that independently of how each service is configured.
- **Not defended:** the network at the far end of the tunnel. Traffic leaves the server in the clear (apart from each site's own TLS), so the server's ISP, or Oracle during the interim, sees destinations. The tunnel moves trust; it does not remove it. This is not an anonymity tool.
- **Residual:** brief leaks while the tunnel reconnects are a known Android behavior that the kill switch reduces but does not eliminate.

### T3. Malicious app on the phone

An app Ryan installed, or was tricked into installing, that stays inside the Android sandbox but asks for dangerous access (accessibility, overlay, notification listener, device admin) or tries to interfere with homeshield.

- **What v1 does:** the app audit lists every app holding high-risk access, flags sideloaded apps, and alerts on each newly installed app. Advanced Protection, which homeshield checks for, blocks most sideloading at the source.
- **Tunnel-only does not mean trusted.** Every app on the phone can reach `10.8.0.1` through the VPN. So each server service authenticates on its own: the API accepts only requests signed by the enrolled device key, ntfy denies everything without a token, and the AdGuard admin page needs its password. A malicious app can knock on these doors; it cannot open them.
- **Attacks on the homeshield app itself:** the app exports only its launcher and the enrollment link handler. An enrollment link is honored only for a few minutes after Ryan taps "Enroll" in the app, and only after he confirms the server address and certificate fingerprint on screen, so another app cannot silently point homeshield at a rogue server. The link must name a private address written in its plain form, so it cannot point at the internet or at an app on the phone itself, and the first link received closes the window, so a second one cannot replace what is on screen. What remains is a link sent by another app in the minutes after "Enroll" was tapped, naming a server on the same private network with its own certificate: the fingerprint comparison is the defence against that, and it is the one step that depends on the owner. The fingerprint shown is the first 8 bytes of the pin; making a certificate whose fingerprint collides with the real one takes about 2^64 attempts, beyond the adversaries in this model, and LATER.md has the longer form. Backups are disabled so the app's data is not copied off the device.
- **Tunnel clients cannot reach private networks.** The firewall drops forwarded traffic to private, link-local and carrier-NAT ranges. A malicious app therefore cannot use the VPN to reach the cloud provider's metadata service now, or the home LAN later.
- **Not defended:** an app that behaves badly using only ordinary permissions; phishing; anything a user approves knowingly.

### T4. Lost device, capable finder

The phone is gone for good and whoever has it has time and tools.

- **What holds:** the device signing key is in the Keystore (StrongBox on a Pixel) and cannot be extracted. Android's file-based encryption protects the WireGuard app's stored key while the phone is locked after a reboot.
- **What v1 adds:** the missed-check-in alert, and revocation. Removing the peer from WireGuard and revoking the device in the API takes two commands and makes anything extracted from the phone useless against the server.
- **Not defended:** extraction from a phone that is taken while unlocked. In that window the finder has whatever the unlocked phone has, including a working VPN, until Ryan revokes it. Revoke first, investigate second.

### T5. The interim cloud host

During the weeks before the MacBook arrives, the server runs on an Oracle Cloud VM. Oracle, and anyone who compromises that VM or the Oracle account, can see everything the server sees: DNS queries, traffic destinations, posture reports, all server keys.

- **Accepted for the interim**, with rules: the VM is treated as staging; nothing from it is trusted after migration (new WireGuard keys, new certificate, re-enrollment, VM and disk deleted); posture data is not carried over by default; the Oracle account uses a strong unique password and two-factor authentication; SSH is key-only.
- This is the one place v1 knowingly departs from "no third-party cloud holding my data". It ends at milestone M12.

### T6. Supply chain and build pipeline

A malicious or compromised dependency, container image or GitHub Action; or a takeover of the GitHub account, which would let an attacker ship a signed APK.

- **What v1 does:** container images pinned by digest, GitHub Actions pinned by commit, exact dependency versions with a checksum-verified Gradle wrapper, Go module checksums, few dependencies by choice, Dependabot for updates, secret scanning in CI. The signing key is used only by the tag-triggered release workflow. Each release publishes the APK's SHA-256 and SETUP.md records the signing certificate fingerprint to check against.
- **Residual:** anyone with write access to the repository can read Actions secrets by editing a workflow. The repository has one owner, so the control is the GitHub account itself: two-factor authentication with a hardware key or passkey. A pinned dependency can still be malicious at the pinned version; review dependency updates before merging them.

### T7. Physical access to the home server

Burglary, or a guest with a few minutes at the MacBook.

- **What is at stake:** A2, A3 and A5, plus a foothold on the home network.
- **Decision deferred to M12:** FileVault on protects the disk but means someone must log in after every restart before the server comes back; automatic login starts unattended but leaves the disk unencrypted. The tradeoff is made explicitly when the machine exists.
- **Recovery:** if the server is stolen, every key on it is rotated and the phone re-enrolled, exactly as in the migration checklist.

## Out of scope, stated outright

| Not defended | Why | Where to look instead |
|---|---|---|
| A compromised operating system on the phone: root, kernel exploit, zero-click spyware | The app is sandboxed. It cannot see below itself, and a compromised OS can make the app report anything, including a perfect score | Hardware key attestation verified by the server (first item in LATER.md) narrows this. GrapheneOS narrows it further |
| Coercion: being forced to unlock the phone | Needs lock-screen features only the OS can provide | GrapheneOS duress PIN |
| A targeted, well-resourced attacker | v1 is built against opportunistic and commodity threats | Advanced Protection plus Intrusion Logging, reviewed by someone qualified |
| Anonymity | Traffic exits from an address tied to Ryan | Tor or a commercial VPN, which this is not |
| Denial of service against the server's public port | One home connection cannot absorb a flood | Accept it; the phone falls back to the kill switch |
| Mistakes by the owner | Approving a malicious app's request, losing the signing key | The audit and alerts make some mistakes visible; none are prevented |

## The self-grading limit

The posture score is the phone's opinion of itself. It is reliable against accidents and drift: a setting left off, an app that gained access it should not have. It is worthless against an attacker who controls the phone's operating system, because that attacker controls what the app sees and what it sends.

v1 handles this in three ways, none of which fully solve it:

1. The limit is stated here and in the app. The score is described as a configuration check, not a guarantee of integrity.
2. An item the app cannot actually read is shown as "check manually", never as a pass.
3. The enrollment request carries the Keystore attestation certificate chain for the device key and the server stores it. v1 does not verify it. Storing it now means off-device attestation can be added later without re-enrolling.

## Alert channel limits

- The API and ntfy are reachable only through the tunnel. If the tunnel is down, the phone cannot report and cannot receive pushes. The app covers this locally with its own notification when the VPN drops; the server covers it with the missed-check-in alert.
- An alert sent only to the phone is useless when the phone is the thing that is lost. v1 requires a second subscriber: a laptop with its own tunnel peer.
- A silent server is indistinguishable from a healthy one. There is no "the server is down" alert in v1 because nothing outside the server is watching it. If alerts matter on a given day, check that the last check-in time in the app is recent.
- Alert text appears in notifications. Set the phone to hide sensitive notification content on the lock screen.

## Secrets and where they must never be

| Secret | Lives in | Never in |
|---|---|---|
| WireGuard server private key, preshared keys | Server volume, created on first start | The repository, CI, chat logs |
| WireGuard peer private key | Shown once as a QR code, then only on the peer | The server after display, the repository |
| TLS private key | Server volume | The repository. The certificate's public-key hash is not secret |
| ntfy password and publish token, AdGuard admin password | Gitignored `.env`, mode 600 | The repository |
| APK signing keystore and passwords | Ryan's computer, GitHub Actions secrets | The repository, the Claude session |
| Device signing key | Android Keystore | Anywhere else; it is not exportable |
| Enrollment token | Shown once, valid 15 minutes, single use, stored hashed | Logs |

## Data kept and for how long

The server stores posture reports, the names of apps with high-risk access or installed from outside Play, alert history, and AdGuard's DNS query log. It does not receive the full app inventory, location, contacts, or any device identifier other than the ID assigned at enrollment.

Reports, alerts, the list of apps and the counts of refused requests are deleted after the retention period, 90 days by default. Three things are not deleted by age, and are stated here rather than hidden:

- The device record (name, public key, enrollment time and address, last seen, last score) is kept for good, revoked or not, as the history of what was ever enrolled.
- An alert that is still open (a failing item nobody has fixed, a phone that is still silent) is kept until it is resolved, because it describes the present, not the past.
- Container logs are capped by size, not by age. They contain no report bodies.

AdGuard's DNS query log starts with the same 90 days; after the first start that period is changed in AdGuard Home's own settings. ntfy keeps messages for 12 hours.

## Assumptions

If any of these is false, parts of this model fail.

1. The phone runs an up-to-date, unmodified Android on supported hardware with a locked bootloader.
2. The lock screen credential is strong and not shared.
3. The GitHub account, the Oracle account and Ryan's computer are not compromised.
4. WireGuard, TLS 1.3 and the Android Keystore do what they are documented to do.
5. Ryan acts on alerts. An alert nobody reads protects nothing.
