package com.ferry.receiver.airplay

import android.view.Surface
import com.ferry.receiver.util.Logger
import com.ferry.windows.VideoSurface
import org.bytedeco.ffmpeg.avcodec.AVCodecContext
import org.bytedeco.ffmpeg.avcodec.AVPacket
import org.bytedeco.ffmpeg.avutil.AVFrame
import org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_FLAG_LOW_DELAY
import org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_H264
import org.bytedeco.ffmpeg.global.avcodec.AV_INPUT_BUFFER_PADDING_SIZE
import org.bytedeco.ffmpeg.global.avcodec.av_new_packet
import org.bytedeco.ffmpeg.global.avcodec.av_packet_alloc
import org.bytedeco.ffmpeg.global.avcodec.av_packet_free
import org.bytedeco.ffmpeg.global.avcodec.av_packet_unref
import org.bytedeco.ffmpeg.global.avcodec.avcodec_alloc_context3
import org.bytedeco.ffmpeg.global.avcodec.avcodec_find_decoder
import org.bytedeco.ffmpeg.global.avcodec.avcodec_free_context
import org.bytedeco.ffmpeg.global.avcodec.avcodec_open2
import org.bytedeco.ffmpeg.global.avcodec.avcodec_receive_frame
import org.bytedeco.ffmpeg.global.avcodec.avcodec_send_packet
import org.bytedeco.ffmpeg.global.avutil.av_frame_alloc
import org.bytedeco.ffmpeg.global.avutil.av_frame_free
import org.bytedeco.ffmpeg.global.avutil.av_mallocz
import org.bytedeco.javacpp.BytePointer
import org.bytedeco.javacpp.Loader
import org.bytedeco.javacpp.PointerPointer

/**
 * VideoDecoder, Windows version — H.264 through FFmpeg, drawn by [VideoSurface].
 *
 * Takes the place of the Fire TV's MediaCodec version and keeps the same outline, so the shared
 * MirrorStreamServer drives either one. Decoding happens inside [decodeNalUnit]: one frame in, one
 * picture out, nothing held back.
 */
class VideoDecoder(outputSurface: Surface) {

    private val surface = outputSurface as VideoSurface
    private val lock = Any()
    private var context: AVCodecContext? = null
    private var packet: AVPacket? = null
    private var frame: AVFrame? = null
    private var damagedFrames = 0

    @Volatile var isHealthy = true
        private set

    /** [spsBytes] and [ppsBytes] start with Annex-B start codes. The size comes from the stream itself. */
    fun initialize(spsBytes: ByteArray, ppsBytes: ByteArray, width: Int, height: Int): Unit = synchronized(lock) {
        val codec = avcodec_find_decoder(AV_CODEC_ID_H264) ?: error("FFmpeg has no H.264 decoder")
        val ctx = avcodec_alloc_context3(codec)
        context = ctx
        val header = spsBytes + ppsBytes
        val extra = BytePointer(av_mallocz((header.size + AV_INPUT_BUFFER_PADDING_SIZE).toLong()))
        extra.put(header, 0, header.size)
        ctx.extradata(extra)
        ctx.extradata_size(header.size)
        // Low delay: output each picture at once instead of waiting to see whether later ones belong
        // before it. Slice threads only: threading by frame would add a frame of lag per thread.
        ctx.flags(ctx.flags() or AV_CODEC_FLAG_LOW_DELAY)
        ctx.thread_type(AVCodecContext.FF_THREAD_SLICE)
        ctx.thread_count(Runtime.getRuntime().availableProcessors().coerceIn(1, 4))
        val result = avcodec_open2(ctx, codec, null as PointerPointer<*>?)
        if (result < 0) {
            release()
            error("FFmpeg could not open the H.264 decoder ($result)")
        }
        packet = av_packet_alloc()
        frame = av_frame_alloc()
        Logger.i("H.264 decoder ready (advertised ${width}x$height)")
    }

    /** Decodes one frame and shows it. Returns false only if this decoder can no longer be used. */
    @Suppress("UNUSED_PARAMETER")
    fun decodeNalUnit(
        nalUnit: ByteArray,
        presentationTimeUs: Long,
        length: Int = nalUnit.size,
        keyframe: Boolean = false,
        waitBudgetMs: Long = Long.MAX_VALUE,
    ): Boolean = synchronized(lock) {
        val ctx = context ?: return false
        val pkt = packet ?: return false
        val picture = frame ?: return false
        if (av_new_packet(pkt, length) < 0) {
            isHealthy = false
            return false
        }
        pkt.data().put(nalUnit, 0, length)
        val sent = avcodec_send_packet(ctx, pkt)
        av_packet_unref(pkt)
        if (sent < 0) {
            // A damaged frame, not a broken decoder: the next keyframe repairs the picture.
            if (damagedFrames++ < MAX_LOGGED_DAMAGE) Logger.w("H.264: frame not decoded ($sent, ${length}B)")
            return true
        }
        while (avcodec_receive_frame(ctx, picture) >= 0) {
            StreamStats.videoWidth = picture.width()
            StreamStats.videoHeight = picture.height()
            surface.show(picture)
            StreamStats.videoShown++
            StreamStats.videoLastShownMs = System.currentTimeMillis()
        }
        true
    }

    fun release(): Unit = synchronized(lock) {
        context?.let { avcodec_free_context(it) }
        packet?.let { av_packet_free(it) }
        frame?.let { av_frame_free(it) }
        context = null
        packet = null
        frame = null
    }

    companion object {
        private const val MAX_LOGGED_DAMAGE = 10

        /**
         * Loads FFmpeg ahead of time. The first use takes a good part of a second, and if that
         * happens as the phone connects, its first picture — the one all later ones build on — is
         * pushed out of the queue while waiting, and the screen stays empty for several seconds.
         */
        fun warmUp() {
            Loader.load(org.bytedeco.ffmpeg.global.avcodec::class.java)
            Loader.load(org.bytedeco.ffmpeg.global.swscale::class.java)
            val surface = VideoSurface()
            VideoDecoder(surface).apply { initialize(ByteArray(0), ByteArray(0), 0, 0); release() }
            surface.close()
        }
    }
}
