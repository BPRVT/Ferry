package com.ferry.windows

import com.ferry.receiver.util.Logger
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinBase
import timber.log.Timber
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.time.LocalTime
import java.util.Locale
import java.util.concurrent.Executors

internal val isWindows = System.getProperty("os.name").startsWith("Windows")

/**
 * Must run before anything else in the process.
 *
 * Coroutines look for a class named android.os.Build to tell whether they are on Android. Ferry has
 * one — a stand-in, see src/main/kotlin/android — so they have to be told to look properly instead,
 * or they never find the window's thread and every status update is lost.
 */
internal fun prepareRuntime() {
    // Where FFmpeg's libraries are unpacked on first run; by default, a folder in the user's home.
    System.setProperty("org.bytedeco.javacpp.cachedir", File(dataDirectory(), "libraries").path)
    System.setProperty("kotlinx.coroutines.fast.service.loader", "false")
    // AirPlay numbers use a decimal point; with, say, German formatting Java would write a comma.
    Locale.setDefault(Locale.Category.FORMAT, Locale.ROOT)
}

/** Settings and the log: %LOCALAPPDATA%\Ferry. FERRY_HOME overrides it, for tests. */
internal fun dataDirectory(): File {
    System.getenv("FERRY_HOME")?.let { return File(it) }
    val base = System.getenv("LOCALAPPDATA")?.let(::File) ?: File(System.getProperty("user.home"), ".local/share")
    // Not "Ferry": that is where the installer puts the program, and uninstalling clears it.
    return File(base, "FerryData")
}

/** Keeps the laptop's screen on while mirroring: watching a phone is not "activity" to Windows. */
internal object KeepAwake {
    // Windows ties the request to the thread that made it, so one thread makes them all.
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "FerryKeepAwake").apply { isDaemon = true } }
    private var on = false

    fun set(enabled: Boolean) {
        if (!isWindows) return
        worker.execute {
            if (enabled == on) return@execute
            on = enabled
            val flags = if (enabled) WinBase.ES_CONTINUOUS or WinBase.ES_DISPLAY_REQUIRED or WinBase.ES_SYSTEM_REQUIRED
                        else WinBase.ES_CONTINUOUS
            runCatching { Kernel32.INSTANCE.SetThreadExecutionState(flags) }
                .onFailure { Logger.w("Could not change the screen-off timer: ${it.message}") }
        }
    }
}

/** Writes the receiver's log to ferry.log, keeping the previous run's as ferry-previous.log. */
internal class FileLog(directory: File) : Timber.Tree() {
    private val file = File(directory, "ferry.log")
    private val writer: PrintWriter
    private var written = 0L

    init {
        directory.mkdirs()
        val previous = File(directory, "ferry-previous.log")
        if (file.exists()) { previous.delete(); file.renameTo(previous) }
        writer = PrintWriter(file.bufferedWriter())
    }

    override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
        if (priority < INFO) return
        val line = buildString {
            append(LocalTime.now().toString().take(12)).append(' ').append("  VDIWE"[priority.coerceIn(2, 6)]).append(' ')
            append(message)
            if (t != null) append('\n').append(StringWriter().also { t.printStackTrace(PrintWriter(it)) })
        }
        synchronized(writer) {
            if (written > MAX_CHARS) return
            written += line.length
            writer.println(line)
            writer.flush()
        }
    }

    private companion object {
        const val INFO = 4
        const val MAX_CHARS = 5_000_000L
    }
}
