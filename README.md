# Drifters v2.0 — Native Android Hybrid Project

Complete Android Studio wrapper project bundling **Drifters Upgrade A + B + C** (`app/src/main/assets/drifters/index.html`) with a full native Kotlin hardware & OS engine.

## What's inside
`app/src/main/assets/drifters/index.html` is the **combined Drifters page** (UpgradeC features + the
more accurate tracking engine: breaks found without GPS speed, tunnel distance kept, privacy zones that
never leak a short ride, CSV privacy, location notice before GPS, offline place names, auto-dim…), wired
to every native feature below.

**Screen-off GPS is written to disk.** While the page isn't listening (screen off, app in background,
app killed by the phone), the ride service appends every fix to `files/pending_fixes.jsonl`. When you
come back the page merges them; if Android killed the app, reopening it shows the interrupted ride with
those points already added — tap Resume or Save.

## Native Android Features Included
1. **True Background Foreground GPS (`DriftersRideService.kt`):** Android 14/15/16 `foregroundServiceType="location"` using Google Play Services `FusedLocationProviderClient` (1 Hz high accuracy) + Partial WakeLock + Background Fix Buffer so zero track points are lost when screen is off or switching apps.
2. **Lock-Screen Interactive Notification:** Shows live speed, distance, moving time & ride state with 1-tap **☕ Break / ▶ Resume** and **Open Cockpit** buttons.
3. **Background Crash Detection & Hands-Free Auto-SMS SOS (`SmsManager`):** Monitors `TYPE_LINEAR_ACCELERATION` in the background service, wakes the phone over the lock screen on high-G impact (`≥ 28 m/s²`), runs the 15-second countdown, and **auto-sends the GPS SOS SMS silently** when `SEND_SMS` is granted.
4. **Hardware Barometric Altimeter (`TYPE_PRESSURE`):** Auto-calibrates against your first accurate GPS fix for rock-steady ghat elevation profiles.
5. **Sensor-Fused IMU Lean Angle (`TYPE_GAME_ROTATION_VECTOR` / `TYPE_ROTATION_VECTOR`):** Quaternion rotation-matrix lean tracking without browser gimbal lock, plus background pothole/bump logging.
6. **Hardware Proximity Auto-Pocket Lock & Physical AMOLED Dimming:** Auto-locks touch screen and dims display brightness to `0.01f` when slipped into a pocket.
7. **Volume-Key Glove Shortcuts (Active Ride):** **Volume Up** toggles Break/Resume; **Volume Down** speaks distance, speed & moving time via Native Android `TextToSpeech` (works over Bluetooth helmet intercoms).
8. **Offline Map Tile Disk Cache (`OfflineTileCache.kt`):** Transparent 150 MB on-device cache for OpenFreeMap vector tiles, styles, fonts, and MapLibre assets—previously viewed/ridden routes render full maps offline.
9. **Scheduled Maintenance & Document Expiry Push Alerts (`ReminderWorker.kt`):** Daily `WorkManager` job checks km-interval service reminders and Insurance / PUC / RC expiry dates even when the app is closed.
10. **Bluetooth Vehicle Auto-Start (`BluetoothRideReceiver.kt`):** Assign any paired Bluetooth helmet intercom, bike cluster, or car stereo to a Garage vehicle for a 1-tap Start Ride prompt on connect.
11. **AMOLED Home Screen Widget (`DriftersWidgetProvider.kt`):** Displays Lifetime Real KM, Selected Vehicle, Fuel Range, and a 1-tap **▶ RIDE** launcher.
12. **Native Android Share Sheet (`FileProvider`):** Seamless sharing of Stealth/Daylight/Sticker PNG cards, GPX tracks, Raw/Business Mileage CSVs, and IndexedDB JSON backups.

## How to Build the APK

### GitHub Actions (no local install)
1. Create a new GitHub repository and upload **the contents of this `Drifters/` folder** so that
   `.github/`, `app/`, `gradle/`, `gradlew`, `settings.gradle.kts` sit at the **top level of the repo**.
   (GitHub only runs workflows from `<repo root>/.github/workflows/`. The web uploader can skip hidden
   folders like `.github` — check it's there after uploading, or use `git push` / GitHub Desktop.)
2. Recommended, once: **Settings → Secrets and variables → Actions → New repository secret**,
   name `DEBUG_KEYSTORE_BASE64`, value = the contents of `keystore.b64`. This gives every build the same
   signing key, so each new APK installs over the previous one **without uninstalling (which would delete
   your rides)**. Keep `drifters-debug.keystore` / `keystore.b64` private and out of the repo.
3. Push to `main` (or Actions → **Build Drifters APK** → Run workflow). After ~5–8 min open the run and
   download **Drifters-v2.0-debug-apk** (a zip containing `Drifters-v2.0-debug.apk`).
4. On the phone: allow "Install unknown apps" for your browser/Files app, then open the APK.

### Android Studio
Open the `Drifters/` folder → let Gradle sync → **Build → Build APK(s)**.
