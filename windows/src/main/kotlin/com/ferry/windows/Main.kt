package com.ferry.windows

import android.net.LanAddresses
import com.ferry.receiver.airplay.MdnsService
import com.ferry.receiver.airplay.StreamStats
import com.ferry.receiver.airplay.VideoDecoder
import com.ferry.receiver.service.ProtocolState
import com.ferry.receiver.util.Logger
import org.bytedeco.ffmpeg.global.avutil.AV_LOG_FATAL
import org.bytedeco.ffmpeg.global.avutil.av_log_set_level
import timber.log.Timber
import java.awt.Component
import java.awt.Desktop
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import javax.swing.ButtonGroup
import javax.swing.JCheckBoxMenuItem
import javax.swing.JFrame
import javax.swing.JMenu
import javax.swing.JMenuItem
import javax.swing.JOptionPane
import javax.swing.JPopupMenu
import javax.swing.JRadioButtonMenuItem
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.UIManager
import kotlin.concurrent.thread
import kotlin.system.exitProcess

fun main() {
    prepareRuntime()
    val dataDirectory = dataDirectory()
    // Before the log is opened, or a second Ferry would wipe the log of the one already running.
    val portIsFree = portIsFree()
    val log = if (portIsFree) runCatching { FileLog(dataDirectory).also { Timber.plant(it) } }.getOrNull() else null
    Thread.setDefaultUncaughtExceptionHandler { where, error -> Logger.e("Unexpected error on ${where.name}", error) }
    SwingUtilities.invokeLater {
        runCatching { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()) }
        if (!portIsFree) {
            JOptionPane.showMessageDialog(
                null,
                "Ferry is already running, or another AirPlay app is.\nClose it, then open Ferry again.",
                "Ferry", JOptionPane.INFORMATION_MESSAGE
            )
            exitProcess(0)
        }
        av_log_set_level(AV_LOG_FATAL)
        App(dataDirectory, log).start()
    }
}

/** iPhones always connect to this port, so only one AirPlay receiver can run on a PC at a time. */
private fun portIsFree(): Boolean =
    runCatching { ServerSocket().use { it.bind(InetSocketAddress(MdnsService.AIRPLAY_PORT)) } }.isSuccess

/** Connects the window to the receiver. Everything here runs on the window's thread. */
private class App(private val dataDirectory: File, private val log: FileLog?) {

    private val surface = VideoSurface()
    private val window = MainWindow(surface)
    private val receiver = Receiver(
        dataDirectory, surface,
        onState = ::stateChanged,
        onSoundOnly = { soundOnly -> SwingUtilities.invokeLater { soundOnlyChanged(soundOnly) } },
    )
    private val preferences get() = receiver.preferences
    private val diagnostics = Diagnostics(dataDirectory)
    private val debugTimer = Timer(500) { window.debugText = debugText() }
    private var state = ProtocolState.DISABLED

    fun start() {
        val afterCrash = diagnostics.startedAfterCrash()
        diagnostics.watchForFreezes()
        Logger.i("Ferry for Windows ${System.getProperty("ferry.version")} starting: ${System.getProperty("os.name")} ${System.getProperty("os.version")}")
        window.showOptions = { owner, x, y -> optionsMenu().show(owner, x, y) }
        window.isAlwaysOnTop = preferences.alwaysOnTop
        window.defaultCloseOperation = JFrame.DO_NOTHING_ON_CLOSE
        window.addWindowListener(object : WindowAdapter() {
            override fun windowClosing(e: WindowEvent) = quit()
        })
        window.setStatus("Starting…", preferences.name, loading = true)
        surface.stretch = preferences.stretch
        window.toggleStretch = { setStretch(!preferences.stretch) }
        window.toggleDebug = { setDebug(!preferences.debug) }
        setDebug(preferences.debug)
        window.isVisible = true
        // Before the iPhone can see this PC, and not on the window's thread: see VideoDecoder.warmUp.
        thread(name = "FerryWarmUp") {
            runCatching { VideoDecoder.warmUp() }.onFailure { Logger.e("FFmpeg did not load", it) }
            SwingUtilities.invokeLater {
                receiver.start()
                if (afterCrash) offerReport()
            }
        }
    }

    private fun setStretch(on: Boolean) {
        preferences.stretch = on
        surface.stretch = on
        // A window already has the picture's shape, so there it would seem to do nothing.
        if (on && window.isMirroring && !window.isFullScreen) window.toggleFullScreen()
    }

    private fun setDebug(on: Boolean) {
        if (on != preferences.debug) preferences.debug = on
        log?.detailed = on
        Logger.chattyLoggingEnabled = on
        window.debugText = if (on) debugText() else null
        if (on) debugTimer.start() else debugTimer.stop()
    }

    private fun debugText() = "STATE  $state  on ${LanAddresses.current().joinToString { it.hostAddress }.ifEmpty { "no network" }}\n" +
        StreamStats.summary().substringAfter('\n')

    private fun offerReport() {
        val answer = JOptionPane.showConfirmDialog(
            window,
            "Ferry did not close properly last time.\nSave a debug report, so the cause can be found?",
            "Ferry", JOptionPane.YES_NO_OPTION
        )
        if (answer == JOptionPane.YES_OPTION) saveReport()
    }

