# BLEUnlock Companion (Android): agent notes

Phone + Wear OS app that lets the BLEUnlock Mac app unlock with a paired phone/watch, and
(phone only, branch `feat/companion-hotspot`) lets the separate **Phone Hotspot** Mac app
turn the phone's hotspot on and off. Mac side of the hotspot: the separate `phone-hotspot-mac` repo.

## Branches (BLEUnlock fork, MacsInSpace/BLEUnlock)
- `feat/android-companion` = fork `master`: unlock companion only. Kept small for a future
  upstream PR to Skyearn/BLEUnlock (no IRK code, no hotspot code). Don't add hotspot work here.
- `feat/companion-hotspot`: builds on it with the hotspot feature. Local only, not pushed.

## Modules
- `core`: shared by phone and watch. `Protocol.kt` (crypto/UUIDs), `CompanionService.kt`
  (foreground service: BLE advertiser + GATT server, starts at boot), `HotspotHook.kt`.
- `app`: phone. QR/paste pairing UI, plus everything hotspot/adb (see below).
- `wear`: watch. Unlock only; hotspot requests answer `HOTSPOT_NO_PERMISSION` (hook unset).

## Protocol (must match the Mac apps byte for byte)
- Service `B1E0C0DE-0001-4C0C-8A11-6E0B1EC0FFEE`; challenge characteristic `…0002…`;
  hotspot characteristic `…0003…`.
- Scan-response service data `[ver 1][keyId 3][token 8]`;
  token = HMAC-SHA256(K, "adv" ‖ u32be(unix/600))[0..8]; keyId = SHA256("id" ‖ K)[0..3].
- Pairing string `bleunlock-companion:1:` + base64url(K). K is a secret: never print or log it.
- Hotspot exchange: Mac reads 16-byte nonce → writes `[cmd 1=on/0=off][HMAC(K,"hotspot"‖cmd‖nonce)[0..16]]`
  → reads status byte (0 OK, 1 no permission, 2 failed, 3 bad auth). The phone delays that
  read response until the command finishes. Nonces are single-use, per device.
