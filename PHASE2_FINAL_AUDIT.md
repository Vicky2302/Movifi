# Movifi — Phase 2 Final Engineering Audit & Verification Report

- **Audit Date:** 2026-12-04
- **Repository:** `/workspaces/Movifi`
- **Base Commit (Phase 1):** `9f7d95493c28fc10d0478cbb4e75c72d8ddf192f` (`Complete Phase 1 architecture and verification`)
- **Phase 2 Scope:** Embedded Ktor HTTP Range Streaming Server (`:core:server`) and Android Mobile SAF Media Library Indexing (`:mobile`)

---

## 1. Files and Modules Audited

- **Gradle / Build Configuration**
  - `settings.gradle.kts`
  - `gradle/libs.versions.toml`
  - `core/server/build.gradle.kts`
  - `mobile/build.gradle.kts`
- **Core Protocol & Database**
  - `core/protocol/src/main/kotlin/com/movifi/core/protocol/WireDtos.kt`
  - `core/database/src/main/kotlin/com/movifi/core/database/mobile/MobileDaos.kt`
  - `core/database/src/main/kotlin/com/movifi/core/database/DatabaseMappers.kt`
- **`:core:server`**
  - `core/server/src/main/AndroidManifest.xml`
  - `core/server/src/main/kotlin/com/movifi/core/server/ServerInterfaces.kt`
  - `core/server/src/main/kotlin/com/movifi/core/server/RandomAccessMediaSources.kt`
  - `core/server/src/main/kotlin/com/movifi/core/server/SafRandomAccessMediaSource.kt`
  - `core/server/src/main/kotlin/com/movifi/core/server/ByteRangeStreaming.kt`
  - `core/server/src/main/kotlin/com/movifi/core/server/MovifiHttpServer.kt`
  - `core/server/src/test/kotlin/com/movifi/core/server/MovifiHttpServerTest.kt`
  - `core/server/src/test/kotlin/com/movifi/core/server/LocalNetworkGuardServerTest.kt`
  - `core/server/src/test/kotlin/com/movifi/core/server/SafRandomAccessMediaSourceTest.kt`
- **`:mobile`**
  - `mobile/src/main/AndroidManifest.xml`
  - `mobile/src/main/kotlin/com/movifi/mobile/library/SafMediaIndexer.kt`
  - `mobile/src/main/kotlin/com/movifi/mobile/server/RoomServerAdapters.kt`
  - `mobile/src/main/kotlin/com/movifi/mobile/server/StreamingForegroundService.kt`
  - `mobile/src/main/kotlin/com/movifi/mobile/MobileAppGraph.kt`
  - `mobile/src/main/kotlin/com/movifi/mobile/MobileLibraryViewModel.kt`
  - `mobile/src/main/kotlin/com/movifi/mobile/MainActivity.kt`
  - `mobile/src/test/kotlin/com/movifi/mobile/SafMediaIndexerTest.kt`
  - `mobile/src/test/kotlin/com/movifi/mobile/MobileSmokeTest.kt`

---

## 2. Defects Discovered

1. **Inaccessible SAF documents could be indexed as available (`SafMediaIndexer.kt`)**

   If a document appeared in `DocumentsContract` cursor results while its underlying descriptor failed to open (`FileNotFoundException` or `SecurityException`), `AndroidMediaMetadataProber.probe()` caught the error and returned empty metadata (`durationMs = 0L, tracks = emptyList()`), allowing `SafMediaIndexer` to insert that entry into Room with `isAvailable = true`.
2. **`file://` URI scheme permitted and missing IO dispatch in `SafMediaSourceFactory` (`SafRandomAccessMediaSource.kt`)**

   `openUri` accepted `ContentResolver.SCHEME_FILE` alongside `ContentResolver.SCHEME_CONTENT`, performed `ContentResolver` IPC without an explicit `withContext(ioDispatcher)`, and could resolve an unknown `0L` cursor size on a non-seekable provider (`statSize < 0`) as `0L` instead of `-1L` (unknown length).
