# Movifi Phase 2 Local Verification Report

- **Project Location:** `E:\Movifi`
- **Backup Verified Intact:** `E:\Movifi-Phase2-Backup` (`Exists: True`, unmodified)
- **Verification Date:** December 5, 2026
- **Target Compatibility:** Android 10 (API 29) through Android 15 (API 35) / Android 16+ (`minSdk = 29`, `compileSdk = 35`, `targetSdk = 35`)

---

## 1. Environment Configuration

All host tools, SDK components, environment variables, IDE JDK bindings, and memory-constrained AVDs were configured without installing AEHD or HAXM (Windows Hypervisor Platform `WHPX 10.0.26300` was active natively).

### 1.1 Host & Toolchain Versions
- **OS / Virtualization:** Windows 11 (`Windows 10.0.26300`), WHPX enabled (`accel: 0`), NVIDIA GeForce RTX 4050 Laptop GPU (Vulkan `1.4.351`, OpenGL ES `3.0`)
- **JDK:** Eclipse Adoptium Temurin `21.0.7+6-LTS` (`C:\Program Files\Eclipse Adoptium\jdk-21.0.7.6-hotspot`)
- **Persistent User Environment Variables:**
  - `JAVA_HOME=C:\Program Files\Eclipse Adoptium\jdk-21.0.7.6-hotspot`
  - `ANDROID_HOME=C:\Users\vvick\AppData\Local\Android\Sdk`
  - User `Path` appended with `platform-tools`, `emulator`, and `cmdline-tools\latest\bin`
- **Project & IDE Configuration:**
  - `E:\Movifi\local.properties` (gitignored): `sdk.dir=C\:\\Users\\vvick\\AppData\\Local\\Android\\Sdk`
  - `E:\Movifi\.idea\gradle.xml`: `<option name="gradleJvm" value="21" />`
  - `E:\Movifi\.idea\misc.xml`: `project-jdk-name="21"`, `languageLevel="JDK_21"`
  - Android Studio `jdk.table.xml` (`C:\Users\vvick\AppData\Roaming\Google\AndroidStudio2026.2.2\options\jdk.table.xml`): registered Temurin JDK `21` (`JavaSDK`) to prevent defaulting to bundled JBR 25

### 1.2 Installed Android SDK Packages (`sdkmanager --list_installed`)
- `cmdline-tools/latest` (`24.0.0`, SHA-1 verified `967ec3b35648fec8bb5720e2745b04073767a1ce`)
- `platforms/android-35` (`2.0.0`) *(existing `platforms/android-37.0` and `sources/android-37.0` preserved)*
- `build-tools/35.0.0` (`35.0.0`) *(existing `build-tools/36.0.0` preserved)*
- `platform-tools` (`37.0.3`, `adb 1.0.41`)
- `emulator` (`37.3.10`)
- `system-images/android-29/google_apis/x86_64` (`13.0.0`)
- `system-images/android-35/google_apis/x86_64` (`9.0.0`)
- `system-images/android-29/android-tv/x86` (`3.0.0`)
- *(Existing `system-images/android-37.0/google_apis_playstore/x86_64` and `Medium_Phone_API_37.0` preserved untouched)*

### 1.3 Configured AVDs & Resource Management
All emulators were launched one at a time after stopping the Gradle daemon to remain safely within the 16 GB system RAM budget:

| AVD Name | Device Profile | Target / ABI | RAM Config | CPU / GPU | Data Partition |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `Movifi_Phone_API29` | `medium_phone` | Android 10.0 ("Q") / `google_apis/x86_64` | `2048 MB` | 4 cores / `auto` (RTX 4050 GLES 3.0) | `6G` |
| `Movifi_Phone_API35` | `medium_phone` | Android 15.0 ("VanillaIceCream") / `google_apis/x86_64` | `2048 MB` (auto-bumped to `2560 MB` by API 35 runtime) | 4 cores / `auto` (RTX 4050 GLES 3.0) | `6442450944 B` |
| `Movifi_TV_API29` | `tv_1080p` | Android TV 10.0 ("Q") / `android-tv/x86` | `2048 MB` | 4 cores / `auto` (RTX 4050 GLES 3.0) | `6442450944 B` |

