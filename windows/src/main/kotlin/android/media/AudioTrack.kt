package android.media

import com.ferry.receiver.util.Logger
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.SourceDataLine

class AudioAttributes private constructor() {
    class Builder {
        @Suppress("UNUSED_PARAMETER") fun setUsage(usage: Int) = this
        @Suppress("UNUSED_PARAMETER") fun setContentType(type: Int) = this
        fun build() = AudioAttributes()
    }

    companion object {
        const val USAGE_MEDIA = 1
        const val CONTENT_TYPE_MOVIE = 3
    }
}

class AudioFormat private constructor(val sampleRate: Int, val channels: Int) {
    class Builder {
        private var sampleRate = 44_100
        private var channels = 2
        fun setSampleRate(rate: Int) = apply { sampleRate = rate }
        fun setChannelMask(mask: Int) = apply { channels = if (mask == CHANNEL_OUT_MONO) 1 else 2 }
        @Suppress("UNUSED_PARAMETER") fun setEncoding(encoding: Int) = this
        fun build() = AudioFormat(sampleRate, channels)
    }

    companion object {
        const val ENCODING_PCM_16BIT = 2
        const val CHANNEL_OUT_MONO = 4
        const val CHANNEL_OUT_STEREO = 12
    }
}

object AudioManager {
    const val STREAM_MUSIC = 3
}

/**
 * Stand-in for Android's AudioTrack: 16-bit PCM out of the PC's default sound device.
 *
 * Volume and the small speed changes the receiver uses to stay in sync (±2%) are applied to the
 * samples here, because Java's sound lines do not reliably offer either on Windows.
 *
 * With no usable sound device it swallows audio at real-time speed instead of failing, so mirroring
 * still works on a PC with its sound disabled.
 */
class AudioTrack private constructor(private val format: AudioFormat, bufferBytes: Int) {

    private val frameBytes = format.channels * 2
    private val line: SourceDataLine? = runCatching {
        val pcm = javax.sound.sampled.AudioFormat(format.sampleRate.toFloat(), 16, format.channels, true, false)
        AudioSystem.getSourceDataLine(pcm).also { it.open(pcm, bufferBytes) }
    }.onFailure { Logger.w("No sound device — mirroring without sound (${it.message})") }.getOrNull()

    val audioSessionId = 1

    /** Samples per second to consume from the sender; differs from the format's rate to catch up. */
    @Volatile var playbackRate = format.sampleRate
    @Volatile private var gain = 1f

    private var scratch = ByteArray(0)
    /** Playing thread only: where the resampler is, in source frames, between calls. */
    private var resamplePosition = 0.0
    /** Playing thread only, and only without a sound device: when what was written so far would have ended. */
    private var silentUntil = System.nanoTime()

    fun setVolume(volume: Float): Int { gain = volume.coerceIn(0f, 1f); return 0 }
    fun play() { line?.start() }
    fun stop() { line?.stop() }
    fun release() { line?.close() }

    fun write(pcm: ByteArray, offset: Int, size: Int, mode: Int): Int {
        val length = process(pcm, offset, size - size % frameBytes)
        pcmTap?.invoke(scratch.copyOf(length), format.sampleRate)
        val out = line
        if (out == null) {
            if (mode == WRITE_BLOCKING) waitAsIfPlaying(length)
            return size
        }
        val writable = if (mode == WRITE_BLOCKING) length else minOf(length, out.available())
        out.write(scratch, 0, writable - writable % frameBytes)
        return size
    }

    /**
     * Without a sound device, takes as long as playing would. Sleeping runs over by a little each time,
     * most of all on Windows, so this goes by when the sound so far should have ended.
     */
    private fun waitAsIfPlaying(bytes: Int) {
        val now = System.nanoTime()
        if (now - silentUntil > 100_000_000) silentUntil = now
        silentUntil += bytes * 1_000_000_000L / (format.sampleRate * frameBytes)
        val ms = (silentUntil - now) / 1_000_000
        if (ms > 0) Thread.sleep(ms)
    }

    /** Copies [pcm] to [scratch] with volume and speed applied; returns the resulting byte count. */
    private fun process(pcm: ByteArray, offset: Int, size: Int): Int {
        val frames = size / frameBytes
        val step = playbackRate.toDouble() / format.sampleRate
        val maxBytes = ((frames / step).toInt() + 2) * frameBytes
        if (scratch.size < maxBytes) scratch = ByteArray(maxBytes)
        val volume = gain

        if (step == 1.0) {
            resamplePosition = 0.0
            for (i in 0 until frames * format.channels) {
                putSample(i, (sampleAt(pcm, offset, i) * volume).toInt())
            }
            return size
        }
        var written = 0
        var position = resamplePosition
        while (position < frames) {
            val frame = position.toInt()
            val next = minOf(frame + 1, frames - 1)
            val fraction = position - frame
            for (channel in 0 until format.channels) {
                val a = sampleAt(pcm, offset, frame * format.channels + channel)
                val b = sampleAt(pcm, offset, next * format.channels + channel)
                putSample(written * format.channels + channel, ((a + (b - a) * fraction) * volume).toInt())
            }
            written++
            position += step
        }
        resamplePosition = position - frames
        return written * frameBytes
    }

    private fun sampleAt(pcm: ByteArray, offset: Int, index: Int): Int {
        val at = offset + index * 2
        return (pcm[at].toInt() and 0xFF) or (pcm[at + 1].toInt() shl 8)
    }

    private fun putSample(index: Int, value: Int) {
        scratch[index * 2] = value.toByte()
        scratch[index * 2 + 1] = (value shr 8).toByte()
    }

    class Builder {
        private var format = AudioFormat.Builder().build()
        private var bufferBytes = 0
        @Suppress("UNUSED_PARAMETER") fun setAudioAttributes(attributes: AudioAttributes) = this
        fun setAudioFormat(value: AudioFormat) = apply { format = value }
        fun setBufferSizeInBytes(bytes: Int) = apply { bufferBytes = bytes }
        @Suppress("UNUSED_PARAMETER") fun setTransferMode(mode: Int) = this
        @Suppress("UNUSED_PARAMETER") fun setPerformanceMode(mode: Int) = this
        fun build() = AudioTrack(format, bufferBytes)
    }

    companion object {
        const val MODE_STREAM = 1
        const val WRITE_BLOCKING = 0
        const val WRITE_NON_BLOCKING = 1
        const val PERFORMANCE_MODE_LOW_LATENCY = 1

        /** Sound kept queued on the PC. Less crackles when the PC is busy; more lags the picture. */
        private const val BUFFER_MS = 60

        /** For tests: sees everything that is played. */
        @Volatile internal var pcmTap: ((ByteArray, Int) -> Unit)? = null

        @Suppress("UNUSED_PARAMETER")
        fun getMinBufferSize(sampleRate: Int, channelMask: Int, encoding: Int): Int {
            val frameBytes = if (channelMask == AudioFormat.CHANNEL_OUT_MONO) 2 else 4
            return sampleRate * BUFFER_MS / 1000 * frameBytes
        }
    }
}
