package com.ferry.windows

import android.content.Context
import android.media.AudioTrack
import com.ferry.receiver.airplay.AirPlayReceiver
import com.ferry.receiver.airplay.StreamStats
import com.ferry.receiver.airplay.handshake.AlacDecoder
import com.ferry.receiver.airplay.handshake.FairPlay
import com.ferry.receiver.service.ProtocolState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** The real receiver, over real sockets, driven by [FakeIPhone]. Everything but the window. */
class MirroringTest {

    @get:Rule val folder = TemporaryFolder()

    private val surface = VideoSurface()
    private val sizes = CopyOnWriteArrayList<Pair<Int, Int>>()
    private val states = CopyOnWriteArrayList<ProtocolState>()
    private val played = ByteArrayOutputStream()
    private lateinit var receiver: AirPlayReceiver

    @Before fun start() {
        surface.onSizeChanged = { w, h -> sizes += w to h }
        AudioTrack.pcmTap = { pcm, _ -> synchronized(played) { played.write(pcm) } }
        receiver = AirPlayReceiver(
            context = Context(folder.root), displayName = "Test PC", audioEnabled = true, forceScreenMirroring = true,
            videoSurfaceProvider = { surface }, onStateChanged = { states += it },
        )
        receiver.start()
        waitFor("the receiver to listen") { runCatching { java.net.Socket("127.0.0.1", 7000).close() }.isSuccess }
    }

    @After fun stop() {
        receiver.stop()
        AudioTrack.pcmTap = null
        waitFor("the port to be free") { runCatching { java.net.ServerSocket(7000).close() }.isSuccess }
        surface.close()
    }

    @Test fun `mirrors video and sound, follows rotation, and survives reconnecting`() {
        surface.setBounds(1920, 1080)
        val portrait = Clip("portrait.h264")
        val landscape = Clip("landscape.h264")

        phone().use { phone ->
            phone.startMirroring()
            val shownBefore = StreamStats.videoShown

            phone.play(portrait)
            // Every frame shown, with none still inside the decoder: that would be added delay.
            waitFor("all portrait frames") { StreamStats.videoShown - shownBefore == portrait.frames.size }
            assertEquals(listOf(498 to 1080), sizes)
            assertQuarters(498, 1080)

            phone.play(landscape)
            waitFor("all landscape frames") { StreamStats.videoShown - shownBefore == portrait.frames.size + landscape.frames.size }
            assertEquals(listOf(498 to 1080, 1920 to 886), sizes)
            assertQuarters(1920, 886)

            soundPackets("sine-aac-eld.packets").forEach { phone.sendSound(it); Thread.sleep(10) }
            assertTones()

            waitFor("connected") { ProtocolState.CONNECTED in states }
            phone.stopMirroring()
        }
        waitFor("ready again") { states.last() == ProtocolState.ADVERTISING }

        // The phone walks off without saying goodbye, then comes back.
        phone().use { it.startMirroring() }
        surface.clear()
        sizes.clear()
        phone().use { phone ->
            phone.startMirroring()
            phone.play(portrait)
            waitFor("a picture after reconnecting") { sizes == listOf(498 to 1080) }
        }
    }

    @Test fun `a small window gets a smaller picture of the same shape`() {
        surface.setBounds(400, 400)
        phone().use { phone ->
            phone.startMirroring()
            phone.play(Clip("landscape.h264"))
            assertQuarters(400, 185)
            // Resized while the phone's screen is still and no new frames arrive.
            surface.setBounds(960, 960)
            assertQuarters(960, 443)
            surface.stretch = true
            assertQuarters(960, 960)
            // The window can be a pixel or two larger than the picture. That is not worth blurring it for.
            surface.setBounds(1921, 887)
            assertQuarters(1920, 886)
            surface.setBounds(960, 960)
            surface.stretch = false
            assertQuarters(960, 443)
        }
    }