**Post-Cleanup Free Disk Space:** `C:` `37.96 GiB` free / `252.29 GiB`, `E:` `12.94 GiB` free / `223.38 GiB`

---

## 2. Android 10+ Compatibility Audit

Inspected source code, manifests, build scripts, and tests across all modules:

1. **SDK Levels:**
   - Updated `:mobile` from `minSdk = 26` to `minSdk = 29` (`E:\Movifi\mobile\build.gradle.kts:13`).
   - Verified `:tv` uses `minSdk = 29`, and both `:mobile` and `:tv` compile and target API `35` (`minSdkVersion=29 targetSdkVersion=35` verified in both built APKs).
2. **Storage Access Framework (SAF) & ContentResolver:**
   - Uses persisted tree URIs (`takePersistableUriPermission`) with no `MANAGE_EXTERNAL_STORAGE` or broad legacy storage permissions.
   - `DocumentsContract.buildTreeDocumentUri` used consistently for tree URI prefix checks.
   - Added fallback in `isUriAccessible` (`openInputStream` on `UnsupportedOperationException`) and re-verification of document accessibility on unchanged-metadata items during `rescanAllFolders()`.
   - Added safe `MediaExtractor` float-to-integer fallback in `getFloatOrNull` for API 29 extractors.
   - Fixed `rescanAllFolders()` behavior when persisted folders are empty so `isAvailable` counts and diagnostic warnings are recorded accurately.
3. **Media Metadata, HDR & Container Track Recognition (`SafMediaIndexer` + `MkvTrackHeaderParser`):**
   - Added HDR format detection (`HDR10` via `COLOR_TRANSFER_ST2084` / `KEY_HDR_STATIC_INFO` / `KEY_HDR10_PLUS_INFO` / `HEVCProfileMain10HDR10` / `HEVCProfileMain10HDR10Plus`, `HLG` via `COLOR_TRANSFER_HLG`, `DOLBY_VISION`, `SDR`) and `bitDepth` (`10` vs `8`) inference.
   - Added lightweight read-only Matroska/EBML `Tracks` and `Info` parser (`MkvTrackHeaderParser.kt`) merged with `MediaExtractor` so container tracks filtered out by AOSP `MatroskaExtractor` (`A_AC3`, `A_EAC3` / Atmos `audio/eac3-joc`, `A_TRUEHD`, `A_DTS`, embedded `S_TEXT/UTF8` / `SRT`, `ASS`, `PGS`) plus track labels (`Name`) are indexed and served over `/api/v1/media/{id}/metadata`.
4. **Random-Access Streaming & 64-Bit File Offsets:**
   - `SafRandomAccessMediaSource` opens read-only `ParcelFileDescriptor`s via `ContentResolver` and uses 64-bit positional offsets (`Os.pread` / seekable descriptors, falling back to `SequentialStreamMediaSource` on non-seekable streams).
   - Verified end-to-end across both synthetic `4.39 GiB` files and the real `29,248,730,205`-byte (`27.24 GiB`) MKV across Android 10 and Android 15 emulators.
5. **HTTP Server (`core:server` / Ktor CIO):**
   - Verified `GET`, `HEAD`, single `Range` (`206 Partial Content`), invalid/out-of-bounds ranges (`416 Range Not Satisfiable`), malformed/multi-range (`400 Bad Request`), and external subtitle delivery (`/subtitle/...`) validating parent `MediaItem` existence and `isAvailable == true`.
   - `LocalNetworkGuard` restricts traffic to loopback / RFC1918 addresses (`403 Forbidden` for public IPs).
   - Bearer SHA-256 session authentication enforces `401 Unauthorized` for missing, mismatched, or revoked device tokens.
   - Stream coroutine cancellation closes underlying SAF media sources and returns `activeStreamCount` to `0`.