3. **Synchronous Binder IPC during `SafMediaIndexer` initialization and server lifecycle calls (`SafMediaIndexer.kt`, `MovifiHttpServer.kt`)**

   `SafMediaIndexer.init` invoked `contentResolver.persistedUriPermissions` synchronously during `MobileLibraryViewModel` construction on the main thread, and `MovifiHttpServer.start()`/`stop()` did not explicitly dispatch Ktor engine bind/shutdown onto `Dispatchers.IO`.
4. **`HEAD` error responses could emit a JSON body (`ByteRangeStreaming.kt`)**

   On `HEAD` requests returning `400`, `416`, or `501`, `respondWithMediaSource` responded with `ErrorResponseDto` instead of a bodyless `HeadOnlyContent`.
5. **Service stop path and `onDestroy()` shutdown budget (`MobileLibraryViewModel.kt`, `StreamingForegroundService.kt`)**

   `MobileLibraryViewModel.stopServer()` used `context.startService(stopIntent)` instead of `context.stopService(...)`, and `StreamingForegroundService.onDestroy()` called `stopServer()` with the default `500 ms` grace / `2,000 ms` timeout without an explicit `withTimeoutOrNull` cap.

---

## 3. Defects Fixed

- **`SafMediaIndexer.kt`**:
  - Added `isUriAccessible(video.documentUri)` verification before indexing newly discovered or changed entries; inaccessible new entries are skipped with a `WARN`/`AUTH` diagnostic log and never marked `isAvailable = true`, and previously indexed inaccessible entries are marked `isAvailable = false`.
  - Changed `refreshPersistedFolders()` to `suspend` on `ioDispatcher` and removed synchronous IPC from `init`, invoking it via `viewModelScope.launch` in `MobileLibraryViewModel.init`.
- **`SafRandomAccessMediaSource.kt`**:
  - Restricted `openUri` strictly to `ContentResolver.SCHEME_CONTENT` (`content://` URIs only).
  - Wrapped `openUri` in `withContext(ioDispatcher)` (`Dispatchers.IO` default).
  - For non-seekable descriptors where `statSize < 0`, treated `knownSizeBytes <= 0L` as `-1L` (unknown content length) instead of truncating to `0L`.
- **`MovifiHttpServer.kt`**:
  - Wrapped `server.start(wait = false)`, `server.engine.resolvedConnectors()`, and `currentEngine?.stop(...)` in `withContext(Dispatchers.IO)`.
- **`ByteRangeStreaming.kt`**:
  - Returned bodyless `HeadOnlyContent` when `isHead == true` for `400`, `416`, and `501` responses (preserving `Content-Range`, `Accept-Ranges`, `ETag`, and `Cache-Control` headers).
- **`MobileLibraryViewModel.kt` & `StreamingForegroundService.kt`**:
  - Switched `MobileLibraryViewModel.stopServer()` to `context.stopService(Intent(context, StreamingForegroundService::class.java))`.
  - Bounded `StreamingForegroundService.onDestroy()` with `runBlocking(Dispatchers.IO) { withTimeoutOrNull(1_500L) { runCatching { controller.stopServer(gracePeriodMillis = 150L, timeoutMillis = 500L) } } }`.
- **Audit Regression Tests Added**:
  - `SafMediaIndexerTest`: verifies inaccessible SAF cursor entries are skipped rather than indexed as available.
  - `SafRandomAccessMediaSourceTest`: verifies `file://` URIs are rejected with `MediaSourceOpenResult.Error("Unsupported URI scheme...")`.
  - `MovifiHttpServerTest`: verifies `HEAD` with out-of-bounds `Range` returns `416` with `Content-Range: bytes */<total>` and `0` body bytes.

---

## 4. Ktor Endpoint Behavior

**Status:** **PASS** (verified by implementation inspection, `MovifiHttpServerTest`, and `LocalNetworkGuardServerTest`)

