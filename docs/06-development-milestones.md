# 6. Development Milestones & Verification Gates

In accordance with Section 12, implementation proceeds **one phase at a time**. After every phase, both `:mobile` and `:tv` must compile, all automated tests must pass, completed behavior and limitations must be documented, and explicit user approval is required before starting the next phase.

---

## Current Workspace & Environment Assessment (Pre-Phase 1)

During repository inspection, the following baseline was observed:
- Repository `/workspaces/Movifi` contains only `README.md` (`Movie streaming ftp platform with extended buffer for android`) and `.git` (initial commit `674280f`).
- **Installed tools:** OpenJDK 21 (`21.0.13`) and OpenJDK 25 (`25.0.5`), Gradle `9.8.2` (requires `GRADLE_USER_HOME` in a writable path like `/tmp/gradle-home` when running inside the sandbox).
- **Missing tools (Important Constraint):** Android SDK (`ANDROID_HOME` / `platforms` / `build-tools`), `adb`, and physical Android Mobile / Android TV 10 hardware are **not** currently present in this Linux container.
  - Pure JVM modules (`:core:model`, `:core:protocol`, `:core:buffer`) can compile and execute unit/stress tests immediately using Gradle + JDK 21.
  - Compiling Android modules (`:mobile`, `:tv`, `:core:*` Android libraries) requires an Android SDK installation and Maven/Google dependency resolution (which will require user approval / environment setup or `BypassSandbox` for SDK/Gradle dependency download when we reach compilation).
  - Real-device verification (4K HEVC hardware decode on Android TV 10, real hotspot throughput, thermal behavior) cannot be claimed in this container and will be explicitly tracked in a physical device verification checklist.

---

## Milestone Roadmap

### Phase 1 — Gradle Foundation, Core Domain, Protocol & Room Databases
- **Scope:**
  - Root Gradle setup (`settings.gradle.kts`, `gradle/libs.versions.toml`, `build.gradle.kts`) targeting Android API 29 minSdk on `:tv`, API 26+ minSdk on `:mobile`, compileSdk 35, Kotlin 2.x, Compose BOM.
  - `:core:model` (all domain models, enums, configs).
  - `:core:protocol` (DTOs, 64-bit `HttpByteRange` parser/formatter, CSPRNG token & SHA-256 helpers, RFC1918 subnet guard).
  - `:core:database` (`MobileDatabase` & `TvDatabase` Room entities, DAOs, type converters).
  - Minimal compilable `:mobile` and `:tv` application skeletons.
- **Exit Gate:** Compile `:mobile` and `:tv` (once Android SDK available) + pass `:core:model`, `:core:protocol`, and `:core:database` unit/Robolectric tests.

### Phase 2 — Embedded HTTP Range Server, SAF Random Access & Mobile Library
- **Scope:**
  - `:core:server`: Ktor CIO embedded HTTP server, `RandomAccessMediaSource` (SAF `ParcelFileDescriptor` + `FileChannel.read(buf, pos)`), `GET`, `HEAD`, `206 Partial Content`, `416 Range Not Satisfiable`, concurrent reads, Bearer token + subnet guard, subtitle serving, `StreamingForegroundService`.
  - Mobile SAF picker (`ACTION_OPEN_DOCUMENT`), persistent URI permissions, metadata indexing into `MobileDatabase`.
- **Exit Gate:** Compile both apps + run server integration tests (including synthetic >4 GB / 20 GB sparse `SeekableByteChannel`, concurrent ranges, 416 handling, auth rejection).

### Phase 3 — `BufferCoordinator` Engine (`:core:buffer`)
- **Scope:**
  - Full `BufferCoordinator` implementation: 2.5 GB configurable disk budget, 8 MB chunks, 24 MB RAM read-ahead cache, concurrent HTTP `ChunkFetcher`, playback-aware prefetch, EWMA speed estimator, active-reader pin protection, consumed-first + backward-retention eviction, CRC32 integrity verification, `.part` interrupted-download recovery, Room `CacheIndexStore` bridge, `StatFs` storage floor monitoring.
- **Exit Gate:** Compile both apps + pass exhaustive `:core:buffer` stress/unit tests (20 GB virtual file simulation, cache exhaustion, corruption recovery, concurrent seek/eviction races, low-storage clamp).

### Phase 4 — Compatibility Inspector, Media3 Player & LibVLC Fallback
- **Scope:**
  - `:core:compatibility`: Media container/codec/HDR/track probe + TV `MediaCodecList` / `AudioTrack.isDirectPlaybackSupported` capability inspector + 4-way classifier (`DIRECT_PLAYBACK`, `ALTERNATIVE_ENGINE_REQUIRED`, `TRANSCODING_REQUIRED`, `UNSUPPORTED`).
  - `:core:player`: `BufferCoordinatorDataSource` for Media3 ExoPlayer (zero duplicate disk cache), `127.0.0.1` loopback proxy for LibVLC fallback, `DelayAudioProcessor`, subtitle style/timing controller, track selector, speed & aspect ratio controls, resume persistence.
- **Exit Gate:** Compile both apps + unit tests for classifier, `BufferCoordinatorDataSource` byte accuracy, and audio/subtitle delay math.

### Phase 5 — Discovery, Pairing, Hotspot Workflow & Remote Control Protocol
- **Scope:**
  - `:core:client` & `:core:diagnostics`: NSD + UDP subnet beacon discovery, PIN & QR pairing flows, Mobile Hotspot guided workflow + optional `LocalOnlyHotspot` + interface IP detector, WebSocket `/ws/control` bidirectional remote control + telemetry, battery/thermal/throughput monitors.
- **Exit Gate:** Compile both apps + integration tests for discovery serialization, PIN lockout/expiry, WebSocket command/telemetry round-trip, disconnect/reconnect recovery.

### Phase 6 — Polished Dark-Themed UI/UX (Mobile & TV)
- **Scope:**
  - `:mobile` Compose Material 3 screens: Library, Connection/Hotspot, QR/PIN Pairing, Full Remote Control (Playback, Volume/Audio, Subtitles, D-pad/Text Input), Buffer Dashboard, Settings & Diagnostics.
  - `:tv` Compose for TV (`tv-material`) screens: Home/Movie Browser, Connection/Pairing Status, Full-screen Player + OSD Overlay, Audio & Subtitle Menus, Playback Settings, Cache Dashboard.
  - Zero placeholder buttons: every visible control wires to real domain behavior or clearly indicates hardware-enforced limits (e.g., `isVolumeFixed`).
- **Exit Gate:** Compile both apps + Compose UI tests (D-pad focus traversal on TV, remote state binding on Mobile).

### Phase 7 — End-to-End Integration, Stress Testing & Hardening
- **Scope:**
  - Full client-server-buffer-player integration tests, long-duration / disconnect-reconnect / low-storage / thermal throttling simulations, and complete physical Android TV 10 validation playbook.
- **Exit Gate:** All automated suites green, full documentation finalized.