6. **Foreground Service, Permissions & Lifecycle:**
   - Manifest declares `INTERNET`, `FOREGROUND_SERVICE`, `ACCESS_NETWORK_STATE`, `WAKE_LOCK`, `ACCESS_WIFI_STATE`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, and `POST_NOTIFICATIONS` (`:mobile`).
   - Added `POST_NOTIFICATIONS` runtime request on Android 13+ (`Build.VERSION_CODES.TIRAMISU+`) in `MainActivity` before starting `StreamingForegroundService`.
   - `StreamingForegroundService` holds `PARTIAL_WAKE_LOCK` (`Movifi:StreamingWakeLock`) and `WifiLock` (`Movifi:StreamingWifiLock`, type `WIFI_MODE_FULL_LOW_LATENCY`), promotes with `ServiceCompat.stopForeground(..., STOP_FOREGROUND_REMOVE)`, uses `START_REDELIVER_INTENT`, and updates `MobileServerController` state deterministically.
7. **Room Database Integration:**
   - Verified exported v1 schemas (`MobileDatabase`, `TvDatabase`), 64-bit byte columns, cascade deletes, diagnostic pruning, and revocation DAOs.
   - Note: Room DBs initialize lazily on first DAO query (no SQLite file exists in `databases/` until the first DB query runs).

---

## 3. Dependency Compatibility & Module Boundaries

Verified via Gradle configuration (`:projects`, unit test runs, and Android Lint XML reports):

- **Core Stack Versions Reviewed:**
  - Android Gradle Plugin: `8.9.1`
  - Room (`room-runtime`, `room-ktx`, `room-compiler`, `room-testing`): `2.7.0`
  - Compose BOM: `2025.04.00`
  - `androidx.core:core-ktx`: `1.16.0`
  - `androidx.appcompat:appcompat`: `1.7.0`
  - `androidx.lifecycle` (`lifecycle-runtime-ktx`, `lifecycle-viewmodel-compose`): `2.8.7`
  - `androidx.activity:activity-compose`: `1.10.1`
  - `androidx.navigation:navigation-compose`: `2.8.9`
  - `androidx.tv:tv-material`: `1.0.0`
  - `androidx.test:core-ktx` `1.6.1`, `androidx.test.ext:junit-ktx` `1.2.1`
- **Compatibility Verdict:** All dependencies support `minSdk = 29` and `compileSdk = 35` with zero incompatible transitive pulls, zero Lint errors, and clean module isolation (`:tv` has zero dependency on `:core:server`; `:core:client`, `:core:buffer`, and `:core:player` belong to Phases 3–5).

---

## 4. Build Results

Executed after the final code edit (`SafMediaIndexer.kt` / `MkvTrackHeaderParser.kt` / `MainActivity.kt`):

```powershell
gradlew.bat :core:model:test :core:protocol:test :core:database:testDebugUnitTest :core:server:testDebugUnitTest :mobile:testDebugUnitTest :tv:testDebugUnitTest :mobile:assembleDebug :tv:assembleDebug :core:database:lintDebug :core:server:lintDebug :mobile:lintDebug :tv:lintDebug --max-workers=2 "-Dorg.gradle.jvmargs=-Xmx2048m -Dfile.encoding=UTF-8"
```

- **Outcome:** `BUILD SUCCESSFUL in 1m 22s` (`exit 0`)
- **`E:\Movifi\mobile\build\outputs\apk\debug\mobile-debug.apk`:** `65,608,429` bytes (`62.57 MB`), `minSdk = 29`, `targetSdk = 35`, ABIs `x86_64`, `x86`, `armeabi-v7a`, `arm64-v8a`
- **`E:\Movifi\tv\build\outputs\apk\debug\tv-debug.apk`:** `24,746,238` bytes (`23.60 MB`), `minSdk = 29`, `targetSdk = 35`, ABIs `x86_64`, `x86`, `armeabi-v7a`, `arm64-v8a`

---

## 5. Unit Test Results

Verified across all `TEST-*.xml` files after final edits:

- **Aggregate Result:** **46 tests executed, 46 passed, 0 skipped, 0 failures, 0 errors**

