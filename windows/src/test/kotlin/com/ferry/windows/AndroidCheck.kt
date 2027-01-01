package com.ferry.windows

import android.content.Context
import android.media.AudioTrack
import com.ferry.receiver.airplay.StreamStats
import com.ferry.receiver.airplay.VideoDecoder
import com.ferry.windows.android.AndroidReceiver
import com.ferry.windows.android.AndroidState
import com.ferry.windows.android.AndroidTools
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import javax.imageio.ImageIO
import kotlin.system.exitProcess

/**
 * Pairs with a real Android and mirrors it: the two things [FakeAndroid] cannot stand in for.
 * Started by ci/android-check.sh, which sets up an emulator and reads its pairing code off its screen.
 *
 *   AndroidCheck <pairing host:port> <code> <host:port> <folder for pictures> <command that turns the phone>
 */
object AndroidCheck {
    @JvmStatic fun main(args: Array<String>) {
        val (pairing, code, address, pictures, turn) = args.toList()
        prepareRuntime()
        VideoDecoder.warmUp()
        TestLog.plant()
        val home = File(pictures, "home").also { it.mkdirs() }
        val preferences = Preferences(Context(home))
        val surface = VideoSurface().apply { setBounds(1920, 1080) }
        val sound = AtomicLong()
        AudioTrack.pcmTap = { pcm, _ -> sound.addAndGet(pcm.size.toLong()) }
        val tools = AndroidTools(File(home, "android"))
        val receiver = AndroidReceiver(tools, preferences, surface) {}

        fun waitFor(what: String, seconds: Int = 40, condition: () -> Boolean) {
            val deadline = System.nanoTime() + seconds * 1_000_000_000L
            while (!condition()) {
                check(System.nanoTime() < deadline) { "timed out waiting for $what; state is ${receiver.state}, picture ${surface.videoSize}" }
                Thread.sleep(50)
            }
            println("OK: $what")
        }
        fun idle() = receiver.state is AndroidState.Idle
        fun save(name: String) = ImageIO.write(surface.snapshot()!!, "png", File(pictures, name))

        try {
            receiver.start()
            receiver.pair(pairing, code)
            // An emulator cannot be found by searching the network, so Ferry pairs and then asks which phone.
            waitFor("pairing") { idle() && preferences.phones.size == 1 }
            check(preferences.phones.single().id.startsWith("adb-")) { "odd id: ${preferences.phones}" }

            receiver.connect(address)
            waitFor("mirroring") { receiver.state is AndroidState.Mirroring }
            waitFor("an upright picture") { surface.videoSize?.let { (w, h) -> h > w } == true && surface.snapshot() != null }
            Thread.sleep(2_000)
            save("upright.png")
            val picture = surface.snapshot()!!
            val colours = (0 until 2_000).map { picture.getRGB(it * 37 % picture.width, it * 53 % picture.height) }.toSet().size
            check(colours > 1) { "the picture is blank" }

            val soundBefore = sound.get()
            val from = System.nanoTime()
            Thread.sleep(4_000)
            val expected = (System.nanoTime() - from) / 1_000_000 * 192
            val arrived = sound.get() - soundBefore
            check(arrived > expected * 0.9 && arrived < expected * 1.1) { "sound does not arrive steadily: $arrived of $expected bytes" }
            println("OK: sound arrives steadily")

            check(ProcessBuilder("sh", "-c", turn).inheritIO().start().waitFor() == 0)
            waitFor("the picture to turn with the phone") { surface.videoSize?.let { (w, h) -> w > h } == true }
            Thread.sleep(2_000)
            save("turned.png")
            println("Shown ${StreamStats.videoShown} pictures")

            receiver.disconnect()
            check(idle() && surface.videoSize != null)
            Thread.sleep(2_000)
            preferences.quality = Quality.SMOOTH
            preferences.sound = false
            surface.clear()
            receiver.connect(address)
            waitFor("mirroring again, smaller and without sound") {
                receiver.state is AndroidState.Mirroring && surface.videoSize?.let { (w, h) -> maxOf(w, h) in 1..1280 } == true
            }
            preferences.quality = Quality.STANDARD
            receiver.reconnect()
            waitFor("changing the picture's quality while mirroring") {
                receiver.state is AndroidState.Mirroring && surface.videoSize?.let { (w, h) -> maxOf(w, h) > 1280 } == true
            }
            receiver.disconnect()
            Thread.sleep(1_500)
            println("adb: " + tools.run("disconnect", address).text)
            surface.clear()
            receiver.connect(address)
            waitFor("mirroring again on a new connection") { receiver.state is AndroidState.Mirroring && surface.videoSize != null }
            receiver.shutdown()
            println("OK: Ferry mirrors a real Android")
            exitProcess(0)
        } catch (e: Throwable) {
            e.printStackTrace()
            exitProcess(1)
        }
    }
}
