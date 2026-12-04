# 5. Advanced Buffer Engine (`BufferCoordinator`) Algorithm

## 5.1 Overview & Single-Cache Ownership

The `:core:buffer` module implements `BufferCoordinator`, an independent, storage-backed streaming cache designed specifically for large 4K files (20 GB+) on memory- and storage-constrained Android TV 10 hardware.

### Core Budget & Defaults
| Parameter | Default Value | Configurable Range | Rationale |
| :--- | :--- | :--- | :--- |
| `maxDiskCacheBytes` | `2_684_354_560L` (2.5 GiB) | 512 MiB – 8 GiB | Fits comfortably on 8–16 GB Android TV flash while holding ~10–15 minutes of 4K HEVC (~25–35 Mbps). |
| `chunkSizeBytes` | `8_388_608` (8 MiB) | 2 MiB – 16 MiB | 20 GB = 2,560 chunks. Coarse enough to keep index tiny (~2,560 rows) and HTTP overhead <0.05%, fine enough for fast seek startup (<300 ms for first read slice). |
| `ramReadAheadBudgetBytes` | `25_165_824` (24 MiB) | 8 MiB – 64 MiB | Holds 3 chunks in RAM (current + next 2) so sequential `read()` calls hit memory without disk syscalls. Never allocates anywhere near 2.5 GB in RAM. |
| `backwardRetentionBytes` | `134_217_728L` (128 MiB) | 32 MiB – 512 MiB | Keeps ~16 chunks behind the playback cursor for instant 10s/30s/60s backward seeks without re-downloading. |
| `minSystemFreeSpaceBytes` | `536_870_912L` (512 MiB) | 256 MiB – 2 GiB | Safety floor via `StatFs`: effective cache cap shrinks dynamically if device storage gets tight. |
| `maxConcurrentDownloads` | `2` (adaptive `1..3`) | `1..4` | Pipelined Range requests saturate hotspot Wi-Fi without overwhelming mobile `FileChannel` or TCP congestion control. |

### Zero Duplicate Caching with Media3 & LibVLC
- **Media3 ExoPlayer** reads solely via `BufferCoordinatorDataSource` (`BaseDataSource`). Media3's `SimpleCache` / `CacheDataSource` is **never** instantiated. ExoPlayer's `DefaultLoadControl` is configured for a small demuxed-sample memory buffer (`minBufferMs = 15_000`, `maxBufferMs = 30_000`, `bufferForPlaybackMs = 2_000`, `bufferForPlaybackAfterRebufferMs = 4_000`).
- **LibVLC (Fallback)** reads from an internal `127.0.0.1` loopback HTTP Range server backed directly by the **same** `BufferCoordinator` instance. Switching engines preserves all 2.5 GB of cached chunks on disk.

---

## 5.2 Data Structures & Disk Layout

```text
<appCacheDir>/movifi_buffer/
  └── <serverId>_<mediaId>/
       ├── chunk_000000.bin        # Complete, CRC32-verified 8 MiB chunk
       ├── chunk_000001.bin
       ├── chunk_000042.part       # In-progress or interrupted download
       └── ...
```

### In-Memory Chunk State Table
Each `chunkIndex` in `0 until totalChunks` maintains a lightweight `ChunkEntry` (~64 bytes in RAM -> ~160 KB total for a 20 GB movie):
- `state`: `ABSENT | DOWNLOADING | COMPLETE | CORRUPT`
- `downloadedBytes: Int` (`0..chunkSizeBytes`)
- `crc32: Long?`
- `activeReaders: Int` (atomic pin count — **invariant: if `activeReaders > 0`, chunk cannot be evicted**)
- `lastReadEpochMs: Long`
- `consumedAtEpochMs: Long?` (non-null once playback cursor advances past `chunkEnd`)

### Small RAM Read-Ahead Ring Cache
- Bounded `LinkedHashMap<Long, ByteArray>` (capacity = `ramReadAheadBudgetBytes / chunkSizeBytes`, default 3 slots = 24 MiB).
- Evicts oldest RAM slot immediately when full (disk copy remains in `.bin` until disk eviction).
- Only populated for chunks near the active read cursor (`[cursorChunk, cursorChunk + 2]`). Random metadata reads (e.g., MKV Cues / MP4 `moov` atom at end of file) bypass RAM caching or use a tiny 256 KB scratch buffer so they don't thrash the sequential read-ahead window.

