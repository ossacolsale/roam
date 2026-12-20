# Roam for Android · experimental

This arm64 app uses the Linux decision engine directly through JNI. Android
replaces NetworkManager, GTK and systemd with public Wi-Fi APIs, a Kotlin
activity and a user-started foreground service. The Linux requirements for
same-SSID roaming, login startup, XDG storage and IPC apply only on Linux.

## Try it

Use Android 8 (API 26) or later with two saved, accessible networks with
different names. Install only an APK whose origin and SHA-256 you trust.
The development app is labelled **Roam (dev)** and uses `it.ossacolsale.roam.dev`. Releases use
`it.ossacolsale.roam`. Neither replaces Roam Test. Development keys vary
between machines. Uninstall a previous development copy if its signer
differs. This erases its selections.

1. Enable Wi-Fi, device location, precise location access and notifications.
   On Android 13+ the system controls the initial notification prompt for
   this target. After denial use app settings. Tap **Aggiorna reti e permessi**.
2. Select at least two profiles with different names. None is preselected.
   Choose Automatic or Confirm and Low, Medium (default) or High responsiveness.
   On Android 10+ you can allow Roam to open the system Wi-Fi panel during
   a weak connection. For hands-free switching leave **Chiedi conferma** off.
   Tap **Avvia monitoraggio**. Stop before editing selections. The service
   waits when Wi-Fi is off or the current network is outside the selection.
3. In Confirm mode use **Cambia** or **Ignora** in the app or notification.
   Prompts expire after 30 seconds. A new candidate invalidates the old action.
   Use **Stop** in either place. A request already handed to Android can still
   complete. Check the active network after any interruption.
4. **Copia report anonimo** copies at most 50 recent status changes from
   memory. The report includes dBm, scan freshness, counts of detected and
   disabled selected profiles, screen and power state, association and IPv4
   presence, monitoring interval and battery optimization exemption. It excludes
   names, network IDs, addresses and keys.

### Samsung acceptance check

Start on the weaker of two trusted saved networks with Automatic and Medium.
With the app visible, move towards the second network. Allow several fresh
scans. Check for sustained degradation, a stronger candidate and a single
confirmed association. Stay there for at least two minutes and check that
the device does not oscillate. Stop, return manually to the first network,
restart monitoring and repeat with the screen off. Inspect the report after
unlocking. Repeat in Confirm mode and decline once. A system-initiated switch
can occur independently. A missing scan, service suspension or a blocked API
is inconclusive. Record the Android version, power-saving state and anonymous
report. Do not share network names or screenshots of the list.

The supplied Samsung SM-A346B Android 16 experiment measured three forced
foreground switches in 6, 4 and 6 seconds. Only the simulated actuator test
replays this sequence. It is not evidence that automatic roaming, background
scanning or a particular access point works on that handset.

In a separate foreground test on that model with power saving, Automatic,
High and the Wi-Fi panel enabled, the system performed four high-accuracy
scans. Roam requested the switch and confirmed association in 4 seconds.
About 40 seconds elapsed from the initial weak reading to the new connection.
This measurement covers one walk with the screen on.

## Limits and privacy

