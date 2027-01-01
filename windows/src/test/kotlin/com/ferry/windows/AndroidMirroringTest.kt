package com.ferry.windows

import android.content.Context
import android.media.AudioTrack
import com.ferry.receiver.airplay.StreamStats
import com.ferry.receiver.airplay.VideoDecoder
import com.ferry.windows.android.Announcement
import com.ferry.windows.android.AndroidReceiver
import com.ferry.windows.android.AndroidState
import com.ferry.windows.android.AndroidTools
import com.ferry.windows.android.Invitation
import com.ferry.windows.android.Phone
import com.ferry.windows.android.StreamPacket
import com.google.zxing.BinaryBitmap
import com.google.zxing.client.j2se.BufferedImageLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** The Android side with the real adb, mirroring [FakeAndroid]. Everything but the window. */
class AndroidMirroringTest {

    @get:Rule val folder = TemporaryFolder()

    private val surface = VideoSurface()
    private val sizes = CopyOnWriteArrayList<Pair<Int, Int>>()
    private val states = CopyOnWriteArrayList<AndroidState>()
    private val played = ByteArrayOutputStream()
    private lateinit var preferences: Preferences
    private lateinit var tools: AndroidTools
    private lateinit var receiver: AndroidReceiver
    private val phone = FakeAndroid()

    @Before fun start() {
        surface.setBounds(1920, 1080)
        surface.onSizeChanged = { w, h -> sizes += w to h }
        AudioTrack.pcmTap = { pcm, _ -> synchronized(played) { played.write(pcm) } }
        preferences = Preferences(Context(folder.root))
        tools = AndroidTools(folder.newFolder("android"))
        receiver = AndroidReceiver(tools, preferences, surface) { if (states.lastOrNull() != receiver.state) states += receiver.state }
        receiver.start()
    }

    @After fun stop() {
        receiver.shutdown()
        phone.close()
        AudioTrack.pcmTap = null
        surface.close()
    }

    private val address get() = "127.0.0.1:${phone.port}"

    @Test fun `mirrors video and sound, follows rotation, and reconnects with new settings`() {
        receiver.connect(address)
        waitForState(AndroidState.Mirroring("Pixel 11"))
        waitFor("the phone to start sending") { phone.isMirroring }
        assertArrayEquals("the program must arrive intact", tools.phoneProgram.readBytes(), phone.files.values.single())
        listOf("max_size=1920", "audio_codec=raw", "keep_active=true", "max_fps=60").forEach { assertTrue(it, it in phone.startedWith) }

        val portrait = Clip("portrait.h264")
        val landscape = Clip("landscape.h264")
        val before = StreamStats.videoShown
        phone.turnTo(498, 1080)
        phone.play(portrait)
        // Every frame shown, with none still inside the decoder: that would be added delay.
        waitFor("all portrait frames") { StreamStats.videoShown - before == portrait.frames.size }
        assertQuarters(498, 1080)
        phone.turnTo(1920, 886)
        phone.play(landscape)
        waitFor("all landscape frames") { StreamStats.videoShown - before == portrait.frames.size + landscape.frames.size }
        assertQuarters(1920, 886)
        assertEquals(listOf(498 to 1080, 1920 to 886), sizes)

        phone.playTones(3.0)
        assertTones()

        preferences.quality = Quality.SMOOTH
        preferences.sound = false
        receiver.reconnect()
        waitFor("a second start") { "max_size=1280" in phone.startedWith }
        assertTrue("audio=false" in phone.startedWith)
        waitForState(AndroidState.Mirroring("Pixel 11"))
        waitFor("the phone to start sending again") { phone.isMirroring }
        phone.play(portrait)
        assertQuarters(498, 1080)
    }

    @Test fun `notices when the phone goes away, and can be told to stop`() {
        receiver.connect(address)
        waitForState(AndroidState.Mirroring("Pixel 11"))
        phone.hangUp()
        waitForState(AndroidState.Idle())

        receiver.connect(address)
        waitForState(AndroidState.Mirroring("Pixel 11"))
        receiver.disconnect()
        assertEquals(AndroidState.Idle(), receiver.state)
        waitFor("the phone to be let go") { !phone.isMirroring }
    }

    @Test fun `giving up while connecting leaves it ready to try again`() {
        phone.startDelayMs = 60_000
        receiver.connect(address)
        waitFor("the program to be started") { phone.startedWith.isNotEmpty() }
        receiver.disconnect()
        phone.startDelayMs = 300
        val from = System.nanoTime()
        receiver.connect(address)
        waitForState(AndroidState.Mirroring("Pixel 11"))
        assertTrue("giving up must not take long", System.nanoTime() - from < 8_000_000_000)
    }

    @Test fun `says what went wrong`() {
        val nobody = java.net.ServerSocket(0).use { it.localPort }
        receiver.connect("127.0.0.1:$nobody")
        waitForState(AndroidState.Idle("Could not reach the phone"))
        receiver.pair("127.0.0.1:$nobody", "123456")
        waitForState(AndroidState.Idle("Could not reach the phone to pair – is it on the same Wi-Fi?"))
    }

    @Test fun `finds a paired phone on the network, even after its port changes`() {
        val known = Phone("adb-TEST-${System.nanoTime()}", "My phone")
        preferences.phones = listOf(known)
        assertEquals(listOf(known to false), receiver.phones)
        phone.announce(known.id)
        waitFor("the phone to be found") { receiver.phones == listOf(known to true) }
        receiver.connect(known)
        waitForState(AndroidState.Mirroring("Pixel 11"))
        assertEquals("its real name is remembered", listOf(Phone(known.id, "Pixel 11")), preferences.phones)

        phone.close()
        waitForState(AndroidState.Idle())
        FakeAndroid().use { back ->
            back.announce(known.id)
            waitFor("the phone to be found again") { receiver.phones.single().second }
            receiver.connect(receiver.phones.single().first)
            waitForState(AndroidState.Mirroring("Pixel 11"))
            waitFor("the phone to start sending") { back.isMirroring }
        }
    }

