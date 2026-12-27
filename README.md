# خريطة الغردقة — HurghadaNav

Offline-first Android navigation app built specifically for riders and drivers in **Hurghada, Egypt** (from Sahl Hasheesh to El Ahyaa).

## Key Features
- **100% Offline Hurghada Map & Routing**: Compact gzipped OpenStreetMap road graph (`hurghada_map.bin`) with 6-decimal precision, Red Sea coastline, islands, one-way lanes, roundabouts, and districts.
- **Motorcycle & Delivery Ready**:
  - **Dual-carriageway lane-aware snapping** & smooth turn penalties (no zigzag alley shortcuts).
  - **Roundabout collapsing** with exit numbers in Egyptian Arabic.
  - **Per-road-class ETA** with live arrival clock time (`وصول HH:mm`).
  - **Route overview** by tapping the turn arrow or ETA bar.
- **Proactive Speed Bump Alerts**:
  - Approach-only, heading-filtered, lateral cross-track filtered alerts (`65m–120m` speed-scaled warning radius).
  - Escalates urgently under `25m` (`مطب حالاً!`).
  - One-tap logging with reaction-time offset behind your bike (from the floating button, power-save screen, or persistent notification).
  - Manage bumps, saved places, and avoided streets directly in-app.
- **Smart Egyptian Arabic & English Search**:
  - Fuzzy matching, `ال` stripping, spelling variant folding (`ة/ه`, `ي/ى`, `ق/ك`, `ص/س`, `ض/د`), Hurghada synonym bridging, and cross-script phonetic matching.
  - Live distance badge (`450 م` / `2.3 كم`) on every result and one-tap clear button.
  - Push-to-talk Arabic voice commands (`مطب`, `وديني <مكان>`, `بحث`, `إلغاء الطريق`).
- **Google Maps / WhatsApp Link Sharing**:
  - Parses `geo:`, `google.navigation:`, Google Maps URLs, `!3d!4d` pins, and stubborn short links (`maps.app.goo.gl`, `share.google`) via silent temporary WebView fallback.
- **AMOLED Power-Save Mode & Custom Voice Alerts**:
  - Pure black turn-by-turn overlay for long shifts.
  - Record 2-second custom voice alerts with transient audio-focus ducking so alerts cut through music or calls.
- **JSON Backup & Restore**:
  - Safe export/import with coordinate validation, deduplication, and avoided-way expiry preservation.

## Project Structure
```text
├── app/
│   └── src/
│       ├── main/java/com/hurghadanav/app/
│       │   ├── MainActivity.kt
│       │   ├── data/        # Models, WAL singleton SQLite DB, BackupManager
│       │   ├── map/         # Offline map loader, A* router, Canvas renderer
│       │   ├── service/     # WorkModeService foreground GPS & bump alerter
│       │   └── util/        # GeoMath, SearchEngine, Stabilizer, Audio, Voice, Intent parser
│       └── test/            # JVM unit tests (GeoMath, SearchEngine, Router, IntentParser)
├── scripts/
│   └── fetch_hurghada_map.py  # Downloads & builds app/src/main/assets/hurghada_map.bin
└── .github/workflows/build.yml
```

## Build & Test
```bash
# 1. Generate the offline map asset (also runs automatically during Gradle preBuild)
python3 scripts/fetch_hurghada_map.py

# 2. Run unit tests and assemble the debug APK
gradle testDebugUnitTest assembleDebug --no-daemon
```
The built APK is output to `app/build/outputs/apk/debug/app-debug.apk`.