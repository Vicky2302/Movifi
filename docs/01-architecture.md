# 1. System Architecture Document — Movifi

## 1.1 Product Objective & Design Principles

Movifi is a two-application Android ecosystem for zero-transcode, bit-exact 4K media streaming and full remote control over a local Wi-Fi / Mobile Hotspot link:

1. **Movifi Mobile (`:mobile`)** — Acts as the **media server** (serving files directly from internal/SAF storage via HTTP Byte-Range requests) and the **remote control client** (controlling playback, tracks, timing, subtitles, and in-app TV navigation over WebSockets).
2. **Movifi TV (`:tv`)** — Targets **Android TV 10 (API 29+)** as the primary baseline. Acts as the **media receiver, intelligent disk/RAM buffer manager, compatibility inspector, and playback engine**.

### Primary Reference Workload
- **File size:** 20 GB (must handle >2 GB `Int.MAX_VALUE` and >4 GB `UInt.MAX_VALUE` using 64-bit `Long` offsets everywhere).
- **Video:** 4K SDR (`3840x2160`), HEVC (H.265).
- **Audio:** Multiple language tracks, including Dolby Digital Plus (E-AC-3 5.1) and AAC 2.0.
- **Subtitles:** Embedded tracks (e.g., SRT/ASS/TX3G/PGS) plus optional sidecar external files (`.srt`, `.vtt`, `.ass`).
- **TV Cache Budget:** Maximum **2.5 GB** disk cache (configurable), paired with a small RAM read-ahead buffer (default **24 MB**, configurable 16–64 MB).
- **Zero Transcoding Guarantee:** During normal playback, the mobile device never re-encodes, remuxes, or modifies the source file. Every served byte is identical to the source storage file.

### Core Architectural Priorities
1. **Reliability & Continuity:** Survive transient Wi-Fi hotspot jitter, backgrounding, and seek storms without stalling or corrupting state.
2. **Low Resource Consumption on Mobile:** Mobile uses `FileChannel.read(ByteBuffer, position)` over SAF `ParcelFileDescriptor`—streaming raw bytes with minimal CPU, heap allocation, and thermal impact.
3. **Single-Cache Ownership on TV:** `BufferCoordinator` owns the 2.5 GB disk cache exclusively. Media3 and LibVLC must **never** instantiate a competing disk cache.
4. **Honesty About Platform Boundaries:** Explicitly handle Android restrictions around silent hotspot activation, TV fixed-volume HDMI/CEC output, and cross-app key injection.

---

## 1.2 High-Level System Topology

```mermaid
flowchart LR
    subgraph Mobile["Movifi Mobile (:mobile)"]
        SAF["SAF Storage<br/>(DocumentFile / FileChannel)"]
        ProbeM["Media Probe<br/>(Metadata & Tracks)"]
        Ktor["Ktor CIO HTTP + WS Server<br/>(Range 206/416 + /ws/control)"]
        FGS["StreamingForegroundService<br/>(WakeLock + WifiLock + Monitors)"]
        RemoteUI["Mobile Compose UI<br/>(Library, Hotspot, QR, Remote, Diagnostics)"]
    end

    subgraph Link["Mobile Hotspot / Local WLAN (Private RFC1918 Subnet)"]
        HTTP["HTTP/1.1 Byte-Range Stream<br/>(Bearer Token Auth)"]
        WS["WebSocket Control & Telemetry<br/>(JSON Frames)"]
        DISC["Discovery<br/>(NSD _movifi._tcp + UDP Beacon)"]
    end

    subgraph TV["Movifi TV (:tv — Android TV 10+)"]
        Compat["Compatibility Inspector<br/>(MediaCodecList + AudioTrack API 29+)"]
        Buf["BufferCoordinator (:core:buffer)<br/>(2.5 GB Disk Cache + 24 MB RAM Window)"]
        M3["Media3 ExoPlayer<br/>(BufferCoordinatorDataSource)"]
        VLC["LibVLC Fallback<br/>(127.0.0.1 Loopback Proxy -> BufferCoordinator)"]
        TvUI["TV Compose UI<br/>(Leanback Focus, Player Overlay, Cache Dashboard)"]
    end

    SAF --> Ktor
    ProbeM --> RemoteUI
    FGS --> Ktor
    RemoteUI <--> WS
    Ktor <--> HTTP
    Ktor <--> WS
    FGS -.-> DISC

    DISC -.-> TvUI
    HTTP --> Buf
    Buf --> M3
    Buf --> VLC
    Compat --> M3
    Compat --> VLC
    WS <--> TvUI
    M3 --> TvUI
    VLC --> TvUI
```

