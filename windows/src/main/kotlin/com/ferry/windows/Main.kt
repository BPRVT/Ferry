package com.ferry.windows

import android.net.LanAddresses
import com.ferry.receiver.airplay.MdnsService
import com.ferry.receiver.airplay.StreamStats
import com.ferry.receiver.airplay.VideoDecoder
import com.ferry.receiver.service.ProtocolState
import com.ferry.receiver.util.Logger
import com.ferry.windows.android.AndroidReceiver
import com.ferry.windows.android.AndroidState
import com.ferry.windows.android.AndroidTools
import org.bytedeco.ffmpeg.global.avutil.AV_LOG_FATAL
import org.bytedeco.ffmpeg.global.avutil.av_log_set_level
import timber.log.Timber
import java.awt.Component
import java.awt.Desktop
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.GridLayout
import java.io.File
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.channels.FileLock
import javax.swing.ButtonGroup
import javax.swing.JCheckBoxMenuItem
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JMenu
import javax.swing.JMenuItem
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JRadioButtonMenuItem
import javax.swing.JTextField
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.UIManager
import kotlin.concurrent.thread
import kotlin.system.exitProcess

fun main() {
    prepareRuntime()
    val dataDirectory = dataDirectory()
    // Before the log is opened, or a second Ferry would wipe the log of the one already running.
    // The port is not enough to go by: while mirroring Android, Ferry does not use it.
    val portIsFree = isOnlyFerry(dataDirectory) && portIsFree()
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

/** Held, and so locked, until Ferry ends, however it ends. */
private var instanceLock: FileLock? = null

private fun isOnlyFerry(dataDirectory: File): Boolean = runCatching {
    dataDirectory.mkdirs()
    instanceLock = RandomAccessFile(File(dataDirectory, "lock"), "rw").channel.tryLock()
    instanceLock != null
}.getOrDefault(true)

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
    private val android = AndroidReceiver(
        AndroidTools(File(dataDirectory, "android")), receiver.preferences, surface,
        onChange = { SwingUtilities.invokeLater { androidChanged() } },
    )
    /** The user asked to add a phone although there is one already, so show the QR code. */
    private var addingPhone = false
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
        window.chooseSource = ::chooseSource
        showStarting()
        surface.fill = preferences.fill
        window.toggleFill = { setFill(!preferences.fill) }
        window.toggleDebug = { setDebug(!preferences.debug) }
        setDebug(preferences.debug)
        window.isVisible = true
        // Before the iPhone can see this PC, and not on the window's thread: see VideoDecoder.warmUp.
        thread(name = "FerryWarmUp") {
            runCatching { VideoDecoder.warmUp() }.onFailure { Logger.e("FFmpeg did not load", it) }
            SwingUtilities.invokeLater {
                startSource()
                if (afterCrash) offerReport()
            }
        }
    }

    // ─── iPhone or Android ───────────────────────────────────────────────────

    private fun chooseSource(source: Source) {
        if (source == preferences.source) return
        Logger.i("Switching to ${source.label}")
        when (preferences.source) {
            Source.APPLE -> receiver.stop()
            Source.ANDROID -> android.stop()
        }
        preferences.source = source
        addingPhone = false
        endedMirroring()
        showStarting()
        startSource()
    }

    private fun startSource() = when (preferences.source) {
        Source.APPLE -> receiver.start()
        Source.ANDROID -> android.start()
    }

    private fun endedMirroring() {
        KeepAwake.set(false)
        window.isConnected = false
    }

    private fun showStarting() = showApple("Starting…", loading = true)

    private fun showApple(status: String, loading: Boolean?) {
        val instructions = if (preferences.source == Source.ANDROID) "" else
            "On your iPhone or iPad, open <b>Control Center</b>,<br>" +
                "tap <b>Screen Mirroring</b>, then choose <b>${preferences.name}</b>."
        window.show(MainWindow.Welcome(preferences.source, status, instructions, loading))
    }

    private fun androidChanged() {
        if (preferences.source != Source.ANDROID) return
        val state = android.state
        val mirroring = state is AndroidState.Mirroring
        if (mirroring) addingPhone = false
        KeepAwake.set(mirroring)
        // Before the window's picture is allowed, so that the page underneath is already the right one.
        window.show(androidPage(state))
        window.isConnected = mirroring
    }

    private fun androidPage(state: AndroidState): MainWindow.Welcome {
        fun page(status: String, text: String, loading: Boolean?, qr: String? = null, vararg actions: Pair<String, () -> Unit>) =
            MainWindow.Welcome(Source.ANDROID, status, text, loading, qr, actions.toList())

        val cancel = "Cancel" to { android.disconnect() }
        val problem = when (state) {
            is AndroidState.Pairing -> return page("Pairing…", "Keep the phone unlocked.", true, null, cancel)
            is AndroidState.Connecting -> return page("Connecting to ${state.name}…", "Keep the phone unlocked.", true, null, cancel)
            is AndroidState.Mirroring -> return page("Mirroring ${state.name}", "", true)
            is AndroidState.Idle -> state.problem
        }
        val phones = android.phones
        val add = "Add another phone" to { addingPhone = true; androidChanged() }
        val help = "Show me how" to ::showAndroidSteps
        return when {
            phones.isEmpty() || addingPhone -> page(
                problem ?: "Add your Android phone",
                "On the phone, open Settings → <b>Developer options</b><br>and turn on <b>Wireless debugging</b>. Then tap those words,<br>" +
                    "tap <b>Pair device with QR code</b>, and scan this.",
                if (problem == null) false else null, android.invitation.qrText,
                help, "Use a 6-digit code instead" to ::pairWithCode,
                *(if (phones.isEmpty()) emptyArray() else arrayOf<Pair<String, () -> Unit>>("Back" to { addingPhone = false; androidChanged() })),
            )
            phones.any { it.second } -> page(
                problem ?: "Ready", "Unlock the phone, then choose it here.", if (problem == null) false else null, null,
                *phones.filter { it.second }.take(3).map { (phone, _) -> "Mirror ${phone.name}" to { android.connect(phone) } }.toTypedArray(), add,
            )
            else -> page(
                problem ?: "Looking for ${phones.first().first.name}…",
                "On the phone, open Settings → <b>Developer options</b><br>and turn on <b>Wireless debugging</b>.",
                if (problem == null) false else null, null, help, add,
            )
        }
    }

    private fun pairWithCode() {
        val code = JTextField(10)
        val address = JTextField(android.pairingAddress.orEmpty(), 18)
        // Filled in by itself once the phone shows its code, unless the user is typing.
        val fill = Timer(500) { if (address.text.isBlank()) android.pairingAddress?.let { address.text = it } }
        val form = JPanel(GridLayout(0, 1, 0, 4)).apply {
            add(JLabel("On the phone, under Wireless debugging, tap \"Pair device with pairing code\"."))
            add(JLabel("Leave that open on the phone, and copy from it:"))
            add(JLabel("Wi-Fi pairing code (6 digits)"))
            add(code)
            add(JLabel("Address & port (usually fills in by itself)"))
            add(address)
        }
        fill.start()
        val answer = JOptionPane.showConfirmDialog(window, form, "Pair with a code", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE)
        fill.stop()
        if (answer != JOptionPane.OK_OPTION) return
        val digits = code.text.filter(Char::isDigit)
        val where = AndroidReceiver.addressIn(address.text)
        if (digits.length != 6 || where == null) {
            tell("Pair with a code", "The code has 6 digits, and the address ends in a colon and a number, such as 192.168.1.20:37123.\nBoth are on the phone's screen.")
            return
        }
        android.pair(where, digits)
    }

    private fun connectByAddress() {
        val entered = JOptionPane.showInputDialog(
            window,
            "For a phone that is already paired but that Ferry does not find.\n" +
                "Type the address and port shown on its Wireless debugging page,\n" +
                "such as 192.168.1.20:37123 or Android_ABC123.local:37123:", ""
        ) ?: return
        AndroidReceiver.addressIn(entered)?.let(android::connect)
            ?: tell("Connect by address", "An address ends in a colon and a number, such as 192.168.1.20:37123.")
    }

    private fun showAndroidSteps() = tell(
        "Setting up an Android phone",
        "You only do this once. The phone needs Android 11 or later, on the same Wi-Fi as this PC.\n\n" +
            "1. Settings → About phone: tap \"Build number\" 7 times, until it says you are a developer.\n" +
            "    (On Samsung: Settings → About phone → Software information.)\n\n" +
            "2. Settings → System → Developer options → Wireless debugging. Turn it on, and choose OK or Allow when asked.\n" +
            "    (On Samsung, Developer options is at the very bottom of Settings.)\n\n" +
            "3. Tap the words \"Wireless debugging\", then \"Pair device with QR code\", and scan the code in Ferry.\n\n" +
            "After that, turn on Wireless debugging and choose the phone in Ferry whenever you want to mirror.\n" +
            "Turn Wireless debugging off again when you are done, if you like: Ferry remembers the phone.",
    )

    private fun tell(title: String, message: String) = JOptionPane.showMessageDialog(window, message, title, JOptionPane.PLAIN_MESSAGE)

    // ─── Settings and debugging ──────────────────────────────────────────────

    private fun setFill(on: Boolean) {
        preferences.fill = on
        surface.fill = on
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

    private fun debugText() = "STATE  ${if (preferences.source == Source.ANDROID) android.state.toString() else state.toString()}  on ${LanAddresses.current().joinToString { it.hostAddress }.ifEmpty { "no network" }}\n" +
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
                        "network addresses. It does not hold anything from your phone's screen." },
                    { "The report could not be saved: ${it.message}" },
                )
                JOptionPane.showMessageDialog(window, message, "Ferry", JOptionPane.PLAIN_MESSAGE)
            }
        }
    }

    private fun stateChanged(state: ProtocolState) {
        if (preferences.source != Source.APPLE) return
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
        showApple(message, loading)
        window.isConnected = state == ProtocolState.CONNECTED
    }

    private fun soundOnlyChanged(soundOnly: Boolean) {
        if (soundOnly && preferences.source == Source.APPLE) {
            window.showWelcome()
            showApple("Playing sound", loading = false)
        }
    }

    private fun optionsMenu() = JPopupMenu().apply {
        val isAndroid = preferences.source == Source.ANDROID
        if (window.isMirroring) {
            add(item(if (window.isFullScreen) "Leave full screen  (Esc)" else "Full screen  (F11)") { window.toggleFullScreen() })
            add(item("Actual size  (1)") { window.actualSize() })
            add(item("Disconnect") { if (isAndroid) android.disconnect() else restart() })
        }
        add(JCheckBoxMenuItem("Fill the screen  (S)", preferences.fill).apply {
            addActionListener { setFill(isSelected) }
        })
        add(JCheckBoxMenuItem("Always on top", preferences.alwaysOnTop).apply {
            addActionListener { preferences.alwaysOnTop = isSelected; window.isAlwaysOnTop = isSelected }
        })
        addSeparator()
        if (!isAndroid) add(item("Change name…") { changeName() })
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
        if (!isAndroid) add(JCheckBoxMenuItem("Weak Wi-Fi: smoother, with more delay", preferences.smoothWifi).apply {
            addActionListener { applySetting { preferences.smoothWifi = isSelected } }
        })
        addSeparator()
        if (isAndroid) {
            if (!window.isMirroring) {
                add(item("Pair with a 6-digit code…") { pairWithCode() })
                add(item("Connect by address…") { connectByAddress() })
                android.phones.takeIf { it.isNotEmpty() }?.let { phones ->
                    add(JMenu("Forget a phone").apply { phones.forEach { (phone, _) -> add(item(phone.name) { android.forget(phone) }) } })
                }
            }
            add(item("Setting up an Android phone") { showAndroidSteps() })
        } else {
            add(item("iPhone can't find this PC?") { showHelp() })
        }
        add(JMenu("Debugging").apply {
            add(JCheckBoxMenuItem("Show live details  (F12)", preferences.debug).apply { addActionListener { setDebug(isSelected) } })
            add(item("Save debug report") { saveReport() })
            add(item("Open log folder") { runCatching { Desktop.getDesktop().open(dataDirectory) } })
        })
        addSeparator()
        add(item("Quit") { quit() })
    }

    private fun item(label: String, action: () -> Unit) = JMenuItem(label).apply { addActionListener { action() } }

    /** These settings are told to the phone as it connects, so a change means connecting again. */
    private fun applySetting(change: () -> Unit) {
        change()
        restart()
    }

    private fun restart() {
        if (preferences.source == Source.ANDROID) return android.reconnect()
        endedMirroring()
        showStarting()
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
            runCatching { android.shutdown() }
            runCatching { receiver.shutdown() }
            exitProcess(0)
        }
    }
}
