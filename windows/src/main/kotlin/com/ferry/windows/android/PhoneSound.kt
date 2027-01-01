package com.ferry.windows.android

import android.media.AudioFormat
import android.media.AudioTrack
import com.ferry.receiver.airplay.StreamStats
import com.ferry.receiver.util.Logger
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Plays a phone's sound: 48 kHz stereo, 16-bit.
 *
 * Wi-Fi delivers it unevenly, and the phone's clock and the PC's never quite agree. So a little is
 * kept waiting, and when more than that builds up it is played very slightly faster until it is gone.
 */
internal class PhoneSound : AutoCloseable {

    private val waiting = LinkedBlockingDeque<ByteArray>()
    @Volatile private var closed = false
    /** Left out so far to get back to the present. */
    @Volatile var skippedMs = 0
        private set
    private val player = thread(name = "FerryPhoneSoundOut", isDaemon = true, priority = Thread.MAX_PRIORITY) { run() }

    fun play(pcm: ByteArray) {
        waiting += pcm
        // A long stall on the Wi-Fi arrives all at once. Skip to the present instead of lagging behind.
        val before = waitingMs()
        if (before <= TOO_MUCH_MS) return
        while (waitingMs() > START_MS) waiting.pollFirst() ?: break
        val skipped = before - waitingMs()
        skippedMs += skipped
        Logger.i("Android: sound was ${before} ms behind, skipped $skipped ms")
    }

    private fun waitingMs(): Int = waiting.sumOf { it.size } / BYTES_PER_MS

    private fun run() {
        val format = AudioFormat.Builder().setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
        val output = AudioTrack.Builder().setAudioFormat(format)
            .setBufferSizeInBytes(AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT))
            .build()
        output.play()
        StreamStats.audioActive = true
        try {
            var starting = true
            while (!closed) {
                if (starting && waitingMs() < START_MS) { Thread.sleep(5); continue }
                starting = false
                val next = waiting.pollFirst(40, TimeUnit.MILLISECONDS)
                if (next == null) { starting = true; continue }
                val ms = waitingMs()
                if (ms > FASTER_ABOVE_MS) output.playbackRate = RATE * 102 / 100 else if (ms <= START_MS) output.playbackRate = RATE
                StreamStats.audioQueue = waiting.size
                StreamStats.audioCatchUp = output.playbackRate != RATE
                output.write(next, 0, next.size, AudioTrack.WRITE_BLOCKING)
            }
        } finally {
            output.stop()
            output.release()
            StreamStats.audioActive = false
        }
    }

    override fun close() {
        closed = true
        player.join(500)
    }

    private companion object {
        const val RATE = 48_000
        const val BYTES_PER_MS = RATE * 4 / 1000
        /** Collected before sound starts: enough for ordinary Wi-Fi unevenness. */
        const val START_MS = 45
        const val FASTER_ABOVE_MS = 100
        const val TOO_MUCH_MS = 350
    }
}