---

## 1.3 Mobile Application Architecture (`:mobile`)

### Responsibilities
1. **Media Library & SAF Access (`ACTION_OPEN_DOCUMENT` / `ACTION_OPEN_DOCUMENT_TREE`):**
   - Persists read URI permissions via `ContentResolver.takePersistableUriPermission`.
   - Extracts container/track metadata via `MediaExtractor` and lightweight container probing without copying files into app-private storage.
   - Stores library catalog, playback history, and recently watched records in Room (`MobileDatabase`).
2. **Embedded HTTP Streaming & Control Server (`Ktor CIO`):**
   - Runs inside `StreamingForegroundService` (`foregroundServiceType="mediaPlayback"` / `"connectedDevice"` depending on manifest capability; `mediaPlayback` or `connectedDevice` avoids Android 15 `dataSync` 6-hour runtime caps).
   - Holds `PowerManager.PARTIAL_WAKE_LOCK` and `WifiManager.WIFI_MODE_FULL_HIGH_PERF` (or `WIFI_MODE_FULL_LOW_LATENCY` on API 29+) during active streaming.
   - Serves bit-exact 64-bit byte ranges (`GET`, `HEAD`, `206 Partial Content`, `416 Range Not Satisfiable`) using stateless positional reads (`FileChannel.read(dst, offset)`), enabling safe concurrent requests from the TV's `BufferCoordinator`.
   - Hosts `/ws/control` for bidirectional remote commands and telemetry streaming.
3. **Hotspot & Network Workflow (Platform-Aware):**
   - Android 8.0+ forbids third-party apps from silently toggling the system tethered Wi-Fi hotspot (`setWifiApEnabled` is restricted to system-signed apps).
   - Movifi implements a **dual-mode hotspot workflow**:
     1. **Guided System Hotspot (Recommended for Android TV 10):** Guides the user to system Tethering/Hotspot settings (`Settings.ACTION_WIRELESS_SETTINGS` / `Settings.ACTION_TETHER_SETTINGS` intent fallback), actively monitors `ConnectivityManager` + `NetworkInterface` for hotspot interfaces (`ap0`, `wlan1`, `swlan0`, `192.168.43.x`, `192.168.49.x`, or active private AP subnet), and binds/advertises the detected IPv4 address.
     2. **Local-Only Hotspot (`WifiManager.startLocalOnlyHotspot`):** Offered as an optional zero-internet local AP when supported by the device (`ACCESS_FINE_LOCATION` or Android 13+ `NEARBY_WIFI_DEVICES`), clearly displaying the OS-generated SSID and passphrase.
4. **Device Health & Diagnostics:**
   - Throughput monitor (bytes/sec rolling window from Ktor socket writes).
   - Battery level, charging state, and thermal status (`PowerManager.getCurrentThermalStatus()` on API 29+, `BatteryManager.EXTRA_TEMPERATURE`) broadcast to UI and diagnostics logs.
5. **Remote Control UI:**
   - Material 3 dark-themed Compose UI covering Library, Hotspot/Connection, Pairing (camera QR scanner + PIN entry/display), Remote Control (Playback, Volume/Audio, Subtitles, D-pad/App Nav), Buffer Dashboard (mirrored from TV telemetry), and Diagnostics.

---

## 1.4 Android TV Application Architecture (`:tv`)

### Responsibilities
1. **TV-First Navigation (`androidx.tv:tv-material` + Compose Focus):**
   - `LEANBACK_LAUNCHER` activity, D-pad focus traversal, non-blocking playback overlays, and predictable back-stack behavior.
2. **Discovery & Pairing (`TvDiscoveryManager`):**
   - Discovers mobile servers via Android NSD (`_movifi._tcp`) and UDP subnet broadcast fallback (critical on mobile hotspots where mDNS multicast may be filtered by certain OEM AP drivers).
   - Supports **both** pairing directions because Android TVs typically lack cameras:
     - **TV-Displays-QR:** TV displays QR containing TV pairing endpoint/challenge; Mobile scans TV QR and pushes Mobile URL + auth token.
     - **TV-Enters-PIN:** TV selects discovered server (or enters manual IP:port) and inputs the 6-digit pairing PIN shown on Mobile.