| Module | Test Class | Tests | Skipped | Failures | Errors |
| :--- | :--- | :---: | :---: | :---: | :---: |
| `:core:model` | `ModelValidationTest` | 3 | 0 | 0 | 0 |
| `:core:protocol` | `HttpByteRangeParserTest` | 6 | 0 | 0 | 0 |
| `:core:protocol` | `SecurityAndWireTest` | 4 | 0 | 0 | 0 |
| `:core:database` | `DatabaseTests` | 6 | 0 | 0 | 0 |
| `:core:server` | `LocalNetworkGuardServerTest` | 1 | 0 | 0 | 0 |
| `:core:server` | `MovifiHttpServerTest` | 12 | 0 | 0 | 0 |
| `:core:server` | `SafRandomAccessMediaSourceTest` | 3 | 0 | 0 | 0 |
| `:mobile` | `MobileSmokeTest` | 1 | 0 | 0 | 0 |
| `:mobile` | `SafMediaIndexerTest` | 7 | 0 | 0 | 0 |
| `:mobile` | `MkvTrackHeaderParserTest` | 2 | 0 | 0 | 0 |
| `:tv` | `TvSmokeTest` | 1 | 0 | 0 | 0 |

---

## 6. Lint Results

Verified from `*/build/reports/lint-results-debug.xml` after final edits:

| Module | Errors / Fatal | Warnings | Details |
| :--- | :---: | :---: | :--- |
| `:core:database` | 0 | 0 | Clean |
| `:core:server` | 0 | 1 | `UseKtx` at `SafRandomAccessMediaSource.kt:63` (`String.toUri`) |
| `:mobile` | 0 | 51 | `ImplicitSamInstance` x1 (`MobileLibraryViewModel.kt:67`), `ObsoleteSdkInt` x2 (`StreamingForegroundService.kt:223,300` where `SDK_INT >= 29` is redundant under `minSdk = 29`), `AndroidGradlePluginVersion` x6, `GradleDependency` x42 |
| `:tv` | 0 | 0 | Clean |

---

## 7. Android 10 & Android 15 Synthetic SAF / Lifecycle Emulator Results

Earlier full platform runs verified stock `ExternalStorageProvider` (`Movies/MovifiTest` with real `screenrecord` MP4 + `64 MiB` + `4.39 GiB` sparse `marker_4gb.bin` + sidecar `.srt`):

- **`Movifi_Phone_API29` (Android 10):** Cold launch `2803 ms`; SAF picker -> `am force-stop` persistence (`Persisted SAF folders: 1`, `Indexed Media (3)`); FGS notification (`foregroundId=1001`), `WakeLock` + `WifiLock` (`WIFI_MODE_FULL_LOW_LATENCY`); Bearer `401` / invalid `400` / `HEAD` / `GET` SHA-256 bit-exact / `206` / `416` / `400` multi-range / external `.srt` / `4.39 GiB` marker at `4294971392` + tail exact; 6 parallel seeks; abrupt disconnect `activeStreamCount=0`; screen-off & Airplane-mode resilience; delete/rename rescan recovery; token revocation (`401`); `Stop` lifecycle cleanup; zero logcat/fdsan errors.
- **`Movifi_Phone_API35` (Android 15):** Cold launch `5065 ms`; scoped storage root guard (`"Can’t use this folder"`) + `USE THIS FOLDER -> ALLOW`; full emulator reboot SAF persistence; Android 13+ runtime `POST_NOTIFICATIONS` prompt (`Allow`); FGS `types=0x00000002` (`mediaPlayback`); `4.39 GiB` marker & tail suite + 6 parallel seeks + guest loopback disconnect (`toybox nc`, `activeStreamCount=0`); screen-off & network offline/restore resilience; delete/rescan (`2 videos, 1 unavailable`); token revocation (`401`); `Stop` cleanup; zero logcat/fdsan errors.

---

## 8. Primary Real Test Media Verification (`27.24 GiB` 4K HDR HEVC MKV)

### 8.1 Test Media Identity & Safety Verification
- **Original File Path:** `E:\www.1TamilMV.capital - Spider Man Brand New Day (2026)\u00a0TRUE WEB-DL - 4K HDR - 2160p HQ -\u00a0HEVC\u00a0- [TAM + TEL + HIN + MAL + KAN + ENG (ATMOS)].mkv` *(contains two Unicode non-breaking spaces `\u00a0` around `TRUE` and `HEVC`)*
- **Exact File Size:** **`29,248,730,205` bytes** (`27.24 GiB` / `29.25 GB`)
- **Integrity Check:** Read-only access only (`"rb"`); file size (`29,248,730,205` bytes), location, filename, and timestamp (`mtime: 1791728466.7389197`) remained untouched.
- **SAF Bridging Method & Transparency:** Because `E:` has `< 17 GiB` free and copying a `27.24 GiB` file into emulator `userdata-qemu.img` on `C:` (`~29.8 GiB` free before expansion) would exhaust OS drive space, the unmodified original MKV was exposed via a temporary Android `DocumentsProvider` (`com.movifi.testbridge`, `StorageManager.openProxyFileDescriptor` reading directly from the original file on `E:` over HTTP). `Movifi` selected this folder cleanly through the stock system `DocumentsUI` SAF picker; `com.movifi.testbridge` and all temporary bridge scripts/binaries were completely uninstalled/deleted after verification.