    /** These values were computed on Linux. Windows must agree, or no iPhone could ever connect. */
    @Test fun `FairPlay unwraps to the same key on every platform`() {
        val key = FairPlay().run { handshake(FakeIPhone.KEY_MESSAGE); decrypt(FakeIPhone.WRAPPED_KEY) }
        assertEquals(FAIRPLAY_KEY, key.joinToString("") { "%02x".format(it) })
    }

    @Test fun `decodes lossless sound`() {
        val pcm = ByteArrayOutputStream()
        AlacDecoder(44_100, 2, 4096).use { alac -> soundPackets("sine-alac.packets").forEach { pcm.write(alac.decode(it)!!) } }
        assertEquals(440, strongestTone(pcm.toByteArray(), 0, listOf(220, 440, 880, 1760)))
    }

    /** One connection at a time: the previous one may take a moment to be let go. */
    private fun phone(): FakeIPhone {
        var phone: FakeIPhone? = null
        waitFor("a connection") { runCatching { phone = FakeIPhone() }.isSuccess }
        return phone!!
    }

    private fun assertQuarters(width: Int, height: Int) {
        var image: BufferedImage? = null
        waitFor("a ${width}x$height picture") {
            image = surface.snapshot()
            image?.let { it.width to it.height } == width to height
        }
        fun near(expected: Color, x: Double, y: Double) {
            val actual = Color(image!!.getRGB((width * x).toInt(), (height * y).toInt()))
            val off = maxOf(abs(expected.red - actual.red), abs(expected.green - actual.green), abs(expected.blue - actual.blue))
            assertTrue("at $x,$y expected $expected, got $actual", off <= 6)
        }
        near(Color.RED, 0.25, 0.4)
        near(Color.GREEN, 0.75, 0.25)
        near(Color.BLUE, 0.25, 0.75)
        near(Color.WHITE, 0.75, 0.75)
    }

    /** 440 Hz on the left and 880 Hz on the right went in, for two seconds. */
    private fun assertTones() {
        val expected = 44_100 * 4 * 3 / 2
        waitFor("sound") { synchronized(played) { played.size() } > expected }
        val pcm = synchronized(played) { played.toByteArray() }
        assertTrue("each packet must be played once, got ${pcm.size} bytes", pcm.size <= 184 * 480 * 4 * 1.03)
        val tones = listOf(220, 440, 880, 1760)
        assertEquals(440, strongestTone(pcm, 0, tones))
        assertEquals(880, strongestTone(pcm, 1, tones))
    }

    private fun strongestTone(pcm: ByteArray, channel: Int, candidates: List<Int>): Int {
        val start = 44_100 / 4
        val count = 4_410
        val samples = DoubleArray(count) { i ->
            val at = (start + i) * 4 + channel * 2
            ((pcm[at].toInt() and 0xFF) or (pcm[at + 1].toInt() shl 8)).toDouble()
        }
        val strengths = candidates.associateWith { hz ->
            var re = 0.0; var im = 0.0
            samples.forEachIndexed { i, s -> val a = 2 * PI * hz * i / 44_100; re += s * cos(a); im += s * sin(a) }
            hypot(re, im) * 2 / count
        }
        val (tone, strength) = strengths.maxBy { it.value }
        assertTrue("sound is too quiet: $strengths", strength > 2_000)
        return tone
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 15_000_000_000
        while (!condition()) {
            assertTrue("timed out waiting for $what; states=$states sizes=$sizes shown=${StreamStats.videoShown}", System.nanoTime() < deadline)
            Thread.sleep(20)
        }
    }

    private companion object {
        init {
            prepareRuntime()
            com.ferry.receiver.airplay.VideoDecoder.warmUp()
            // Into the test report, where a failure on a machine nobody can log in to is diagnosed.
            timber.log.Timber.plant(object : timber.log.Timber.Tree() {
                override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                    if (priority >= 4) println(message + (t?.let { "\n" + it.stackTraceToString() } ?: ""))
                }
            })
        }

        const val FAIRPLAY_KEY = "b3bb1fef09d1aa153ab3c8448cbdd42f"
    }
}