3. **Universal Media Compatibility Detection (`:core:compatibility`):**
   - Inspects media metadata from the server and queries the **actual TV hardware/OS capabilities** at runtime via `MediaCodecList(MediaCodecList.ALL_CODECS)`, `VideoCapabilities.areSizeAndRateSupported`, `AudioManager.getDevices(GET_DEVICES_OUTPUTS)`, and `AudioTrack.isDirectPlaybackSupported` (API 29+).
   - Never infers codec support from Android OS version alone.
   - Classifies each item into `DIRECT_PLAYBACK`, `ALTERNATIVE_ENGINE_REQUIRED`, `TRANSCODING_REQUIRED`, or `UNSUPPORTED`.
4. **Single-Cache Playback Architecture (`:core:buffer` + `:core:player`):**
   - **`BufferCoordinator`** owns the 2.5 GB disk cache (8 MB chunks) and 24 MB RAM read-ahead buffer.
   - **Primary Engine — Media3 ExoPlayer:** Reads exclusively through `BufferCoordinatorDataSource` (custom `BaseDataSource`). Media3's `SimpleCache` is **not** used. ExoPlayer's `DefaultLoadControl` keeps only a short sample buffer in memory (~15–45 seconds of demuxed frames) while `BufferCoordinator` manages the 2.5 GB disk cache and HTTP prefetch pipeline.
   - **Fallback Engine — LibVLC:** Selected automatically when `ALTERNATIVE_ENGINE_REQUIRED` (e.g., MKV/AVI/TS quirks, DTS/TrueHD software decode, PGS/ASS complex rendering) or when user/fallback triggers after Media3 decoder/extractor error. LibVLC reads from a lightweight `127.0.0.1` loopback HTTP Range server backed directly by the **same** `BufferCoordinator` instance—guaranteeing zero duplicate cache storage and instant engine handoff using cached chunks.
5. **Remote Control Receiver & Platform Boundaries:**
   - Receives WebSocket commands from Mobile.
   - **Playback/Subtitles/Audio:** Executes play, pause, seek, speed, aspect ratio, audio track, subtitle track/style, custom PCM audio delay (`DelayAudioProcessor` in Media3 / `setAudioDelay` in LibVLC), and subtitle timing delay (`SubtitleDelayController` / `setSpuDelay` in LibVLC).
   - **Volume:** Controls player stream gain (`0.0f..1.0f`) universally. Integrates TV `AudioManager` `STREAM_MUSIC` volume **only** when `!audioManager.isVolumeFixed` (on HDMI-CEC / fixed-volume setups, reports `systemVolumeSupported = false` honestly to Mobile).
   - **Navigation & Text Input:** Translates D-pad, OK, Back, app route navigation, and text input inside Movifi TV's Compose UI. Does **not** claim OS-wide key injection outside Movifi TV (which Android blocks without privileged `INJECT_EVENTS` permission).

---

## 1.5 Threading, Lifecycle & Process Model

| Concern | Mechanism |
| :--- | :--- |
| Mobile HTTP I/O & Range Serving | Ktor CIO coroutine pool (`Dispatchers.IO` bounded for `FileChannel` positional reads) inside `StreamingForegroundService`. |
| TV Disk Cache & Chunk Prefetch | Dedicated `BufferCoordinator` coroutine scope (`SupervisorJob` + bounded `Dispatchers.IO` worker pool of 2–3 HTTP connections + `Mutex`/per-chunk lock). |
| Player Threading | Media3 runs on a dedicated `PlaybackLooper` / Main-looper thread; `BufferCoordinatorDataSource.read()` blocks briefly only on cache miss (interruptible via `Thread.interrupt` / `CancellationException` on seek). |
| Persistence | Room databases on both Mobile and TV using `Dispatchers.IO` + reactive `Flow` queries. |
| Crash & Disconnect Recovery | TV `CacheIndex` persists committed chunks to disk + Room; `.part` incomplete files are verified or resumed on restart. Streaming HTTP client retries transient drops with exponential backoff. |