All endpoints under `/api/v1` (`MovifiProtocolConstants.API_PREFIX`) enforce:
- Local-network peer address check via `LocalNetworkGuard.isLocalNetworkAddress(...)` (`403 FORBIDDEN_NETWORK` for non-local peers).
- Bearer session token authentication via `SessionTokenValidator` (`401 UNAUTHORIZED` for missing/invalid/revoked tokens).
- Strict resource ID regex validation via `SecurityTokens.isValidResourceId(...)` (`[a-zA-Z0-9_-]{8,64}`; `400 INVALID_MEDIA_ID` / `INVALID_ID` on malformed IDs).
- Zero filesystem path parameters; all resources resolve solely through `MediaCatalogProvider`.

| Method | Path | Behavior |
| :--- | :--- | :--- |
| `GET` | `/api/v1/health` | `200 OK` returning `ServerHealthDto` (uptime, `activeStreamCount`, device health snapshot) |
| `GET` | `/api/v1/library` | `200 OK` returning `LibraryResponseDto` filtered to `isAvailable == true` |
| `GET` | `/api/v1/media/{mediaId}/metadata` | `200 OK` returning `MediaMetadataResponseDto`, or `404 MEDIA_NOT_FOUND` |
| `HEAD` | `/api/v1/media/{mediaId}/stream` | `200 OK`, `206 Partial Content`, `400`, `416`, or `501` headers with empty body |
| `GET` | `/api/v1/media/{mediaId}/stream` | `200 OK` (full stream), `206 Partial Content` (byte slice), `400 INVALID_RANGE`, `416 RANGE_NOT_SATISFIABLE`, `403 SAF_PERMISSION_REVOKED`, `404`, or `501 RANDOM_ACCESS_UNSUPPORTED` |
| `HEAD` / `GET` | `/api/v1/media/{mediaId}/subtitles/{subtitleId}` | Streams linked external `.srt`/`.vtt`/`.ass`/`.ssa` files with `200`/`206`/`416` support |

---

## 5. HTTP Range Implementation

**Status:** **PASS**

- **64-bit offsets**: Uses `HttpByteRangeParser` (`Long`) supporting `bytes=start-end`, `bytes=start-`, and `bytes=-suffixLength` (clamping `end` to `totalLength - 1`).
- **Headers**: Sets `Accept-Ranges: bytes` (or `none` for non-seekable sources), `ETag`, `Cache-Control: no-store`, `Content-Type`, `Content-Length`, and `Content-Range: bytes <start>-<end>/<total>` on `206`.
- **Invalid/Empty Ranges**:
  - Malformed or multi-range syntax (`bytes=0-10,20-30`) returns `400 Bad Request` (`INVALID_RANGE`).
  - Out-of-bounds ranges, `bytes=-0`, or any `Range` on a `0`-byte file return `416 Range Not Satisfiable` with `Content-Range: bytes */<total>`.
  - `0`-byte files without `Range` return `200 OK` with `Content-Length: 0`.
- **Large-file verification**: `MovifiHttpServerTest` verifies `HEAD` and `GET` byte-range seeks on a synthetic 20 GiB (`21_474_836_480L` bytes) sparse `SeekableByteChannel` past 4 GiB (`4_294_967_296L + 1024L`) and at the 20 GiB tail, plus concurrent seeks across multiple offsets.

---

## 6. SAF Random-Access Implementation

**Status:** **PASS** (Robolectric + real `ParcelFileDescriptor` on temp files) / **NOT TESTED** (physical OEM Android SAF providers)

