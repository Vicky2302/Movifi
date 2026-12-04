# 3. Database Schema Design (Room)

Movifi separates persistence into two independent Room databases (`MobileDatabase` and `TvDatabase`) inside `:core:database`, sharing immutable domain enums and value types from `:core:model`.

---

## 3.1 Entity-Relationship Overview

```mermaid
erDiagram
    %% Mobile Database
    MOBILE_MEDIA_ITEM ||--o{ MOBILE_MEDIA_TRACK : has
    MOBILE_MEDIA_ITEM ||--o{ MOBILE_EXTERNAL_SUBTITLE : has
    MOBILE_MEDIA_ITEM ||--o{ MOBILE_PLAYBACK_HISTORY : tracks
    MOBILE_PAIRED_DEVICE ||--o{ MOBILE_STREAM_SESSION : initiates

    %% TV Database
    TV_PAIRED_SERVER ||--o{ TV_RESUME_STATE : stores
    TV_PAIRED_SERVER ||--o{ TV_CACHE_SESSION : owns
    TV_CACHE_SESSION ||--o{ TV_CACHE_CHUNK : contains
```

---

## 3.2 Mobile Database (`MobileDatabase`, version = 1)

### Table 1: `media_items`
Stores indexed videos selected via SAF. Original files are never copied or mutated.

| Column | SQL Type | Constraints | Notes |
| :--- | :--- | :--- | :--- |
| `media_id` | `TEXT` | `PRIMARY KEY` | Stable UUID or SHA-256 of canonical SAF URI |
| `content_uri` | `TEXT` | `NOT NULL UNIQUE` | Persisted SAF `content://` URI |
| `display_name` | `TEXT` | `NOT NULL` | File name (e.g., `Movie.2024.2160p.HEVC.mkv`) |
| `title` | `TEXT` | `NOT NULL` | Cleaned display title |
| `file_size_bytes` | `INTEGER` | `NOT NULL` | 64-bit `Long` (supports 20 GB+) |
| `mime_type` | `TEXT` | `NOT NULL` | e.g. `video/x-matroska`, `video/mp4` |
| `container_format` | `TEXT` | `NOT NULL` | `MKV`, `MP4`, `TS`, `WEBM`, `AVI`, `UNKNOWN` |
| `duration_ms` | `INTEGER` | `NOT NULL` | Total duration in milliseconds |
| `last_modified_epoch_ms` | `INTEGER` | `NOT NULL` | Used for `ETag` & cache invalidation |
| `etag` | `TEXT` | `NOT NULL` | `"${mediaId}-${fileSizeBytes}-${lastModified}"` |
| `added_at_epoch_ms` | `INTEGER` | `NOT NULL` | Timestamp added to library |
| `is_available` | `INTEGER` | `NOT NULL` | `1` if SAF URI still readable, `0` if missing/revoked |

### Table 2: `media_tracks`
Stores probed video, audio, and embedded subtitle tracks for compatibility inspection.

| Column | SQL Type | Constraints | Notes |
| :--- | :--- | :--- | :--- |
| `track_id` | `TEXT` | `PRIMARY KEY` | `"${mediaId}:${trackType}:${trackIndex}"` |
| `media_id` | `TEXT` | `NOT NULL REFERENCES media_items(media_id) ON DELETE CASCADE` | Indexed |
| `track_index` | `INTEGER` | `NOT NULL` | Extractor/demuxer track index |
| `track_type` | `TEXT` | `NOT NULL` | `VIDEO`, `AUDIO`, `SUBTITLE` |
| `codec` | `TEXT` | `NOT NULL` | `HEVC`, `AVC`, `EAC3`, `AAC`, `DTS`, `SRT`, `ASS`, `PGS`, etc. |
| `mime_type` | `TEXT` | `NOT NULL` | Platform MIME e.g. `video/hevc`, `audio/eac3` |
| `language` | `TEXT` | `NULL` | ISO-639-2/BCP-47 tag (`eng`, `spa`, `jpn`) |
| `label` | `TEXT` | `NULL` | Human-readable track title |
| `width` | `INTEGER` | `NULL` | Video only (`3840`) |
| `height` | `INTEGER` | `NULL` | Video only (`2160`) |
| `frame_rate` | `REAL` | `NULL` | Video only (`23.976`) |
| `profile` | `INTEGER` | `NULL` | Codec profile constant |
| `level` | `INTEGER` | `NULL` | Codec level constant |
| `bit_depth` | `INTEGER` | `NULL` | `8` or `10` |
| `hdr_format` | `TEXT` | `NULL` | `SDR`, `HDR10`, `HLG`, `DOLBY_VISION` |
| `channel_count` | `INTEGER` | `NULL` | Audio only (`2`, `6`, `8`) |
| `sample_rate_hz` | `INTEGER` | `NULL` | Audio only (`48000`) |
| `bitrate_bps` | `INTEGER` | `NULL` | Track or average bitrate |
| `is_default` | `INTEGER` | `NOT NULL` | `1`/`0` |

