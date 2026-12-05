package com.movifi.core.player

import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import com.movifi.core.model.PlaybackBufferDurations

@UnstableApi
object MovifiLoadControlFactory {
    fun build(durations: PlaybackBufferDurations): LoadControl {
        val maxBufMs = durations.forwardBufferMs.toInt().coerceAtLeast(2_000)
        val initBufMs = durations.initialBufferMs.toInt().coerceIn(250, maxBufMs)
        val rebufferMs = durations.rebufferResumeMs.toInt().coerceIn(250, maxBufMs)
        val minBufMs = maxOf(initBufMs, rebufferMs, (maxBufMs / 2).coerceAtLeast(initBufMs))
            .coerceAtMost(maxBufMs)
        val backBufMs = durations.backBufferMs.toInt().coerceAtLeast(0)

        return DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                minBufMs,
                maxBufMs,
                initBufMs,
                rebufferMs
            )
            .setBackBuffer(backBufMs, /* retainBackBufferFromKeyframe = */ true)
            .build()
    }
}

@UnstableApi
object PlaybackErrorMapper {

    fun shouldFallbackToLibVlc(error: PlaybackException): Boolean {
        return when (error.errorCode) {
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED -> true
            else -> false
        }
    }

    fun formatMedia3Error(error: PlaybackException): String {
        val codeName = error.errorCodeName
        return when {
            shouldFallbackToLibVlc(error) ->
                "Hardware/Media3 decoder could not decode stream ($codeName): ${error.cause?.message ?: error.message}"
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                "Network connection interrupted while streaming from mobile server ($codeName)"
            error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
                "Server rejected media request ($codeName)"
            else -> "Playback error ($codeName): ${error.message ?: "Unknown error"}"
        }
    }
}