- `SafMediaSourceFactory` accepts only `content://` (`ContentResolver.SCHEME_CONTENT`) URIs and runs on `Dispatchers.IO`.
- Opens `contentResolver.openFileDescriptor(uri, "r")` and probes seekability using `FdSeekabilityProber.System` (`Os.lseek(fd, 0L, OsConstants.SEEK_CUR)`).
- **Seekable FDs**: Wraps `FileInputStream(pfd.fileDescriptor).channel` in `SeekableByteChannelMediaSource` using stateless positional `FileChannel.read(ByteBuffer, position)` (`pread`), allowing concurrent HTTP range requests without sharing a mutable file cursor. `close()` releases `FileChannel`, `FileInputStream`, and `ParcelFileDescriptor` once via `AtomicBoolean`.
- **Non-seekable FDs**: Closes the probe `ParcelFileDescriptor` immediately and falls back to `SequentialStreamMediaSource` (`isSeekable = false`, `Accept-Ranges: none`), serving un-ranged `GET` sequentially in bounded chunks and returning `501 Not Implemented` (`RANDOM_ACCESS_UNSUPPORTED`) for `Range` requests without loading the file into RAM.
- **Error mapping**: `SecurityException` → `PermissionDenied` (`403 SAF_PERMISSION_REVOKED`), `FileNotFoundException` → `NotFound` (`404`).

---

## 7. SAF Indexing and Room Integration

**Status:** **PASS** (Robolectric + in-memory `MobileDatabase` verified) / **PARTIAL** (real `MediaExtractor`/`MediaMetadataRetriever` device probing not run on physical hardware)

- `MainActivity` integrates `ActivityResultContracts.OpenDocumentTree()` → `MobileLibraryViewModel.onFolderPicked(uri)` → `SafMediaIndexer.indexSelectedFolder(uri)`.
- `AndroidSafPermissionStore` calls `takePersistableUriPermission` (`FLAG_GRANT_READ_URI_PERMISSION`) and queries `persistedUriPermissions`.
- `SafMediaIndexer` performs iterative cycle-safe BFS traversal using `DocumentsContract.buildChildDocumentsUriUsingTree` + `ContentResolver.query` on `Dispatchers.IO`, checking `ensureActive()` for cancellation and emitting `LibraryScanState` via `StateFlow`.
- Recognizes `video/*` MIME types and `.mkv`, `.mp4`, `.m4v`, `.mov`, `.ts`, `.m2ts`, `.mts`, `.webm`, `.avi`, `.flv`, `.wmv` extensions; links sidecar `.srt`/`.vtt`/`.ass`/`.ssa` subtitles.
- Prevents duplicates via deterministic URI-hashed `mediaId` (`vid_<sha256-24>`), Room `UNIQUE` index on `media_items.content_uri`, and single-flight `Mutex`; skips re-probing when size, timestamp, and tracks are unchanged.
- Skips inaccessible new entries, marks deleted/revoked items `isAvailable = false` (preserving `playback_history` foreign keys), and records `DiagnosticEventEntity` rows on permission revocation.
- `RoomMediaCatalogProvider` and `RoomSessionTokenValidator` bridge `MobileDatabase` DAOs to `MovifiHttpServer`.

---

## 8. Memory and Concurrency Guarantees

**Status:** **PASS**

- **Zero whole-file buffering**: `grep` across all `src/main` files confirms zero `readBytes()` calls and zero full-file `ByteArray` allocations.
- **Bounded streaming buffers**: `SeekableRangeContent` and `SequentialStreamContent` allocate at most one `ByteArray` of `ServerConfig.streamBufferSizeBytes` (default `256 KiB`, bounded `8 KiB..1 MiB`) per active stream. In `MovifiHttpServerTest`, 20 GiB slice streaming verified `maxSingleReadBytes <= 32 KiB` and `totalBytesRead` equal strictly to the requested slices.
- **Disconnect & cancellation cleanup**: `SeekableRangeContent` and `SequentialStreamContent` check `currentCoroutineContext().ensureActive()` per chunk and close `RandomAccessMediaSource` / `InputStream` inside `withContext(NonCancellable)` `finally` blocks. `MovifiHttpServerTest` verifies abrupt TCP socket disconnect resets `activeStreamCount` and open source count back to `0`.
- **Thread safety**: `MovifiHttpServer` guards lifecycle transitions with `Mutex` and runs engine operations on `Dispatchers.IO`; `SafMediaIndexer` serializes scans with `Mutex` on `Dispatchers.IO`.

