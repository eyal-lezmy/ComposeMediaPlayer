@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package io.github.kdroidfilter.composemediaplayer.vlc

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.viewinterop.UIKitView
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.cValue
import kotlinx.cinterop.useContents
import platform.CoreGraphics.CGAffineTransformMakeScale
import platform.CoreGraphics.CGPointMake
import platform.CoreGraphics.CGRect
import platform.CoreGraphics.CGRectMake
import platform.UIKit.UIColor
import platform.UIKit.UIView

/**
 * Hosts [VlcKitVideoPlayerState.videoView]. The windowed and the fullscreen surface exist at the same
 * time while fullscreen is on; [active] says which of them holds the picture.
 */
@Composable
internal fun VlcKitSurface(
    state: VlcKitVideoPlayerState,
    contentScale: ContentScale,
    active: Boolean,
    modifier: Modifier,
) {
    // Read here so that a change recomposes the view: the crop depends on it.
    val aspectRatio = state.aspectRatio
    UIKitView(
        modifier = modifier,
        factory = { VlcHostView(state) },
        update = { host -> host.show(active, contentScale, aspectRatio) },
        onRelease = { host -> host.release() },
    )
}

private class VlcHostView(private val state: VlcKitVideoPlayerState) : UIView(frame = cValue<CGRect>()) {
    private var contentScale: ContentScale = ContentScale.Fit
    private var aspectRatio = 16f / 9f

    init {
        backgroundColor = UIColor.blackColor
        clipsToBounds = true
        userInteractionEnabled = false
    }

    fun show(active: Boolean, contentScale: ContentScale, aspectRatio: Float) {
        this.contentScale = contentScale
        this.aspectRatio = aspectRatio
        if (active && state.videoView.superview != this) addSubview(state.videoView)
        setNeedsLayout()
    }

    fun release() {
        if (state.videoView.superview == this) state.videoView.removeFromSuperview()
    }

    override fun layoutSubviews() {
        super.layoutSubviews()
        if (state.videoView.superview != this) return
        bounds.useContents {
            val width = size.width
            val height = size.height
            if (width <= 0 || height <= 0) return
            // libVLC fits the picture inside its view, so the view takes the picture's shape: larger
            // than this one to crop (it is clipped), scaled on one axis to stretch.
            val pictureWidth = when (contentScale) {
                ContentScale.Crop -> maxOf(width, height * aspectRatio)
                ContentScale.FillBounds -> minOf(width, height * aspectRatio)
                else -> width
            }
            val pictureHeight = when (contentScale) {
                ContentScale.Crop, ContentScale.FillBounds -> pictureWidth / aspectRatio
                else -> height
            }
            val stretch = contentScale == ContentScale.FillBounds
            // Not `frame`, which is undefined under a transform.
            state.videoView.setTransform(
                CGAffineTransformMakeScale(
                    if (stretch) width / pictureWidth else 1.0,
                    if (stretch) height / pictureHeight else 1.0,
                )
            )
            state.videoView.setBounds(CGRectMake(0.0, 0.0, pictureWidth, pictureHeight))
            state.videoView.setCenter(CGPointMake(width / 2, height / 2))
        }
    }
}
