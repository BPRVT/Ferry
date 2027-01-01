package com.ferry.windows.android

import com.ferry.receiver.util.Logger
import com.ferry.windows.isWindows
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

/** What an adb command printed, and whether it reported success. */
internal class Answer(val ok: Boolean, val text: String)

/**
 * Google's adb, which is how a PC reaches an Android phone that has Wireless debugging turned on, and
 * scrcpy's small phone-side program, which adb starts there to send the screen.
 *
 * Ferry runs its own private copy of adb, on its own port and with its USB and network searching off.
 * So it never disturbs an adb the user has for something else, and it listens only to this PC, which
 * means no second question from Windows Firewall. Finding phones is [PhoneFinder]'s job.
 *
 * Calls block; not for the window's thread.
 */
internal class AndroidTools(private val directory: File) : AutoCloseable {

    val serverVersion: String = resource("version").use { it.readBytes() }.decodeToString().trim()
    val phoneProgram = File(directory, "scrcpy-server")
    private val adb = File(directory, if (isWindows) "adb.exe" else "adb")
    private var daemon: Process? = null
    private var closed = false
    private val running = HashSet<Process>()

    /** Starts adb if it is not running. */
    fun start(): Unit = synchronized(this) {
        check(!closed) { "closed" }
        if (daemon?.isAlive == true) return
        unpack()
        // One left behind by a Ferry that crashed would hold the port, and might be an older version.
        if (isListening()) {
            launch("kill-server").waitFor(5, TimeUnit.SECONDS)
            waitUntil(3_000) { !isListening() }
        }
        // Started by us, rather than left for the first command to start in the background: one started
        // that way keeps hold of that command's output, which then never ends, and outlives Ferry.
        val log = File(directory, "adb.log")
        val started = ProcessBuilder(adb.path, "server", "nodaemon").withSettings()
            .redirectErrorStream(true).redirectOutput(log).start()
        daemon = started
        waitUntil(15_000) { isListening() || !started.isAlive }
        if (!started.isAlive || !isListening()) throw IOException("adb did not start: ${log.readText().take(500)}")
        Logger.i("Android: adb ready")
    }

    private fun isListening() = runCatching {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", PORT), 500) }
    }.isSuccess

    private fun waitUntil(ms: Long, condition: () -> Boolean) {
        val deadline = System.nanoTime() + ms * 1_000_000
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(50)
    }

    private fun unpack() {
        directory.mkdirs()
        val names = if (isWindows) listOf("adb.exe", "AdbWinApi.dll", "AdbWinUsbApi.dll") else listOf("adb")
        (names + "scrcpy-server").forEach { name ->
            val wanted = resource(name).use { it.readBytes() }
            val file = File(directory, name)
            if (file.isFile && file.readBytes().contentEquals(wanted)) return@forEach
            file.writeBytes(wanted)
            file.setExecutable(true)
        }
    }

    private fun resource(name: String) =
        AndroidTools::class.java.getResourceAsStream("/android-tools/$name") ?: error("android-tools/$name is missing from Ferry")

    private fun ProcessBuilder.withSettings() = apply {
        environment().keys.removeAll { it.startsWith("ADB_") || it.startsWith("ANDROID_") }
        environment() += mapOf("ANDROID_ADB_SERVER_PORT" to "$PORT", "ADB_MDNS" to "0", "ADB_USB" to "0")
    }

    private fun launch(vararg command: String): Process =
        ProcessBuilder(adb.path, *command).withSettings().redirectErrorStream(true).start()
            .also { it.outputStream.close() }

    /** Runs one adb command to its end. */
    fun run(vararg command: String, timeoutS: Long = 15): Answer {
        start()
        val process = synchronized(this) {
            check(!closed) { "closed" }
            launch(*command).also { running += it }
        }
        try {
            val output = java.util.concurrent.CompletableFuture.supplyAsync { process.inputStream.readBytes().decodeToString().trim() }
            if (!process.waitFor(timeoutS, TimeUnit.SECONDS)) return Answer(false, "no answer within $timeoutS seconds")
            return Answer(process.exitValue() == 0, output.get(5, TimeUnit.SECONDS))
        } finally {
            process.destroyForcibly()
            synchronized(this) { running -= process }
        }
    }

    /** Starts a command that keeps running; the caller must end it. Its output is the process's input stream. */
    fun open(vararg command: String): Process {
        start()
        return launch(*command)
    }

    /** Ends any command in progress, so that whoever is waiting for it stops waiting. */
    fun interrupt() = synchronized(this) { running.forEach { it.destroyForcibly() } }

    /** Ends adb. It must not outlive Ferry: a running adb.exe cannot be replaced by an update. */
    override fun close(): Unit = synchronized(this) {
        closed = true
        interrupt()
        daemon?.destroyForcibly()?.waitFor(3, TimeUnit.SECONDS)
        daemon = null
    }

    companion object {
        /** Not adb's usual 5037, which belongs to Android Studio and the like. */
        const val PORT = 15037
    }
}
