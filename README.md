# android-mdns

A small Android app that makes the device answer mDNS queries for `<hostname>.local` on the local network, so
`ssh nova.local`, `ping nova.local` or `adb connect nova.local:5555` work the way they do for a Mac, a Linux box running
Avahi, or a spruce handheld.

## Why

Stock Android doesn't publish a `<name>.local` address record. Its built-in mDNS stack (`NsdManager`) publishes a host
only for an app that registers a DNS-SD service, under a generated name (`Android_<id>.local` on recent versions), and
the API to choose that name (`NsdServiceInfo.setHostname`) is hidden. No maintained app was found that publishes a custom hostname on
Android 11+, and many home routers (TP-Link Deco among them) don't resolve local names. So this app runs its own
minimal mDNS responder.

## Install

Download `android-mdns-v<version>.apk` from the [latest release](https://github.com/kelsin/android-mdns/releases/latest)
and install it over adb:

```bash
adb install -r android-mdns-v0.1.0.apk
adb shell settings put global device_name nova       # optional: the name to publish (see below)
adb shell am start -n io.github.kelsin.mdns/.MainActivity
```

Open the app once after installing. Android delivers the boot broadcast only to apps that have been opened, and opening
the app starts the responder. On Android 13+ the app asks for notification permission. The responder runs without it,
but its status notification stays hidden.

Then check it from a Mac on the same network:

```bash
dns-sd -G v4 nova.local      # should print the device's WiFi IPv4 address
dns-sd -G v4v6 nova.local    # also the IPv6 addresses, if the network has IPv6
ping nova.local
```

## How it picks the name

The first of these that gives a usable name wins:

1. The override typed on the app's screen.
2. The global setting `device_name` (`Settings.Global`). sync-roms sets this over adb to the lowercase card name, and
   it's also the name shown under *Settings > About*.
3. `Build.MODEL`.
4. `android`.

Names are lowercased, and anything outside `[a-z0-9-]` becomes `-`, so `Retroid Pocket Nova` publishes as
`retroid-pocket-nova.local`. Changing `device_name` while the app runs takes effect straight away.

If another device on the network already holds the name, the app does what mDNS prescribes (RFC 6762 sections 8 and 9).
It probes before claiming a name, and if the name is taken it moves on to `<name>-2`, `<name>-3` and so on. The screen
shows the name actually in use.

## What it answers

- **A** queries for `<name>.local`: the WiFi IPv4 address.
- **AAAA** queries: the WiFi interface's routable IPv6 addresses (global or ULA). These are only published when the
  network has IPv6. Link-local `fe80::` addresses are left out, because Android always has one and most tools can't use
  one without a scope ID.
- Any other type for the name gets an NSEC record, so a Mac asking for AAAA on an IPv4-only network gets a quick "no
  such record" instead of waiting for a timeout.
- Legacy unicast queries (`dig @224.0.0.251 -p 5353 nova.local`) get a unicast reply.

It announces the name when it starts and whenever the address changes. When it stops, it sends goodbye packets so caches
drop the name. It also handles known-answer suppression and simultaneous-probe tiebreaking.

The DNS packet code is written from scratch in `app/src/main/kotlin/io/github/kelsin/mdns/dns`. JmDNS was not used,
because it isn't clear that it can publish a bare host A record for a custom name.

## How it runs

- **Foreground service**, type `connectedDevice`. The service serves other devices on the local network, and it holds
  `CHANGE_WIFI_MULTICAST_STATE`, which is one of the permissions Android 14 requires for that type. Android 15+ also
  still lets this type start from `BOOT_COMPLETED`, which it doesn't allow for `dataSync`, and it has no daily time cap
  (`dataSync` is limited to 6 hours a day on Android 15+). `specialUse` would also work, but it's meant for apps that
  fit no other type.
- **The service stays up while WiFi is down; the responder doesn't.** A network callback starts the responder and takes
  the `WifiManager.MulticastLock` when WiFi connects, and stops both when WiFi drops. The service itself doesn't stop,
  because Android 12+ forbids a background app from starting a foreground service when WiFi comes back. Only boot, an
  app update or the user opening the app may start one. While it waits, the notification says *Waiting for WiFi*.
- **Boot**: a receiver for `BOOT_COMPLETED` starts the service. It also listens for `MY_PACKAGE_REPLACED`, because
  `adb install -r` kills the running service. Both broadcasts are exempt from the Android 12 background-start
  restriction. If an OEM blocks the start anyway, the app logs the error. Opening the app then starts the service.
- The switch on the screen turns the responder off and stops the service. That choice is remembered across reboots.

## Keeping wireless debugging on (optional)

Android turns wireless debugging off whenever WiFi drops or the device roams to another access point. That includes
moving between mesh nodes, or between the 2.4 and 5 GHz bands of one node. With *Keep wireless debugging on* switched
on, the app turns it back on, but only on the WiFi networks in its allowlist. Your Mac's `adb` then finds the device
over mDNS and reconnects, even though the port changes each time.

It needs four things the app can't grant itself. Run these once per device, over USB:

```bash
adb shell pm grant io.github.kelsin.mdns android.permission.WRITE_SECURE_SETTINGS
adb shell pm grant io.github.kelsin.mdns android.permission.ACCESS_FINE_LOCATION
adb shell pm grant io.github.kelsin.mdns android.permission.ACCESS_BACKGROUND_LOCATION
adb shell settings put global adb_allowed_connection_time 0
```

- `WRITE_SECURE_SETTINGS` lets the app switch wireless debugging on.
- The two location permissions are there because Android only tells apps the WiFi network's name if they hold location.
  The background one is needed because the service also runs when the app isn't open. Location itself must stay
  switched on (Settings → Location). The app reads only the network name; it never asks for a position.
- The last line stops Android forgetting a paired computer after 7 days without a connection ("Disable adb
  authorization timeout" in Developer options).

Then, on the device:

1. Switch *Keep wireless debugging on* on. The allowlist starts with the network you're on, and you can add others,
   one per line, or with *Add current network*. The status line lists anything still missing.
2. In Developer options → Wireless debugging, pair with your Mac: *Pair device with pairing code*, then on the Mac
   `adb pair <ip>:<port>` with the code.

Android itself decides which access points to trust. The first time the device joins one of your access points it
hasn't seen, Android asks "Allow wireless debugging on this network?". Tick *Always allow on this network* and tap
*Allow*, and it won't ask again for that access point. On networks outside the allowlist the app does nothing, so
Android never asks there.

If you tap *Cancel*, or switch wireless debugging off in Settings, it stays off until the next time WiFi connects or
the device roams. To stop the app turning it back on, switch *Keep wireless debugging on* off. The feature runs inside
the responder's service, so the main switch must be on too.

## Limits

- **Not yet tested on a device.** Two questions are still open: whether the Retroid Pocket Nova reliably receives
  multicast, and whether its firmware lets the service start at boot.
- **Only while awake.** When a handheld sleeps, its CPU and often its WiFi go to sleep too, and nothing answers. The
  app deliberately holds no wakelock. Wake the device, and it answers again within a second or two.
- **OEM battery managers** may kill the service. It asks Android to restart it (`START_STICKY`). If it keeps dying,
  exempt it from battery optimisation:
  `adb shell dumpsys deviceidle whitelist +io.github.kelsin.mdns`.
- **WiFi only.** Ethernet and USB tethering aren't watched.
- **Host names only.** The app doesn't advertise services (`_ssh._tcp` and the like) or answer reverse (PTR) lookups.
- **Port 5353 is shared** with SO_REUSEADDR. If another app holds it exclusively, the screen shows *Failed* with the
  error.
- If the device has a lock screen, Android sends `BOOT_COMPLETED` only after the first unlock.

## Building

Everything goes through the Gradle wrapper; Android Studio isn't needed.

```bash
brew install openjdk@17 android-commandlinetools
source scripts/env.sh          # sets JAVA_HOME and ANDROID_HOME for this shell only
yes | sdkmanager --licenses
sdkmanager "platforms;android-37.0" "build-tools;36.0.0"

./gradlew testDebugUnitTest    # unit tests: DNS encoding/decoding, answering, conflicts, naming
./gradlew lintDebug
./gradlew assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

`scripts/env.sh` points `JAVA_HOME` at Homebrew's `openjdk@17` and `ANDROID_HOME` at the cask's SDK folder
(`$(brew --prefix)/share/android-commandlinetools`). It changes nothing outside the current shell. Without Homebrew,
set both variables yourself. Gradle downloads anything else it needs.

Requirements: minSdk 30 (Android 11), target and compile SDK 37, JDK 17, AGP 9.5 with its built-in Kotlin, and no
runtime dependencies.

## Releases

Releases are made by [release-please](https://github.com/googleapis/release-please). It runs the same way as in
sync-roms:

- Use [Conventional Commits](https://www.conventionalcommits.org) for commits and PR titles (`feat: ...`,
  `fix(responder): ...`). A workflow checks PR titles. Merge with squash, so the PR title becomes the commit on `main`.
- Each push to `main` updates a release PR. Merging that PR tags `v<version>`, creates the GitHub release and attaches
  the signed `android-mdns-v<version>.apk`.
- Never edit `version.txt`, `CHANGELOG.md` or `.release-please-manifest.json` by hand. Gradle reads `versionName` from
  `version.txt`, and `versionCode` is computed from it (`1.2.3` gives `1002003`).
- Optionally, set a `RELEASE_PLEASE_TOKEN` secret (a PAT) as in sync-roms, so CI runs on release PRs. PRs opened with
  the default token don't trigger workflows.

### Signing

Release APKs are signed in CI with a key held in four Actions secrets: `ANDROID_KEYSTORE_BASE64`,
`ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` and `ANDROID_KEY_PASSWORD`. To create the key and the secrets once:

```bash
scripts/setup-signing.sh       # writes ~/Documents/android-mdns-release.jks
```

The script finds Homebrew's `openjdk@17` itself (macOS's own `keytool` is only a stub), makes a random password, generates the keystore outside the repo and pipes each value into `gh secret set`.
None of them appear on the command line or in the output. It then puts the password on the clipboard so you can save
it in 1Password along with the keystore file and alias. Keep that keystore: Android won't install an update signed with
a different key over an existing install.

To build a signed release locally, export the same four values (with `ANDROID_KEYSTORE_FILE` as the keystore's path
instead of base64) and run `./gradlew assembleRelease`.

## Licence

[MIT](LICENSE)
