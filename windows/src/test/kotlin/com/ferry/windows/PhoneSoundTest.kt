package com.ferry.windows

import android.media.AudioTrack
import com.ferry.windows.android.PhoneSound
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** When an Android phone's sound is played in full, and when some of it is skipped. */
class PhoneSoundTest {

    private val played = AtomicInteger()
    private val playedMs get() = played.get() / 192

    @After fun stop() { AudioTrack.pcmTap = null }

    /** Packets of 5 ms, each of which takes the PC a few milliseconds longer to hand over than it should. */
    @Test fun `plays everything on a PC that is a little slow`() {
        AudioTrack.pcmTap = { pcm, _ -> played.addAndGet(pcm.size); Thread.sleep(3) }
        PhoneSound().use { sound ->
            val started = System.nanoTime()
            repeat(400) { n ->
                while (System.nanoTime() < started + n * 5_000_000L) Thread.sleep(1)
                sound.play(ByteArray(5 * 192))
            }
            Thread.sleep(600)
            assertTrue("played $playedMs of 2000 ms, skipped ${sound.skippedMs}", playedMs + sound.skippedMs >= 1_900)
            assertTrue("played $playedMs of 2000 ms, skipped ${sound.skippedMs}", playedMs >= 1_600)
        }
    }

    @Test fun `skips to the present when a stall ends`() {
        AudioTrack.pcmTap = { pcm, _ -> played.addAndGet(pcm.size) }
        PhoneSound().use { sound ->
            repeat(200) { sound.play(ByteArray(5 * 192)) }
            Thread.sleep(600)
            assertTrue("played $playedMs of 1000 ms, skipped ${sound.skippedMs}", sound.skippedMs >= 600 && playedMs in 1..400)
        }
    }
}