---

## 9. Test Commands and Actual Verification Results

All commands below were executed **after the final audit fixes** and exited with code `0` (`BUILD SUCCESSFUL`):

| Command | Scope | Result |
| :--- | :--- | :--- |
| `JAVA_HOME=/usr/local/sdkman/candidates/java/21.0.13.0+2-ms GRADLE_USER_HOME=/tmp/gradle-home ANDROID_USER_HOME=/tmp/android-home ./gradlew :core:model:test :core:protocol:test :core:database:testDebugUnitTest :core:server:testDebugUnitTest :mobile:testDebugUnitTest :tv:testDebugUnitTest --offline --no-parallel --max-workers=1 -Dorg.gradle.jvmargs="-Xmx1536m -Dfile.encoding=UTF-8"` | All 6 module unit/Robolectric test suites | **PASS** — **42 tests, 0 skipped, 0 failures, 0 errors** (exit code 0) |
| `JAVA_HOME=/usr/local/sdkman/candidates/java/21.0.13.0+2-ms GRADLE_USER_HOME=/tmp/gradle-home ANDROID_USER_HOME=/tmp/android-home ./gradlew :mobile:assembleDebug --offline --no-parallel --max-workers=1 -Dorg.gradle.jvmargs="-Xmx1536m -Dfile.encoding=UTF-8"` | `:mobile` APK compilation & packaging | **PASS** (exit code 0) |
| `JAVA_HOME=/usr/local/sdkman/candidates/java/21.0.13.0+2-ms GRADLE_USER_HOME=/tmp/gradle-home ANDROID_USER_HOME=/tmp/android-home ./gradlew :tv:assembleDebug --offline --no-parallel --max-workers=1 -Dorg.gradle.jvmargs="-Xmx1536m -Dfile.encoding=UTF-8"` | `:tv` APK compilation & packaging | **PASS** (exit code 0) |
| `JAVA_HOME=/usr/local/sdkman/candidates/java/21.0.13.0+2-ms GRADLE_USER_HOME=/tmp/gradle-home ANDROID_USER_HOME=/tmp/android-home ./gradlew :core:server:lintDebug :mobile:lintDebug --offline --no-parallel --max-workers=1 -Dorg.gradle.jvmargs="-Xmx1536m -Dfile.encoding=UTF-8"` | Android Lint static analysis | **PASS** — 0 errors (exit code 0) |
| `:core:server:dependencies`, `:mobile:dependencies`, `:tv:dependencies` (`debugCompileClasspath`) | Module dependency boundaries | **PASS** (`:core:server` → `:core:model`, `:core:protocol`; `:tv` has no dependency on `:core:server`) |

### Per-Suite XML Test Report Breakdown

| Test Suite | Tests | Skipped | Failures | Errors |
| :--- | :---: | :---: | :---: | :---: |
| `com.movifi.core.model.ModelValidationTest` | 3 | 0 | 0 | 0 |
| `com.movifi.core.protocol.HttpByteRangeParserTest` | 6 | 0 | 0 | 0 |
| `com.movifi.core.protocol.SecurityAndWireTest` | 4 | 0 | 0 | 0 |
| `com.movifi.core.database.DatabaseTests` | 6 | 0 | 0 | 0 |
| `com.movifi.core.server.LocalNetworkGuardServerTest` | 1 | 0 | 0 | 0 |
| `com.movifi.core.server.MovifiHttpServerTest` | 11 | 0 | 0 | 0 |
| `com.movifi.core.server.SafRandomAccessMediaSourceTest` | 3 | 0 | 0 | 0 |
| `com.movifi.mobile.MobileSmokeTest` | 1 | 0 | 0 | 0 |
| `com.movifi.mobile.SafMediaIndexerTest` | 6 | 0 | 0 | 0 |
| `com.movifi.tv.TvSmokeTest` | 1 | 0 | 0 | 0 |
| **Total** | **42** | **0** | **0** | **0** |

