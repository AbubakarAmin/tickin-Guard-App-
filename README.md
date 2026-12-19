# Tickin Guard App

Android guard-side application for the Tickin dinner/event ticketing and gate-entry system.

Guard phones scan ticket QR codes, verify their Ed25519 signature locally, ask the paired host phone for the entry decision first, and fall back to Supabase when the host is unreachable. Every scan is written to the guard phone's local append-only log before any network request and retried with the same `scan_id` until acknowledged.

> **Project status:** Not ready for production admission or distribution. Debug APKs are for development and testing only. Signed release APKs are for controlled rehearsals only until the on-device acceptance tests and a full event rehearsal pass. Do not use the app to admit guests until then.

## Contents

- [How it works](#how-it-works)
- [Features and scan flow](#features-and-scan-flow)
- [Project structure](#project-structure)
- [Requirements](#requirements)
- [Build the app](#build-the-app)
- [Release signing](#release-signing)
- [Setup and pairing](#setup-and-pairing)
- [Using the scanner](#using-the-scanner)
- [Offline rules and override](#offline-rules-and-override)
- [Security notes](#security-notes)
- [Troubleshooting](#troubleshooting)
- [Related repositories](#related-repositories)

## How it works

```text
Guard phone ── private event hotspot (HTTP :8080) ──► Host phone (authority)
     │                                                   │
     │                                                   ▼
     └──────────── HTTPS fallback (scan/pending sync) ──► Supabase ◄── View panel
```

- A guard account is created on the host phone and synced to Supabase.
- The guard pairs with the host by automatic discovery (hotspot gateway / Android NSD), manual IPv4 entry, or pasted pairing data from the host.
- On scan, the guard verifies the `AD1.<payload>.<signature>` QR format, Ed25519 signature, and event code locally. Invalid or forged codes are rejected offline with no network call.
- The guard saves the pending scan locally with a UUID `scan_id` generated once. It then asks the host; if the host is unreachable or replies `NOT_SYNCED`, it asks Supabase using the same `scan_id`.
- Accepted and rejected results stay on screen until the guard taps. The camera pauses during the check/result states.
- The guard phone stores no ticket database. It keeps only its own scan log, cached settings/roster for offline rules, and encrypted login session.

## Features and scan flow

### Screens

1. **Pair / login** — host discovery status, host IPv4 entry, pasted pairing data, guard username/password.
2. **Scanner** — CameraX preview with bundled ML Kit barcode scanning model, torch toggle, tap-to-focus, IN/OUT mode when exit scanning is enabled, connection status pill, pending count, and `TEST MODE` banner until go-live.
3. **Result** — full-screen colour decision with name, class, roll, ticket number, reason, and "Tap to scan next".
4. **My recent scans** — local scan history with sync state.
5. **Status/connection** — `HOST` (green), `CLOUD` (blue), or `OFFLINE` (red), pending counts, and details.

### Scan and pause state machine

```text
SCANNING ──QR seen──► CHECKING (camera off) ──► RESULT (camera off) ──tap──► SCANNING
```

- The camera stops analysis as soon as one QR is read; no second scan starts until the guard taps.
- The result remains visible through rotation, screen off, backgrounding, and app restart.
- Taps are ignored for the first 0.6 seconds so a result is not dismissed accidentally.
- After dismissal, the same QR is ignored for 5 seconds to avoid rescanning a ticket still in view.
- The activity is locked to portrait.
- Pending scans are resolved automatically when the app restarts or reconnects.

### Local verification

- QR prefix `AD1`, payload JSON, Ed25519 signature, and event code are checked on-device.
- Payload fields: `e` event code, `t` ticket ID, `v` code version, `n` ticket number, `c` class code, `r` roll number, `s` student name.
- A valid signature does not prove the ticket is unused or unrevoked; those checks come from the host/cloud or cached offline rules.

### Decision sources

- **Host (primary):** `POST /scan` on the paired host over the hotspot. Connect timeout is short (about 800 ms, total 1.5 s).
- **Cloud fallback:** `public.guard_scan` on Supabase with the same `scan_id`, total timeout about 3 s.
- **Offline:** when neither server is reachable, the local cached roster/settings rules decide whether to show a red rejection or yellow "CHECK ID" flow.
- A final server answer is never overridden by asking another server. The only exception is the host's `NOT_SYNCED`, which tells the guard to ask Supabase.
- Circuit breaker: after 2 failures against a server, it is skipped and probed every 5 seconds until it responds.
- On connecting to a host with a different `host_id`, all of this phone's scans are resent so entries the old host never uploaded can be recovered.

## Project structure

```text
android/
  build.gradle.kts          Root Gradle plugin versions
  settings.gradle.kts       Includes :core and :guard
  gradle.properties
  gradlew, gradlew.bat
  gradle/wrapper/           Gradle wrapper 8.7
  core/                     Shared Kotlin library
    src/main/java/com/tickin/core/
      GateLogic.kt          Roster hash, decision rules, scan merge, counters
      TicketQr.kt           AD1 QR parsing and Ed25519 verification
    src/test/java/com/tickin/core/GateLogicTest.kt
  guard/                    Guard Android application (com.tickin.guard)
    build.gradle.kts
    src/main/AndroidManifest.xml
    src/main/java/com/tickin/guard/
      MainActivity.kt       Compose UI, camera scanning, result/session logic
      GuardConnectivity.kt  Host/cloud availability state
      GuardNetwork.kt       Host LAN calls, Supabase fallback, discovery, encrypted session
      GuardDatabase.kt      Room scan log and cached settings/roster
      GuardTheme.kt
    src/main/res/           Theme, icons
    src/test/java/com/tickin/guard/GuardConnectivityTest.kt
```

## Requirements

- Android phone with API 26 (Android 8.0) or newer and a working camera.
- JDK 17.
- Android SDK platform 35 and build tools.
- A paired Tickin host phone with a guard account and a private event hotspot.
- Supabase publishable/anon key and URL for cloud fallback (supplied at build time).
- Guard account username/password created on the host and synced to Supabase.

## Build the app

From the repository root:

```powershell
cd android

$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-17\"
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"

# Public Supabase build configuration. Use the publishable/anon key only.
$env:TICKIN_SUPABASE_URL = "https://<your-project-ref>.supabase.co"
$env:TICKIN_SUPABASE_PUBLISHABLE_KEY = "<your-publishable-or-anon-key>"

.\gradlew.bat :core:test :guard:assembleDebug
```

Debug APK output:

```text
android/guard/build/outputs/apk/debug/guard-debug.apk
```

The Supabase URL and publishable key can also be supplied as Gradle properties `tickinSupabaseUrl` and `tickinSupabasePublishableKey`. Release builds fail if either value is missing.

## Release signing

The build reads signing values from `android/release-keystore.properties` when present. Both the keystore and the properties file are git-ignored. Do not commit them.

Example `android/release-keystore.properties`:

```properties
storeFile=tickin-release.jks
storePassword=<strong-store-password>
guardKeyAlias=guard
guardKeyPassword=<strong-key-password>
```

Create a keystore and key if needed:

```powershell
keytool -genkeypair -keystore tickin-release.jks -alias guard `
  -keyalg RSA -keysize 2048 -validity 10000 -storetype PKCS12
```

Build:

```powershell
cd android
.\gradlew.bat :core:test :guard:assembleRelease
```

Output:

```text
android/guard/build/outputs/apk/release/guard-release.apk
```

Keep the keystore and passwords outside git.

## Setup and pairing

1. **On the host phone**
   - Apply the Supabase schema (see the Host App repository) and sign in as admin.
   - Create a guard account with a unique username and a password of 8+ characters.
   - Connect to the internet and tap **Sync now** so the account and settings reach Supabase.
   - Turn on the private event hotspot and start the host service.
   - Open **Pairing** to show/share the pairing data.
2. **On the guard phone**
   - Install the APK and allow camera permission.
   - Join the event Wi-Fi hotspot.
   - Open the app. It searches for the host automatically using the hotspot gateway and Android NSD.
   - If detection fails, open **Connection options**:
     - enter the host IPv4 address manually, or
     - paste the pairing JSON from the host app.
   - Enter the guard username and password.
3. **Verify**
   - The status pill should show `HOST` (green) when the host is reachable, or `CLOUD` (blue) when using Supabase fallback.
   - The `TEST MODE` banner remains until the host goes live.

## Using the scanner

- Point the camera at the ticket QR code. The app requests a 720p analysis stream and supports tap-to-focus and torch.
- After a QR is read, the camera stops and a full-screen result appears.
- Wait for the result to be processed; the screen stays until you tap it.
- A green result means a server committed the entry. A red result means rejected or invalid. A yellow result means offline ID check is required (only when offline admission or supervisor override is active).
- Tap the result to return to scanning. The same QR is ignored for 5 seconds.
- Keep the phone's screen on during the event. A low-battery warning appears below 20%.
- Logout is blocked while scans are still pending. If a disk write fails, the app shows a red error and does not admit the guest.

Result reasons may include `OK`, `UNKNOWN_TICKET`, `OLD_CODE`, `REVOKED`, `ALREADY_USED`, `ALREADY_INSIDE`, `NOT_INSIDE`, `EXIT_DISABLED`, `NOT_SYNCED`, `BAD_FORMAT`, `BAD_ENCODING`, `BAD_KEY_OR_SIGNATURE`, `BAD_SIGNATURE`, `BAD_PAYLOAD`, `WRONG_EVENT`, `DENIED_BY_GUARD`, and network/offline variants.

## Offline rules and override

When neither host nor Supabase is reachable:

1. If this phone already admitted the ticket since go-live, show red `ALREADY USED`.
2. If offline admit is off (the default) and no supervisor override is active, show red `NO CONNECTION — CALL ORGANISER`. Nothing is admitted.
3. If offline admit is on or the override is active, show yellow `CHECK ID` with name, class, and roll and two buttons:
   - **Let in** — saved as accepted with `source=GUARD_OFFLINE`.
   - **Turn away** — saved as rejected with reason `DENIED_BY_GUARD`.
4. Neither choice is sent before the guard decides.

**Supervisor override:** the organiser enters the override code on the guard phone. It is checked against the cached bcrypt `override_hash`; five wrong codes lock it for 5 minutes. A valid code enables offline admit on that phone for 30 minutes.

Pending offline scans sync automatically to the host (`/scans/offline`) or Supabase (`guard_sync_offline`) when a connection returns. They are stored locally and kept until acknowledged.

## Security notes

- **Never commit secrets.** `.gitignore` excludes `.env`, keystores, `*.jks`, `release-keystore.properties`, build outputs, and APKs.
- The guard APK contains only the Supabase URL and publishable/anon key. Never embed a service-role key or the Ed25519 signing private key.
- Guard sessions and credentials are stored in Keystore-backed encrypted storage (AES-GCM with an Android Keystore key).
- Host-LAN traffic is plain HTTP with no TLS; use only a private, strongly protected event hotspot. Do not expose the host port to untrusted networks.
- The QR signature prevents forged/edited tickets but does not prove a ticket is unused or unrevoked; never expose the roster database or ticket private key on a guard phone.
- Do not reuse guard passwords or put real passwords in documentation, source, or logs.

## Troubleshooting

| Problem | Check |
|---|---|
| Host not detected | Confirm the guard is on the host's hotspot, the host service is running, and the host IP is reachable. Try **Connection options** and enter the host IPv4 address or paste pairing data. |
| Login fails | Confirm the guard account exists, is active, was synced from the host to Supabase, and the password is correct. Five wrong attempts lock the login for 5 minutes. |
| Status stays `OFFLINE` | Check host service/hotspot and the guard's internet connection (for Supabase fallback). Use **Sync now** in the details panel to retry pending scans. |
| Camera does not scan | Grant camera permission, use tap-to-focus, increase lighting, and keep the QR inside the frame. Clean the lens and try 720p-capable camera behavior. |
| Pending count does not drop | Check Alerts/host connectivity. Pending scans retry while the app is open; rejected scan IDs are reported and kept. |
| Test mode will not turn off | `TEST MODE` ends only after the host organiser completes **Go live** and the guard receives the updated settings. |
| Release build fails | Set `TICKIN_SUPABASE_URL` and `TICKIN_SUPABASE_PUBLISHABLE_KEY`; confirm the signing properties/keystore exist. |
| Saved session error | Sign in again; a changed/corrupt Keystore key invalidates the saved encrypted session. |

## Related repositories

- **Host app:** https://github.com/AbubakarAmin/tickin-Host-App-
- **Ticket generation and rendering tools:** https://github.com/AbubakarAmin/tickin-Ticket-Genration-Rendering-Tools-

The guard app shares the `:core` ticket verification/decision logic and the Supabase schema with the host app.