---

## 5.3 Read Path (`readAt(offset: Long, buffer: ByteArray, length: Int): Int`)

1. Validate `0 <= offset < totalFileBytes`. Return `-1` (EOF) if `offset >= totalFileBytes`.
2. Compute `chunkIndex = (offset / chunkSizeBytes).toInt()` and `inChunkOffset = (offset % chunkSizeBytes).toInt()`.
3. Update `playbackCursorBytes = max(playbackCursorBytes, offset)` (unless seek event explicitly resets cursor backward) and mark prior chunks `< cursorChunk` with `consumedAtEpochMs`.
4. **Pin chunk:** Atomically increment `chunk.activeReaders` in `try { ... } finally { decrement }`.
5. **Fast Path (RAM Hit):** If `chunkIndex` is in RAM read-ahead cache, copy slice and return immediately (`< 0.05 ms`).
6. **Disk Hit (`COMPLETE`):**
   - Open/reuse pooled read-only `FileChannel` for `chunk_<idx>.bin`.
   - Verify integrity: if `verifyOnFirstRead` hasn't run since startup, stream-verify CRC32 against stored `CacheIndex` CRC32. On mismatch -> mark `CORRUPT`, delete file, fall through to Step 7.
   - Read requested bytes (`min(length, expectedChunkBytes - inChunkOffset)`). If this chunk is `cursorChunk` or `cursorChunk + 1`, promote into RAM read-ahead slot asynchronously.
7. **Cache Miss (`ABSENT` or `DOWNLOADING` or `PARTIAL`):**
   - Notify prefetch scheduler with **urgent priority** for `chunkIndex` (cancelling low-priority distant prefetch if worker pool is saturated).
   - **Streaming Read-Through Optimization:** If `chunkIndex` is currently `DOWNLOADING` sequentially, wait on a `CompletableDeferred` / `ChunkProgressSignal` until `downloadedBytes >= inChunkOffset + 1` (not necessarily waiting for all 8 MB to finish!). This reduces seek latency from ~1–2 seconds to **first-packet latency (~50–150 ms)** while still committing the full 8 MB chunk cleanly to disk.
   - If the `readAt` caller coroutine is cancelled (e.g., user scrubbed timeline again), throw `CancellationException` immediately and unpin `activeReaders`.

---

## 5.4 Playback-Aware Prefetch & Dynamic Speed Estimation

### Dynamic Bandwidth Estimator (EWMA)
On every completed 64 KB network read from `ChunkFetcher`:
- Measure `instantBps = bytesRead / elapsedSeconds`.
- Update Exponentially Weighted Moving Average:
  $$\text{ewmaBps}_t = \alpha \cdot \text{instantBps} + (1 - \alpha) \cdot \text{ewmaBps}_{t-1}$$
  with $\alpha = 0.25$ during steady state, $\alpha = 0.5$ after a network stall or reconnect so recovery adapts quickly.

### Prefetch Horizon Calculation
The player reports `PlaybackMetrics(positionMs, durationMs, playbackSpeed, mediaBitrateBps, isSeeking)`:
- Effective consumption rate: $R_{\text{play}} = \text{mediaBitrateBps} \times \text{playbackSpeed}$ (fallback estimate: `totalFileBytes * 8 / durationSec` if VBR track bitrate unavailable).
- Target forward prefetch bytes $H_{\text{target}}$:
  $$H_{\text{target}} = \min\Big(\text{maxDiskCacheBytes} - \text{backwardRetentionBytes},\; \max(64\text{ MiB},\; 30\text{ s} \times \frac{R_{\text{play}}}{8})\Big)$$
  When network throughput $\text{ewmaBps} > 1.5 \times R_{\text{play}}$, prefetch greedily fills up to the safe forward budget (`maxDiskCacheBytes - backwardRetentionBytes`, ~2.37 GiB) so future hotspot interference cannot interrupt playback!
