package com.ferry.windows

import android.net.LanAddresses
import com.ferry.windows.android.AndroidSession
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.sin

/**
 * Plays an Android phone: the phone's side of Google's adb protocol, for the real adb to connect to,
 * and scrcpy's stream format on top of it.
 *
 * Two things it cannot stand in for are pairing and scrcpy's program itself, which need a real
 * Android. AndroidCheck covers those.
 */
class FakeAndroid(private val model: String = "Pixel 11") : Closeable {

    private val server = ServerSocket(0)
    val port: Int get() = server.localPort
    private val connections = CopyOnWriteArrayList<Connection>()
    private var announced: List<JmDNS> = emptyList()

    /** What the sending program was started with. */
    @Volatile var startedWith = ""
    /** Files copied to the phone. */
    val files = ConcurrentHashMap<String, ByteArray>()
    /** The program takes a moment to start; until then, connections to it are turned away. */
    var startDelayMs = 300L

    @Volatile private var video: Stream? = null
    @Volatile private var sound: Stream? = null
    private var opened = 0

    val isMirroring: Boolean get() = video != null

    init { thread(isDaemon = true) { runCatching { while (true) connections += Connection(server.accept()) } } }

    /** Announces itself as a phone with Wireless debugging turned on does. */
    fun announce(id: String) {
        announced = LanAddresses.current().map { address ->
            JmDNS.create(address).also { it.registerService(ServiceInfo.create("_adb-tls-connect._tcp.local.", id, port, 0, 0, mapOf("v" to "ADB_SECURE_SERVICE_VERSION"))) }
        }
    }

    fun turnTo(width: Int, height: Int) = video!!.write(ByteBuffer.allocate(12).putInt(1 shl 31).putInt(width).putInt(height).array())

    /** Sends a clip the way Android's encoder does: its settings separately, ahead of the first picture. */
    fun play(clip: Clip, fps: Int = 60) {
        val out = video!!
        clip.frames.forEachIndexed { i, frame ->
            if (i == 0) out.packet(CONFIG, START_CODE + clip.sps + START_CODE + clip.pps)
            out.packet((if (i == 0) KEYFRAME else 0L) or (i * 1_000_000L / fps), START_CODE + frame)
            Thread.sleep(1000L / fps)
        }
    }

    /** 440 Hz on the left, 880 Hz on the right, sent in real time. */
    fun playTones(seconds: Double) {
        val out = sound!!
        val started = System.nanoTime()
        repeat((seconds * 48_000 / 1024).toInt()) { n ->
            val pcm = ByteBuffer.allocate(1024 * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until 1024) {
                val t = (n * 1024 + i) / 48_000.0
                pcm.putShort((8000 * sin(2 * PI * 440 * t)).toInt().toShort()).putShort((8000 * sin(2 * PI * 880 * t)).toInt().toShort())
            }
            out.packet(n * 1024 * 1_000_000L / 48_000, pcm.array())
            val ahead = (n + 1) * 1024 * 1_000_000_000L / 48_000 - (System.nanoTime() - started)
            if (ahead > 0) Thread.sleep(ahead / 1_000_000)
        }
    }

    /** Ends the way a phone does when Wireless debugging is turned off. */
    fun hangUp() = connections.forEach { it.close() }

    override fun close() {
        server.close()
        hangUp()
        announced.forEach { it.close() }
    }

    private fun Stream.packet(timeAndFlags: Long, data: ByteArray) =
        write(ByteBuffer.allocate(12 + data.size).putLong(timeAndFlags).putInt(data.size).put(data).array())

    /** One of the things adb has going on over its one connection. */
    private inner class Stream(private val connection: Connection, val id: Int, val peer: Int) {
        val received = LinkedBlockingQueue<ByteArray>()
        private val acknowledged = LinkedBlockingQueue<Unit>()
        @Volatile var closed = false

        fun write(data: ByteArray) = data.toList().chunked(64 * 1024).forEach { part ->
            if (closed) throw java.io.IOException("closed")
            connection.send(WRTE, id, peer, part.toByteArray())
            while (acknowledged.poll(100, TimeUnit.MILLISECONDS) == null) if (closed) throw java.io.IOException("closed")
        }
        fun acknowledge() { acknowledged += Unit }
        fun close() { if (!closed) { closed = true; connection.send(CLSE, id, peer) } }
    }

