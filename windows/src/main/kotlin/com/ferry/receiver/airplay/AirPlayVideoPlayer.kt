package com.ferry.receiver.airplay

import android.content.Context
import android.view.Surface

/**
 * Windows version: does nothing, and is never asked to.
 *
 * On the TV this plays a video from its web address when an app hands one over instead of mirroring.
 * The Windows app only mirrors: it runs with `forceScreenMirroring`, which tells the iPhone not to
 * offer that route. It exists because the shared AirPlayReceiver refers to it.
 */
@Suppress("UNUSED_PARAMETER")
class AirPlayVideoPlayer(context: Context, surfaceProvider: () -> Surface?, onEnded: () -> Unit = {}) {
    fun play(url: String, startPositionFraction: Double) {}
    fun setRate(rate: Float) {}
    fun scrub(positionSec: Double) {}
    fun info(): PlaybackInfo? = null
    fun release() {}
}
