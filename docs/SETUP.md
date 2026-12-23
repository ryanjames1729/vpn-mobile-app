# Setup

This guide grows with each milestone. It currently covers the Android app: creating the signing key, making a release, installing it, and running Diagnostics. The server sections arrive with milestones M6 and M12.

Commands are for macOS. Windows equivalents are given where they differ.

## 1. What you need on your computer

| Tool | Why | Install |
|---|---|---|
| A JDK (for `keytool`) | Create the signing key, once | macOS: `brew install --cask temurin`. Windows: `winget install EclipseAdoptium.Temurin.21.JDK` |
| Android platform-tools (for `adb`) | Install and update the app | macOS: `brew install --cask android-platform-tools`. Windows: `winget install Google.PlatformTools` |
| A USB cable that carries data | Connect the phone | |

## 2. Signing key (once)

Android only installs an update if it is signed by the same key as the version already on the phone. This key is therefore the identity of your app. It is created on your computer and never enters this repository or the Claude session.

Create it. You will be asked to choose a password; generate a long one in your password manager.

```bash
keytool -genkeypair -v -storetype PKCS12 -keystore homeshield-release.p12 -alias homeshield -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=homeshield"
```

Print its fingerprint:

```bash
keytool -list -v -keystore homeshield-release.p12 -alias homeshield | grep SHA256:
```

The `SHA256:` line is the certificate fingerprint. It is public, not secret. Send it to Claude, or paste it yourself as the last line of `android/signing-cert.sha256`. From then on the release workflow refuses to publish an APK signed by any other key.

**Back up two things in your password manager now:** the file `homeshield-release.p12` (as an attachment) and its password. If you lose either, you can never update the installed app; you would have to uninstall it, losing its enrollment, and start again with a new key.

## 3. Give GitHub the key

The release workflow needs the key to sign the APK. It reads it from two repository secrets.

Copy the key file to the clipboard as text:

```bash
base64 -i homeshield-release.p12 | pbcopy
```

On Windows PowerShell:

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("homeshield-release.p12")) | Set-Clipboard
```

In the repository on GitHub, open Settings, then Secrets and variables, then Actions, and add two repository secrets:

| Name | Value |
|---|---|
| `HS_KEYSTORE_BASE64` | Paste the clipboard |
| `HS_KEYSTORE_PASSWORD` | The password you chose |

Then clear your clipboard, and move `homeshield-release.p12` off your desktop into the password manager.

Anyone who can change workflows in this repository can read these secrets. Protect the GitHub account with a passkey or hardware key.

## 4. Make a release

On GitHub, open the Actions tab, choose **Release**, press **Run workflow**, and enter a version such as `0.0.1`. Pushing a tag named `v0.0.1` does the same thing.

Each release must have a higher version than the last. The workflow runs the tests, builds and signs the APK, checks the signature against the recorded fingerprint, and publishes a GitHub Release with two files: `homeshield-<version>.apk` and its `.sha256`.

## 5. Check the download

Download both files from the release page. Confirm the file is the one the workflow built:

```bash
shasum -a 256 -c homeshield-0.0.1.apk.sha256
```

It should print `homeshield-0.0.1.apk: OK`. The release notes also show the signing certificate fingerprint; it must match the one from step 2.

## 6. Install on the phone

1. On the Pixel, open Settings, About phone, and tap **Build number** seven times to enable developer options.
2. Open Settings, System, Developer options, and turn on **USB debugging**.
3. Connect the phone by USB, keep it unlocked, and accept the "Allow USB debugging?" prompt.
4. Install:

```bash
adb install homeshield-0.0.1.apk
```

5. Turn **USB debugging** off again when you are done.

**Leave Advanced Protection on for the first attempt.** Whether `adb install` works with it on is the most important open question in the plan. If the install fails, copy the exact error message and stop there; do not turn protections off to get past it.

To update later, repeat steps 2 to 5 with the new APK and `adb install -r`.

## 7. Run Diagnostics (milestone M3)

The first build has one screen. It checks what Android lets a normal app see on your phone, which decides how the posture and app audit screens get built.

1. Open **homeshield** and tap **Run checks**.
2. Tap **Share** and send the result to Claude. It contains setting states and counts only. App names appear on screen under "On this phone only" and are never included in what is shared.
3. For these cards, compare "On this phone only" with what Settings shows, and report "matches" or what differs:

| Card | Compare with |
|---|---|
| Active device admins | Settings, Security and privacy, More security and privacy, Device admin apps |
| Enabled accessibility services | Settings, Accessibility (services switched on) |
| Notification listeners | Settings, Notifications, Notification read, reply and control |
| Special access held by other apps | Settings, Apps, Special app access: Display over other apps, Usage access, All files access, Install unknown apps |

4. Leave the app installed. After about a day, open it, run the checks again, and share once more. The "Background job cadence" card will then show how often Android really runs hourly background work.
5. The "Reach the server through the tunnel" card will say it could not be tested. That is expected until the server exists (milestone M6); run it again then.

## What to report back for M3

1. Did `adb install` work with Advanced Protection on? If not, the exact error.
2. The shared Diagnostics result.
3. "Matches" or the differences for the four cards in the table above.
4. A day later, the second Diagnostics result.
