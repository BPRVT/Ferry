package com.ferry.windows

import android.view.Surface
import com.ferry.receiver.util.Logger
import org.bytedeco.ffmpeg.avutil.AVFrame
import org.bytedeco.ffmpeg.global.avutil.AVCOL_RANGE_JPEG
import org.bytedeco.ffmpeg.global.avutil.AVCOL_SPC_BT470BG
import org.bytedeco.ffmpeg.global.avutil.AVCOL_SPC_SMPTE170M
import org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_BGR0
import org.bytedeco.ffmpeg.global.avutil.av_frame_alloc
import org.bytedeco.ffmpeg.global.avutil.AV_FRAME_CROP_UNALIGNED
import org.bytedeco.ffmpeg.global.avutil.av_frame_apply_cropping
import org.bytedeco.ffmpeg.global.avutil.av_frame_free
import org.bytedeco.ffmpeg.global.avutil.av_frame_get_buffer
import org.bytedeco.ffmpeg.global.avutil.av_frame_ref
import org.bytedeco.ffmpeg.global.avutil.av_frame_unref
import org.bytedeco.ffmpeg.global.avutil.av_opt_set_int
import org.bytedeco.ffmpeg.global.swscale.SWS_BICUBIC
import org.bytedeco.ffmpeg.global.swscale.SWS_CS_ITU601
import org.bytedeco.ffmpeg.global.swscale.SWS_CS_ITU709
import org.bytedeco.ffmpeg.global.swscale.sws_alloc_context
import org.bytedeco.ffmpeg.global.swscale.sws_freeContext
import org.bytedeco.ffmpeg.global.swscale.sws_getCoefficients
import org.bytedeco.ffmpeg.global.swscale.sws_init_context
import org.bytedeco.ffmpeg.global.swscale.sws_scale_frame
import org.bytedeco.ffmpeg.global.swscale.sws_setColorspaceDetails
import org.bytedeco.ffmpeg.swscale.SwsContext
import org.bytedeco.javacpp.BytePointer
import java.awt.Graphics2D
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.nio.ByteOrder
import java.nio.IntBuffer
import kotlin.concurrent.thread

/**
 * Turns decoded frames into an image exactly the size it will occupy on screen.
 *
 * Scaling here, once, rather than when drawing is what keeps this fast and sharp: the window then
 * only copies pixels. A frame already at its on-screen size is not scaled at all, just converted
 * from video colour to screen colour — every iPhone pixel sent is one pixel on the laptop.
 *
 * It happens on its own thread, always with the newest frame. A laptop too slow to draw every frame
 * then skips some, instead of the decoder falling behind and the picture lagging further and further.
 */
class VideoSurface : Surface() {

    /** The video's size changed — the phone was turned, or a new session began. Any thread. */
    var onSizeChanged: (width: Int, height: Int) -> Unit = { _, _ -> }
    /** A new picture is ready to [draw]. Any thread. */
    var onFrame: () -> Unit = {}

    /** Guards [latest], the sizes and [changed]. Held only briefly, so nobody waits for scaling. */
    private val lock = Object()
    private val latest: AVFrame = av_frame_alloc()
    private var videoWidth = 0
    private var videoHeight = 0
    private var boundsWidth = 0
    private var boundsHeight = 0
    private var changed = false
    private var closed = false

    /** Guards [front] and [back]. */
    private val imageLock = Any()
    private var front: BufferedImage? = null
    private var back: BufferedImage? = null

    init {
        thread(name = "FerryVideoScaler", isDaemon = true, priority = Thread.MAX_PRIORITY - 1) { renderLoop() }
    }

    fun show(frame: AVFrame) {
        val resized: Boolean
        synchronized(lock) {
            av_frame_unref(latest)
            if (av_frame_ref(latest, frame) < 0) return
            resized = frame.width() != videoWidth || frame.height() != videoHeight
            videoWidth = frame.width()
            videoHeight = frame.height()
            changed = true
            lock.notifyAll()
        }
        if (resized) onSizeChanged(frame.width(), frame.height())
    }

    /** Sets the space available, in real screen pixels, and refits the current picture to it. */
    fun setBounds(width: Int, height: Int) = synchronized(lock) {
        if (width == boundsWidth && height == boundsHeight) return
        boundsWidth = width
        boundsHeight = height
        changed = true
        lock.notifyAll()
    }

