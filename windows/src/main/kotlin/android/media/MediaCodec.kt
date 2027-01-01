package android.media

import android.view.Surface
import com.ferry.receiver.util.Logger
import org.bytedeco.ffmpeg.avcodec.AVCodecContext
import org.bytedeco.ffmpeg.avcodec.AVPacket
import org.bytedeco.ffmpeg.avutil.AVFrame
import org.bytedeco.ffmpeg.global.avcodec.AV_INPUT_BUFFER_PADDING_SIZE
import org.bytedeco.ffmpeg.global.avcodec.av_new_packet
import org.bytedeco.ffmpeg.global.avcodec.av_packet_alloc
import org.bytedeco.ffmpeg.global.avcodec.av_packet_free
import org.bytedeco.ffmpeg.global.avcodec.av_packet_unref
import org.bytedeco.ffmpeg.global.avcodec.avcodec_alloc_context3
import org.bytedeco.ffmpeg.global.avcodec.avcodec_find_decoder_by_name
import org.bytedeco.ffmpeg.global.avcodec.avcodec_free_context
import org.bytedeco.ffmpeg.global.avcodec.avcodec_open2
import org.bytedeco.ffmpeg.global.avcodec.avcodec_receive_frame
import org.bytedeco.ffmpeg.global.avcodec.avcodec_send_packet
import org.bytedeco.ffmpeg.global.avutil.AV_SAMPLE_FMT_FLTP
import org.bytedeco.ffmpeg.global.avutil.av_frame_alloc
import org.bytedeco.ffmpeg.global.avutil.av_frame_free
import org.bytedeco.ffmpeg.global.avutil.av_mallocz
import org.bytedeco.ffmpeg.global.avutil.av_channel_layout_default
import org.bytedeco.javacpp.BytePointer
import org.bytedeco.javacpp.FloatPointer
import org.bytedeco.javacpp.PointerPointer
import java.nio.ByteBuffer
import java.nio.ByteOrder

object MediaCodecInfo {
    object CodecProfileLevel {
        const val AACObjectLC = 2
        const val AACObjectELD = 39
    }
}

class MediaFormat private constructor() {
    internal var sampleRate = 0
    internal var channels = 0
    internal var config = ByteArray(0)

    @Suppress("UNUSED_PARAMETER") fun setInteger(key: String, value: Int) {}
    fun setByteBuffer(key: String, buffer: ByteBuffer) {
        if (key == "csd-0") config = ByteArray(buffer.remaining()).also { buffer.duplicate().get(it) }
    }

    companion object {
        const val MIMETYPE_AUDIO_AAC = "audio/mp4a-latm"
        const val KEY_AAC_PROFILE = "aac-profile"

        @Suppress("UNUSED_PARAMETER")
        fun createAudioFormat(mime: String, sampleRate: Int, channels: Int) = MediaFormat().also {
            it.sampleRate = sampleRate
            it.channels = channels
        }
    }
}

/**
 * Stand-in for Android's MediaCodec, for AAC sound only, decoded by FFmpeg.
 *
 * iPhones send mirroring sound as AAC-ELD, a low-delay AAC that Windows' own codecs do not handle.
 * Video does not come through here; see VideoDecoder.
 *
 * Android's codec runs in the background behind numbered buffers. This one decodes on the spot, so
 * there is one input buffer and a short list of finished outputs. Single-threaded, like its caller.
 */
class MediaCodec private constructor() {

    class BufferInfo {
        var offset = 0
        var size = 0
    }

    private var context: AVCodecContext? = null
    private val packet: AVPacket = av_packet_alloc()
    private val frame: AVFrame = av_frame_alloc()
    private val input = ByteBuffer.allocate(MAX_PACKET)
    private val outputs = ArrayDeque<ByteBuffer>()
    private var failures = 0

