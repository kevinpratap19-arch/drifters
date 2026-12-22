# Drifters v2.3 — Native Android Hybrid Project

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


## New in v2.3.0
* **The page updates itself.** Upload a new `index.html` to the public repository `drifters-web`; GitHub tests,
  signs and publishes it, and the app installs it. This project only needs a new APK when Kotlin code changes.
  A page that fails to start is thrown away and the previous one comes back (`update/PageUpdateCore.kt`).
* **Crash detection that works with the screen off** (`crash/`): impact while riding, then a sudden stop, then no
  movement. Then 30 seconds of alarm over the lock screen, then an SMS to all emergency contacts, repeated every
  30 seconds while there is no signal. A single knock never triggers it. Test it in Garage → Settings.
* **Screen-off rides** (`ride/`): the notification keeps counting, and speed, fatigue, distance and break alerts are
  spoken by the service. Break / Resume on the notification works while the page is closed.
* **"Ride tracking stopped" notice** when the phone kills the app during a ride.
* Recovers when Android kills the page's process; asks for precise location; only the crash alarm shows over the lock screen.
* 23 fixes in the page, see `tests/behaviour.test.mjs` in `drifters-web`.

## New in v2.2.0
* **Dedicated Overall Stats Dashboard (4th Bottom Tab: `Stats`):** Period switcher (`7D`/`30D`/`90D`/`Year`/`All`), Executive KPIs with period-over-period deltas, Distance & Trips SVG Bar Chart, Avg vs. P80 Cruising Speed Dual-Line Chart, Aggregate Road-Type & Speed-Zone Stacked Bars, 16-Week Activity Calendar Heatmap with streaks, Day-of-Week & Time-of-Day Rhythm, Full-to-Full Fuel Economy Trend Line, Running Cost Split, All-Rides Heatmap, and Clickable Personal Records (including Steepest DEM Climb Grade %).
* **Highway vs. Ghat vs. City Road Breakdown:** Instant telemetry classifier + optional 1-tap OpenStreetMap Overpass enrichment displaying real highway numbers (`NH`/`SH`).
* **Live Rain Radar Overlay:** 1-tap `🌧️ Radar` button on both Live Cockpit Map and Trip Detail Map streaming live RainViewer precipitation radar below your route line.
* **True DEM Elevation & Road Gradient %:** Copernicus 90m DEM elevation sync via Open-Meteo computing accurate climb gain/loss, Elevation chart profile, and Steepest Climb Grade %.
* **v2.1 Stability Fixes:** Location disclosure shown before system permission popup, clean `LOCATION_DENIED` handling, off-main-thread GPS disk spooling (`DriftersSpoolIO` + `DriftersGpsLoop`), `versionCode = 3` / `versionName = "2.2.0"`, and restored `Drifters/` subfolder fallback in GitHub Actions.

## Native Android Features Included
1. **True Background Foreground GPS (`DriftersRideService.kt`):** Android 14/15/16 `foregroundServiceType="location"` using Google Play Services `FusedLocationProviderClient` (1 Hz high accuracy) + Partial WakeLock + Background Fix Buffer so zero track points are lost when screen is off or switching apps.
2. **Lock-Screen Interactive Notification:** Shows live speed, distance, moving time & ride state with 1-tap **☕ Break / ▶ Resume** and **Open Cockpit** buttons.
3. **Crash alarm & hands-free SMS SOS (`crash/CrashGuard.kt`, `CrashAlarm.kt`, `SosSender.kt`):** see "New in v2.3.0".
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
   download **Drifters-v2.3-debug-apk** (a zip containing `Drifters-v2.3-debug.apk`).
4. On the phone: allow "Install unknown apps" for your browser/Files app, then open the APK.

### Android Studio
Open the `Drifters/` folder → let Gradle sync → **Build → Build APK(s)**.