### 8.2 Ground-Truth Container, Video, Audio & Subtitle Inspection (`ffmpeg` + EBML)
- **Container:** `Matroska` (`libebml v1.4.5 + libmatroska v1.7.1`, `mkvmerge v100.0`, Duration `02:25:03.35` = `8,703,349 ms`, `26,885 kb/s`)
- **Video Track `#0` (`eng`):** `hevc` (`V_MPEGH/ISO/HEVC`), `3832x1600`, `yuv420p10le(tv, bt2020nc/bt2020/smpte2084)` (10-bit **HDR10 SMPTE ST 2084 / BT.2020**), `23.98 fps`, `HEVCProfileMain10HDR10` (`profile=4096`, `level=32768`)
- **Audio Tracks (`#1`–`#6`, all `48000 Hz`, 6-channel 5.1):**
  - `#1` (`tam` / `ta`): `ac3` (`A_AC3`, `5.1(side)`, `384 kbps`, `FlagForced=1`, `www.1TamilMV.capital - [DD+5.1 - 384Kbps]`)
  - `#2` (`tel` / `te`): `ac3` (`A_AC3`, `5.1(side)`, `384 kbps`)
  - `#3` (`hin` / `hi`): `ac3` (`A_AC3`, `5.1(side)`, `384 kbps`)
  - `#4` (`mal` / `ml`): `aac` (`A_AAC`, `5.1`)
  - `#5` (`kan` / `kn`): `aac` (`A_AAC`, `5.1`)
  - `#6` (`eng` / `en`): `eac3` (`A_EAC3`, `5.1(side)`, `768 kbps`, `www.1TamilMV.capital - [DD+5.1 - ATMOS 768Kbps]`)
- **Subtitle Track `#7` (`eng` / `en`):** Embedded `SubRip` (`S_TEXT/UTF8`, 1,775 frames, `58,931` bytes). *(No external `.srt` sidecar file.)*

### 8.3 Result 1 — File Successfully Indexed (`PASS` on Android 10 API 29 & Android 15 API 35)
- **Baseline Bug Found Before Fix:** Android's platform `MediaExtractor` (on both API 29 and API 35) exposed only `3` of the `8` container tracks (`HEVC`, `mal AAC`, `kan AAC`), dropping `AC3` (`tam/tel/hin`), `EAC3-ATMOS` (`eng`), and embedded `SubRip` (`eng`), while `SafMediaIndexer` hardcoded `hdrFormat = SDR` and omitted `bitDepth`.
- **Verified Post-Fix Indexing Result (Both API 29 & API 35 Emulators):**
  - Selected folder in `DocumentsUI`, persisted SAF permission verified across `am force-stop`, `Movifi` UI showed:
    - `MKV • 27.24 GiB • 8 tracks • 0 subs • Available`
    - `HEVC 3832x1600 HDR10 • 6 audio [AC3/AAC/EAC3-ATMOS (5.1)] • 1 embedded sub`
  - `/api/v1/library` & `/api/v1/media/vid_489cd5777e2ed14a16870a24/metadata` returned exact container (`MKV`), size (`29248730205`), duration (`8703349 ms`), and **all 8 tracks**:
    - Track 0: `VIDEO` `HEVC` (`video/hevc`), `3832x1600`, **`bitDepth: 10`**, **`hdrFormat: HDR10`**
    - Tracks 1–3: `AUDIO` `AC3` (`audio/ac3`), `tam`/`tel`/`hin`, `channelCount: 6`, `sampleRateHz: 48000`
    - Tracks 4–5: `AUDIO` `AAC` (`audio/mp4a-latm`), `mal`/`kan`, `channelCount: 6`, `sampleRateHz: 48000`, `bitrateBps: 64000`
    - Track 6: `AUDIO` `EAC3-ATMOS` (`audio/eac3-joc`), `en`, `channelCount: 6`, `sampleRateHz: 48000`, `label: "www.1TamilMV.capital - [DD+5.1 - ATMOS 768Kbps]"`
    - Track 7: `SUBTITLE` `SRT` (`application/x-subrip`), `en`, embedded inside MKV