    /**
     * Cover all the space available, trimming what does not fit, rather than leaving edges black.
     * The picture keeps its shape. See [cover] for when this is not done.
     */
    var fill = false
        set(value) = synchronized(lock) {
            field = value
            changed = true
            lock.notifyAll()
        }

    /** The size of the video being shown, or null when there is none. */
    val videoSize: Pair<Int, Int>? get() = synchronized(lock) { if (videoWidth > 0) videoWidth to videoHeight else null }

    /** Forgets the picture, so a new session cannot open on the previous one's last frame. */
    fun clear() {
        synchronized(lock) {
            av_frame_unref(latest)
            videoWidth = 0
            videoHeight = 0
            synchronized(imageLock) { front = null }
        }
        onFrame()
    }

    /** Draws the picture centred in [width]×[height]; [g] must be in real screen pixels. */
    fun draw(g: Graphics2D, width: Int, height: Int) = synchronized(imageLock) {
        val image = front ?: return
        g.drawImage(image, (width - image.width) / 2, (height - image.height) / 2, null)
        Unit
    }

    /** A copy of what is on screen now, or null. For tests. */
    internal fun snapshot(): BufferedImage? = synchronized(imageLock) {
        front?.let { f -> BufferedImage(f.width, f.height, BufferedImage.TYPE_INT_RGB).also { it.setData(f.raster) } }
    }

    // ─── Scaler thread ───────────────────────────────────────────────────────

    private fun renderLoop() {
        val frame = av_frame_alloc()
        val scaler = Scaler()
        while (true) {
            val size = synchronized(lock) {
                while (!closed && !(changed && videoWidth > 0 && boundsWidth > 0 && boundsHeight > 0)) lock.wait()
                if (closed) null else {
                    changed = false
                    av_frame_unref(frame)
                    av_frame_ref(frame, latest)   // shares the pixels; nothing is copied
                    val covered = if (fill) cover(videoWidth, videoHeight, boundsWidth, boundsHeight) else null
                    if (covered == null) fit(videoWidth, videoHeight, boundsWidth, boundsHeight) else {
                        crop(frame, covered.first, covered.second)
                        boundsWidth to boundsHeight
                    }
                }
            } ?: break
            runCatching {
                val (width, height) = size
                val image = synchronized(imageLock) { back.also { back = null } }
                    ?.takeIf { it.width == width && it.height == height }
                    ?: BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
                scaler.scale(frame, image)
                val current = synchronized(lock) {
                    // Cleared while we were scaling: this picture belongs to a session that is over.
                    (videoWidth > 0).also { if (it) synchronized(imageLock) { back = front; front = image } }
                }
                if (current) onFrame()
            }.onFailure { Logger.e("Could not draw a frame", it) }
        }
        scaler.close()
        av_frame_free(frame)
        av_frame_free(latest)
    }

    /** Ends the scaler thread. Only for tests: the app uses one surface until it exits. */
    internal fun close() = synchronized(lock) {
        closed = true
        lock.notifyAll()
    }

    companion object {
        /** The largest size with the video's shape that fits the space. */
        fun fit(videoWidth: Int, videoHeight: Int, maxWidth: Int, maxHeight: Int): Pair<Int, Int> {
            val scale = minOf(maxWidth.toDouble() / videoWidth, maxHeight.toDouble() / videoHeight)
            // Within a pixel of actual size means actual size: rounding must not cause a resample.
            if (kotlin.math.abs(videoWidth * scale - videoWidth) < 1.5 &&
                kotlin.math.abs(videoHeight * scale - videoHeight) < 1.5 &&
                videoWidth <= maxWidth && videoHeight <= maxHeight) return videoWidth to videoHeight
            return Math.round(videoWidth * scale).toInt().coerceAtLeast(1) to
                Math.round(videoHeight * scale).toInt().coerceAtLeast(1)
        }

        /**
         * The size of the middle part of the video that has the same shape as the space, so that it can
         * cover it without being distorted. Null if the whole video should be shown instead: because it
         * already fills the space to within a pixel or two, or because too little of it would be left,
         * as with a phone held upright on a wide screen.
         */
        internal fun cover(videoWidth: Int, videoHeight: Int, width: Int, height: Int): Pair<Int, Int>? {
            val (fittedWidth, fittedHeight) = fit(videoWidth, videoHeight, width, height)
            if (width - fittedWidth <= 2 && height - fittedHeight <= 2) return null
            val scale = maxOf(width.toDouble() / videoWidth, height.toDouble() / videoHeight)
            // Even numbers, because colour is stored for pairs of pixels.
            val partWidth = Math.round(width / scale / 2).toInt().times(2).coerceIn(2, videoWidth)
            val partHeight = Math.round(height / scale / 2).toInt().times(2).coerceIn(2, videoHeight)
            val visible = partWidth.toDouble() * partHeight / (videoWidth.toDouble() * videoHeight)
            return if (visible < LEAST_VISIBLE) null else partWidth to partHeight
        }

        /** An iPad held sideways keeps 75% to 85% on a laptop, and an upright one would keep under half. */
        private const val LEAST_VISIBLE = 0.6

        /** Narrows [frame] to its middle. Only the frame's description changes; the pixels are shared. */
        private fun crop(frame: AVFrame, width: Int, height: Int) {
            val left = (frame.width() - width) / 4 * 2
            val top = (frame.height() - height) / 4 * 2
            frame.crop_left(left.toLong())
            frame.crop_right((frame.width() - width - left).toLong())
            frame.crop_top(top.toLong())
            frame.crop_bottom((frame.height() - height - top).toLong())
            check(av_frame_apply_cropping(frame, AV_FRAME_CROP_UNALIGNED) >= 0) { "FFmpeg could not crop the picture" }
        }
    }
}