* The APK deliberately targets API 28 to retain the compatibility behavior of
  [legacy Wi-Fi APIs](https://developer.android.com/about/versions/10/privacy/changes).
  It is distributed outside Google Play and misses protections enforced by
  later targets. Android may grant broader location access for legacy apps.
  No background location permission is requested explicitly. Devices may
  hide profiles, throttle scans or block installation and switching.
  Keep system protections enabled. Compatibility can disappear.
* Only user-selected profiles with unambiguous names and compatible security
  are eligible. Identical session rows and WPA2/WPA3 or Open/OWE transition
  rows with the same ID, name and BSSID constraint collapse into one profile.
  Conflicting IDs and overlapping security variants across profiles with the
  same name are excluded. A changed security identity requires reselection.
  Unquoted or hidden names, legacy WEP scans
  and unsupported security types cannot be matched reliably. The system picks
  the actual BSSID. Same-name APs of the current network never compete.
  Selection is stored as HMAC-SHA256 of security and name with a local
  Android Keystore key. A replacement with identical name and security cannot
  always be distinguished across sessions. Review selections after editing
  saved networks. Backup and Internet access are disabled.
* The service reads passive [Wi-Fi scan results](https://developer.android.com/develop/connectivity/wifi/wifi-scan)
  and the current connection every five seconds while moving or evaluating a
  weak connection. It reacts to Wi-Fi state, RSSI and scan broadcasts and
  significant-motion sensor events when the device supplies the sensor.
  After a stable strong signal (at least −65 dBm) or no selected networks
  detected, the polling interval can increase to 30 seconds. Movement triggers
  a minute of faster monitoring. The sensor estimates movement without GPS
  or location history. Outside coverage, while stationary, active scans are
  limited to roughly one per two minutes after the initial search.
  During degradation, search or candidate validation it requests scans when
  recent alternative observations are missing, with at least 15 seconds between
  requests (10 seconds in High mode) and at most four requests per session
  in a rolling two-minute window. Two requests are reserved for a weak link
  (−72 dBm or below). Android can delay or deny requests, particularly in the
  background or under power saving. Scan freshness and disabled selected
  profiles are shown in the app.
  Scan timestamps use microseconds since boot, converted to seconds for the
  core. Future results and results older than 30 seconds are ignored.
  Repeated cached observations cannot advance candidate stability.
  When a candidate's signal varies too widely, the latest sample starts a
  new stability window. Medium and High need two distinct observations, Low
  needs three. Final validation still reads the current scan results.
  For RSSI from −126 through −1 dBm, quality is `clamp(2 × (dBm + 96), 0, 100)`.
  The field-adjusted Medium and High modes consider a sustained signal of
  approximately −75 and −72 dBm respectively degraded. The engine still
  requires fresh, stable candidate observations before switching.
  In a Samsung Android 16 field test, public app scan requests used low-latency
  scanning and sometimes missed a nearby stronger network which a privileged
  system scan detected. The optional [Wi-Fi panel](https://developer.android.com/reference/android/provider/Settings.Panel#ACTION_WIFI)
  let Android perform additional high-accuracy scans on this phone with power
  saving on. Scan type and timing depend on the device.
* With the panel option enabled and Roam focused, a degrading or searching
  connection at −72 dBm or below can open the visible system panel once every
  two minutes. Roam listens for results and pauses its own scan requests while
  the panel is open. It requests dismissal on switch, confirmation prompt,
  service stop or after 35 seconds. You can dismiss it earlier. Leave the
  network selection to Roam. In the background or with the screen locked the
  service relies on ordinary scans.
* Roam takes no permanent wake lock. Doze and vendor power saving can pause or
  stop monitoring and limit scans. The user-started foreground service requests
  recreation after system process death (`START_STICKY`), and a gap over one
  minute resets stale decision history. Monitoring stays requested while Wi-Fi
  is off, outside the selected networks, or without a signal. A force-stop,
  explicit Stop, reboot, invalid selections or missing permissions can end it.
  On Samsung, check the per-app battery setting and the never-sleeping apps
  list. Even an exemption does not guarantee timely scanning or service restart.
* When Wi-Fi is enabled but disconnected, Roam searches selected saved profiles
  using the same Rust policy with no current connection, requiring fresh stable
  scans and respecting Confirm mode. An existing Android association is allowed
  to complete. While connected to an unselected network, Roam waits without
  initiating a switch. A switch uses `enableNetwork(id, true)` after a second
  eligibility check, without an initial disconnect. Android can remember that
  preference. Association needs three consecutive completed readings of the
  expected ID about one second apart within 25 seconds. IPv4 presence is
  separate. Internet reachability is never tested. Failed or unexpected
  associations and rejected requests wait at least one minute before another
  attempt. A system-managed connection change resets the policy.

## Build and validation

Use Linux x86_64, JDK 17, Python 3.11+, Rust stable, Android SDK Platform 35,
Build Tools 35.0.0, NDK 28.2.13676358 and GNU binutils. Set `ANDROID_HOME`.
Override `ANDROID_NDK_HOME` for another local NDK. From the repository root:

```sh
rustup target add aarch64-linux-android
cargo test --locked -p roam-core -p roam-android
android/gradlew -p android testDebugUnitTest lintDebug assembleDebug assembleRelease
bash android/verify.sh android/app/build/outputs/apk/debug/app-debug.apk debug
bash android/verify.sh android/app/build/outputs/apk/release/app-release-unsigned.apk unsigned
```

Unit tests run the host JNI library with a synthetic radio. The NDK build
links only the Rust bridge and its dependencies. The verifier checks the
assembled manifest, permissions, signing state, ZIP integrity, ABI and
[16 KiB alignment](https://developer.android.com/guide/practices/page-sizes).
The sole lint exception for the expired Play target is scoped to the target
declaration. Deprecated Wi-Fi calls are isolated in the Android adapter.

## Release signing

Before authorizing the first Android tag, create a **dedicated permanent**
PKCS12 key on a trusted offline machine, outside this checkout. Enter a long
unique password interactively. Keep encrypted offline backups of the key and
password separately. Losing the key prevents in-place updates.

```sh
umask 077
keytool -genkeypair -keystore roam-release.p12 -storetype PKCS12 -alias roam \
  -keyalg RSA -keysize 4096 -validity 12000 -dname "CN=Roam Android Release"
keytool -exportcert -keystore roam-release.p12 -alias roam | sha256sum
```

Configure the repository variable **ANDROID_CERT_SHA256** with the 64 hex
digits of the certificate digest. Create the **android-signing** GitHub
environment, restrict it to reviewed release tags and the protected default
branch for manual retries, and protect tag creation. Give only this
environment the secrets **ANDROID_KEYSTORE_BASE64** (single-line base64 of
the file) and **ANDROID_KEYSTORE_PASSWORD** (the same password for key and
store). On a trusted machine with authenticated GitHub CLI, pipe the file
directly and use the hidden prompt for the password.

```sh
base64 -w0 roam-release.p12 | gh secret set ANDROID_KEYSTORE_BASE64 --env android-signing --repo ossacolsale/roam
gh secret set ANDROID_KEYSTORE_PASSWORD --env android-signing --repo ossacolsale/roam
```

Never use a debug or prototype key, paste credentials into chat or put them
in Gradle properties. PR builds have no signing credentials. Only the signing
job receives secrets and it runs no repository code. A missing key, missing
or unexpected digest, invalid package or checksum blocks publication.

`version.py` reads the workspace version. Each major, minor and patch triplet
has 100 codes, using base 1000 for minor and patch. RCs use slots 1–98,
stable uses 99. Publish increasing versions only. A retry preserves the code.
See the [tag and retry procedure](../README.md#releases).