    @Suppress("UNUSED_PARAMETER")
    fun configure(format: MediaFormat, surface: Surface?, crypto: Any?, flags: Int) {
        val decoder = avcodec_find_decoder_by_name("aac") ?: error("FFmpeg has no AAC decoder")
        val ctx = avcodec_alloc_context3(decoder)
        context = ctx
        ctx.sample_rate(format.sampleRate)
        av_channel_layout_default(ctx.ch_layout(), format.channels)
        val extra = BytePointer(av_mallocz((format.config.size + AV_INPUT_BUFFER_PADDING_SIZE).toLong()))
        extra.put(format.config, 0, format.config.size)
        ctx.extradata(extra)
        ctx.extradata_size(format.config.size)
        val result = avcodec_open2(ctx, decoder, null as PointerPointer<*>?)
        check(result >= 0) { "FFmpeg could not open the AAC decoder ($result)" }
    }

    fun start() {}
    fun stop() {}

    @Suppress("UNUSED_PARAMETER") fun dequeueInputBuffer(timeoutUs: Long): Int = 0
    @Suppress("UNUSED_PARAMETER") fun getInputBuffer(index: Int): ByteBuffer? = input

    @Suppress("UNUSED_PARAMETER")
    fun queueInputBuffer(index: Int, offset: Int, size: Int, presentationTimeUs: Long, flags: Int) {
        val ctx = context ?: return
        check(av_new_packet(packet, size) >= 0) { "out of memory" }
        packet.data().put(input.array(), offset, size)
        val sent = avcodec_send_packet(ctx, packet)
        av_packet_unref(packet)
        if (sent < 0) {
            // A damaged packet is a click; the next one decodes normally. Log the first few only.
            if (failures++ < MAX_LOGGED_FAILURES) Logger.w("AAC: packet not decoded ($sent, ${size}B)")
            return
        }
        while (avcodec_receive_frame(ctx, frame) >= 0) outputs.addLast(interleave(frame))
    }

    @Suppress("UNUSED_PARAMETER")
    fun dequeueOutputBuffer(info: BufferInfo, timeoutUs: Long): Int {
        val next = outputs.firstOrNull() ?: return INFO_TRY_AGAIN_LATER
        info.offset = 0
        info.size = next.capacity()
        return 0
    }

    @Suppress("UNUSED_PARAMETER") fun getOutputBuffer(index: Int): ByteBuffer? = outputs.firstOrNull()
    @Suppress("UNUSED_PARAMETER") fun releaseOutputBuffer(index: Int, render: Boolean) { outputs.removeFirstOrNull() }

    fun release() {
        context?.let { avcodec_free_context(it) }
        context = null
        av_packet_free(packet)
        av_frame_free(frame)
    }

    /** FFmpeg's AAC output is one float array per channel; AudioTrack wants interleaved 16-bit. */
    private fun interleave(frame: AVFrame): ByteBuffer {
        check(frame.format() == AV_SAMPLE_FMT_FLTP) { "unexpected AAC sample format ${frame.format()}" }
        val channels = frame.ch_layout().nb_channels()
        val samples = frame.nb_samples()
        val out = ByteBuffer.allocate(samples * channels * 2).order(ByteOrder.LITTLE_ENDIAN)
        val plane = FloatArray(samples)
        for (channel in 0 until channels) {
            FloatPointer(frame.data(channel)).get(plane)
            for (i in 0 until samples) {
                val value = (plane[i] * 32767f).coerceIn(-32768f, 32767f).toInt()
                out.putShort((i * channels + channel) * 2, value.toShort())
            }
        }
        return out
    }

    companion object {
        const val INFO_TRY_AGAIN_LATER = -1
        private const val MAX_PACKET = 16 * 1024
        private const val MAX_LOGGED_FAILURES = 5

        fun createDecoderByType(mime: String): MediaCodec {
            require(mime == MediaFormat.MIMETYPE_AUDIO_AAC) { "unsupported codec $mime" }
            return MediaCodec()
        }
    }
}
