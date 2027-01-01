package com.ferry.windows.android

import com.ferry.receiver.airplay.StreamStats
import com.ferry.receiver.airplay.VideoDecoder
import com.ferry.receiver.util.Logger
import com.ferry.windows.VideoSurface
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.random.Random

/** What to ask the phone for. [maxSize] limits the picture's longer side. */
internal data class StreamSettings(val maxSize: Int, val bitRate: Int, val sound: Boolean)

/** One piece of the stream from the phone. */
internal sealed interface StreamPacket {
    /** The picture has this size from here on: sent at the start and whenever the phone is turned. */
    class Size(val width: Int, val height: Int) : StreamPacket
    /** [isConfig]: not a picture or sound itself, but what the decoder needs for the ones after it. */
    class Data(val bytes: ByteArray, val isConfig: Boolean, val isKeyframe: Boolean, val timeUs: Long) : StreamPacket

    companion object {
        private const val MAX_BYTES = 32 * 1024 * 1024

        /** Reads the next one. The format is scrcpy's; see Streamer.java in its server. */
        fun read(input: DataInputStream): StreamPacket {
            val first = input.readInt()
            val second = input.readInt()
            val third = input.readInt()
            if (first < 0) return Size(second, third)
            if (third !in 0..MAX_BYTES) throw IOException("the stream from the phone is damaged")
            return Data(
                ByteArray(third).also(input::readFully),
                isConfig = first and (1 shl 30) != 0,
                isKeyframe = first and (1 shl 29) != 0,
                timeUs = ((first and 0x1FFFFFFF).toLong() shl 32) or (second.toLong() and 0xFFFFFFFF),
            )
        }
    }
}

/**
 * Mirrors one phone that adb is connected to as [serial].
 *
 * scrcpy's program runs on the phone for as long as this lasts and deletes itself afterwards; nothing
 * is installed. It sends H.264 video and plain PCM sound through adb's encrypted connection.
 */