    private fun saveReport() {
        thread(name = "FerryReport") {
            val result = runCatching { diagnostics.saveReport(preferences) }.onFailure { Logger.e("Could not save the report", it) }
            SwingUtilities.invokeLater {
                val message = result.fold(
                    { "Saved on your desktop:\n${it.name}\n\nIt holds Ferry's log and details of this PC, including device names and\n" +
                        "network addresses. It does not hold anything from your iPhone's screen." },
                    { "The report could not be saved: ${it.message}" },
                )
                JOptionPane.showMessageDialog(window, message, "Ferry", JOptionPane.PLAIN_MESSAGE)
            }
        }
    }

    private fun stateChanged(state: ProtocolState) {
        this.state = state
        KeepAwake.set(state == ProtocolState.CONNECTED)
        val message = when (state) {
            ProtocolState.ADVERTISING -> "Ready"
            ProtocolState.CONNECTED -> "Connecting…"
            ProtocolState.ERROR -> "No network – check that this PC is on Wi-Fi"
            ProtocolState.DISABLED -> "Starting…"
        }
        val loading = when (state) {
            ProtocolState.ADVERTISING -> false
            ProtocolState.CONNECTED, ProtocolState.DISABLED -> true
            ProtocolState.ERROR -> null
        }
        window.setStatus(message, preferences.name, loading)
        window.isConnected = state == ProtocolState.CONNECTED
    }

    private fun soundOnlyChanged(soundOnly: Boolean) {
        if (soundOnly) {
            window.showWelcome()
            window.setStatus("Playing sound", preferences.name, loading = false)
        }
    }

    private fun optionsMenu() = JPopupMenu().apply {
        if (window.isMirroring) {
            add(item(if (window.isFullScreen) "Leave full screen  (Esc)" else "Full screen  (F11)") { window.toggleFullScreen() })
            add(item("Actual size  (1)") { window.actualSize() })
            add(item("Disconnect") { restart() })
        }
        add(JCheckBoxMenuItem("Stretch to fill the screen  (S)", preferences.stretch).apply {
            addActionListener { setStretch(isSelected) }
        })
        add(JCheckBoxMenuItem("Always on top", preferences.alwaysOnTop).apply {
            addActionListener { preferences.alwaysOnTop = isSelected; window.isAlwaysOnTop = isSelected }
        })
        addSeparator()
        add(item("Change name…") { changeName() })
        add(JMenu("Picture").apply {
            val group = ButtonGroup()
            Quality.entries.forEach { quality ->
                add(JRadioButtonMenuItem(quality.label, quality == preferences.quality).also { entry ->
                    group.add(entry)
                    entry.addActionListener { applySetting { preferences.quality = quality } }
                })
            }
        })
        add(JCheckBoxMenuItem("Play sound on this PC", preferences.sound).apply {
            addActionListener { applySetting { preferences.sound = isSelected } }
        })
        add(JCheckBoxMenuItem("Weak Wi-Fi: smoother, with more delay", preferences.smoothWifi).apply {
            addActionListener { applySetting { preferences.smoothWifi = isSelected } }
        })
        addSeparator()
        add(item("iPhone can't find this PC?") { showHelp() })
        add(JMenu("Debugging").apply {
            add(JCheckBoxMenuItem("Show live details  (F12)", preferences.debug).apply { addActionListener { setDebug(isSelected) } })
            add(item("Save debug report") { saveReport() })
            add(item("Open log folder") { runCatching { Desktop.getDesktop().open(dataDirectory) } })
        })
        addSeparator()
        add(item("Quit") { quit() })
    }

    private fun item(label: String, action: () -> Unit) = JMenuItem(label).apply { addActionListener { action() } }

    /** These settings are told to the iPhone as it connects, so a change means connecting again. */
    private fun applySetting(change: () -> Unit) {
        change()
        restart()
    }

    private fun restart() {
        KeepAwake.set(false)
        window.isConnected = false
        window.setStatus("Starting…", preferences.name, loading = true)
        receiver.restart()
    }

    private fun changeName() {
        val entered = JOptionPane.showInputDialog(window, "Name to show on your iPhone and iPad:", preferences.name) ?: return
        if (Preferences.clean(entered) != preferences.name) applySetting { preferences.name = entered }
    }

    private fun showHelp() {
        JOptionPane.showMessageDialog(
            window as Component,
            "1. The iPhone or iPad and this PC must be on the same Wi-Fi.\n\n" +
                "2. Windows Firewall must let Ferry through. Open the Start menu, search for\n" +
                "    \"Allow an app through Windows Firewall\", and tick both boxes beside Ferry.\n\n" +
                "3. A VPN on either device can hide them from each other. Turn it off to check.",
            "iPhone can't find this PC?", JOptionPane.PLAIN_MESSAGE
        )
    }

    private fun quit() {
        window.isVisible = false
        thread(name = "FerryShutdown") {
            runCatching { receiver.shutdown() }
            exitProcess(0)
        }
    }
}