### 8.4 Result 2 — File Successfully Streamed (`PASS` on Android 10 API 29 & Android 15 API 35)
Tested against live `MovifiHttpServer` (`spiderman_http_suite.py`, `SUITE_EXIT=0` on both API 29 and API 35, every downloaded slice verified SHA-256 bit-exact against `E:\www.1TamilMV...mkv`):
- **Auth Guard:** Unauthenticated requests rejected (`401`).
- **`HEAD /stream`:** `200`, `Content-Length: 29248730205`, `Accept-Ranges: bytes`, empty body.
- **Range Seeks Across Full `27.24 GiB`:**
  - Start (`0..1048575`, `1 MiB`): `206` bit-exact (`sha256=0a578b4b93aa83af...`)
  - Past `4 GiB` (`4294967296`, `512 KiB`): `206` bit-exact (`sha256=106e3c933cb89966...`)
  - Mid-movie `13.6 GiB` (`14624365056`, `512 KiB`): `206` bit-exact (`sha256=97f66c850cddadcc...`)
  - Late `25 GiB` (`26843545600`, `512 KiB`): `206` bit-exact (`sha256=d9ab456004a93713...`)
  - Final `1 MiB` EOF / Matroska `Cues` (`29247681629..29248730204`): `206` bit-exact (`sha256=b21f2c1770949f37...`)
  - Suffix `-65536`: `206` bit-exact; past EOF `416`; multi-range `400`.
- **Concurrent Multi-GiB Seeks:** 6 parallel downloads at `1 GiB`, `5 GiB`, `10 GiB`, `15 GiB`, `20 GiB`, `25 GiB` (`256 KiB` each) all returned `206` bit-exact concurrently.
- **Abrupt Cancellation:** Opening a `64 MiB` Range at `12 GiB`, reading `32 KiB`, and closing the socket returned `activeStreamCount = 0` cleanly on both API 29 and API 35.

### 8.5 Result 3 — File Successfully Decoded and Played (`PARTIAL` — Emulator Codec & HDR Limitations Observed)

| Target Device / OS | AAC 5.1 Audio (`mal`/`kan`) | AC-3 / E-AC-3 ATMOS Audio | HEVC 4K 10-bit HDR10 Video | `MediaPlayer` + HTTP Seek Behavior | Display HDR |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **`Movifi_Phone_API29`** (`Android 10`, live `MovifiHttpServer`) | **`DECODED_OK`** (`OMX.google.aac.decoder`, 6ch PCM `48000 Hz`) | **UNSUPPORTED** (no AC3/EAC3 decoder in AOSP API 29) | **`DECODE_FAILED`** (`OMX.google.hevc.decoder`: max `2048x2048`, 8-bit Main `1`/`4` only; `CodecException 0xffffffc3`) | Prepared (`8703349 ms`, `3832x1600`), sought (`27813 ms`), played audio clock while emitting `info(805,-61)` (`VIDEO_NOT_PLAYING`) | `[]` (SDR panel) |
| **`Movifi_Phone_API35`** (`Android 15`) | **`DECODED_OK`** (`c2.android.aac.decoder`, 6ch PCM `48000 Hz`) | **UNSUPPORTED** (no AC3/EAC3 decoder in AOSP API 35) | **`DECODE_FAILED`** (ALL 3 HEVC decoders: `c2.goldfish.hevc.decoder`, `c2.android.hevc.decoder`, `OMX.google.hevc.decoder` advertise 8-bit `1`/`4` only; `IllegalStateException`) | Prepared (`8703349 ms`, `3832x1600`), sought (`299517 ms`), played audio clock while emitting `info(805,14);info(805,-38)` | `[]` (SDR panel) |
| **`Movifi_TV_API29`** (`Android TV 10`, HTTP stream `10.0.2.2:19876/file`) | **`DECODED_OK`** (`OMX.google.aac.decoder`, 6ch PCM `48000 Hz`) | **UNSUPPORTED** (no AC3/EAC3 decoder in AOSP TV API 29) | **`DECODE_FAILED`** (`OMX.google.hevc.decoder`: max `2048x2048`, 8-bit Main only; `CodecException 0xffffffc3`) | Prepared (`8703349 ms`, `3832x1600`), sought (`27836 ms`), played audio clock while emitting `info(805,-61)` (`VIDEO_NOT_PLAYING`) | `[]` (SDR panel) |

