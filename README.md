# homeshield

A personal, self-hosted security suite for one Android phone: a home server (WireGuard, AdGuard Home, a small API, ntfy) and a companion app that checks the phone's security posture, audits installed apps, and reports to infrastructure its owner controls.

It layers on top of Android's own protections. It does not replace them, and it does not pretend to do things only the operating system can do.

**Status:** in progress. The server (tunnel, DNS, API, alerts) is built and tested; the Android app shows the scored posture checklist, audits installed apps and notifies about new ones, enrolls with the server from a one-time link and reports to it over a pinned, signed connection. The app and server have been run together on an emulator; on the owner's phone and a deployed server they have not been yet. A review of the whole project against its scope is recorded in the plan. See [PLAN.md](PLAN.md) for the milestones and what has been checked.

## Layout

```
/server     Docker Compose stack for the server           (from milestone M4)
/android    Kotlin app, Jetpack Compose, minSdk 34         (from milestone M3)
/docs       Threat model, architecture, verification notes, setup
/.github    CI: lint, tests, secret scan, signed release   (from milestone M2)
```

## Documents

| File | What it is |
|---|---|
| [SCOPE.md](SCOPE.md) | What v1 is, what it is not, and the acceptance checks |
| [PLAN.md](PLAN.md) | Milestones, how each is verified, decisions made |
| [LATER.md](LATER.md) | Backlog. Nothing in it is built in v1 |
| [docs/THREAT-MODEL.md](docs/THREAT-MODEL.md) | What is protected, from whom, and where it stops |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | The design: network, enrollment, request signing, alerts, permissions |
| [docs/VERIFICATION.md](docs/VERIFICATION.md) | Android 17 and server-stack facts checked against current documentation |

## What it will not do

Duress PINs, lock-screen PIN scrambling, hardware USB cutoff, memory hardening, and detection of kernel-level spyware need changes to the operating system. An app on stock Android cannot do them. GrapheneOS can.

## Secrets

No key, token or password belongs in this repository. WireGuard keys and the TLS key are generated on the server into Docker volumes. Server secrets live in a gitignored `.env`. The APK signing key lives on its owner's computer and in GitHub Actions secrets. CI scans every push for secrets.
