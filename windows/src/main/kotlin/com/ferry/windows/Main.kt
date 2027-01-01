package com.ferry.windows

import com.ferry.receiver.airplay.MdnsService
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
import javax.swing.UIManager
import kotlin.concurrent.thread
import kotlin.system.exitProcess

fun main() {
    prepareRuntime()
    val dataDirectory = dataDirectory()
    runCatching { Timber.plant(FileLog(dataDirectory)) }
    Thread.setDefaultUncaughtExceptionHandler { where, error -> Logger.e("Unexpected error on ${where.name}", error) }
    SwingUtilities.invokeLater {
        runCatching { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()) }
        if (!portIsFree()) {
            JOptionPane.showMessageDialog(
                null,
                "Ferry is already running, or another AirPlay app is.\nClose it, then open Ferry again.",
                "Ferry", JOptionPane.INFORMATION_MESSAGE
            )
            exitProcess(0)
        }
        av_log_set_level(AV_LOG_FATAL)
        App(dataDirectory).start()
    }
}

/** iPhones always connect to this port, so only one AirPlay receiver can run on a PC at a time. */
private fun portIsFree(): Boolean =
    runCatching { ServerSocket().use { it.bind(InetSocketAddress(MdnsService.AIRPLAY_PORT)) } }.isSuccess

/** Connects the window to the receiver. Everything here runs on the window's thread. */
private class App(private val dataDirectory: File) {

    private val surface = VideoSurface()
    private val window = MainWindow(surface)
    private val receiver = Receiver(
        dataDirectory, surface,
        onState = ::stateChanged,
        onSoundOnly = { soundOnly -> SwingUtilities.invokeLater { soundOnlyChanged(soundOnly) } },
    )
    private val preferences get() = receiver.preferences

    fun start() {
        Logger.i("Ferry for Windows starting: ${System.getProperty("os.name")} ${System.getProperty("os.version")}")
        window.showOptions = { owner, x, y -> optionsMenu().show(owner, x, y) }
        window.isAlwaysOnTop = preferences.alwaysOnTop
        window.defaultCloseOperation = JFrame.DO_NOTHING_ON_CLOSE
        window.addWindowListener(object : WindowAdapter() {
            override fun windowClosing(e: WindowEvent) = quit()
        })
        window.setStatus("Starting…", preferences.name)
        window.isVisible = true
        // Before the iPhone can see this PC, and not on the window's thread: see VideoDecoder.warmUp.
        thread(name = "FerryWarmUp") {
            runCatching { VideoDecoder.warmUp() }.onFailure { Logger.e("FFmpeg did not load", it) }
            SwingUtilities.invokeLater { receiver.start() }
        }
    }

    private fun stateChanged(state: ProtocolState) {
        KeepAwake.set(state == ProtocolState.CONNECTED)
        val message = when (state) {
            ProtocolState.ADVERTISING -> "Ready"
            ProtocolState.CONNECTED -> "Connecting…"
            ProtocolState.ERROR -> "No network – check that this PC is on Wi-Fi"
            ProtocolState.DISABLED -> "Starting…"
        }
        window.setStatus(message, preferences.name)
        window.isConnected = state == ProtocolState.CONNECTED
    }

    private fun soundOnlyChanged(soundOnly: Boolean) {
        if (soundOnly) {
            window.showWelcome()
            window.setStatus("Playing sound", preferences.name)
        }
    }

    private fun optionsMenu() = JPopupMenu().apply {
        if (window.isMirroring) {
            add(item(if (window.isFullScreen) "Leave full screen  (Esc)" else "Full screen  (F11)") { window.toggleFullScreen() })
            add(item("Actual size  (1)") { window.actualSize() })
            add(item("Disconnect") { restart() })
        }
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
        add(item("Open log folder") { runCatching { Desktop.getDesktop().open(dataDirectory) } })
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
        window.setStatus("Starting…", preferences.name)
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