### Table 3: `external_subtitles`
Stores user-linked sidecar subtitle URIs (`.srt`, `.vtt`, `.ass`, `.ssa`).

| Column | SQL Type | Constraints | Notes |
| :--- | :--- | :--- | :--- |
| `subtitle_id` | `TEXT` | `PRIMARY KEY` | UUID |
| `media_id` | `TEXT` | `NOT NULL REFERENCES media_items(media_id) ON DELETE CASCADE` | Indexed |
| `content_uri` | `TEXT` | `NOT NULL` | Persisted SAF URI for subtitle file |
| `file_name` | `TEXT` | `NOT NULL` | Original file name |
| `format` | `TEXT` | `NOT NULL` | `SRT`, `VTT`, `ASS`, `SSA` |
| `language` | `TEXT` | `NULL` | Inferred or user-tagged language |
| `file_size_bytes` | `INTEGER` | `NOT NULL` | File size |

### Table 4: `playback_history`
Tracks recently watched movies and last-known positions across sessions.

| Column | SQL Type | Constraints | Notes |
| :--- | :--- | :--- | :--- |
| `media_id` | `TEXT` | `PRIMARY KEY REFERENCES media_items(media_id) ON DELETE CASCADE` | One latest summary row per movie |
| `last_position_ms` | `INTEGER` | `NOT NULL` | Last reported TV playback position |
| `duration_ms` | `INTEGER` | `NOT NULL` | Movie duration |
| `completed` | `INTEGER` | `NOT NULL` | `1` if >= 95% watched |
| `last_watched_epoch_ms` | `INTEGER` | `NOT NULL` | Sorted descending for "Recently Watched" |
| `last_device_id` | `TEXT` | `NULL` | Paired TV device ID |

### Table 5: `paired_devices`
Stores trusted paired TV devices and active session tokens.

| Column | SQL Type | Constraints | Notes |
| :--- | :--- | :--- | :--- |
| `device_id` | `TEXT` | `PRIMARY KEY` | TV persistent installation UUID |
| `device_name` | `TEXT` | `NOT NULL` | e.g., `Living Room Android TV` |
| `session_token_hash` | `TEXT` | `NOT NULL` | SHA-256 hash of 256-bit session token |
| `paired_at_epoch_ms` | `INTEGER` | `NOT NULL` | Creation timestamp |
| `last_seen_epoch_ms` | `INTEGER` | `NOT NULL` | Last authenticated request/heartbeat |
| `is_revoked` | `INTEGER` | `NOT NULL` | `1` if user disconnected/revoked access |

### Table 6: `diagnostic_events`
Bounded ring-log (auto-pruned to latest 1,000 rows) for connection, range error, and thermal events.

| Column | SQL Type | Constraints | Notes |
| :--- | :--- | :--- | :--- |
| `event_id` | `INTEGER` | `PRIMARY KEY AUTOINCREMENT` | |
| `timestamp_epoch_ms` | `INTEGER` | `NOT NULL` | Indexed |
| `severity` | `TEXT` | `NOT NULL` | `INFO`, `WARN`, `ERROR` |
| `category` | `TEXT` | `NOT NULL` | `HTTP_RANGE`, `HOTSPOT`, `THERMAL`, `AUTH`, `WS` |
| `message` | `TEXT` | `NOT NULL` | Diagnostic summary |

---

## 3.3 TV Database (`TvDatabase`, version = 1)

### Table 1: `paired_servers`
Stores paired Mobile media servers for fast reconnection.

| Column | SQL Type | Constraints | Notes |
| :--- | :--- | :--- | :--- |
| `server_id` | `TEXT` | `PRIMARY KEY` | Mobile installation UUID |
| `server_name` | `TEXT` | `NOT NULL` | Mobile device model/label |
| `last_host_ip` | `TEXT` | `NOT NULL` | Last known hotspot IPv4 |
| `last_port` | `INTEGER` | `NOT NULL` | Last known Ktor port |
| `session_token` | `TEXT` | `NOT NULL` | Encrypted/stored Bearer token (Android Keystore encrypted or app-private DB) |
| `paired_at_epoch_ms` | `INTEGER` | `NOT NULL` | |
| `last_connected_epoch_ms` | `INTEGER` | `NOT NULL` | |

