# Setup

This guide grows with each milestone. It has two parts so far:

- **Part A, the Android app** (sections 1 to 7): the signing key, making a release, installing it, running Diagnostics.
- **Part B, the server on Oracle Cloud** (sections 8 to 15): the interim server, connecting the phone, checking it, alerts, and what to do if the phone is lost. The MacBook section arrives with milestone M12.

The two parts do not depend on each other; do them in either order.

Commands for your own computer are for macOS. Windows equivalents are given where they differ.

# Part A: the Android app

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

The fingerprint recorded for this project on 2026-12-24 (also in `android/signing-cert.sha256`):

```
7E:4E:0B:A3:92:B4:2A:3C:59:D4:C8:68:A9:4C:EF:1C:94:0B:82:8E:97:AC:01:98:E2:10:18:39:62:6D:1E:8B
```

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

The Diagnostics screen checks what Android lets a normal app see on your phone, which decides how the posture and app audit screens get built. In the first builds it is the only screen; from `0.1.0` it is the second tab.

1. Open **homeshield** and tap **Run checks**.
2. Tap **Share** and send the result to Claude. It contains setting states and counts only. App names appear on screen under "On this phone only" and are never included in what is shared. (Release `v0.0.1` also put the phone's own Wi-Fi address in one error line; later releases do not.)
3. Check four results against Android's own Settings. The results are the boxes in the list inside the homeshield app, not anything in Settings. A box shows an "On this phone only" list only when it has something to list. The quickest way to find each Settings page is the search box at the top of Settings.

| Result box in homeshield | Settings page to search for | What to report |
|---|---|---|
| Active device admins | "Device admin apps" | Is anything switched on there? |
| Enabled accessibility services | "Accessibility" | Is any downloaded app or service switched on? |
| Notification listeners | "Notification read, reply and control" | How many apps are allowed? Does the list in homeshield name the same ones? |
| Special access held by other apps | "Special app access", then Display over other apps, Usage access, All files access, Install unknown apps | For each: is every app that homeshield lists shown as allowed, and is any app you installed yourself allowed in Settings but missing from homeshield? Preinstalled Google apps missing from homeshield's list are expected in `v0.0.1` |

4. Leave the app installed. After about a day, open it, run the checks again, and share once more. The "Background job cadence" card will then show how often Android really runs hourly background work.
5. The "Reach the server through the tunnel" card will say it could not be tested. That is expected until the server exists (milestone M6); run it again then.

## What to report back for M3

1. Did `adb install` work with Advanced Protection on? If not, the exact error.
2. The shared Diagnostics result.
3. "Matches" or the differences for the four cards in the table above.
4. A day later, the second Diagnostics result.

## The Posture screen (milestone M9)

From release `0.1.0` the app opens on **Posture**: a score out of 100 and 13 items, each marked **Pass**, **Fail** or **Check manually**. Diagnostics moved to the second tab. The checks run again every time you return to the app.

**Install it.** Make release `0.1.0` (section 4). In the **Run workflow** box, set "Use workflow from" to the branch that holds this milestone; until `main` is updated that is `claude/pensive-mccarthy-q5sla5`. Check the download (section 5) and install with `adb install -r` (section 6), but leave USB debugging **on** for step 1 below.

**What to expect before the server exists.** "VPN connected" is a critical item and fails until the WireGuard tunnel is up, so the score is held at 49. The card says so, and says what the score would be without that limit. "Block connections without VPN" shows **Check manually** until always-on VPN has been set up once. Both are correct for a phone with no VPN yet.

**Acceptance check 7.** For each step, say whether the screen did what is described.

1. **USB debugging.** Open homeshield with USB debugging still on. "USB debugging" and "Developer options" should be under "Needs attention", each with a red **Fail**. Note the "would be" figure on the score card. Tap the "USB debugging" item: Developer options should open. Turn USB debugging off there and press Back. The item should now be under "Passing" and the "would be" figure higher.
2. **Private DNS.** Tap the "Private DNS" item. Network & internet should open; choose Private DNS there, pick "Private DNS provider hostname", enter `dns.google` and save. Press Back until you are in homeshield. The item should show **Fail** and the "would be" figure should be lower. Then set Private DNS back to **Automatic** and check that the item passes again.
3. **VPN.** This one needs the server (milestone M6). With the tunnel up, always-on VPN on and "Block connections without VPN" on, both VPN items should pass and the score should no longer be held at 49. Switch the tunnel off in the WireGuard app: "VPN connected" should turn to **Fail** and the score should drop to 49. This holds with "Block connections without VPN" on as well: Android then gives apps no network at all, and the app reads that as a dropped tunnel, not as "no connection". (That reading was added in the Phase 4 review and has not been seen on a phone yet; if the item shows "Check manually" instead of Fail, tell me.) In airplane mode the item shows "Check manually", because there the app cannot tell.
4. **Where each item takes you.** Tap each of the other items once and note any that opens the wrong page or only the main Settings page. Three were built from documentation and have not been tried on a Pixel: "Screen lock" (should open the screen lock chooser), "Play Protect scanning" (should open Play Protect) and "Security update" (should open System update).
5. **Check manually.** For each item shown as **Check manually**, say what it is. With Advanced Protection on, "Play Protect scanning" should pass; "Block connections without VPN" is the one expected before M6.

When you are done, turn off **Developer options** as well as USB debugging; both count against the score.

## What to report back for M9

1. The score, and the "would be" figure if the card shows one.
2. Steps 1 and 2 above: did each item turn to Fail and back, did the figure move, and did the right Settings page open?
3. Any item whose tap opened the wrong page (step 4).
4. The items shown as Check manually (step 5).
5. Anything on the screen that disagrees with what Settings shows.
6. Step 3, once the server from Part B is running.

## The Apps screen (milestone M10)

From release `0.2.0` the app has a third tab, **Apps**, between Posture and Diagnostics. It shows how many apps are installed, the ones that did not come from the Play Store, and seven cards under "High-risk access", one for each kind of access that lets an app see or do far more than an ordinary one. Tapping an app opens that app's page in Settings. Each card has a **Compare with Settings** button that opens the Settings page the card should agree with.

**Install it.** Make release `0.2.0` the same way as `0.1.0` (section 4, with "Use workflow from" set to the branch that holds this milestone), check the download (section 5) and install with `adb install -r` (section 6). Installing over the old version keeps the app's data.

**Allow notifications.** Open the Apps tab. A red card says "Notifications are off". Tap **Allow notifications** and allow them when Android asks. The card goes away. If Android does not ask, the app opens its notification page in Settings; switch notifications on there and go back.

**Acceptance check 8: the lists match Settings.** For each of the seven cards, tap **Compare with Settings** and compare. The number in the card's heading should equal the number of apps Settings shows as on or "Allowed". Apps that came with the phone count too; the card lists the ones you installed first.

| Card | Compare with |
|---|---|
| Accessibility | Services that are switched **on** |
| Device admin | Device admin apps that are switched **on**. The button opens Security & privacy; go to More security & privacy > Device admin apps |
| Notification access | Apps under "Allowed" |
| Display over other apps, Usage access, All files access, Install unknown apps | Apps showing "Allowed" |

**Settle the accessibility question.** The Diagnostics run in milestone M3 found no accessibility services, while Settings showed Gemini and Verizon Protect as on. To find out which is right:

1. Look at the Accessibility card first and note what it lists.
2. In Settings > Accessibility, switch on a built-in service you can easily switch off again. **Accessibility Menu** is a good one: it only adds a button to the screen. Android will ask you to confirm; that is expected.
3. Go back to homeshield. The Accessibility card should now list it (it is part of "Android Accessibility Suite").
4. Switch the service off again and check that it leaves the card.

If the card lists it in step 3, the reading works, and Gemini and Verizon Protect are simply not accessibility services that are switched on. If it does not, Android is hiding other apps' services from homeshield and the card cannot be relied on; say so and the card will be changed to say that plainly.

**Acceptance check 9, the half that needs no server: a new app.**

1. Pick a harmless app to install from a file. F-Droid's own site offers small open-source apps as APK files; a simple calculator or note app is enough. Download the APK to your computer. Check where it comes from as you would for any software.
2. Leave homeshield open on the Apps tab and install the APK from the computer with `adb install the-file.apk` (USB debugging on, as in section 6). With Advanced Protection on, installing from a file on the phone itself is blocked, which is why this uses `adb`.
3. Within a few seconds a notification should say "New app installed:" with the app's name, and the Apps tab should list it under "Installed in the last 7 days" and "Not from the Play Store", marked **Sideloaded: installed from a computer over adb**.
4. Tap the notification: it should open the Apps tab.
5. To test the background check as well, uninstall the app, close homeshield (swipe it away from the recent apps), install the APK again, and leave the phone alone. A notification should arrive within about 15 minutes; Android may take longer if the phone is idle. Note how long it took.
6. Uninstall the test app, and turn USB debugging and Developer options off again.

Installing an app from the Play Store raises the same notification, saying "From the Play Store". That is intended: must-have 3 asks for an alert on any newly installed app.

## What to report back for M10

1. For each of the seven cards: "matches", or what differs (the two numbers are enough).
2. The accessibility test: did the service you switched on appear in the card, and leave it again?
3. The new-app test: did the notification arrive with the app open, was the app marked as sideloaded, and did tapping the notification open the Apps tab?
4. The background test (step 5): did a notification arrive, and after how long?
5. Under "Not from the Play Store", one app was installed by Chrome in the M3 run. Is it a web app you added to the home screen?
6. Anything on the screen that is wrong or hard to read.

# Part B: the server on Oracle Cloud (interim)

This puts the server on a free Oracle Cloud VM until the MacBook is ready. It is staging: when the server moves home, the VM and its disk are deleted and everything is set up fresh (SCOPE.md, "Interim cloud host: rules").

**What has and has not been tested.** The server stack is tested automatically on every change, on x86 and on arm64 (the VM's architecture): the firewall, the tunnel, DNS filtering, and a start from a fresh copy with `init.sh`. What nobody has tested is the Oracle side: I cannot reach Oracle's console or a real VM. Steps marked **(from Oracle's documentation, not tested here)** may differ in detail from what you see. If one does, stop and tell me what the screen shows.

Allow about an hour. You need a credit card (Oracle uses it to check identity; the resources used here are free) and, for section 12, a second way onto the internet that is not through the tunnel, such as a laptop on home Wi-Fi.

## 8. Create the VM

### 8.1 An SSH key for the server

On your own computer:

```bash
ssh-keygen -t ed25519 -f ~/.ssh/homeshield-oracle -C homeshield-oracle
```

Give it a passphrase. This makes two files; `homeshield-oracle.pub` is the public half that Oracle gets.

### 8.2 Account and VM (from Oracle's documentation, not tested here)

1. Sign up at oracle.com/cloud/free. Choose the **home region** nearest you. It cannot be changed later, and free ARM capacity varies by region.
2. In the console: **Compute**, **Instances**, **Create instance**.
3. Name: `homeshield`.
4. **Image**: Canonical Ubuntu 24.04.
5. **Shape**: Ampere, `VM.Standard.A1.Flex`, with **1 OCPU and 6 GB memory**. The free allowance is 2 OCPU and 12 GB in total; this uses half and is far more than the stack needs.
6. **Networking**: the VM needs a public address, and Oracle only allows one in a **public subnet**. Make the network first, on its own page, then pick it in this form. (The form can also create a network itself, but on 2026-12-28 that path left the **Automatically assign public IPv4 address** switch grey, with the warning "You must select a public subnet", even with "Create new public subnet" chosen. Other people report the same.)
   1. In a second browser tab, open the console menu: **Networking**, **Virtual cloud networks**, **Start VCN Wizard**, **Create VCN with Internet Connectivity**. Give it the name `homeshield`, leave everything else as offered, and create it. It makes a public subnet, a private subnet you will not use, and the gateway that connects the public one to the internet.
   2. Back in the Create instance form, under "Primary network" choose **Select existing virtual cloud network** and pick `homeshield`. Under "Subnet" choose **Select existing subnet** and pick the one with **public** in its name. If the lists do not show the new network, reload the form.
   3. The **Automatically assign public IPv4 address** switch can now be turned on. Turn it on.
7. **SSH keys**: paste the contents of `~/.ssh/homeshield-oracle.pub`.
8. Leave the boot volume at its default size. Create.

If it says **out of capacity**, try another availability domain in the same form, or try again later; this is common for free ARM VMs. If signup or capacity keeps failing, any small arm64 or x86 Ubuntu 24.04 VPS works with sections 9 onward unchanged.

Write down the VM's **public IP address**.

While you are in the console, find and write down two things for the record at the end of this part: the monthly **outbound data allowance** shown for your account, and what Oracle says about **reclaiming idle Always Free instances**.

### 8.3 Open the WireGuard port in Oracle's network (from Oracle's documentation, not tested here)

1. **Networking**, **Virtual cloud networks**, your network, **Security Lists**, the default security list.
2. **Add Ingress Rules**: source CIDR `0.0.0.0/0`, IP protocol **UDP**, destination port range `51820`.

Leave the existing SSH rule (TCP 22). Add nothing else: everything other than WireGuard is reached through the tunnel.

## 9. Prepare the VM

Log in from your computer:

```bash
ssh -i ~/.ssh/homeshield-oracle ubuntu@YOUR_VM_IP
```

Everything in sections 9 and 10 is typed on the VM.

Update it:

```bash
sudo apt-get update && sudo apt-get -y upgrade
```

Install Docker from Docker's own package repository:

```bash
sudo apt-get install -y ca-certificates curl git
```

```bash
sudo install -m 0755 -d /etc/apt/keyrings
```

```bash
sudo curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
```

```bash
echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/ubuntu $(. /etc/os-release && echo "$VERSION_CODENAME") stable" | sudo tee /etc/apt/sources.list.d/docker.list
```

```bash
sudo apt-get update && sudo apt-get install -y docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin
```

Let your user run Docker without `sudo`. (Anyone who can run Docker controls the whole machine; on this VM that is only you.)

```bash
sudo usermod -aG docker ubuntu
```

Load the kernel's WireGuard now and at every boot:

```bash
sudo modprobe wireguard && echo wireguard | sudo tee /etc/modules-load.d/wireguard.conf
```

Check that SSH accepts keys only. This should print `passwordauthentication no`:

```bash
sudo sshd -T | grep -i '^passwordauthentication'
```

Log out, then log in again with the `ssh` command above, so the Docker group takes effect:

```bash
exit
```

**Do not enable `ufw`.** Oracle's Ubuntu image manages its firewall with `iptables` rules of its own, and `ufw` conflicts with them.

## 10. Start the server

Get the code:

```bash
git clone https://github.com/ryanjames1729/vpn-mobile-app.git homeshield
```

```bash
cd homeshield/server
```

Create the settings file, giving it the VM's public IP address. This also generates the server's passwords (AdGuard Home's admin page, and reading alerts):

```bash
scripts/init.sh YOUR_VM_IP
```

Build and start. The first time takes a few minutes:

```bash
docker compose up -d --build
```

Check it:

```bash
scripts/doctor.sh
```

Every line should start with `ok`, and it should end with `No problems found`. A `note` line saying there are no peers yet is expected. If WireGuard is reported as running in userspace, the `modprobe` step above was missed; run it, then `docker compose restart wireguard`.

(SCOPE.md's acceptance check 1 says "copy `.env.example` to `.env`". `init.sh` now does that for you and adds the generated passwords.)

## 11. Connect the phone

### 11.1 Make the phone's configuration

On the VM, make your terminal window large, then:

```bash
scripts/add-peer.sh phone --qr-only
```

A QR code appears. **Anyone who photographs it can connect as your phone**, so do not screenshot it, and clear the terminal afterwards (`clear`). The private key inside it is shown this once and is not kept on the server. If the code is too big for the window, zoom the terminal out and run `scripts/remove-peer.sh phone`, then the command above again.

### 11.2 On the Pixel

1. Install **WireGuard** from the Play Store (publisher: WireGuard Development Team).
2. Open it, tap **+**, **Scan from QR code**, scan, and name the tunnel `homeshield`.
3. Switch the tunnel on and accept Android's VPN prompt.
4. Settings, Network and internet, VPN, the gear next to WireGuard: turn on **Always-on VPN** and **Block connections without VPN**.
5. Settings, Network and internet, **Private DNS**: choose **Automatic** or **Off**. Do not enter a provider hostname; that would send DNS past AdGuard Home.
6. In Chrome: Settings, Privacy and security, **Use secure DNS**: either off, or "Use your current service provider". Choosing a named provider there also sends Chrome's DNS past AdGuard Home.

### 11.3 AdGuard Home's admin page

On the phone, with the tunnel on, open `http://10.8.0.1:3000`. The user is `owner`. To see the password, on the VM:

```bash
grep HS_ADGUARD_PASSWORD .env
```

Save it in your password manager and clear the terminal. The page is plain `http` on purpose: it is reachable only inside the encrypted tunnel (ARCHITECTURE.md 2.8).

## 12. Check it (acceptance checks 1 to 4)

| # | Check | How | Expected |
|---|---|---|---|
| 1 | Every container healthy | On the VM: `scripts/doctor.sh` | `No problems found` |
| 2 | The phone connects | On the VM: `scripts/list-peers.sh`. On the phone: open a web page | `phone` shows a recent "last handshake"; the page loads |
| 3a | Lookups are logged | AdGuard Home admin page, **Query Log** | The sites you just opened appear, from client `10.8.0.2` |
| 3b | Ads are blocked | On the phone, open `doubleclick.net` | It fails to load, and the Query Log shows it as blocked |
| 4a | Only WireGuard and SSH face the internet | From a computer that is **not** on the tunnel: `nmap -Pn -p- YOUR_VM_IP` (install with `brew install nmap`; it takes a few minutes) | Only `22/tcp` is open |
| 4b | DNS is closed from outside | Same computer: `dig +time=3 +tries=1 @YOUR_VM_IP example.com` | Times out |
| 4c | The admin page is closed from outside | Same computer: `curl -m 5 http://YOUR_VM_IP:3000` | Fails or times out |
| 4d | The kill switch holds | On the phone, switch the tunnel off inside the WireGuard app, then open a web page | The page does not load; switch the tunnel back on |

The API and ntfy (ports 8443 and 2586) are part of the server now. Check 4a covers them: neither port may show as open from outside. From the same outside computer, `curl -m 5 -k https://YOUR_VM_IP:8443/healthz` and `curl -m 5 -k https://YOUR_VM_IP:2586/v1/health` must both fail or time out.

Two more things to try, both open questions from the build:

- **Is DNS slow to start?** Right after the tunnel connects, open a page. If the first page takes several seconds while later ones are quick, tell me. (With Private DNS on Automatic, Android first tries encrypted DNS on a port the server does not answer.)
- **Diagnostics again.** In the homeshield app, run the checks once more: the "Reach the server through the tunnel" card should now pass.

## 13. Looking after the server

All from `homeshield/server` on the VM.

| Task | Command |
|---|---|
| Health check | `scripts/doctor.sh` |
| List devices | `scripts/list-peers.sh` |
| Add a device | `scripts/add-peer.sh NAME --qr-only` |
| **Phone lost or stolen** | Section 15 |
| Enrolled phones and their last report | `scripts/admin.sh devices` |
| Enroll a phone | `scripts/enroll.sh NAME` (section 16) |
| Alerts raised, and whether each was pushed | `scripts/admin.sh alerts` |
| Send a test alert | `scripts/admin.sh test-alert` |
| Requests the API refused | `scripts/admin.sh failures` |
| Update to the newest code | `git pull`, then `scripts/init.sh` (adds any setting a newer version needs; keeps the rest), then `docker compose up -d --build`, then `scripts/doctor.sh` |
| Stop everything | `docker compose down` (keeps keys and settings) |

**After a reboot** the containers start by themselves. Run `scripts/doctor.sh` if in doubt.

**If Oracle reclaims the VM.** Oracle may reclaim free VMs it considers idle, and a quiet VPN server looks idle. You lose the server's keys, AdGuard's settings and its query log, and the API's certificate, stored reports and alert history; nothing on the phone. Rebuilding is sections 8.2 to 11 again and takes about fifteen minutes; the phone needs the new QR code. Until then the phone has no internet while "Block connections without VPN" is on; turn that off to get by. Converting the Oracle account to Pay As You Go is reported to stop reclamation while free resources stay free, but it attaches real billing to the account. That is your call; this guide does not assume it.

**While it is on Oracle, your traffic leaves from a datacenter address.** Some sites will show CAPTCHAs or refuse to load. That goes away when the server moves home.

### If the phone does not connect

Work down this list and stop at the first one that fails.

1. `scripts/doctor.sh` on the VM. Fix anything it reports first.
2. The address in the phone's tunnel (WireGuard app, tap the tunnel, "Endpoint") is the VM's public IP and port 51820.
3. Is anything arriving? On the VM run the command below, then switch the tunnel off and on. Lines should appear. Stop it with Ctrl+C.

```bash
sudo tcpdump -ni any udp port 51820
```

4. **No lines:** the packets are not reaching the VM. Recheck the ingress rule in section 8.3, and that it is on the security list your VM's subnet uses.
5. **Lines appear, but `scripts/list-peers.sh` still shows "never":** the VM's own firewall is the likely cause. Docker normally opens published ports itself and I expect it to here, but I could not test it on Oracle's image. Send me the output of the two commands below before changing anything.

```bash
sudo iptables -S | head -n 40
```

```bash
sudo iptables -t nat -S | grep -n 51820
```

## What to report back for M6

1. The result of each row in the section 12 table, and the two extra questions under it.
2. The outbound data allowance and the idle-instance wording from the Oracle console (section 8.2).
3. Anything in the Oracle steps (8.2, 8.3) that did not match what you saw.
4. The full `scripts/doctor.sh` output. It contains no secrets.

## 14. Alerts (milestone M8)

The server now raises alerts and pushes them through its own ntfy service. Until the phone is enrolled (section 16) the only alerts are the ones you send by hand, which is enough to set up and test both receivers.

If the server was set up before this milestone, update it first (the last row of the table in section 13). `scripts/init.sh` adds the two new ntfy values to your `.env` and leaves the rest alone.

You need two things from the VM. Show them, save the password in your password manager, then clear the terminal (`clear`):

```bash
scripts/admin.sh pin
```

```bash
grep HS_NTFY_OWNER_PASSWORD .env
```

From the first command you want the line `certificate sha256:`. It is not secret. The password is: anyone with it who is also on your tunnel can read your alerts (they cannot send any).

### 14.1 The ntfy app on the phone (app steps from ntfy's documentation, not tested here)

1. Install **ntfy** from the Play Store (developer: Philipp C. Heckel).
2. With the tunnel on, in ntfy: **Settings**, **Manage users**, add a user. Service URL `https://10.8.0.1:2586`, username `owner`, the password from above.
3. Back on the main screen tap **+**. Topic name `hs-alerts`. Turn on **Use another server** and enter `https://10.8.0.1:2586`.
4. The app warns that the server's certificate is not trusted, and shows it. Compare its SHA-256 fingerprint with the `certificate sha256` line from the VM. Trust it only if they match. (If the app shows no such prompt, add the certificate under Settings, Advanced, Manage certificates instead, and tell me.)
5. The app keeps a connection open to your server and shows a permanent "listening" notification while it does. That is how alerts arrive at once without Google's push service. If Android asks whether ntfy may ignore battery optimisation, allow it.
6. Android settings, Notifications, **Sensitive notifications** (or "Notifications on lock screen"): choose to hide sensitive content. Alerts name apps and checks, and should not be readable on a locked phone.

Test it. On the VM:

```bash
scripts/admin.sh test-alert
```

A notification titled "homeshield test alert" should arrive within about ten seconds. Then:

```bash
scripts/admin.sh alerts
```

The test alert's row should show a time under PUSHED. `waiting` there means the server could not hand it to ntfy; run `scripts/doctor.sh`.

### 14.2 A second receiver (not tested here)

An alert that goes only to the phone is no use when the phone is the thing that is missing. Give a laptop its own way in.

1. On the VM: `scripts/add-peer.sh laptop --config-only` prints a WireGuard configuration. Copy it into the WireGuard app on the laptop (macOS: App Store, "WireGuard"; "Add Empty Tunnel" and paste, or save it as a `.conf` file and import). The same care as the phone's QR code: it holds a private key. Clear the terminal afterwards.
2. The laptop does not need the tunnel all the time. Switch it on when you want to look.
3. With the laptop's tunnel on, open `https://10.8.0.1:2586` in a browser. The browser warns about the certificate. Open the certificate details, compare the SHA-256 fingerprint with the `certificate sha256` line, and continue only if they match.
4. Choose **Subscribe to topic** and enter `hs-alerts`. The page asks for a username and password: `owner` and the same password as on the phone. It then shows every alert of the last 12 hours, so it works as a catch-up view even when it was closed at the time.

Without a browser, this prints the last 12 hours of alerts (it asks for the password):

```bash
curl -k -u owner "https://10.8.0.1:2586/hs-alerts/json?poll=1"
```

(`-k` skips the certificate check. That is acceptable here only because the request can travel nowhere but through your own tunnel.)

The full history, 90 days of it, is on the server whatever the receivers saw: `scripts/admin.sh alerts`.

### 14.3 What the alerts mean

| Alert | Meaning | What to do |
|---|---|---|
| `NAME: CHECK now fails` | A check went from passing to failing. Critical and high checks arrive loudly; a medium one (Developer options, Private DNS) arrives as an ordinary notification | Open the homeshield app; it explains the check and links to the setting |
| `NAME: CHECK recovered` | The same check passes again | Nothing |
| `NAME: score fell from A to B` | The score dropped by 10 or more and no single check went from passing to failing: checks that used to pass could no longer be read | Open the homeshield app |
| `NAME: an app to review` / `N apps to review` | An app with sensitive access, or installed from outside the Play Store, is new, or an app gained such access | If you did not install it or grant that, remove the app |
| `NAME: no check-in for ...` | The phone has not reported for 12 hours. Repeats daily | Phone off, without signal, or the VPN is down? If you do not know where the phone is, section 15 |
| `NAME is back online` | It reported again | Nothing |
| `Device enrolled: NAME` | A phone was enrolled with an enrollment link | **If this was not you, someone used your link.** Revoke it: the alert says how |
| `Device revoked: NAME` | You revoked a device | Nothing |

Limits worth knowing: alerts travel only inside the tunnel, so a phone with the VPN off receives nothing until it is back (ntfy keeps 12 hours for it). And nothing watches the server itself: if the VM is down, there are no alerts at all, including no missed-check-in alert.

### 14.4 Changing the ntfy password

Delete the `HS_NTFY_OWNER_PASSWORD` line from `.env`, then:

```bash
scripts/init.sh
```

```bash
docker compose up -d
```

```bash
docker compose restart ntfy
```

`init.sh` generates a new one. Enter it in the ntfy app (Settings, Manage users) and in the laptop's browser. The restart matters: it is what shuts out anyone who knew the old password.

## 15. If the phone is lost or stolen

Do these in order. The first is Android's own and matters most; homeshield does not lock or wipe a phone.

1. **Lock or erase it with Google.** From any browser, sign in at `android.com/find`, choose the phone, and use **Secure device** (locks it and signs it out of your Google account) or **Erase device**. Erasing is final, and stops you locating it afterwards.
2. **Cut its way into your server.** From a computer that has the server's SSH key:

```bash
scripts/remove-peer.sh phone
```

   From that moment the phone cannot reach the server, your DNS, or the alerts, whatever happens to it.

3. **Refuse its reports.** Find its ID, then revoke it:

```bash
scripts/admin.sh devices
```

```bash
scripts/admin.sh revoke DEVICE_ID
```

   A "Device revoked" alert confirms it on your second receiver.

4. **Look at what it last said.** `scripts/admin.sh devices` shows when it last reported and its score. `scripts/admin.sh alerts` shows anything that changed before it went quiet.
5. **Change what the phone knew.** Your Google account password and its sign-in sessions first. Then, before you set up a replacement: the ntfy password (section 14.4). The AdGuard Home password can wait: its page is reachable only through the tunnel, which the lost phone no longer has, and AdGuard Home has no page for changing it.
6. **Replacement phone.** Section 11 for a new tunnel (`scripts/add-peer.sh phone --qr-only` works again once the old peer is removed), then section 14.1, then section 16 to enroll it.

What homeshield will not do, and stock Android cannot be made to do by an app: lock the phone at a wrong PIN pattern, wipe it on a duress code, or cut power to its USB port. Those need a different operating system (GrapheneOS).

## What to report back for M8

1. Did the test alert arrive on the phone, and how long after the command?
2. In step 4 of section 14.1, what did the ntfy app show for the certificate, and did the fingerprint match?
3. Did it also arrive with the phone locked and idle for ten minutes or more (run `scripts/admin.sh test-alert` again after leaving the phone alone)?
4. The second receiver: which way did you use (browser or `curl`), and did the alert show?
5. Anything in the ntfy app's steps that did not match what you saw. They come from ntfy's documentation, not from a phone.

## 16. Enroll the phone (milestone M11)

Enrolling ties the homeshield app to this server. From then on the phone sends its posture report every hour, and at once when something changes, and the server raises the alerts in section 14.3 from those reports.

**Before you start:** the tunnel is up on the phone (section 11), alerts arrive (section 14), and the phone's date and time are set automatically.

**Install release `0.3.0`** the same way as the earlier ones (section 4, with "Use workflow from" set to the branch that holds this milestone; then sections 5 and 6 with `adb install -r`). The app now has a fourth tab, **Server**, which says "Not enrolled".

### 16.1 Enroll

1. On the phone, open homeshield, go to the **Server** tab and tap **Enroll**. The app now listens for an enrollment link for 5 minutes. A link that arrives at any other time is ignored.
2. On the VM, within those 5 minutes:

```bash
scripts/enroll.sh phone
```

   It prints a QR code and a line `Server fingerprint: XXXX-XXXX-XXXX-XXXX`. The QR code works once and for 15 minutes. **Do not screenshot it or paste it anywhere**: until it is used, it would let someone else on your tunnel enroll in the phone's place.

3. Point the phone's camera at the QR code and tap the link it offers. homeshield opens and asks **"Is this your server?"**, showing an address, a fingerprint and the name `phone`.
4. **Compare the fingerprint on the phone with the one in the terminal**, all four groups. The address should be `https://10.8.0.1:8443`. If both match, tap **They match: enroll**. If either differs, tap Cancel and tell me; do not enroll.
5. The tab should change to **Enrolled as phone**, and a moment later show a first check-in "Accepted by the server". A `Device enrolled: phone` alert arrives through ntfy.
6. Clear the terminal (`clear`), then look at the server's side:

```bash
scripts/admin.sh devices
```

   One device named `phone`, state `active`, with a score equal to the one on the app's Posture tab.

If the camera does not offer the link: `scripts/enroll.sh phone --link-only` prints it as text. Get it to the phone without it passing through anything that keeps a copy, and paste it into the field under "Waiting for the enrollment link". This is a fallback; the QR code is the better way.

**If it does not work,** the Server tab says why in a sentence. The common ones:

| The app says | Likely cause |
|---|---|
| The link was ignored | Enroll was not tapped first, or more than 5 minutes passed. Tap Enroll, then scan again (the same QR code still works if it is under 15 minutes old and unused) |
| The server did not answer | The tunnel is down, or the API is not running (`scripts/doctor.sh`). If both are fine, see item 3 under "What to report back for M11" |
| The server refused the link | The link is older than 15 minutes or was already used. Make a new one. **If you did not use it yourself, run `scripts/admin.sh devices` and revoke any device that is not yours** |
| This phone's clock is about N minutes ahead of / behind the server's | Set the phone's date and time to automatic |
| The server that answered does not have the certificate named in the link | Something other than your server answered at that address. Do not continue; tell me |

To start over: **Reset enrollment** on the Server tab removes the key and what the app knows about the server. Then revoke the old entry on the server (`scripts/admin.sh revoke DEVICE_ID`) and enroll again. The same two steps are needed if the server is ever rebuilt, and once more when it moves to the MacBook.

### 16.2 What the phone now tells you by itself

Three notifications come from the app, not from the server, because they are about the server being out of reach: **VPN is not connected**, **"Block connections without VPN" is off**, and **Check-ins are failing** (no report accepted for more than 3 hours). Each appears once and goes away when the cause does. They need notifications allowed for homeshield (the Apps tab says if they are off).

### 16.3 Acceptance checks 9 (the server half), 10, 11 and 12

**Check 10: a posture drop reaches you.** Turn **USB debugging** on (Developer options), then open homeshield. Within a minute or so an alert `phone: usb_debugging now fails` should arrive through ntfy on the phone and on the second receiver. If Developer options were off before, a second, quieter alert `phone: developer_options now fails` comes with it; that one is a medium check. Turn USB debugging off again and open homeshield: `phone: usb_debugging recovered` follows. Then try it without opening the app: turn USB debugging on and leave the phone alone. The alert should arrive within about 15 minutes, when the app's background check next runs; Android may take longer on an idle phone. Note how long it took.

**Check 9, server half: a sideloaded app reaches you.** Repeat the new-app test from the M10 section (install a harmless APK with `adb install`). Besides the app's own notification, an alert `phone: an app to review` should arrive through ntfy, naming the package.

**Check 11: silence is noticed.** At the default settings this takes 12 hours of the phone being off the network. To see it in under an hour instead, shorten the two timers for the test. On the VM, in `.env`, set `HS_CHECKIN_INTERVAL_SECONDS=900` and `HS_MISSED_CHECKIN_SECONDS=1800`, then:

```bash
docker compose up -d
```

On the phone tap **Check in now** once, so it learns the new interval. Wait 30 minutes (after a restart the server gives phones that long before it blames them), then put the phone in airplane mode and leave it for 40 minutes. The second receiver (the laptop on the tunnel) should show `phone: no check-in for ...`. Take the phone out of airplane mode and open homeshield: `phone is back online` follows. **Then put both values back** (`3600` and `43200`) and run `docker compose up -d` again; with the short values, an ordinary night with the phone idle will raise alerts.

**Check 12: old records are deleted.** The server deletes reports and alerts older than `HS_RETENTION_DAYS` (90) every hour, and once each time it starts. To see it without waiting 90 days: at least a day after enrolling, set `HS_RETENTION_DAYS=1` in `.env`, run `docker compose up -d`, then read what the server deleted as it started:

```bash
docker compose logs api | grep purged
```

The newest line says how many check-ins, alerts and other records went; with a day of reports behind it, `checkins` should be above zero. If there is no such line, nothing was old enough yet: the server writes it only when it deleted something. (`scripts/admin.sh purge` runs the same deletion by hand, but straight after a restart it prints zeros, because the start-up run has already done the work.) `scripts/admin.sh alerts` should no longer list anything older than a day, except an alert that is still open: a problem nobody has fixed stays listed however old it is. Put the value back to `90` and run `docker compose up -d`.

## What to report back for M11

1. Enrollment: did the fingerprint on the phone match the terminal, and did the tab change to "Enrolled as phone"? If the camera did not offer the link, say so.
2. Did `scripts/admin.sh devices` show the phone with the same score as the Posture tab?
3. Did the app reach the server? This is the first time it is tried through a real tunnel. Android 17 keeps apps off the local network unless they hold a permission homeshield does not ask for; a VPN tunnel should be exempt, but that is documented, not yet seen. If the app says "The server did not answer (SocketTimeoutException)" while the tunnel is up and `scripts/doctor.sh` is happy, that rule is the likely cause: tell me the exact sentence and I will add the permission.
4. Check 10: did the alert arrive with the app open, and how long did it take with the app closed?
5. Check 9: did `an app to review` arrive and name the package?
6. Check 11: did the missed-check-in alert show on the second receiver, and "back online" afterwards?
7. Check 12: the newest `purged` line from the API log.
8. Which of the three notifications in 16.2 you saw, if any, and whether each went away again.