**Key Playback Compatibility Conclusion:**
- Container demuxing, HTTP Range streaming across the entire `27.24 GiB` file, seek accuracy, and **AAC 5.1 (`mal`, `kan`) audio decoding** work end-to-end across Phone (API 29 & API 35) and Android TV (API 29).
- **Full 4K 10-bit HEVC HDR10 video decoding, HDR10 display tone-mapping, and Dolby AC-3 / E-AC-3 ATMOS audio decoding are NOT supported by stock Android x86/x86_64 emulator OMX/Codec2 software/goldfish decoders**, confirming why Movifi's Phase 3–5 **Media3 + libVLC fallback engine** (`PlayerEngineType.LIBVLC`) and physical target TV hardware testing are required for direct multi-codec playback.

---

## 9. Android TV Foundation App Verification (`Movifi_TV_API29`)

- Rebuilt `tv-debug.apk` (`24,746,238 B`, `minSdk = 29`, `targetSdk = 35`) installed (`Success`) and cold-launched via `LEANBACK_LAUNCHER` intent in `966 ms` (`WaitTime: 968 ms`; warm launch `95 ms`).
- Verified Leanback launcher intent resolves to `com.movifi.tv.MainActivity` while standard phone `LAUNCHER` returns `No activity found`.
- Verified Compose TV UI rendered cleanly (`"Movifi TV"`, `"Foundation initialized • DB: movifi_tv.db • Max cache budget: 2560 MiB"`), D-pad & Back navigation cleanly exited to `tvlauncher`, and `OPEN_DOCUMENT_TREE` resolved `No activity found` on Android TV. Zero TV crash logs.

---

## 10. Bugs Discovered and Fixes

1. **`minSdk` Mismatch in `:mobile`:** Updated `mobile/build.gradle.kts:13` from `26` to `29`.
2. **Android 10 `MediaExtractor` Float Metadata Exception (`SafMediaIndexer.kt`):** Added integer-to-float fallback in `getFloatOrNull`.
3. **Rescan Accessibility & Empty Folder Edge Cases (`SafMediaIndexer.kt`):** Fixed empty persisted folder `isAvailable` counts, unchanged-metadata accessibility re-checks, `openInputStream` fallback, and `DocumentsContract.buildTreeDocumentUri` normalization.
4. **HDR10 & 10-Bit Video Recognition Bug (`SafMediaIndexer.kt`):** Fixed hardcoded `HdrFormat.SDR`; added `detectHdrFormat` (`HDR10`, `HLG`, `DOLBY_VISION`) and `inferVideoBitDepth` (`10` vs `8`).
5. **Missing MKV Multi-Audio (AC-3/E-AC-3 Atmos) & Embedded Subtitle Tracks (`MkvTrackHeaderParser.kt`, `SafMediaIndexer.kt`):** Added read-only EBML `Tracks`/`Info` header parsing and merge logic so tracks omitted by AOSP `MediaExtractor` (`AC3`, `EAC3-ATMOS`, embedded `SRT`) and human-readable track labels are preserved cleanly.
6. **UI Track Visibility (`MainActivity.kt`):** Added concise track/HDR/embedded-subtitle summary line inside `MediaItemCard`.
7. **Orphan Subtitle Serving (`MovifiHttpServer.kt:344`):** Blocked subtitle downloads (`404`) when parent `MediaItem` is missing or unavailable.
8. **Android 13+ Foreground Notification Permission & Service Lifecycle (`MainActivity.kt`, `StreamingForegroundService.kt`):** Added `POST_NOTIFICATIONS` request on API 33+, `runCatching` foreground promotion, `ServiceCompat.stopForeground(..., STOP_FOREGROUND_REMOVE)`, `START_REDELIVER_INTENT`, and synchronous `MobileServerController` state updates.
9. **IDE JDK 25 Override:** Added `.idea/gradle.xml`, `.idea/misc.xml`, and JDK `21` in Studio `jdk.table.xml`.