    @Test fun `the QR code can be read and says what Android expects`() {
        val invitation = Invitation.create()
        for (scale in listOf(1.0, 1.25, 1.5, 2.0)) {
            val side = 190
            val image = BufferedImage((side * scale).toInt() + 20, (side * scale).toInt() + 20, BufferedImage.TYPE_INT_RGB)
            val code = QrCode(side).apply { setSize(side, side); text = invitation.qrText }
            image.createGraphics().apply { translate(10, 10); scale(scale, scale) }.let { code.paint(it) }
            val read = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(BufferedImageLuminanceSource(image)))).text
            assertEquals(invitation.qrText, read)
        }
        assertTrue(Regex("WIFI:T:ADB;S:ferry-[a-z0-9]{10};P:[a-z0-9]{12};;").matches(invitation.qrText))
        val where = java.net.InetSocketAddress("127.0.0.1", 1)
        assertTrue(invitation.accepts(Announcement(Announcement.Kind.PAIRING, invitation.name, where)))
        assertFalse(invitation.accepts(Announcement(Announcement.Kind.PAIRING, Invitation.create().name, where)))
        assertFalse(invitation.accepts(Announcement(Announcement.Kind.READY, invitation.name, where)))
    }

    @Test fun `understands the addresses phones show`() {
        for ((shown, address) in listOf(
            "192.168.1.20:37123" to "192.168.1.20:37123",
            " 192.168.1.20:37123\n" to "192.168.1.20:37123",
            "Android_FVGO5EML.local:44089 and 4 more" to "Android_FVGO5EML.local:44089",
            "192.168.1.20" to null, "192.168.1.20:99999" to null, "192.168.1.20:371234" to null, "-s:5555" to null, "482913" to null, "" to null,
        )) assertEquals(shown, address, AndroidReceiver.addressIn(shown))
    }

    @Test fun `reads the stream's packet headers`() {
        val bytes = ByteBuffer.allocate(64)
            .putInt(1 shl 31).putInt(1080).putInt(2400)
            .putLong(1L shl 62).putInt(2).put(1).put(2)
            .putLong((1L shl 61) or 5_000_000_123).putInt(1).put(9)
        val input = DataInputStream(bytes.array().inputStream())
        (StreamPacket.read(input) as StreamPacket.Size).let { assertEquals(1080 to 2400, it.width to it.height) }
        (StreamPacket.read(input) as StreamPacket.Data).let { assertTrue(it.isConfig && !it.isKeyframe); assertArrayEquals(byteArrayOf(1, 2), it.bytes) }
        (StreamPacket.read(input) as StreamPacket.Data).let { assertTrue(!it.isConfig && it.isKeyframe); assertEquals(5_000_000_123, it.timeUs) }
    }

    private fun waitForState(wanted: AndroidState) = waitFor("$wanted") { receiver.state == wanted }

    private fun assertQuarters(width: Int, height: Int) {
        var image: BufferedImage? = null
        waitFor("a ${width}x$height picture") { image = surface.snapshot(); image?.let { it.width to it.height } == width to height }
        fun near(expected: Color, x: Double, y: Double) {
            val actual = Color(image!!.getRGB((width * x).toInt(), (height * y).toInt()))
            val off = maxOf(abs(expected.red - actual.red), abs(expected.green - actual.green), abs(expected.blue - actual.blue))
            assertTrue("at $x,$y expected $expected, got $actual", off <= 6)
        }
        near(Color.RED, 0.25, 0.4); near(Color.GREEN, 0.75, 0.25); near(Color.BLUE, 0.25, 0.75); near(Color.WHITE, 0.75, 0.75)
    }

    /**
     * 440 Hz on the left and 880 Hz on the right must come out that way. Of the 3 seconds sent, 1.7 will do,
     * because after a stall some is rightly skipped, and a shared machine has those. See PhoneSoundTest.
     */
    private fun assertTones() {
        waitFor("sound", { "${synchronized(played) { played.size() } / 192} ms came" }) { synchronized(played) { played.size() } > 48_000 * 4 * 17 / 10 }
        val pcm = synchronized(played) { played.toByteArray() }
        for ((channel, wanted) in listOf(0 to 440, 1 to 880)) {
            val strongest = listOf(220, 440, 880, 1760).maxBy { hz ->
                var re = 0.0; var im = 0.0
                for (i in 0 until 4_800) {
                    val at = (12_000 + i) * 4 + channel * 2
                    val sample = (pcm[at].toInt() and 0xFF) or (pcm[at + 1].toInt() shl 8)
                    re += sample * cos(2 * PI * hz * i / 48_000); im += sample * sin(2 * PI * hz * i / 48_000)
                }
                hypot(re, im)
            }
            assertEquals(wanted, strongest)
        }
    }

    private fun waitFor(what: String, soFar: () -> String = { "" }, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 25_000_000_000
        while (!condition()) {
            assertTrue("timed out waiting for $what ${soFar()}; states=$states sizes=$sizes", System.nanoTime() < deadline)
            Thread.sleep(20)
        }
    }

    private companion object {
        init {
            prepareRuntime()
            VideoDecoder.warmUp()
            TestLog.plant()
        }
    }
}
