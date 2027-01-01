package android.media.audiofx

/** The Fire TV app's "audio boost" setting. The Windows app does not offer it, so it is never opened. */
@Suppress("UNUSED_PARAMETER")
class LoudnessEnhancer(audioSession: Int) {
    var enabled = false
    fun setTargetGain(gainMillibels: Int): Unit = throw UnsupportedOperationException("not available on Windows")
    fun release() {}
}