### Table 2: `cache_sessions`
Maps a remote `media_id` + `etag` to a local disk cache directory inside `BufferCoordinator`.

| Column | SQL Type | Constraints | Notes |
| :--- | :--- | :--- | :--- |
| `cache_key` | `TEXT` | `PRIMARY KEY` | `"${serverId}:${mediaId}"` |
| `server_id` | `TEXT` | `NOT NULL` | |
| `media_id` | `TEXT` | `NOT NULL` | |
| `etag` | `TEXT` | `NOT NULL` | Invalidates cached chunks if source file changes |
| `total_file_bytes` | `INTEGER` | `NOT NULL` | 64-bit file length |
| `chunk_size_bytes` | `INTEGER` | `NOT NULL` | Default `8_388_608` (8 MB) |
| `total_chunks` | `INTEGER` | `NOT NULL` | `ceil(totalFileBytes / chunkSizeBytes)` |
| `last_accessed_epoch_ms` | `INTEGER` | `NOT NULL` | Used for cross-movie LRU eviction |

### Table 3: `cache_chunks`
Persistent index of every cached or partial 8 MB chunk on disk, enabling instant resume after app restart and corruption detection.

| Column | SQL Type | Constraints | Notes |
| :--- | :--- | :--- | :--- |
| `chunk_pk` | `TEXT` | `PRIMARY KEY` | `"${cacheKey}:${chunkIndex}"` |
| `cache_key` | `TEXT` | `NOT NULL REFERENCES cache_sessions(cache_key) ON DELETE CASCADE` | Indexed |
| `chunk_index` | `INTEGER` | `NOT NULL` | `0 .. totalChunks-1` |
| `byte_offset` | `INTEGER` | `NOT NULL` | `chunkIndex * chunkSizeBytes` (64-bit `Long`) |
| `expected_bytes` | `INTEGER` | `NOT NULL` | `chunkSizeBytes` (or smaller for final chunk) |
| `downloaded_bytes` | `INTEGER` | `NOT NULL` | Bytes committed on disk so far |
| `state` | `TEXT` | `NOT NULL` | `PARTIAL`, `COMPLETE`, `CORRUPT` |
| `crc32` | `INTEGER` | `NULL` | 32-bit CRC computed on chunk completion; verified on read |
| `last_read_epoch_ms` | `INTEGER` | `NOT NULL` | Updated when player reads this chunk |
| `consumed_at_epoch_ms` | `INTEGER` | `NULL` | Timestamp playback cursor moved past this chunk |

**Indices on `cache_chunks`:**
- `UNIQUE INDEX idx_cache_chunks_session_idx ON cache_chunks(cache_key, chunk_index)`
- `INDEX idx_cache_chunks_eviction ON cache_chunks(state, consumed_at_epoch_ms, last_read_epoch_ms)`

### Table 4: `resume_states`
Stores exact playback position, selected tracks, and user subtitle/audio adjustments per movie.

| Column | SQL Type | Constraints | Notes |
| :--- | :--- | :--- | :--- |
| `media_id` | `TEXT` | `PRIMARY KEY` | |
| `server_id` | `TEXT` | `NOT NULL` | |
| `position_ms` | `INTEGER` | `NOT NULL` | Resume timestamp |
| `duration_ms` | `INTEGER` | `NOT NULL` | |
| `playback_speed` | `REAL` | `NOT NULL` | Default `1.0f` |
| `preferred_audio_track_id` | `TEXT` | `NULL` | Selected audio track ID |
| `preferred_subtitle_track_id` | `TEXT` | `NULL` | Selected embedded or external subtitle ID (`"OFF"` if disabled) |
| `audio_delay_ms` | `INTEGER` | `NOT NULL` | Default `0` |
| `subtitle_delay_ms` | `INTEGER` | `NOT NULL` | Default `0` |
| `aspect_ratio_mode` | `TEXT` | `NOT NULL` | `FIT`, `FILL`, `ZOOM`, `ORIGINAL` |
| `preferred_engine` | `TEXT` | `NOT NULL` | `AUTO`, `MEDIA3`, `LIBVLC` |
| `updated_at_epoch_ms` | `INTEGER` | `NOT NULL` | |