---

## 11. Remaining Issues (Non-Blocking)

1. **Android Lint Warnings (`0` Errors Total):** `ImplicitSamInstance` x1 (`MobileLibraryViewModel.kt:67`), `ObsoleteSdkInt` x2 (`StreamingForegroundService.kt:223,300`), `UseKtx` x1 (`SafRandomAccessMediaSource.kt:63`), `AndroidGradlePluginVersion` x6, and `GradleDependency` x42 (kept pinned intentionally).
2. **Android Emulator Codec & HDR Ceilings:** Standard AOSP emulators lack AC-3/E-AC-3/Atmos decoders, lack HDR panel capabilities (`[]`), and limit HEVC decoders to 8-bit Main profiles (requiring physical hardware or `libVLC` Phase 3–5 integration for full 4K 10-bit HDR + Dolby audio playback).
3. **Windows `adb forward` TCP FIN Delay on API 35 Un-Ranged 4.39 GiB Stream:** Closing a host socket mid-transfer over `adb forward` buffered FIN under API 35 FUSE draining, whereas direct guest loopback aborts and finite range aborts cancelled immediately (`activeStreamCount=0`).

---

## 12. Features Not Physically Tested (`NOT TESTED`)

1. **Full TV App (`:tv`) Live HTTP Client, Disk Buffer & ExoPlayer/libVLC Playback — `NOT TESTED`:** `:core:client`, `:core:buffer`, and `:core:player` are Phase 3–5 modules and do not exist yet in Phase 2 `:tv`.
2. **Cross-Emulator / Real Wi-Fi / Hotspot Peer-to-Peer Streaming Between Physical Devices — `NOT TESTED`:** Streaming ran over `adb forward` / loopback (`127.0.0.1`), not two physical devices over Wi-Fi/hotspot RF radios.
3. **Hardware 4K 10-bit HDR10 & Dolby AC-3 / E-AC-3 ATMOS Frame Rendering & Audio Pass-Through — `NOT TESTED`:** Emulators lack HW 10-bit HEVC HDR10 and Dolby audio decoders (documented explicitly above).
4. **Android 11, 12, 13, 14, and Android 16/17 Runtime Runs — `NOT TESTED`:** Runtime testing covered API 29 (`Android 10` Phone & TV) and API 35 (`Android 15` Phone).
5. **QR Pairing UI & WebSocket Remote Control — `NOT TESTED`:** Token authentication used `sqlite3`-seeded SHA-256 tokens and protocol unit tests.
6. **Multi-Hour Thermal / Doze Soak Testing — `NOT TESTED`.**

---

## 13. Final Recommendation

**READY** for Phase 2 commit (user-approved).

- Both `:mobile` and `:tv` enforce `minSdk = 29` with `compileSdk = 35` / `targetSdk = 35`, pass **46/46 unit tests**, and produce **0 Lint errors** across every module.
- Real-media verification on your unmodified `29,248,730,205`-byte (`27.24 GiB`) 4K HDR HEVC Spider-Man MKV proved **SAF indexing (8/8 tracks + HDR10 + AC-3 + E-AC-3 ATMOS + embedded SRT)** and **64-bit HTTP Range streaming, multi-GiB seeks, concurrency, and cancellation** work accurately across Android 10 and Android 15, while clearly separating and documenting emulator platform decoding ceilings (AAC 5.1 decoded; 10-bit 4K HEVC HDR10 and AC-3/E-AC-3 Atmos decoders unavailable in AOSP emulators).
- No `git add`, `git commit`, `git push`, or destructive Git commands were executed, `E:\Movifi-Phase2-Backup` remains untouched, all temporary test bridge packages/artifacts were cleaned, and your original MKV file is verified intact.
