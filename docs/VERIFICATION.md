# Verification notes (Phase 2)

Checked on 2026-12-23 against current documentation. Each finding carries one of three labels:

- **Confirmed**: read in a primary source this session (developer.android.com, a project's own repository or registry).
- **Secondary**: from search results or news coverage; the primary page was not reachable from this session.
- **Untested**: documentation is silent or ambiguous. These become device probes in milestone M3 or host checks in M6 and M12.

Hosts that were blocked from this session: `docs.oracle.com`, `source.android.com`, `support.google.com`, `android.googlesource.com`, `android-developers.googleblog.com`, `docs.orbstack.dev`, `docs.docker.com`.

## Corrections to the kickoff prompt

| Kickoff prompt said | What the docs say |
|---|---|
| Advanced Protection restricts accessibility services | It also **blocks installing apps from unknown sources**, and reportedly blocks updates to apps installed that way. This affects how homeshield itself gets onto the phone. See item 2. |
| Developer verification enforcement started in four countries on 2026-09-30 | Correct (Brazil, Indonesia, Singapore, Thailand), but only for installs from participating app stores. Direct sideloads are not enforced anywhere yet. No US date is published; Google says global rollout is "2027 and beyond". |
| Lockdown tile needs device owner | `lockNow()` already forces a strong-auth unlock and needs only a device admin with the force-lock policy, not device owner. This item can move up the backlog. |
| Remote wipe via `wipeData` | For an app targeting API 34+, `wipeData` throws from the primary user. The call is `wipeDevice(int)`. |
| Evict keys on lock | `FLAG_EVICT_CREDENTIAL_ENCRYPTION_KEY` is for managed-profile owners only. A device owner gets the same effect only by calling `reboot()`. |
| Posture check for "always-on VPN" | The always-on VPN app name is not readable by a normal app. Only "a VPN is active" and (probably) "lockdown is on" are readable. |
| Posture check for "lock screen strength" | A normal app gets a four-level bucket (none, low, medium, high). It cannot see PIN versus pattern or the length. |
| Play Integrity verdict in the posture list | Possible, but needs a Google Cloud project, a call to Google's servers to decode each token, and returns a reduced verdict for an app that is not on Play. See item 9. |

## 1. Device owner APIs on Android 17 (ADB-provisioned)

For the LATER tier. Nothing here is built in v1.

| Capability | API | Status |
|---|---|---|
| Failed-unlock callback | `DeviceAdminReceiver.onPasswordFailed(Context, Intent, UserHandle)` (API 26), `getCurrentFailedPasswordAttempts()`; needs `<watch-login/>` | Confirmed |
| Wipe after N failures | `setMaximumFailedPasswordsForWipe`; wipes immediately and does **not** invoke the callback, so a photo-then-wipe flow must count failures itself | Confirmed |
| Wipe | `wipeDevice(int flags)` (API 34); `wipeData` throws for targetSdk 34+ on the primary user | Confirmed |
| Reboot | `DevicePolicyManager.reboot(ComponentName)` (API 24) | Confirmed |
| USB data signaling | `setUsbDataSignalingEnabled`, `canUsbDataSignalingBeDisabled` (API 31). Disabling it also disables USB debugging | Confirmed; Pixel hardware support **untested** |
| 2G off | `UserManager.DISALLOW_CELLULAR_2G` (API 34) via `addUserRestriction` | Confirmed |
| Security and network logs | `setSecurityLoggingEnabled` / `retrieveSecurityLogs` (API 24), `setNetworkLoggingEnabled` / `retrieveNetworkLogs` (API 26). Throws if any other user or profile is unaffiliated | Confirmed; whether Private Space counts as an unaffiliated profile is **untested** |
| Lock and require PIN | `lockNow()`; device then needs strong auth. Needs `<force-lock/>` only | Confirmed |
| Periodic PIN requirement | `setRequiredStrongAuthTimeout` (API 26), 1 to 72 hours | Confirmed |
| Evict keys without reboot | Not available to a device owner | Confirmed |
| Provisioning | `adb shell dpm set-device-owner <pkg>/<receiver>`; fails if any account exists on the device | Secondary; whether removing accounts avoids a factory reset on Android 17 is **untested** |

Sources: [DevicePolicyManager](https://developer.android.com/reference/android/app/admin/DevicePolicyManager), [DeviceAdminReceiver](https://developer.android.com/reference/android/app/admin/DeviceAdminReceiver), [UserManager](https://developer.android.com/reference/android/os/UserManager).

## 2. Advanced Protection

- **Reading its state.** `android.security.advancedprotection.AdvancedProtectionManager` (API 36): `isAdvancedProtectionEnabled()` plus a change callback. Needs `android.permission.QUERY_ADVANCED_PROTECTION_MODE` in the manifest. It returns one boolean; there is no per-feature list. Confirmed. Whether a sideloaded app is granted the permission is **untested**.
- **What it enforces.** Blocks installs from unknown sources, restricts USB data, mandates Play Protect scanning (confirmed, Android 17 features page). Also 2G and WEP off, Chrome hardening, optional Intrusion Logging, and from the December 2026 update individually selectable "expert features" (secondary).
- **Coexistence with device owner.** Appears compatible: Google has announced admin enforcement of Advanced Protection on managed devices. Secondary. Policy conflicts (both sides setting USB and unknown-sources restrictions) are **untested**.
- **Installing homeshield with Advanced Protection on.** On-device sideloading is blocked. Whether `adb install` still works is **untested** and is the first thing M3 checks. Updates to an app first installed from an unknown source are reportedly blocked too (secondary), so v1 has no in-app self-update.
- **Accessibility.** Android 17 with Advanced Protection revokes accessibility access from apps not flagged `isAccessibilityTool` (secondary, several consistent reports; the attribute itself is confirmed). No homeshield feature uses an accessibility service.
- **Deep links.** There is no public `Settings.ACTION_*` for Advanced Protection, Theft Detection Lock, Offline Device Lock, inactivity reboot or Intrusion Logging. The app opens `ACTION_SECURITY_SETTINGS` and shows the path in text. Confirmed.
- **Reading theft and logging features.** No public API found for Theft Detection Lock, Offline Device Lock or Intrusion Logging state. These are shown as "check manually" items, never as green ticks the app cannot back up.
- **72-hour inactivity reboot.** Sources disagree on whether it is default or Advanced Protection only. Untested.

Sources: [AdvancedProtectionManager](https://developer.android.com/reference/android/security/advancedprotection/AdvancedProtectionManager), [Advanced Protection guide](https://developer.android.com/privacy-and-security/advanced-protection-mode), [Android 17 features](https://developer.android.com/about/versions/17/features), [Settings reference](https://developer.android.com/reference/android/provider/Settings), [Bayton on managed devices](https://bayton.org/android/android-enterprise-faq/what-is-advanced-protection-mode/), [The Hacker News on accessibility](https://thehackernews.com/2026/03/android-17-blocks-non-accessibility.html), [Android Authority on expert features](https://www.androidauthority.com/android-17-advanced-protection-expert-features-3741670/).

## 3. Developer verification

- Enforcement began 2026-09-30 for users in Brazil, Indonesia, Singapore and Thailand, and only for installs from participating stores. Confirmed.
- Direct sideloads are not yet enforced. No US date. Confirmed.
- `adb install` is exempt. Confirmed.
- The "advanced flow" for unregistered apps is a one-time setup with a 24-hour wait. Confirmed.
- A free limited-distribution account needs no government ID, registers package names, and covers up to 50 authorized devices. Confirmed.

**Decision:** document `adb install` in SETUP.md and do not register now. Keep one stable signing key from the first release so registering later stays possible. Revisit when Google publishes a US date.

Sources: [Developer verification](https://developer.android.com/developer-verification), [guides](https://developer.android.com/developer-verification/guides), [FAQ](https://developer.android.com/developer-verification/guides/faq), [limited distribution](https://developer.android.com/developer-verification/guides/limited-distribution).

## 4. Local Network permission

`android.permission.ACCESS_LOCAL_NETWORK` (API 37, runtime permission), enforced for apps targeting API 37. The documented definition of "local network" is a broadcast-capable interface such as Wi-Fi or Ethernet and **excludes VPN connections**. Confirmed. So calling the API at `10.8.0.1` through the WireGuard tunnel should need no permission; this is probed on the device in M3. LAN scanning stays on the server.

Sources: [Local network permission](https://developer.android.com/privacy-and-security/local-network-permission), [local network definition](https://developer.android.com/privacy-and-security/local-network-definition).

**Seen in M11, on the CI emulator (Android 17, SDK 37, userdebug image), 2026-12-25.** The restriction is real and it is silent:

- The release build, which does not hold the permission, could not open a TCP connection to a server at `10.0.2.2` (the emulator's name for the machine it runs on, a private address on its ordinary network). The attempt did not fail at once; it timed out (`SocketTimeoutException` after the app's 10-second limit). Nothing on the phone said why.
- A second app without the permission, running only `nc`, could not open the connection either. The emulator's shell user, which the rule does not apply to, could. So the cause is Android's rule, not homeshield's networking code.
- With the same build plus `ACCESS_LOCAL_NETWORK` in its manifest, and the permission granted with `adb shell pm grant`, the connection worked at once and the whole enrollment and check-in test passed.
- `adb shell am compat disable RESTRICT_LOCAL_NETWORK <package>`, the switch documented for Android 16, did not lift the restriction on this image, with or without a restart of the emulator.

**Still not known:** whether a connection to `10.8.0.1` through the WireGuard tunnel is left alone, as the documentation says. An emulator with no VPN cannot show that. It is the first thing the enrollment on the phone answers (SETUP.md section 16). If the app there reports "The server did not answer (SocketTimeoutException)" with the tunnel up, this is the likely cause, and the fix is to add the permission to the app with its reason in ARCHITECTURE.md section 8.2.

## 5. WireGuard on Android

- Official app `com.wireguard.android` is the v1 tunnel.
- Tunnel library `com.wireguard.android:tunnel`: latest on Maven Central is `1.0.20260102`; the repository has a newer tag `1.0.20260315`. Licence Apache-2.0. Confirmed.
- Embedding it later means homeshield becomes the VPN app, replacing the official one (Android allows one active VPN).

Sources: [Maven metadata](https://repo1.maven.org/maven2/com/wireguard/android/tunnel/maven-metadata.xml), [wireguard-android COPYING](https://github.com/WireGuard/wireguard-android/blob/master/COPYING).

## 6. App audit on Android 17

- `QUERY_ALL_PACKAGES` gives a sideloaded app full package visibility; the Play policy on it applies only to Play distribution. No Android 16 or 17 change found. Confirmed from docs.
- Usage access (`PACKAGE_USAGE_STATS`) adds last-used times only. Not needed; not requested in v1.

| What | How | Status |
|---|---|---|
| Enabled accessibility services | `AccessibilityManager.getEnabledAccessibilityServiceList` | Confirmed API; device probe |
| Active device admins | `DevicePolicyManager.getActiveAdmins()` | Exists; whether it lists other apps' admins is **untested** |
| Notification listeners | `NotificationManagerCompat.getEnabledListenerPackages` | Confirmed |
| Overlay, usage access, all-files, install-packages | `AppOpsManager.checkOpNoThrow(op, uid, pkg)` for other apps. Reading AOSP source suggests no caller check, but that was the main branch, not Android 17 | **Untested**. Fallback: show "requests this access" from the manifest, labelled as such |
| Sideloaded | `PackageManager.getInstallSourceInfo` (installing package, package source) | Confirmed |
| New app installed | Manifest receivers do not get `PACKAGE_ADDED`. Use a periodic WorkManager diff (15-minute floor) plus a registered receiver while the app is open | Confirmed |

Sources: [package visibility](https://developer.android.com/training/package-visibility/declaring), [PackageManager](https://developer.android.com/reference/android/content/pm/PackageManager), [implicit broadcast exceptions](https://developer.android.com/develop/background-work/background-tasks/broadcasts/broadcast-exceptions), [Android 17 behavior changes](https://developer.android.com/about/versions/17/behavior-changes-all).

## 7. Posture checks available to a normal app

| Check | Source of truth | Status | Deep link |
|---|---|---|---|
| Lock screen set | `KeyguardManager.isDeviceSecure()` | Confirmed | `ACTION_SECURITY_SETTINGS` |
| Lock strength bucket | `DevicePolicyManager.getPasswordComplexity()` with `REQUEST_PASSWORD_COMPLEXITY` | Confirmed | same |
| Patch age | `Build.VERSION.SECURITY_PATCH` | Confirmed | `ACTION_DEVICE_INFO_SETTINGS` |
| Advanced Protection | `AdvancedProtectionManager` | Confirmed API; grant untested | `ACTION_SECURITY_SETTINGS` plus text |
| Private DNS | `LinkProperties.isPrivateDnsActive()` / `getPrivateDnsServerName()` | Confirmed | No dedicated intent found; `ACTION_WIRELESS_SETTINGS` |
| VPN active | `NetworkCapabilities.TRANSPORT_VPN` | Confirmed | `ACTION_VPN_SETTINGS` |
| VPN kill switch | `Settings.Secure` key `always_on_vpn_lockdown` | Readable per AOSP source; **untested** on device | `ACTION_VPN_SETTINGS` |
| Always-on VPN app | Not readable by third-party apps | Confirmed not possible | |
| Developer options, USB debugging | `Settings.Global.DEVELOPMENT_SETTINGS_ENABLED`, `ADB_ENABLED` | Confirmed | `ACTION_APPLICATION_DEVELOPMENT_SETTINGS` |
| Wireless debugging | `Settings.Global` key `adb_wifi_enabled` | Readable per source; untested | same |
| Install-unknown-apps grants | AppOps read for other apps (see item 6) | Untested | `ACTION_MANAGE_UNKNOWN_APP_SOURCES` |
| Play Protect | No public API. Mandated when Advanced Protection is on | Inferred from Advanced Protection; otherwise "check manually" | none |
| Root indicators | `su` paths, test-keys build tag. Heuristics only; real evidence is hardware attestation | Confirmed limits | |

One consequence for the Private DNS item: with the tunnel pushing AdGuard as DNS, Android's Private DNS should be **Automatic or Off**, not a provider hostname. A hostname sends DNS to that provider and bypasses AdGuard filtering (secondary). The posture check therefore marks "hostname set" as a warning, the opposite of what a generic checklist would do.

## 8. Android Keystore

EC P-256 keys with `setIsStrongBoxBacked(true)` and `setAttestationChallenge` are available to a normal app. Android 17 adds a per-app key count limit (50,000), irrelevant here. Confirmed. This supports per-device request signing in v1 and server-side attestation later.

Source: [KeyGenParameterSpec.Builder](https://developer.android.com/reference/android/security/keystore/KeyGenParameterSpec.Builder).

**Seen in M11 on the CI emulator:** the app's device key (P-256, signing only, attestation challenge set) was created in the emulator's keystore, the server accepted the enrollment signed with it, and every later check-in signed with it verified on the server. The emulator has no StrongBox, so this exercised the fallback to the main keystore. StrongBox itself was shown to work on the Pixel in the M3 probe (row 9 below).

## 9. Play Integrity for an app that is not on Play

- Needs a Google Cloud project; Play Console linkage is optional. Confirmed.
- Each token is decoded by a call from the server to Google with a service account. Local decoding needs keys from Play Console, so is unavailable. Confirmed.
- The verdict for a sideloaded build: app unrecognized, unlicensed, basic device integrity only; the stronger device labels are omitted for unlicensed apps on Android 13+. Confirmed.
- Whether decoding works at all for a package Play has never seen: untested.

**Recommendation:** defer to LATER. It adds a Google dependency to a project whose point is to avoid one, for a weak signal. Hardware key attestation gives better evidence with no Google API call.

Sources: [Play Integrity setup](https://developer.android.com/google/play/integrity/setup), [verdicts](https://developer.android.com/google/play/integrity/verdicts).

## 10. Server stack

| Component | Choice | Status |
|---|---|---|
| WireGuard image | Considered `lscr.io/linuxserver/wireguard` (tag `1.0.20260223`, arm64, GPL-3.0, CLI QR output) and `wg-easy` (AGPL-3.0, web UI cannot be disabled). Plan uses a small self-built Alpine image instead; see PLAN.md decision 2 | Confirmed facts |
| AdGuard Home | `adguard/adguardhome`, pin `v1.0.3` or later (v1.0.3 fixes a security advisory). Moved from 0.107 to 1.0 in November 2026, so the config schema must be generated from the pinned image, not copied from old guides | Confirmed versions; schema untested |
| ntfy | `binwiederhier/ntfy` `v2.39.0`, arm64. `auth-default-access: deny-all` with tokens. The Android app delivers instantly from a self-hosted server without Firebase and can import a self-signed certificate | Confirmed |
| Service isolation | API, ntfy and AdGuard share the WireGuard container's network namespace and bind to the tunnel address; only UDP 51820 is published | Design reasoning; proven by the CI integration test in M4 |
| TLS in the tunnel | Self-signed EC P-256 certificate generated on the server; the app pins its public key hash at enrollment | Design decision |
| API language | Go, standard library plus `modernc.org/sqlite` (no CGO). No maintained Android attestation verifier exists in Go or Python, so the later attestation check is hand-written either way | Judgement |

Sources: [linuxserver/docker-wireguard](https://github.com/linuxserver/docker-wireguard), [wg-easy licence](https://github.com/wg-easy/wg-easy/blob/master/LICENSE), [AdGuard Home changelog](https://github.com/AdguardTeam/AdGuardHome/blob/master/CHANGELOG.md), [ntfy config](https://github.com/binwiederhier/ntfy/blob/main/docs/config.md), [ntfy phone docs](https://github.com/binwiederhier/ntfy/blob/main/docs/subscribe/phone.md).

## 11. Oracle Cloud Always Free

- Ampere A1 free allowance is now 2 OCPU and 12 GB in total. Secondary, several consistent reports.
- Idle rule: reclaimable if 95th-percentile CPU stays under 20% for 7 days, which a VPN box will. Converting the account to Pay As You Go reportedly stops reclamation while free resources stay free. Secondary.
- Opening the port takes two steps: a VCN ingress rule for UDP 51820, and an `iptables` accept rule on the Ubuntu image, whose default chain rejects everything else. Secondary.
- Outbound data allowance and reserved-IP terms: untested; confirm in the console at signup.

Sources: [Oracle Always Free resources](https://docs.oracle.com/en-us/iaas/Content/FreeTier/resourceref.htm) (not reachable; via search), [InfoQ](https://infoq.com/news/2026/07/oracle-cloud-free-tier-limits/), [Linuxiac](https://linuxiac.com/oracle-quietly-cuts-free-tier-ampere-a1-resources-in-half/), [Oracle on Ubuntu image firewall](https://blogs.oracle.com/developers/post/enabling-network-traffic-to-ubuntu-images-in-oracle-cloud-infrastructure).

## 12. Docker on an Apple Silicon Mac

Almost everything here is untested and belongs to M12.

- Runtime: OrbStack (free for personal use) recommended, Colima as the open-source fallback. Secondary.
- Whether the runtime's Linux VM kernel has the WireGuard module: untested. The self-built image includes a userspace fallback for this reason.
- Inbound UDP port publishing from the Mac's LAN address into the container: untested.
- All three runtimes start at user login, so an unattended restart needs automatic login, which requires FileVault to be off. That is a real tradeoff for a machine holding VPN keys and is decided in M12.
- Lid-closed operation without an external display is unreliable on Apple Silicon. Plan on lid open, or an HDMI dummy plug.

## 13. Carrier-grade NAT check

Compare the router's WAN address with a what-is-my-IP result. If they differ, or the WAN address is in `100.64.0.0/10` or a private range, the connection is behind NAT and cannot accept inbound WireGuard. Fallbacks: keep the Oracle VM as the public endpoint, native IPv6 if the ISP offers it, or Tailscale/Headscale.

## Device probes carried into M3

These are the untested items, turned into a Diagnostics screen in the first APK so the answers come from the actual Pixel.

1. Does `adb install` work with Advanced Protection on? Does `adb install -r` update work?
2. Is `QUERY_ADVANCED_PROTECTION_MODE` granted, and does the API return the right value?
3. Does `getActiveAdmins()` list other apps' admins?
4. Does `getEnabledAccessibilityServiceList` list other apps' services?
5. Can AppOps modes of other apps be read (overlay, usage access, all-files, install-packages)?
6. Which settings keys are readable: `always_on_vpn_lockdown`, `adb_wifi_enabled`, `private_dns_mode`?
7. What does `LinkProperties` report for Private DNS with the tunnel up?
8. Does HTTPS to `10.8.0.1` through the tunnel work without the Local Network permission at targetSdk 37?
9. Does StrongBox key generation with an attestation challenge succeed, and how long is the chain?
10. What does `getInstallSourceInfo` return for adb-installed, Play-installed and file-installed apps?
11. How often does a 1-hour periodic WorkManager job actually run over 24 hours?

## Device probe results

From the Diagnostics screen of release `v0.0.1` on the owner's Pixel 8 Pro: Android 17 (SDK 37.2), security patch 2026-12-05, release-keys build. Run on 2026-12-24 with developer options and USB debugging off, on Wi-Fi, no VPN, **Advanced Protection off**.

| # | Question | Answer | Status |
|---|---|---|---|
| 1 | `adb install` with Advanced Protection on; `-r` update | **Works.** `adb install -r` of `v0.0.2` over `v0.0.1` succeeded with Advanced Protection on, and the app kept its data. (The first install, of `v0.0.1`, was done with it off. A first install with it on has not been tried; the update path is the one that matters from here.) | Answered |
| 2 | Is `QUERY_ADVANCED_PROTECTION_MODE` granted to a sideloaded app | Granted, and the API tracks the setting: `false` with the mode off, `true` after it was switched on | Answered |
| 3 | Does `getActiveAdmins()` list other apps' admins | Returned none, and Settings shows none switched on. Consistent, but with nothing to see it does not show that another app's admin would be visible | Consistent; not proven |
| 4 | Does `getEnabledAccessibilityServiceList` list other apps' services | Returned none, and the `enabled_accessibility_services` setting was empty too. The owner then reported two entries shown as on in Settings, Accessibility (seen after Advanced Protection was switched on). **Possible mismatch**: either other apps' services are hidden from the app, or those entries are not enabled accessibility services. Needs a second report to settle. The run with Advanced Protection on again reported none, from both the API and the settings key. Still unsettled: to be decided by switching one built-in service on briefly and running the checks. Until then the audit must not show "no accessibility services" as a pass. From M10 the Apps screen reads accessibility by both routes and joins them, says an empty result is unconfirmed, and SETUP.md ("The Apps screen") has the steps that settle this | **Open** |
| 5 | Can AppOps modes of other apps be read | Yes: no call was refused across 111 app and access pairs. Modes came back as a mix of allowed, errored (switched off) and default. "Default" means "decided by the permission grant", so access = allowed, or default with the granted flag. Accuracy against Settings not yet compared | Answered; accuracy open |
| 6 | Which settings keys are readable | Readable: `development_settings_enabled`, `adb_enabled`, `adb_wifi_enabled`, `private_dns_mode`, `private_dns_specifier`, `package_verifier_user_consent`, `enabled_accessibility_services`, `enabled_notification_listeners`. `always_on_vpn_lockdown` was not refused but was empty with no VPN configured. `always_on_vpn_app` is refused, as predicted | Answered, except the lockdown key (M6) |
| 7 | `LinkProperties` Private DNS with the tunnel up | Needs the tunnel | M6 |
| 8 | Reach `10.8.0.1` without the Local Network permission | Needs the tunnel. The permission is not granted, which is the condition the test needs. On an emulator with no VPN a private address is not reachable without it (section 4), so this question matters | M6, then enrollment (SETUP.md section 16) |
| 9 | StrongBox key with attestation challenge | Works: StrongBox-backed, 282 ms to generate, attestation chain of 5 certificates, sign and verify succeed | Answered |
| 10 | `getInstallSourceInfo` for each kind of install | Play: installer `com.android.vending` (136 apps). Preinstalled: no installer (282). `adb`: installer empty, initiating package `com.android.shell`, package source "other". One app has installer `com.android.chrome`. A file-manager install has not been seen | Answered, except file installs |
| 11 | How often an hourly background job runs | Over the first 2.3 hours: 3 runs, 63 and 75 minutes apart, against a target of 60. A full day, including overnight, is still to come | Early answer; a day's run open |

Also seen:

- `QUERY_ALL_PACKAGES` gives a sideloaded app the full list: 420 packages, 69 of them user apps.
- Notification access: 6 apps, the same count from the API and from the settings key, and the owner counted 6 in Settings.
- Install unknown apps: the app read no app as allowed, and the owner saw none allowed in Settings.
- Display over other apps: the app read 5 as allowed (7 with the granted flag). The owner saw about 25 apps on that Settings page; how many of them are allowed is not yet known.
- Advanced Protection was switched on after this run. The second run (release `v0.0.2`, same day, Advanced Protection on) gave the same answers except where noted in the table. It also confirmed both fixes: the report no longer carries the phone's address, and the app labels itself as an `adb` install.
- Lock screen: secure, strength bucket "medium".
- Root indicators: none, as expected on a stock phone.
- `private_dns_mode` reads as empty when the setting has never been changed.
- `adb_enabled`, `adb_wifi_enabled` and `development_settings_enabled` all read `0` in every run so far. They have not yet been read on this phone while switched on; acceptance check 7 does that (SETUP.md, "The Posture screen"). On the CI emulator `adb_enabled` reads `0` even with `adb` connected and `development_settings_enabled` has no value, so an emulator says nothing about how a retail phone stores them.

## Device results from release `0.3.0` (2026-12-28)

Reported by the owner from the Pixel 8 Pro, Advanced Protection on, no VPN yet.

- **Row 4 is answered: the accessibility reading works.** A service switched on in Settings appeared in the Accessibility card and left it when switched off. So the two entries seen in Settings in the first run (Gemini, Verizon Protect) were not accessibility services that are switched on.
- **Row 5: the app-op rule agrees with Settings.** All seven high-risk access cards matched what Settings shows, by the owner's comparison.
- **Row 3 is unchanged:** no device admin is switched on, so it is still not shown that another app's admin would be visible.
- Posture: score 49, held there by "VPN connected" (critical) failing; without that limit 86. "Block connections without VPN" reads as "check manually" with no VPN configured, as predicted. USB debugging and Private DNS read as passing once put right, and every item opened a fitting Settings page.
- A new app installed with `adb` while homeshield was open raised the notification, was labelled as sideloaded, and the notification opened the Apps tab. Not reported: the same with homeshield closed (the 15-minute background job).
- The one app installed by Chrome is a home-screen shortcut (a web app).

## Open after the Phase 4 review (2026-12-28)

- **How a dropped tunnel looks to the app with "Block connections without VPN" on.** The review reasoned that Android then reports no active network to the app, which the app used to read as "no connection" and show as "check manually", with no "VPN is not connected" notification. The app now reads "a network is there, no VPN is up, and I have none" as a failing VPN. This is reasoning from Android's documented behaviour, tested only against a stand-in for the phone. To be seen on the Pixel once the tunnel exists: tunnel off with the kill switch on should show **Fail** and raise the notification; airplane mode should show "check manually".
- **The secret scanner missed our own passwords about one time in five.** Found by testing it with values in the shape `init.sh` generates (32 hex characters), not by reading its rules. Two rules of our own now cover the `.env` values and WireGuard keys; 100 runs of the self-test in a row passed. The self-test runs in CI.
