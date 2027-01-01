package com.ferry.windows

import android.net.LanAddresses
import com.ferry.receiver.airplay.StreamStats
import com.ferry.receiver.util.Logger
import java.awt.GraphicsEnvironment
import java.io.File
import java.net.NetworkInterface
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.sound.sampled.AudioSystem
import javax.swing.SwingUtilities
import javax.swing.filechooser.FileSystemView
import kotlin.concurrent.thread

/** Finding out what went wrong on a PC nobody else can see: crash traces and the debug report. */
internal class Diagnostics(private val dataDirectory: File) {

    /** Exists while Ferry runs. Still there at the next start means the last run did not end properly. */
    private val running = File(dataDirectory, "running")

    /** True if the last run crashed, was killed, or the PC lost power. Call once, at the start. */
    fun startedAfterCrash(): Boolean {
        val crashed = running.exists()
        runCatching { dataDirectory.mkdirs(); running.writeText("") }
        // Runs however Ferry ends normally, including Windows shutting down, but not in a crash.
        Runtime.getRuntime().addShutdownHook(Thread { running.delete() })
        return crashed
    }

    /** Logs what every thread is doing if the window stops responding, which leaves no other trace. */
    fun watchForFreezes() = thread(name = "FerryFreezeWatch", isDaemon = true) {
        while (true) {
            val answered = java.util.concurrent.CountDownLatch(1)
            SwingUtilities.invokeLater { answered.countDown() }
            if (!answered.await(FREEZE_S, TimeUnit.SECONDS)) {
                Logger.e("The window has not responded for $FREEZE_S seconds. Threads:\n${threads()}")
                answered.await()
                Logger.i("The window is responding again")
            }
            Thread.sleep(2_000)
        }
    }

    /** Collects everything useful into one zip file. Takes some seconds: not for the window's thread. */
    fun saveReport(preferences: Preferences, directory: File = FileSystemView.getFileSystemView().homeDirectory): File {
        val time = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss"))
        val report = File(directory, "Ferry-debug-$time.zip")
        ZipOutputStream(report.outputStream().buffered()).use { zip ->
            fun entry(name: String, write: () -> Unit) { zip.putNextEntry(ZipEntry(name)); write(); zip.closeEntry() }
            entry("about.txt") { zip.write(describe(preferences).toByteArray()) }
            // Named one by one: the settings folder also holds this PC's private pairing key.
            val logs = listOf("ferry.log", "ferry-previous.log").map { File(dataDirectory, it) }
            (logs + crashFiles()).filter { it.isFile }.forEach { file ->
                entry(file.name) { file.inputStream().use { it.copyTo(zip) } }
            }
        }
        return report
    }

    /** What Java writes when the program itself is brought down, for instance inside FFmpeg. */
    private fun crashFiles(): List<File> = programDirectory?.listFiles()
        ?.filter { it.name.startsWith("crash-") }?.sortedByDescending { it.lastModified() }?.take(3).orEmpty()

    private fun describe(preferences: Preferences) = buildString {
        fun section(title: String, content: () -> Any?) {
            append("== ").append(title).append('\n')
            append(runCatching { content() }.getOrElse { "could not be read: $it" }).append("\n\n")
        }
        section("Ferry") {
            "version ${System.getProperty("ferry.version")}\nname ${preferences.name}\npicture ${preferences.quality}\n" +
                "stretch ${preferences.stretch}\nsound ${preferences.sound}\nweak Wi-Fi ${preferences.smoothWifi}\nalways on top ${preferences.alwaysOnTop}\n" +
                "set to ${preferences.source.label}, ${preferences.phones.size} Android phones paired"
        }
        section("PC") {
            val memory = Runtime.getRuntime()
            "${System.getProperty("os.name")} ${System.getProperty("os.version")} ${System.getProperty("os.arch")}\n" +
                "Java ${System.getProperty("java.vm.version")}\n${memory.availableProcessors()} processors\n" +
                "memory used ${(memory.totalMemory() - memory.freeMemory()) shr 20} of ${memory.maxMemory() shr 20} MB"
        }
        section("Screens") {
            GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.joinToString("\n") {
                "${it.displayMode.width}x${it.displayMode.height} ${it.displayMode.refreshRate} Hz, " +
                    "scale ${it.defaultConfiguration.defaultTransform.scaleX}"
            }
        }
        section("Sound devices") { AudioSystem.getMixerInfo().joinToString("\n") { it.name } }
        section("Network adapters in use") {
            NetworkInterface.getNetworkInterfaces().asSequence().filter { it.isUp }.joinToString("\n") { adapter ->
                "${adapter.name} (${adapter.displayName}): ${adapter.interfaceAddresses.joinToString { it.address.hostAddress }}"
            }
        }
        section("Announcing on") { LanAddresses.current().joinToString { it.hostAddress } }
        if (isWindows) {
            section("Network type (a Public network is often blocked)") {
                powershell("Get-NetConnectionProfile | Format-List InterfaceAlias,NetworkCategory,IPv4Connectivity")
            }
            section("Firewall rules for Ferry") {
                val program = ProcessHandle.current().info().command().get().replace("'", "''")
                "$program\n" + powershell(
                    "Get-NetFirewallApplicationFilter -Program '$program' -ErrorAction SilentlyContinue | " +
                        "Get-NetFirewallRule | Format-Table DisplayName,Enabled,Direction,Action,Profile -AutoSize"
                ).ifEmpty { "none: Windows has not been told to let Ferry through" }
            }
        }
        section("Stream") { StreamStats.summary() }
        section("Threads") { threads() }
    }

    private fun powershell(command: String): String {
        val output = File.createTempFile("ferry", ".txt")
        try {
            val process = ProcessBuilder("powershell", "-NoProfile", "-NonInteractive", "-Command", command)
                .redirectErrorStream(true).redirectOutput(output).start()
            process.outputStream.close()
            if (!process.waitFor(30, TimeUnit.SECONDS)) { process.destroyForcibly(); return "no answer from Windows" }
            return output.readText().trim()
        } finally {
            output.delete()
        }
    }

    private fun threads() = Thread.getAllStackTraces().entries.sortedBy { it.key.name }
        .joinToString("\n") { (thread, stack) -> "${thread.name} (${thread.state})" + stack.joinToString("") { "\n    at $it" } }

    companion object {
        private const val FREEZE_S = 5L

        /** Where the packaged program's files are, which is where Java is told to put crash files. */
        private val programDirectory: File? = System.getProperty("ferry.directory")?.let(::File)
    }
}
