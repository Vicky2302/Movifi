package com.movifi.core.player

import android.view.ViewGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.movifi.core.model.AspectRatioMode
import com.movifi.core.model.PlayerEngineType
import org.videolan.libvlc.util.VLCVideoLayout

/**
 * Renders the active Media3 [PlayerView] or LibVLC [VLCVideoLayout] inside Compose while
 * mapping [AspectRatioMode] cleanly without instantiating built-in player controls.
 */
@UnstableApi
@Composable
fun MovifiPlayerSurface(
    controller: MovifiPlayerController,
    activeEngine: PlayerEngineType,
    aspectRatioMode: AspectRatioMode,
    modifier: Modifier = Modifier
) {
    DisposableEffect(controller) {
        onDispose {
            controller.attachMedia3View(null)
            controller.attachLibVlcLayout(null)
        }
    }

    Box(modifier = modifier.fillMaxSize().background(Color.Black)) {
        if (activeEngine == PlayerEngineType.LIBVLC) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    VLCVideoLayout(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        controller.attachLibVlcLayout(this)
                    }
                },
                update = { layout ->
                    controller.attachLibVlcLayout(layout)
                }
            )
        } else {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        useController = false
                        setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        controller.attachMedia3View(this)
                    }
                },
                update = { view ->
                    view.resizeMode = when (aspectRatioMode) {
                        AspectRatioMode.FIT, AspectRatioMode.ORIGINAL -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                        AspectRatioMode.FILL -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                        AspectRatioMode.ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                    }
                    controller.attachMedia3View(view)
                }
            )
        }
    }
}