    private inner class Connection(private val socket: Socket) : Closeable {
        private val output = DataOutputStream(socket.getOutputStream())
        private val streams = ConcurrentHashMap<Int, Stream>()
        private var nextId = 1

        init { thread(isDaemon = true) { runCatching { serve() }; close() } }

        fun send(command: Int, first: Int, second: Int, data: ByteArray = ByteArray(0)) = synchronized(output) {
            val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(command).putInt(first).putInt(second).putInt(data.size).putInt(data.sumOf { it.toInt() and 0xFF }).putInt(command.inv())
            output.write(header.array() + data)
            output.flush()
        }

        private fun serve() {
            val input = DataInputStream(socket.getInputStream().buffered())
            while (true) {
                val header = ByteBuffer.wrap(ByteArray(24).also(input::readFully)).order(ByteOrder.LITTLE_ENDIAN)
                val command = header.int; val theirs = header.int; val ours = header.int
                val data = ByteArray(header.int).also(input::readFully)
                when (command) {
                    CNXN -> send(CNXN, 0x01000001, 256 * 1024, "device::ro.product.name=fake;ro.product.model=$model;ro.product.device=fake;features=".toByteArray())
                    OPEN -> open(theirs, data.decodeToString().trimEnd('\u0000'))
                    OKAY -> streams[ours]?.acknowledge()
                    WRTE -> streams[ours]?.let { send(OKAY, ours, theirs); it.received += data }
                    CLSE -> streams.remove(ours)?.let { stream -> stream.closed = true; if (video === stream) { video = null; opened = 0 } }
                }
            }
        }

        private fun open(peer: Int, service: String) {
            val isProgram = service.startsWith("localabstract:scrcpy_")
            if (isProgram && !(startedWith.contains("scid=" + service.substringAfterLast('_')) && System.currentTimeMillis() > programReadyAt)) {
                return send(CLSE, 0, peer)
            }
            val stream = Stream(this, nextId++, peer)
            streams[stream.id] = stream
            send(OKAY, stream.id, peer)
            thread(isDaemon = true) {
                runCatching {
                    when {
                        isProgram -> program(stream)
                        service.startsWith("shell:") -> shell(stream, service.removePrefix("shell:"))
                        service.startsWith("sync:") -> receiveFiles(stream)
                        else -> stream.close()
                    }
                }
            }
        }

        private var programReadyAt = Long.MAX_VALUE

        private fun shell(stream: Stream, command: String) {
            if ("com.genymobile.scrcpy.Server" in command) {
                startedWith = command
                opened = 0
                programReadyAt = System.currentTimeMillis() + startDelayMs
                stream.write("[server] INFO: Device: [Fake] $model (Android 17)\n".toByteArray())
                while (!stream.closed) Thread.sleep(50)
                return
            }
            val answer = when {
                "device_name" in command -> model
                command.startsWith("echo ") -> command.removePrefix("echo ")
                else -> ""
            }
            stream.write("$answer\n".toByteArray())
            stream.close()
        }

        /** The program's connections come in a fixed order: video, sound if wanted, control. */
        private fun program(stream: Stream) {
            val wantsSound = "audio=false" !in startedWith
            when (opened++) {
                0 -> {
                    stream.write(byteArrayOf(0))
                    stream.write(model.toByteArray().copyOf(AndroidSession.NAME_BYTES))
                    stream.write(ByteBuffer.allocate(4).putInt(AndroidSession.H264).array())
                    video = stream
                }
                1 -> if (wantsSound) {
                    stream.write(ByteBuffer.allocate(4).putInt(AndroidSession.RAW_SOUND).array())
                    sound = stream
                }
            }
        }

        private fun receiveFiles(stream: Stream) {
            val buffer = ByteArrayOutputStream()
            fun take(count: Int): ByteArray {
                while (buffer.size() < count) buffer.write(stream.received.take())
                val all = buffer.toByteArray()
                buffer.reset()
                buffer.write(all, count, all.size - count)
                return all.copyOf(count)
            }
            fun number() = ByteBuffer.wrap(take(4)).order(ByteOrder.LITTLE_ENDIAN).int
            var path = ""
            val content = ByteArrayOutputStream()
            while (true) when (take(4).decodeToString()) {
                "STAT" -> { take(number()); stream.write("STAT".toByteArray() + ByteArray(12)) }
                "SEND" -> { path = take(number()).decodeToString().substringBeforeLast(','); content.reset() }
                "DATA" -> content.write(take(number()))
                "DONE" -> { number(); files[path] = content.toByteArray(); stream.write("OKAY".toByteArray() + ByteArray(4)) }
                else -> return stream.close()
            }
        }

        override fun close() {
            streams.values.forEach { it.closed = true }
            streams.clear()
            video = null
            runCatching { socket.close() }
        }
    }

    private companion object {
        val START_CODE = byteArrayOf(0, 0, 0, 1)
        const val CNXN = 0x4e584e43
        const val OPEN = 0x4e45504f
        const val OKAY = 0x59414b4f
        const val CLSE = 0x45534c43
        const val WRTE = 0x45545257
        const val CONFIG = 1L shl 62
        const val KEYFRAME = 1L shl 61
    }
}

/** `./gradlew -p windows fakeAndroid`: a phone for a Ferry on this PC to find, which already knows it. */
object FakeAndroidMain {
    /** Put `phones=adb-FAKE-phone|Test phone` in Ferry's settings.properties to make them acquainted. */
    private const val ID = "adb-FAKE-phone"

    @JvmStatic fun main(args: Array<String>) {
        val seconds = args.firstOrNull()?.toInt() ?: 60
        prepareRuntime()
        FakeAndroid("Test phone").use { phone ->
            phone.announce(ID)
            println("Waiting for Ferry to choose this phone")
            val deadline = System.nanoTime() + 60_000_000_000
            while (!phone.isMirroring) {
                check(System.nanoTime() < deadline) { "Ferry did not connect within a minute" }
                Thread.sleep(50)
            }
            println("Mirroring")
            val tones = thread(isDaemon = true) { phone.playTones(seconds.toDouble()) }
            val clips = listOf(Clip("portrait.h264"), Clip("landscape.h264"))
            val started = System.nanoTime()
            while (System.nanoTime() - started < seconds * 1_000_000_000L) {
                phone.play(clips[if (System.nanoTime() - started < seconds * 500_000_000L) 0 else 1])
            }
            tones.join(1_000)
        }
        println("Done")
        kotlin.system.exitProcess(0)
    }
}
