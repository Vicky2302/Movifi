# Movifi

Local Android-to-Android-TV high-bitrate media streaming platform featuring Saf-backed random-access HTTP Range serving, multi-tier adaptive buffering/disk caching, hardware compatibility classification with automatic Media3 -> LibVLC fallback, network discovery, QR/PIN pairing, and live WebSocket remote control.

## Supported Platforms

- **Minimum Android Version:** Android 10 (API 29) (`minSdk = 29`)
- **Compile & Target SDK:** Android 15 (API 35) (`compileSdk = 35`, `targetSdk = 35`)
- **JDK / Kotlin:** JVM 21

## Module Architecture (11 Modules)

- `:core:model` — Shared domain models, validation rules, adaptive buffer policy (`AdaptiveBufferPolicy`), playback telemetry, and strict separation of HTTP chunk transfer config (`HttpChunkConfig`), sample buffer durations (`PlaybackBufferDurations`), and disk cache allocation (`DiskCacheAllocation`).
- `:core:protocol` — 64-bit HTTP Byte-Range parser, constant-time token helpers, and Kotlinx Serialization DTOs for REST, UDP discovery, QR pairing invites, and WebSocket control/telemetry.
- `:core:database` — Room schemas & migrations (`MobileDatabase`, `TvDatabase` v2 with `MIGRATION_1_2`) plus DataStore Preferences `1.1.4` stores (`TvBufferPreferencesStore`, `MobileStreamingPreferencesStore`).
- `:core:server` — Embedded Ktor CIO HTTP server (`MovifiHttpServer`) with RFC1918/loopback network guard, 64-bit `206 Partial Content` streaming, 6-digit PIN pairing & lockout (`PinPairingManager`), multi-TV WebSocket hub (`MovifiWsControlHub`), and UDP discovery responder.
- `:core:buffer` — Single-owner streaming buffer & disk cache engine (`BufferCoordinator`), EWMA bandwidth estimator, RAM read-ahead cache, 64-bit `.part`/CRC32 chunk store (`DiskChunkStore`), and pin-protected `LRU` / `PREDICTIVE` / `HYBRID` eviction planner.
- `:core:client` — Reusable Ktor CIO Byte-Range `ChunkFetcher` (`KtorHttpChunkFetcher`), REST API & UDP scanner (`MovifiApiClient`, `UdpDiscoveryScanner`), challenge-verified QR pairing receiver (`TvQrPairingReceiver`), and dual-queue auto-reconnecting WebSocket client (`MovifiWsControlClient`).
- `:core:diagnostics` — Android storage/cache location enumeration, thermal/battery/network health monitor, Android `NsdManager` helper, and Wi-Fi Local-Only Hotspot helper (API 29 legacy `wifiConfiguration` + API 30+ `softApConfiguration`).
- `:core:compatibility` — Device video decoder (`MediaCodecInfo.isHardwareAccelerated` + HDR profiles) & audio passthrough capability inspector (`AndroidDeviceCapabilityInspector`) and `MediaCompatibilityClassifier`.
- `:core:player` — Unified playback controller (`MovifiPlayerController`) supporting ExoPlayer/Media3 (`BufferCoordinatorDataSource` + `DelayAudioProcessor`), automatic LibVLC fallback over `127.0.0.1` `LoopbackBufferHttpProxy`, subtitle delay & external SRT/VTT/ASS/SSA parser (`SubtitleDelayController`), and resume persistence.
- `:mobile` — Android Mobile server & remote control Jetpack Compose app (Library + SAF scanner, Server/Hotspot/PIN/QR Connect, Live TV Remote Control + D-pad/Text input, Mobile Health + Settings + Diagnostics).
- `:tv` — Android TV Leanback Compose app (Library + Compatibility badges, NSD/UDP Discover + PIN/QR Pairing, Fullscreen Player + OSD + LibVLC recovery, Live Buffer & Disk Cache Dashboard, Hardware Capabilities screen).

## Security & Permissions Model

- **Authentication:** Local 6-digit OTP PIN (120s TTL, 5-attempt lockout) or challenge-bound QR invite (`movifi://pair?...`) issues per-TV 256-bit Bearer session tokens (stored hashed server-side; revocable per device).
- **Network Scope:** HTTP streaming and `/ws/control` reject non-loopback, non-RFC1918 clients by default (`enforceLocalNetworkOnly = true`). No hardcoded secrets or credentials exist in the codebase, and `android:allowBackup="false"` is set on both apps.
- **Mobile Permissions:** `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE`, `ACCESS_COARSE_LOCATION` & `ACCESS_FINE_LOCATION` (`maxSdkVersion="32"`), `NEARBY_WIFI_DEVICES` (`neverForLocation`), `WAKE_LOCK`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, and `POST_NOTIFICATIONS`.
- **TV Permissions:** `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE`, `android.software.leanback` (`required="true"`), `touchscreen` (`required="false"`).

## Build, Test & Install

```bash
# Run all unit/Robolectric tests across all 11 modules
./gradlew :core:model:test :core:protocol:test :core:buffer:test :core:client:test \
  :core:compatibility:testDebugUnitTest :core:database:testDebugUnitTest \
  :core:diagnostics:testDebugUnitTest :core:player:testDebugUnitTest \
  :core:server:testDebugUnitTest :mobile:testDebugUnitTest :tv:testDebugUnitTest

# Run Android Lint across all Android modules
./gradlew :core:compatibility:lintDebug :core:database:lintDebug :core:diagnostics:lintDebug \
  :core:player:lintDebug :core:server:lintDebug :mobile:lintDebug :tv:lintDebug

# Build Debug APKs
./gradlew :mobile:assembleDebug :tv:assembleDebug

# Build Unsigned Release APKs (configure a local release signingConfig before Play/TV sideload release signing)
./gradlew :mobile:assembleRelease :tv:assembleRelease
```

Default debug APK output paths:
- Mobile: `mobile/build/outputs/apk/debug/mobile-debug.apk`
- Android TV: `tv/build/outputs/apk/debug/tv-debug.apk`
