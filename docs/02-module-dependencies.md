# 2. Module Dependency Diagram & Structure

## 2.1 Gradle Multi-Module Architecture

The codebase is organized into pure-Kotlin/JVM core modules (fast unit/stress testing without an Android emulator) and Android library/application modules (`:mobile`, `:tv`).

```mermaid
flowchart TD
    Mobile[":mobile<br/>(Android Mobile App: Server + Remote UI)"]
    TV[":tv<br/>(Android TV 10+ App: Player + TV UI)"]

    CoreServer[":core:server<br/>(Ktor CIO HTTP Range + WS Control Server)"]
    CoreClient[":core:client<br/>(HTTP Range Fetcher + WS Client + Discovery)"]
    CoreBuffer[":core:buffer<br/>(BufferCoordinator Engine — Pure JVM)"]
    CorePlayer[":core:player<br/>(Media3 + LibVLC + DataSource + Delay Processors)"]
    CoreCompat[":core:compatibility<br/>(MediaCodecList + AudioTrack + Probe Classifier)"]
    CoreDatabase[":core:database<br/>(Room MobileDatabase & TvDatabase)"]
    CoreDiag[":core:diagnostics<br/>(Thermal, Battery, Throughput, Storage Monitors)"]
    CoreProtocol[":core:protocol<br/>(DTOs, Range Parser, Auth/HMAC, Error Codes — Pure JVM)"]
    CoreModel[":core:model<br/>(Domain Models, Enums, Config — Pure JVM)"]

    Mobile --> CoreServer
    Mobile --> CoreDatabase
    Mobile --> CoreCompat
    Mobile --> CoreDiag
    Mobile --> CoreClient
    Mobile --> CoreProtocol
    Mobile --> CoreModel

    TV --> CoreClient
    TV --> CoreBuffer
    TV --> CorePlayer
    TV --> CoreCompat
    TV --> CoreDatabase
    TV --> CoreDiag
    TV --> CoreProtocol
    TV --> CoreModel

    CoreServer --> CoreProtocol
    CoreServer --> CoreModel

    CoreClient --> CoreProtocol
    CoreClient --> CoreModel

    CorePlayer --> CoreBuffer
    CorePlayer --> CoreCompat
    CorePlayer --> CoreModel

    CoreBuffer --> CoreModel

    CoreCompat --> CoreModel

    CoreDatabase --> CoreModel

    CoreDiag --> CoreModel
```

---

## 2.2 Module Inventory & Responsibilities

| Module | Type | Key Dependencies | Primary Responsibilities |
| :--- | :--- | :--- | :--- |
| `:core:model` | Pure Kotlin JVM | `kotlinx-coroutines-core` | Immutable domain types (`MediaItem`, `TrackInfo`, `PlaybackClassification`, `BufferConfig`, `RemoteCommand`, `SessionInfo`, `DeviceHealthSnapshot`). Zero Android dependencies. |
| `:core:protocol` | Pure Kotlin JVM | `kotlinx-serialization-json`, `:core:model` | Wire DTOs (REST + WebSocket), 64-bit `HttpByteRange` parser/formatter, 256-bit CSPRNG token generation, PIN/QR pairing challenge models, RFC1918/hotspot subnet validator. |
| `:core:buffer` | Pure Kotlin JVM | `kotlinx-coroutines-core`, `:core:model` | Independent `BufferCoordinator` engine: 2.5 GB disk cache, 8 MB chunk store, RAM read-ahead ring buffer, `ChunkFetcher` interface, `CacheMetadataStore` interface, CRC32 integrity checks, `.part` recovery, EWMA bandwidth estimator, eviction & pinning. |
| `:core:database` | Android Library (Room) | `androidx.room`, `:core:model` | `MobileDatabase` (media catalog, SAF URIs, playback history, paired TVs, diagnostics log) and `TvDatabase` (persistent chunk index, resume positions, track/subtitle prefs, paired servers). |
| `:core:server` | Android Library | `ktor-server-cio`, `ktor-server-websockets`, `:core:protocol`, `:core:model` | Embedded HTTP server, SAF `ParcelFileDescriptor`/`FileChannel` `RandomAccessMediaSource`, `206`/`416` range engine, auth & local-network interceptor, WebSocket hub, subtitle file streaming. |
| `:core:client` | Android Library | `ktor-client-okhttp` (or CIO), `ktor-client-websockets`, `:core:protocol`, `:core:model` | `ChunkFetcher` HTTP Range implementation for `BufferCoordinator`, NSD (`_movifi._tcp`) + UDP broadcast discovery, pairing client, auto-reconnecting WebSocket remote client. |
| `:core:compatibility` | Android Library | Android `MediaExtractor`, `MediaCodecList`, `AudioManager`, `:core:model` | Media stream probing (container, video codec/profile/level/bit-depth/fps/HDR, audio tracks, subtitle tracks), TV hardware/software decoder & audio passthrough inspection, 4-state classifier. |
| `:core:player` | Android Library | `media3-exoplayer`, `libvlc-all`, `:core:buffer`, `:core:compat`, `:core:model` | Unified `MovifiPlayer` abstraction over Media3 (primary) and LibVLC (fallback), `BufferCoordinatorDataSource` (Media3), loopback HTTP proxy (LibVLC), `DelayAudioProcessor`, subtitle timing/styling, aspect/zoom, track switching. |
| `:core:diagnostics` | Android Library | Android `BatteryManager`, `PowerManager`, `StatFs`, `ConnectivityManager`, `:core:model` | Reactive `Flow` monitors for thermal state, battery/charging, disk space, hotspot interface detection, and throughput telemetry. |
| `:mobile` | Android App | Compose Material 3, CameraX/MLKit or ZXing (QR), `:core:server`, `:core:database`, `:core:compat`, `:core:diag`, `:core:client` | Mobile entry point, `StreamingForegroundService`, SAF picker, Hotspot guide + `LocalOnlyHotspot`, QR/PIN pairing, Remote Control UI, Library & Diagnostics UI. |
| `:tv` | Android TV App | `androidx.tv:tv-material`, Compose, `:core:player`, `:core:buffer`, `:core:client`, `:core:compat`, `:core:database`, `:core:diag` | Leanback TV entry point, D-pad navigation, TV QR/PIN pairing UI, Movie browser, Full-screen player + OSD overlay, Audio/Subtitle menus, Cache Dashboard. |

---

## 2.3 Dependency Rules (Enforced by Architecture)

1. **No circular dependencies:** `:core:buffer` never imports Media3, LibVLC, Ktor, or Android `Context`. It communicates via `ChunkFetcher`, `StorageMonitor`, and `CacheIndexStore` interfaces.
2. **Testability by design:** `:core:protocol` and `:core:buffer` compile and run on standard JVM (`./gradlew :core:buffer:test`), enabling deterministic stress testing of 20 GB sparse ranges, eviction races, and corruption recovery in seconds.
3. **Single source of truth for caching:** `:core:player` depends on `:core:buffer`, never on Media3's `SimpleCache`.
