# 4. Network Protocol & Security Design

## 4.1 Discovery Protocol (Dual-Layer)

Because mobile hotspots across Android OEMs occasionally block or throttle mDNS multicast (`224.0.0.251:5353`), Movifi runs **two complementary discovery channels** simultaneously:

1. **Android NSD (mDNS):**
   - Service type: `_movifi._tcp.`
   - TXT attributes: `ver=1`, `serverId=<uuid>`, `name=<deviceName>`, `httpPort=<port>`.
2. **UDP Subnet Discovery Beacon (Hotspot Fallback):**
   - TV broadcasts `MOVIFI_DISCOVER_V1` (JSON with `tvDeviceId`, `tvName`, `nonce`) to `255.255.255.255:47890` and the directed subnet broadcast (e.g., `192.168.43.255:47890`).
   - Mobile listens on UDP `47890` (bound only to active private/hotspot interfaces) and replies unicast with `MOVIFI_ANNOUNCE_V1` containing `serverId`, `serverName`, `hostIp`, `httpPort`, `pairingRequired`.
3. **Manual IP:Port Entry:** Always available as zero-dependency fallback on TV.

---

## 4.2 Pairing & Authentication Protocol

All media, library, and remote-control endpoints require an authenticated session. Public/WAN interfaces are rejected.

### Pairing Modes (Camera-Optional for Android TV)
1. **PIN Pairing (TV -> Mobile):**
   - Mobile generates a cryptographically random 6-digit one-time PIN (valid for 120 seconds, max 5 failed attempts with exponential lockout) and displays it alongside a QR payload.
   - TV selects discovered Mobile server, user enters the 6-digit PIN via TV remote (or Mobile remote once paired).
2. **QR Pairing (Mobile Camera -> TV Screen):**
   - TV opens a temporary local pairing listener on an ephemeral port and renders a QR code containing `movifi://pair?tvIp=<ip>&tvPort=<port>&challenge=<nonce>&tvId=<uuid>&tvName=<name>`.
   - Mobile scans the QR code, verifies the TV is on the same private subnet, and POSTs a signed pairing invitation directly to the TV's local listener (or displays the matching PIN).

### Pairing Exchange (`/api/v1/pair/*`)
- `POST /api/v1/pair/request` (unauthenticated, rate-limited, local-subnet-only):
  - Request: `{ "deviceId": "...", "deviceName": "...", "pin": "482910" }`
  - Server verifies PIN constant-time, generates a **256-bit CSPRNG session token** (`SecureRandom` -> Base64URL), stores `SHA-256(token)` in `paired_devices`, and returns:
  - Response `200 OK`: `{ "serverId": "...", "serverName": "...", "sessionToken": "<256-bit-token>", "wsPath": "/ws/control" }`
- `POST /api/v1/pair/revoke` (authenticated):
  - Marks token revoked, closes active WebSocket & HTTP streams for that `deviceId`.

---

## 4.3 Security Controls

1. **Private Network Interface & Source IP Guard:**
   - Every incoming HTTP and WebSocket connection checks `call.request.local.remoteHost` (socket peer address) against RFC1918 / RFC6598 / link-local ranges (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, `169.254.0.0/16`, `127.0.0.1` for tests). Any non-local peer receives `403 Forbidden`.
   - Ktor binds specifically to detected hotspot/Wi-Fi IPv4 addresses when available rather than exposing WAN/cellular `rmnet` interfaces.
2. **Bearer Token Verification:**
   - All non-pairing endpoints require `Authorization: Bearer <sessionToken>`.
   - Token lookup compares `SHA-256(presentedToken)` in constant time (`MessageDigest.isEqual`) against non-revoked rows in `paired_devices`.
3. **Strict Request Validation & Path Safety:**
   - `mediaId` and `subtitleId` are validated against `[a-zA-Z0-9_-]{8,64}` and resolved **only** through Room `media_items` / `external_subtitles` SAF URIs. Filesystem paths are never accepted from HTTP clients (eliminating path traversal).
4. **No Arbitrary Command Execution:**
   - WebSocket commands use a closed sealed enum (`RemoteCommand`) validated via strict JSON schema (`ignoreUnknownKeys = false` on command envelope). Zero shell or OS-command execution exists.

---

## 4.4 HTTP Streaming & Metadata API

### Endpoints
| Method | Path | Purpose |
| :--- | :--- | :--- |
| `GET` | `/api/v1/health` | Authenticated server health (uptime, active sessions, thermal/battery summary) |
| `GET` | `/api/v1/library` | List available movies + metadata + track summaries |
| `GET` | `/api/v1/media/{mediaId}/metadata` | Detailed tracks, compatibility probe info, and linked external subtitles |
| `HEAD` | `/api/v1/media/{mediaId}/stream` | Returns `Content-Length`, `Accept-Ranges: bytes`, `ETag`, `Content-Type` without body |
| `GET` | `/api/v1/media/{mediaId}/stream` | Full or `206 Partial Content` byte-range stream |
| `GET` | `/api/v1/media/{mediaId}/subtitles/{subtitleId}` | Streams external subtitle file (`.srt`, `.vtt`, `.ass`) |

### HTTP Byte-Range Specification (64-bit `Long` Safe)

All offsets and lengths use signed 64-bit `Long` (supporting files up to `Long.MAX_VALUE`, far beyond 20 GB).