---

## 10. Android Device Testing Still Required

**Status:** **NOT TESTED** (no Android emulator, `adb`, or physical device is available in this container)

1. End-to-end `OpenDocumentTree` folder selection, `takePersistableUriPermission` persistence across app restarts/reboots, and permission revocation via Android System Settings.
2. Real OEM SAF `DocumentsProvider` (`ExternalStorageProvider`, `MediaDocumentsProvider`, cloud providers) `ParcelFileDescriptor` seekability and sustained 20 GB+ `FileChannel.read(dst, pos)` throughput.
3. Real `AndroidMediaMetadataProber` (`MediaExtractor` / `MediaMetadataRetriever`) probing against 4K HEVC MKV/MP4/TS media files.
4. `StreamingForegroundService` survival under screen lock, Doze, `WakeLock`/`WifiLock` retention, and Android 13+ `POST_NOTIFICATIONS` / Android 14+ `FOREGROUND_SERVICE_MEDIA_PLAYBACK` runtime behavior.

---

## 11. Remaining Limitations

- **Plain HTTP on local hotspot/LAN**: TLS is not enabled for local-subnet HTTP streaming (consistent with Phase 0 architecture); traffic on the local Wi-Fi link relies on subnet isolation and Bearer tokens.
- **Pairing / token provisioning deferred to Phase 5**: `RoomSessionTokenValidator` validates SHA-256 token hashes against `paired_devices`, while `/api/v1/pair/*`, hotspot interface binding, and QR/PIN UI belong to later phases.
- **Non-seekable SAF providers**: Cloud/pipe providers without seekable FDs support sequential `GET` streaming (`Accept-Ranges: none`) and reject `Range` requests with `501 RANDOM_ACCESS_UNSUPPORTED`.
- **Container build environment**: Requires JDK 21 (`JAVA_HOME`), writable `GRADLE_USER_HOME` / `ANDROID_USER_HOME`, writable `~/.m2` (or `BypassSandbox`) for Robolectric jar locking, and `--no-parallel --max-workers=1 -Xmx1536m` to stay within container memory limits.

---

## 12. Git Status and Confirmation

- **Current `HEAD`**: `9f7d95493c28fc10d0478cbb4e75c72d8ddf192f` (`Complete Phase 1 architecture and verification`).
- **Modified tracked files (unstaged)**:
  - `core/database/src/main/kotlin/com/movifi/core/database/DatabaseMappers.kt`
  - `core/database/src/main/kotlin/com/movifi/core/database/mobile/MobileDaos.kt`
  - `core/protocol/src/main/kotlin/com/movifi/core/protocol/WireDtos.kt`
  - `gradle/libs.versions.toml`
  - `mobile/build.gradle.kts`
  - `mobile/src/main/AndroidManifest.xml`
  - `mobile/src/main/kotlin/com/movifi/mobile/MainActivity.kt`
  - `settings.gradle.kts`
- **Untracked Phase 2 files & directories**:
  - `core/server/`
  - `mobile/src/main/kotlin/com/movifi/mobile/MobileAppGraph.kt`
  - `mobile/src/main/kotlin/com/movifi/mobile/MobileLibraryViewModel.kt`
  - `mobile/src/main/kotlin/com/movifi/mobile/library/`
  - `mobile/src/main/kotlin/com/movifi/mobile/server/`
  - `mobile/src/test/kotlin/com/movifi/mobile/SafMediaIndexerTest.kt`
  - `PHASE2_FINAL_AUDIT.md`
- **Excluded / Ignored**: `local.properties`, `.gradle/`, `.kotlin/`, and `**/build/` are excluded via `.gitignore`.
- **Confirmation**: No `git add`, `git commit`, or `git push` was executed, and Phase 3 has not been started.