/** FFmpeg's scaler and colour converter, set up again only when something about the job changes. */
private class Scaler : AutoCloseable {

    private data class Job(val fromWidth: Int, val fromHeight: Int, val format: Int, val matrix: Int, val fullRange: Int, val width: Int, val height: Int)

    private var job: Job? = null
    private var context: SwsContext? = null
    private val output: AVFrame = av_frame_alloc()
    private lateinit var pixels: IntBuffer

    fun scale(frame: AVFrame, image: BufferedImage) {
        // The colour standard the stream states; Apple devices use BT.709, so that is the default.
        val matrix = when (frame.colorspace()) {
            AVCOL_SPC_BT470BG, AVCOL_SPC_SMPTE170M -> SWS_CS_ITU601
            else -> SWS_CS_ITU709
        }
        val fullRange = if (frame.color_range() == AVCOL_RANGE_JPEG) 1 else 0
        val wanted = Job(frame.width(), frame.height(), frame.format(), matrix, fullRange, image.width, image.height)
        if (wanted != job) prepare(wanted)

        val rows = sws_scale_frame(context, output, frame)
        check(rows >= 0) { "FFmpeg could not scale the picture ($rows)" }

        val target = (image.raster.dataBuffer as DataBufferInt).data
        val rowInts = output.linesize(0) / 4
        for (row in 0 until image.height) {
            pixels.position(row * rowInts)
            pixels.get(target, row * image.width, image.width)
        }
    }

    private fun prepare(wanted: Job) {
        job = null
        sws_freeContext(context)
        val ctx = sws_alloc_context()
        context = ctx
        mapOf(
            "srcw" to wanted.fromWidth, "srch" to wanted.fromHeight, "src_format" to wanted.format,
            "dstw" to wanted.width, "dsth" to wanted.height, "dst_format" to AV_PIX_FMT_BGR0,
            "sws_flags" to SWS_BICUBIC, "threads" to THREADS,
        ).forEach { (name, value) ->
            check(av_opt_set_int(ctx, name, value.toLong(), 0) >= 0) { "FFmpeg rejected $name=$value" }
        }
        check(sws_init_context(ctx, null, null) >= 0) { "FFmpeg could not prepare to scale $wanted" }
        sws_setColorspaceDetails(
            ctx, sws_getCoefficients(wanted.matrix), wanted.fullRange,
            sws_getCoefficients(SWS_CS_ITU709), 1, 0, 1 shl 16, 1 shl 16,
        )

        av_frame_unref(output)
        output.width(wanted.width)
        output.height(wanted.height)
        output.format(AV_PIX_FMT_BGR0)
        check(av_frame_get_buffer(output, 0) >= 0) { "out of memory" }
        pixels = BytePointer(output.data(0)).capacity(output.linesize(0).toLong() * wanted.height)
            .asByteBuffer().order(ByteOrder.nativeOrder()).asIntBuffer()
        job = wanted
    }

    override fun close() {
        sws_freeContext(context)
        context = null
        av_frame_free(output)
    }

    private companion object {
        val THREADS = Runtime.getRuntime().availableProcessors().coerceIn(1, 6)
    }
}