1. **Headers Always Returned on `HEAD` and `GET`:**
   - `Accept-Ranges: bytes`
   - `ETag: "<etag>"`
   - `Content-Type: <media.mimeType>` (e.g., `video/x-matroska`)
   - `Cache-Control: no-store` (prevents intermediate proxies from interfering; TV's `BufferCoordinator` manages caching)
2. **No `Range` Header (`GET`):**
   - Status: `200 OK`
   - `Content-Length: <fileSizeBytes>`
   - Streams `[0, fileSizeBytes - 1]`.
3. **Valid `Range` Header (`bytes=<start>-<end>`, `bytes=<start>-`, `bytes=-<suffix>`):**
   - Parsed strictly into `LongRange(start, endInclusive)` clamped to `fileSizeBytes - 1`.
   - Status: `206 Partial Content`
   - `Content-Range: bytes <start>-<end>/<fileSizeBytes>`
   - `Content-Length: <end - start + 1>`
   - Streams exact byte slice using concurrent stateless `FileChannel.read(byteBuffer, position)` in 256 KB reusable pooled buffers (`ByteBuffer.allocateDirect` or heap array pool—never loading full chunks into heap).
4. **Invalid or Unsatisfiable `Range` Header:**
   - Examples: `start >= fileSizeBytes`, `start > end`, malformed syntax, negative suffix `bytes=-0`.
   - Note: Multi-range requests (`bytes=0-100,200-300`) are either rejected cleanly or served per RFC 9110; for Movifi's single-range chunk fetcher, invalid syntax returns `400 Bad Request` and out-of-bounds range returns:
   - Status: `416 Range Not Satisfiable`
   - `Content-Range: bytes */<fileSizeBytes>`
5. **Client Disconnection & Concurrency:**
   - Each HTTP stream opens or borrows a thread-safe reference-counted `RandomAccessMediaSource` backed by `ParcelFileDescriptor` + `FileChannel`.
   - Because `FileChannel.read(dst, position)` does not mutate shared channel position, 2–4 concurrent TV chunk downloads + random seek probes run simultaneously without locking or file-cursor corruption.
   - If the TV closes the socket mid-transfer (e.g., user seeks), Ktor cancels the writer coroutine cleanly and decrements the `FileChannel` reference count.

---

## 4.5 WebSocket Remote Control & Telemetry (`/ws/control`)

Authentication: `Authorization: Bearer <sessionToken>` during WebSocket upgrade handshake.

### Message Envelope
```json
{
  "type": "COMMAND | TELEMETRY | ACK | ERROR",
  "messageId": "uuid",
  "timestampMs": 1764839782000,
  "payload": { ... }
}
```

### Mobile -> TV Commands (`RemoteCommand`)
- **Playback:** `Play`, `Pause`, `TogglePlayPause`, `SeekTo(positionMs)`, `SeekRelative(deltaMs)`, `SetSeekInterval(intervalMs)`, `SetPlaybackSpeed(speed)`, `Restart`, `Stop`, `LoadMedia(mediaId, startPositionMs)`
- **Audio:** `SetPlayerVolume(volume0To1)`, `AdjustSystemVolume(direction)` *(only effective when `!isVolumeFixed`)*, `SetMuted(muted)`, `SelectAudioTrack(trackId)`, `SetAudioDelay(delayMs)`, `SetAudioPassthrough(enabled, allowedEncodings)`
- **Subtitles:** `SetSubtitlesEnabled(enabled)`, `SelectSubtitleTrack(trackId)`, `SetSubtitleStyle(sizeSp, colorArgb, bottomFraction)`, `SetSubtitleDelay(delayMs)`
- **Navigation (Scoped to Movifi TV App):** `DpadUp`, `DpadDown`, `DpadLeft`, `DpadRight`, `DpadSelect`, `NavigateBack`, `NavigateScreen(route)`, `SendTextInput(fieldId, text)`, `DisconnectSession`

### TV -> Mobile Telemetry (`TvTelemetrySnapshot`, pushed every 500 ms during playback or on state change)
- `playbackState` (`IDLE`, `BUFFERING`, `PLAYING`, `PAUSED`, `ENDED`, `ERROR`)
- `activeEngine` (`MEDIA3`, `LIBVLC`)
- `compatibilityClassification` (`DIRECT_PLAYBACK`, `ALTERNATIVE_ENGINE_REQUIRED`, `TRANSCODING_REQUIRED`, `UNSUPPORTED`)
- `positionMs`, `durationMs`, `playbackSpeed`
- `playerVolume`, `isMuted`, `systemVolumePercent`, `isSystemVolumeFixed`
- `availableAudioTracks`, `activeAudioTrackId`, `audioDelayMs`, `passthroughActive`
- `availableSubtitleTracks`, `activeSubtitleTrackId`, `subtitlesEnabled`, `subtitleDelayMs`, `subtitleStyle`
- `bufferSnapshot`: `diskUsedBytes`, `diskBudgetBytes`, `ramUsedBytes`, `bufferedAheadMs`, `downloadSpeedBps`, `activeChunkIndex`, `cachedChunkCount`

### Connection Recovery
- Heartbeat `PING`/`PONG` every 5 seconds; 15-second timeout triggers client transition to `RECONNECTING`.
- Exponential backoff reconnect (`500 ms -> 1s -> 2s -> 4s -> max 10s`).
- On reconnect, TV immediately pushes full `TvTelemetrySnapshot` so Mobile Remote UI syncs without stale state.