internal class AndroidSession(
    private val tools: AndroidTools,
    private val serial: String,
    private val settings: StreamSettings,
    private val surface: VideoSurface,
    /** The session ended by itself: the phone went away or turned Wireless debugging off. Once, any thread. */
    private val onEnded: () -> Unit,
) : AutoCloseable {

    private val closed = AtomicBoolean()
    private val sockets = ArrayList<Socket>()
    private var process: Process? = null
    private var tunnel = 0
    @Volatile private var lastDataMs = System.currentTimeMillis()

    /** The phone's model, such as "Pixel 11". Known once [start] returns. */
    var model = ""
        private set

    /** Starts mirroring. Blocks until the phone is sending, or throws if it will not. */
    fun start() {
        try {
            val id = "%08x".format(Random.nextInt(1, Int.MAX_VALUE))
            // Named for this session, because the previous one may not have finished deleting its own.
            val program = "/data/local/tmp/ferry-$id.jar"
            val pushed = tools.run("-s", serial, "push", tools.phoneProgram.path, program, timeoutS = 30)
            if (!pushed.ok) throw IOException("could not copy the sending program to the phone: ${pushed.text}")
            val forwarded = tools.run("-s", serial, "forward", "tcp:0", "localabstract:scrcpy_$id")
            tunnel = forwarded.text.lines().last().trim().toIntOrNull()
                ?: throw IOException("could not open a channel to the phone: ${forwarded.text}")
            startProgram(program, id)

            val video = connectFirst()
            val sound = if (settings.sound) connect() else null
            // Nothing is sent on this one. Its being open is what lets the phone's screen be woken and kept on.
            val control = connect()
            tools.run("-s", serial, "forward", "--remove", "tcp:$tunnel")
            tunnel = 0

            val input = DataInputStream(video.getInputStream().buffered(BUFFER))
            model = ByteArray(NAME_BYTES).also(input::readFully).takeWhile { it != 0.toByte() }.toByteArray().decodeToString()
            StreamStats.resetStreams()
            StreamStats.videoLinkUp = true
            lastDataMs = System.currentTimeMillis()
            stream("FerryPhoneVideo") { playVideo(input) }
            if (sound != null) stream("FerryPhoneSound") { playSound(DataInputStream(sound.getInputStream().buffered(BUFFER))) }
            stream("FerryPhoneControl") { control.getInputStream().copyTo(java.io.OutputStream.nullOutputStream()) }
            thread(name = "FerryPhoneWatch", isDaemon = true) { watch() }
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    private fun startProgram(program: String, id: String) {
        val options = listOf(
            "scid=$id", "log_level=info", "tunnel_forward=true",
            "max_size=${settings.maxSize}", "video_bit_rate=${settings.bitRate}", "max_fps=60",
            // Plain sound: no more than a fifth of the video's data, nothing to decode, and no added delay.
            if (settings.sound) "audio_codec=raw" else "audio=false",
            "clipboard_autosync=false", "keep_active=true",
        )
        val started = tools.open(
            "-s", serial, "shell",
            "CLASSPATH=$program app_process / com.genymobile.scrcpy.Server ${tools.serverVersion} " + options.joinToString(" "),
        )
        process = started
        thread(name = "FerryPhoneLog", isDaemon = true) {
            runCatching { started.inputStream.bufferedReader().forEachLine { if (it.isNotBlank()) Logger.i("Android: phone says: $it") } }
        }
    }

    /**
     * adb accepts a connection even before the program on the phone is listening, and then drops it.
     * So the program sends one byte on the first connection, and until that comes, try again.
     */
    private fun connectFirst(): Socket {
        val deadline = System.nanoTime() + START_TIMEOUT_S * 1_000_000_000L
        while (!closed.get()) {
            val socket = connect()
            val answered = runCatching { socket.soTimeout = 5_000; socket.getInputStream().read() }.getOrDefault(-1) >= 0
            if (answered) return socket.also { it.soTimeout = 0 }
            synchronized(sockets) { sockets -= socket }
            socket.close()
            if (process?.isAlive != true) throw IOException("the sending program stopped on the phone")
            if (System.nanoTime() > deadline) throw IOException("the phone did not start sending")
            Thread.sleep(100)
        }
        throw IOException("cancelled")
    }

    private fun connect(): Socket {
        val socket = Socket()
        synchronized(sockets) {
            if (closed.get()) throw IOException("cancelled")
            sockets += socket
        }
        socket.receiveBufferSize = BUFFER
        socket.connect(InetSocketAddress("127.0.0.1", tunnel), 5_000)
        return socket
    }

    private fun stream(name: String, play: () -> Unit) = thread(name = name, isDaemon = true, priority = Thread.MAX_PRIORITY - 1) {
        runCatching(play).onFailure { if (!closed.get()) Logger.i("Android: $name ended: $it") }
        end()
    }

    private fun playVideo(input: DataInputStream) {
        val codec = input.readInt()
        if (codec != H264) throw IOException("the phone cannot send its screen (code $codec)")
        val decoder = VideoDecoder(surface)
        try {
            // Size and settings come in the stream itself, again each time the phone is turned.
            decoder.initialize(ByteArray(0), ByteArray(0), 0, 0)
            StreamStats.decoderState = "ok"
            var config = ByteArray(0)
            var countedFrom = System.nanoTime()
            var counted = 0
            var shownBefore = StreamStats.videoShown
            while (true) {
                when (val packet = StreamPacket.read(input)) {
                    is StreamPacket.Size -> Logger.i("Android: picture is ${packet.width}x${packet.height}")
                    is StreamPacket.Data -> if (packet.isConfig) config = packet.bytes else {
                        lastDataMs = System.currentTimeMillis()
                        StreamStats.videoLastArrivalMs = lastDataMs
                        decoder.decodeNalUnit(config + packet.bytes, packet.timeUs, keyframe = packet.isKeyframe)
                        config = ByteArray(0)
                        counted++
                    }
                }
                val elapsed = System.nanoTime() - countedFrom
                if (elapsed >= 1_000_000_000) {
                    StreamStats.videoFps = (counted * 1_000_000_000L / elapsed).toInt()
                    StreamStats.videoShownFps = ((StreamStats.videoShown - shownBefore) * 1_000_000_000L / elapsed).toInt()
                    shownBefore = StreamStats.videoShown
                    countedFrom += elapsed
                    counted = 0
                }
            }
        } finally {
            decoder.release()
        }
    }

    private fun playSound(input: DataInputStream) {
        if (input.readInt() != RAW_SOUND) {
            // Some phones refuse to share their sound. The picture goes on without it.
            Logger.w("Android: the phone does not share its sound")
            while (input.read() >= 0) Unit
            return
        }
        PhoneSound().use { sound ->
            while (true) {
                val packet = StreamPacket.read(input)
                lastDataMs = System.currentTimeMillis()
                if (packet is StreamPacket.Data && !packet.isConfig) sound.play(packet.bytes)
            }
        }
    }

    /**
     * A phone that leaves the Wi-Fi does not say so, and the connection would stay open for minutes
     * with a frozen picture. Silence alone proves nothing, as a still screen sends little; so ask.
     */
    private fun watch() {
        while (!closed.get()) {
            Thread.sleep(1_000)
            if (System.currentTimeMillis() - lastDataMs < SILENCE_MS || closed.get()) continue
            val alive = runCatching { tools.run("-s", serial, "shell", "echo here", timeoutS = 5).text.contains("here") }.getOrDefault(false)
            if (alive) lastDataMs = System.currentTimeMillis() else {
                Logger.i("Android: the phone no longer answers")
                end()
            }
        }
    }

    private fun end() {
        if (shutDown()) onEnded()
    }

    /** Ends the session without calling [onEnded]. */
    override fun close() { shutDown() }

    /** True if this call is the one that ended it. */
    private fun shutDown(): Boolean {
        if (!closed.compareAndSet(false, true)) return false
        // The program on the phone ends, and tidies up after itself, when its connections close.
        synchronized(sockets) { sockets.forEach { runCatching { it.close() } } }
        process?.let { if (!it.waitFor(1, TimeUnit.SECONDS)) it.destroyForcibly() }
        if (tunnel != 0) runCatching { tools.run("-s", serial, "forward", "--remove", "tcp:$tunnel", timeoutS = 3) }
        StreamStats.resetStreams()
        return true
    }

    companion object {
        const val NAME_BYTES = 64
        const val H264 = 0x68_32_36_34
        const val RAW_SOUND = 0x00_72_61_77
        private const val BUFFER = 256 * 1024
        private const val START_TIMEOUT_S = 20
        private const val SILENCE_MS = 5_000
    }
}