- On a Device Owner "on", the status value is `[status][iv 12][AES-256-GCM ct||tag]`:
  - key = HMAC(K, "hotspot-wifi" ‖ nonce), AAD = [status];
  - plaintext = `[ssidLen][ssid][passLen][password]`.
  The Mac joins with those (Android Auto's WifiInfoResponse, in reverse). Long reads (offset > 0)
  are served from `hotspotLastValue`.

## Hotspot: how it works (phone)
Routes, tried in order (`HotspotController.apply`):
1. **Device Owner (main route, Android 16+)**: `DeviceOwnerTether.kt`.
   - The public `TetheringManager.startTethering` call is allowed for the Device Owner when the
     request carries its own `SoftApConfiguration`. Verified in the phone's TetheringService:
     `isRequestAllowedForDOOrCarrierApp` = Wi-Fi type plus a soft AP config.
   - The app makes up the hotspot name ("<model> for Mac") and a 24-character password once
     (`HotspotConfig`, prefs keys do_ssid/do_password; values typed in older test versions are discarded), fixed to channel 36 on 5 GHz.
   - While the phone is on Wi-Fi, the hotspot shares that Wi-Fi's channel.
   - `setBssid` is refused (MAC randomization isn't NONE), and the BSSID changes on every start.
   - Stop error 17 means "already off"; a tethering event callback tracks on/off.
   - Set it up once from a computer with `tools/set-device-owner.sh [-s serial]`. **No
     sign-out needed**:
     - Android refuses a Device Owner while accounts exist. It checks them at boot or on
       account changes (`CalculateHasIncompatibleAccountsTask`, a cached map), via
       `getAccounts()`, which hides accounts whose provider app is disabled.
     - So the script disables each account-provider package (`pm disable-user`, data kept)
       and **waits until its authenticator leaves `dumpsys account`** (a few seconds; reboot
       too early and the check still sees it). Then it reboots, waits for "Finished
       calculating hasIncompatibleAccountsTask", runs `dpm set-device-owner` and re-enables
       the packages.
     - Verified on the API 36 Play emulator with a Google account: the account and its tokens
       work afterwards.
     - **Shared account types are the danger.** Several apps can provide one type (Microsoft
       Authenticator, Company Portal and Intune all provide `com.microsoft.workaccount`/`entra`).
       Switching off only the active one hands the type to another app, and Android then
       **deletes** those accounts. This happened on the user's phone (2026-12-12): two
       work-account entries were lost; Authenticator codes and Outlook were fine.
       So the script switches off *every* provider of each type in use, from
       `AccountTypesProvider` (`adb shell content query --uri
       content://com.github.macsinspace.bleunlockcompanion.accounttypes`, DUMP-protected).
       Types must be read by attribute id (`obtainAttributes`), as shrunk apps drop attribute
       names. A takeover check remains as a backstop.
     - Over Wireless debugging, use the mDNS serial: it survives the reboot; IP:5555 doesn't.
     - **Fails on Android 17 (Pixel, CP3A.261005.005):** with every provider of every in-use
       type disabled across the reboot, the boot-time check still finds incompatible accounts.
       Only the Android 16 emulator honours it. In that run, Reddit's account count went from
       3 to 1 (cause unknown; possibly the app pruning its own entries). Don't run the script on
       Android 17 phones; it is kept only for Android 16.
     - `AccountTypesProvider` uses QUERY_ALL_PACKAGES plus getPackageInfo(GET_SERVICES), because
       queryIntentServices hides other apps' non-exported authenticators (13 of 28 on the phone).
     - Still needed: no other users (Private space counts).
     - Dead ends (all tried; none avoids the sign-out on this Android 17 Pixel):
       - test-only APK: Google accounts report `DEVICE_OR_PROFILE_OWNER_DISALLOWED`;
       - disabling just the authenticator component: refused for shell;
       - setting it straight after boot, before the check finishes: falsely reports accounts;
       - no-sign-out disable-account-apps script: Android 17 still sees the accounts;
       - carrier privileges via `cmd phone cc set-value -p carrier_certificate_string_array`:
         `cc: Permission denied` on this production build (shell lacks the permission), 2026-12-13.
       - device *admin* (the Settings toggle) is NOT device *owner*: it can't start the hotspot.
     - Accounts can also be added after Device Owner is set (verified).
     - Undo with "Release Device Owner" in the app.
   - The phone was set up as Device Owner on 2026-12-13 via a full manual account sign-out
     (the proven route on Android 17; the no-sign-out script is kept for Android 16 only).
     After `dpm set-device-owner` the user signs all accounts back in; they work normally.
     **This is the daily route**: hands-free, ~10 s, generated name/password sent to the Mac.
2. Root via TetherMain (below). The local-adb *hotspot* route was removed in 0.8.0 (it needs
   Wireless debugging, which only starts on Wi-Fi, so it was unreliable as a hotspot route).
   The LocalAdb/AdbPairing/AdbDiscovery code came **back in 0.10.0** but only as a standalone
   "Keep adb open on port 5555" convenience (see below), never on the hotspot path.
4. **Popup (default when nothing else works, since 0.7.0)**: `HotspotAsk` posts a heads-up
   notification "Your Mac needs internet"; tapping opens Android's hotspot screen
   (`com.android.settings.WIFI_TETHER_SETTINGS`, falls back to TETHER_SETTINGS). Status
   `HOTSPOT_ASK_USER` (4) goes back at once (no credentials: the phone can't read Android's
   hotspot settings). The Mac already has them from **Scan Phone's Hotspot Code…** (camera reads
   Android's hotspot share QR, `WIFI:S:…;P:…;;`), offered right after pairing. It waits up to
   2 minutes for the network.
   "Off" does nothing (Android switches an unused hotspot off). A tethering callback
   (`DeviceOwnerTether.watch`, works without DO) clears the notification once the hotspot is up.
   If root/adb fails, the popup is used instead.

Old note on routes 2 and 3: They use Android's own hotspot
   settings and can't send credentials to the Mac.

Android only lets TETHER_PRIVILEGED callers start tethering. The shell user (uid 2000) has it.
- `TetherMain.kt` is run as shell:
  `CLASSPATH=<apk> app_process /system/bin com.github.macsinspace.bleunlockcompanion.TetherMain on|off`.
  It calls `ITetheringConnector.startTethering/stopTethering` by reflection, with caller package
  `com.android.shell`. That gives the real hotspot (Android's saved SSID/password, mobile data shared).
  Kept by an R8 rule in `proguard-rules.pro`.
- `cmd wifi start-softap` does NOT work: it is root-only ("Uid 2000 does not have access").
- `HotspotController.run`: uses root first if an `su` binary exists (`su 2000 -c`, 10 s
  timeout), otherwise local adb.
- `LocalAdb.kt` is the app's own adb client (libadb-android 3.1.1 via JitPack, Conscrypt, BouncyCastle):
  - `pairAndSetUp`: Wireless debugging pairing, then `pm grant … WRITE_SECURE_SETTINGS`,
    then `tcpip:5555`.
  - `ensureTcpPort`: sets `adb_wifi_enabled=1`, finds the TLS port via mDNS, connects via
    127.0.0.1 and sends `tcpip:5555`.
  - `shell`: runs commands over 127.0.0.1:5555.
## Keep adb open on port 5555 (standalone, since 0.10.0 — NOT the hotspot)
A user convenience, unrelated to the hotspot: reopen adb on 5555 after a reboot so the user can
`adb connect <phone>:5555` from home. Off by default (`AdbConfig.keepOpen`, prefs "adb").
- `App.kt`: sets `HotspotHook.handler`; on Wi-Fi `onAvailable`, if `AdbConfig.keepOpen` and the
  port is closed and the app is paired, runs `LocalAdb.ensureTcpPort()`.
- MainActivity has its own "Keep adb open on port 5555" section (toggle, Pair with Wireless
  debugging, Open port now, status). Needs INTERNET, ACCESS_WIFI_STATE,
  CHANGE_WIFI_MULTICAST_STATE, ACCESS_LOCAL_NETWORK, WRITE_SECURE_SETTINGS; brings back libadb +
  Conscrypt + BouncyCastle (APK back to ~10 MB, arm64-only) and `AdbPairingReceiver`.
- `AdbPairing.kt`: pairing code is typed into a notification reply (RemoteInput), because
  Settings' pairing dialog closes if you switch apps.
- `AdbDiscovery.kt`: own NSD discovery, accepts only this phone's addresses. libadb's
  `AdbMdns` found nothing, so it isn't used.

## Android constraints learned (Pixel 9 Pro XL, Android 17, build CP3A.261005.005)
- Wireless debugging only runs while the phone is a Wi-Fi client. It won't start on cellular
  or while the phone is only hosting a hotspot. Once `tcpip:5555` is done, adbd keeps
  listening on 5555 (all interfaces) until reboot, even off Wi-Fi.
- Android 17 needs `ACCESS_LOCAL_NETWORK` (runtime, requested on "Set up adb"). Without it,
  NSD shows a "Choose a device to connect" picker that spins forever.
- A raw socket probe of 5555 shows up in adbd's log as "connection terminated", so the UI
  only probes every 5 s.
- Earlier experiment: ADB Auto-Enable (github.com/mouldybread/adb-auto-enable, risharde
  fork) uses the same mechanism, but only at boot with 3 retries. It is no longer needed.

## Build / sign / install
- `./gradlew :app:assembleRelease :wear:assembleRelease`.
  - Phone APK is arm64-only (~10 MB, Conscrypt native code).
  - Version is set in `app/build.gradle.kts` (0.4.1 / code 6 at last commit).
- Signing: `local.properties` (gitignored) points `companion.keystore` at
  a sideload keystore kept outside the repo:
  - every build must use it so updates install over the existing app and keep the pairing.
- Install:
  - `adb install -r` when the Mac's adb sees the phone (both on the same Wi-Fi;
    use the phone's mDNS serial, `adb-<serial>-<id>._adb-tls-connect._tcp`);
  - otherwise the user sends the APK with LocalSend.
- Test APKs are staged in a local `build/hotspot-test/` folder outside the repo.
- Quick hotspot test from the Mac:
  `adb shell "CLASSPATH=$(adb shell pm path com.github.macsinspace.bleunlockcompanion | cut -d: -f2) app_process /system/bin com.github.macsinspace.bleunlockcompanion.TetherMain on"`
  (`off` to stop). Prints `ok` on success.

## Working with the user's phone
- Don't dump the phone screen (uiautomator) or read unrelated logs: it exposed private
  notifications once. Filter logcat to the app's own tags (`BLEUnlockAdb`, `BLEUnlockAdbPair`,
  `BLEUnlockAdbMdns`, `BLEUnlockHotspot`).
- Turning the phone hotspot on while the Mac is tethered to it can cut the session's network.
  Check which network the Mac is on first (`ipconfig getsummary en0`).
- Commit/push only when asked.

## Open items
- Not yet verified end to end:
  - after a reboot, joining Wi-Fi reopens 5555 by itself;
  - the in-app "Set up adb" pairing (this phone's permission was granted from the Mac).
- Auto-off of the hotspot (idle / Mac out of range) isn't implemented on the phone. The Mac
  turns it off when it is back on other internet.
- The app's `Log.i` lines didn't show in logcat during one run. Not investigated.
