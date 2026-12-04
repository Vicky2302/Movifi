# 7. Testing Strategy

Movifi's testing strategy combines fast deterministic JVM tests, Android Robolectric/instrumented tests, and an explicit physical Android TV 10 hardware verification protocol. We **never** claim real-device codec/thermal/hotspot behavior passes without running on physical devices.

---

## 7.1 Automated Test Layers

| Layer | Target Modules | Execution Environment | Purpose |
| :--- | :--- | :--- | :--- |
| **Layer 1: Pure JVM Unit & Property Tests** | `:core:model`, `:core:protocol`, `:core:buffer` | `./gradlew test` (fast, <15s) | 64-bit byte-range edge cases, 20 GB virtual `BufferCoordinator` simulations, eviction/pinning races, CRC32 corruption, EWMA bandwidth math. |
| **Layer 2: Local JVM Integration Tests** | `:core:server` + `:core:client` + `:core:buffer` | `./gradlew test` (embedded Ktor test/loopback) | Real HTTP Range streaming over loopback against synthetic 20 GB sparse files; WebSocket remote control & reconnect recovery. |
| **Layer 3: Android Robolectric / Room Tests** | `:core:database`, `:core:compatibility`, `:core:diagnostics`, `:mobile`, `:tv` | `./gradlew testDebugUnitTest` | Room schema migrations & queries, `MediaCodecList` classifier logic with mocked codec capabilities, `StatFs` storage clamping, Compose UI state tests. |
| **Layer 4: Android Instrumented Tests** | `:mobile`, `:tv`, `:core:player` | `./gradlew connectedAndroidTest` (Emulator / Physical TV) | Real `ParcelFileDescriptor` SAF streaming, `StreamingForegroundService` survival, Media3 `BufferCoordinatorDataSource` playback, LibVLC fallback switch, TV D-pad focus tests. |

---

## 7.2 Section 11 Scenario Coverage Matrix

| Requirement (Section 11) | Automated Test Verification (JVM / Instrumented) | Physical Device Verification Checklist |
| :--- | :--- | :--- |
| **1. Large files up to 20 GB and beyond** | Sparse `SeekableByteChannel` virtual 20 GiB (`21_474_836_480L` bytes) & 25 GiB tests in `:core:server` and `:core:buffer`; verify `Long` offsets past `2 GiB` and `4 GiB` boundaries (`2_147_483_648L`, `4_294_967_296L`, `21_474_836_400L`). | Stream a real 20 GB 4K MKV/MP4 from Mobile internal storage to Android TV 10; seek to `00:05`, `01:00`, `02:15`. |
| **2. Different containers & codecs** | Compatibility classifier test matrix covering MKV/MP4/TS/AVI with HEVC/AVC/VP9/AV1, E-AC-3/AAC/DTS/TrueHD, SRT/ASS/PGS. | Test sample clips per container/codec on target Android TV 10 box; verify `DIRECT_PLAYBACK` vs `ALTERNATIVE_ENGINE_REQUIRED` (LibVLC). |
| **3. 4K HEVC playback** | Verify `MediaCodecList` hardware-accelerated HEVC Main/Main10 3840x2160 capability matching in `:core:compatibility`. | Play 4K SDR HEVC clip on Android TV 10 over hotspot; verify zero dropped frames / no software-decode stutter. |
| **4. Multiple audio tracks** | Test track enumeration, selection, and `DelayAudioProcessor` offset calculation in `:core:player`. | Switch between DD+ 5.1 and AAC 2.0 tracks via Mobile Remote and TV OSD; verify A/V sync & passthrough behavior. |
| **5. Subtitles (embedded & external)** | Test external `.srt`/`.vtt`/`.ass` HTTP serving, subtitle delay timing offset, and style serialization. | Toggle embedded & sidecar subtitles, change font size/color/position/delay from Mobile Remote. |
| **6. Random seeking** | Burst random-seek stress test on 20 GiB `BufferCoordinator` (1,000 random offsets) verifying zero byte corruption (`byte == expectedByteAt(offset)`), pin cleanup, and cancellation safety. | Rapid timeline scrubbing from Mobile slider and TV D-pad during active 4K playback. |
| **7. Network disconnection & 8. Reconnection** | `FaultInjectingChunkFetcher` drops TCP stream mid-chunk at random offsets; verify `.part` resume, EWMA adaptation, WebSocket backoff reconnect, and telemetry resync. | Toggle TV Wi-Fi off for 15s mid-movie, toggle back on; verify playback resumes from 2.5 GB buffer and reconnects automatically. |
| **9. Cache exhaustion** | Fill 2.5 GiB virtual budget (or scaled 64 MiB test budget with 8 MiB chunks) across sequential reads; assert `diskUsedBytes <= maxDiskCacheBytes`, backward-seek retention preserved, and active-reader pinned chunks never evicted. | Watch >3 GB of a 20 GB movie continuously; verify TV Cache Dashboard stays <= 2.5 GB. |
| **10. Cache corruption** | Flip random bytes in a `.bin` chunk on disk; verify CRC32 mismatch triggers quarantine, clean re-fetch from server, and exact byte delivery to player. | Corrupt a cached chunk via `adb` on test build and verify self-healing re-download without crash. |
| **11. Long-duration playback** | Automated 100,000-iteration read/evict/prefetch loop in `:core:buffer` asserting bounded heap growth and zero leaked `FileChannel` descriptors. | Continuous 2-hour 4K movie playback over Mobile Hotspot. |
| **12. Background operation** | Instrumented test verifying `StreamingForegroundService` continues serving HTTP ranges with screen locked / app backgrounded. | Lock Mobile screen during movie playback and verify uninterrupted TV streaming. |
| **13. Thermal performance** | Unit test thermal state escalation (`MODERATE` / `SEVERE` / `CRITICAL`) triggers telemetry alerts and optional prefetch concurrency throttling (`2 -> 1` worker). | Monitor Mobile battery temperature & `ThermalStatus` during 60+ min 4K hotspot stream. |
| **14. Low storage conditions** | Mock `StorageMonitor` dropping available TV flash below `minSystemFreeSpaceBytes`; assert `effectiveCap` shrinks dynamically, ahead-chunks trim gracefully, and `STORAGE_LOW` warning surfaces without crash. | Test on Android TV with <700 MB free space and verify graceful cache cap reduction. |