- **Container Header/Index Priority:** On movie open (before normal sequential prefetch), if the player probes the start (`chunk 0`) and end of the file (`chunk totalChunks-1`, where MP4 `moov` or MKV `Cues` often live), those requested chunks execute immediately at urgent priority without triggering a massive prefetch wave at the end of the file.

---

## 5.5 Eviction Policy (Consumed-First + Backward Retention + Pin Protection)

Before allocating disk space for a new `8 MiB` chunk, `BufferCoordinator` checks:
$$\text{effectiveCap} = \min(\text{maxDiskCacheBytes},\; \text{currentDiskUsed} + \text{availableSystemBytes} - \text{minSystemFreeSpaceBytes})$$

If `currentDiskUsed + chunkSizeBytes > effectiveCap`, run `evictToMakeRoom(neededBytes)`:

1. **Hard Exclusion Rules (Never Evict):**
   - Any chunk with `activeReaders > 0` (currently pinned by Media3/LibVLC).
   - Any chunk in `DOWNLOADING` state.
   - The current playback chunk `cursorChunk` and immediate ahead window `[cursorChunk, cursorChunk + 2]`.
2. **Eviction Priority Tiers (Lowest Value First):**
   - **Tier 1 (Expired Consumed Chunks):** Chunks behind the backward-seek retention boundary (`byteEnd < playbackCursorBytes - backwardRetentionBytes`), ordered oldest `consumedAtEpochMs` first (furthest behind cursor).
   - **Tier 2 (Distant Stale Chunks from Other Movies / Old Seeks):** Chunks belonging to inactive `cacheKey` sessions or orphaned seeks far outside `[cursorChunk - retentionChunks, cursorChunk + horizonChunks]`, ordered by oldest `lastReadEpochMs`.
   - **Tier 3 (Backward-Retention Window under Pressure):** Only if Tier 1 & Tier 2 cannot free enough space (e.g., low storage event), evict chunks inside the backward retention window ordered furthest behind `cursorChunk` first.
   - **Tier 4 (Farthest Ahead Prefetch):** Only if `effectiveCap` shrank dynamically due to TV low storage; trim farthest-ahead chunks so active playback doesn't choke.
3. If no evictable chunk exists (all remaining bytes are pinned), suspend download gracefully with `BufferState.STORAGE_EXHAUSTED` diagnostic event rather than deleting pinned data or crashing.

---

## 5.6 Integrity Checking & Interrupted-Download Recovery

1. **Incremental Write & Checksum:**
   - Downloader writes network buffers into `chunk_<idx>.part` using `FileChannel` and updates an in-progress `CRC32` (or computes `CRC32` on completion).
   - On reaching `expectedBytes`, `channel.force(true)` (or flush), compute/verify `CRC32`, atomically rename `chunk_<idx>.part` -> `chunk_<idx>.bin`, and commit `COMPLETE` + `crc32` to `CacheIndexStore` (Room).
2. **Interrupted-Download Recovery:**
   - If Wi-Fi drops at `4,500,000` bytes of an 8 MB chunk:
     - `.part` file retains `4,500,000` bytes on disk; `CacheIndex` records `PARTIAL`, `downloadedBytes = 4_500_000`.
     - On reconnect (or app restart), downloader verifies `file.length() >= downloadedBytes`, truncates any trailing uncommitted garbage beyond `downloadedBytes`, and sends `Range: bytes=<chunkStart + downloadedBytes>-<chunkEnd>`.
     - Upon finishing remaining bytes, `CRC32` is computed across the full 8 MB `.bin` file before marking `COMPLETE`.
3. **Corruption Detection & Self-Healing:**
   - If startup reconciliation finds a missing `.bin` file, mismatched file size, or failed `CRC32` on read:
     - Chunk is immediately marked `CORRUPT`, deleted from disk, evicted from RAM ring buffer, and re-queued at urgent priority if near the playback cursor.
     - Diagnostic counter `corruptChunksRecovered` increments for the Cache Dashboard.
4. **Source File Mutated (`ETag` Mismatch):**
   - On session start (`HEAD /stream`), if the server's `ETag` differs from `cache_sessions.etag`, all cached chunks for that `cacheKey` are purged cleanly before playback begins.
