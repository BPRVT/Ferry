package com.ferry.windows

import android.content.Context
import android.net.nsd.NsdManager
import android.provider.Settings
import com.ferry.receiver.airplay.AirPlayReceiver
import com.ferry.receiver.service.ProtocolState
import com.ferry.windows.android.Phone
import java.io.File

/** How much detail to ask the phone for. It scales its screen to fit inside this. */
enum class Quality(val label: String, val width: Int, val height: Int) {
    SMOOTH("Smoother (720p)", 1280, 720),
    STANDARD("Standard (1080p)", 1920, 1080),
    SHARP("Sharper (1440p)", 2560, 1440),
}

/** What kind of phone Ferry is set to mirror. The two work quite differently, so one at a time. */
enum class Source(val label: String) { APPLE("iPhone / iPad"), ANDROID("Android") }

/** The user's choices, remembered between runs. */
class Preferences(context: Context) {
    private val stored = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var name: String
        get() = stored.getString("name", null)?.takeIf { it.isNotBlank() } ?: DEFAULT_NAME
        set(value) = stored.edit().putString("name", clean(value)).apply()
    var quality: Quality
        get() = Quality.entries.find { it.name == stored.getString("quality", null) } ?: Quality.STANDARD
        set(value) = stored.edit().putString("quality", value.name).apply()
    var sound: Boolean
        get() = stored.getBoolean("sound", true)
        set(value) = stored.edit().putBoolean("sound", value).apply()
    var smoothWifi: Boolean
        get() = stored.getBoolean("smoothWifi", false)
        set(value) = stored.edit().putBoolean("smoothWifi", value).apply()
    var alwaysOnTop: Boolean
        get() = stored.getBoolean("alwaysOnTop", false)
        set(value) = stored.edit().putBoolean("alwaysOnTop", value).apply()
    /** Stored as "stretch", which is what this did before 2.0.0: whoever turned that on wants this. */
    var fill: Boolean
        get() = stored.getBoolean("stretch", false)
        set(value) = stored.edit().putBoolean("stretch", value).apply()
    var source: Source
        get() = Source.entries.find { it.name == stored.getString("source", null) } ?: Source.APPLE
        set(value) = stored.edit().putString("source", value.name).apply()
    /** Android phones this PC is paired with, most recently used first. */
    var phones: List<Phone>
        get() = stored.getString("phones", null).orEmpty().lines().filter { '|' in it }
            .map { Phone(it.substringBefore('|'), it.substringAfter('|')) }
        set(value) = stored.edit().putString("phones", value.joinToString("\n") { "${it.id}|${it.name}" }).apply()
    var debug: Boolean
        get() = stored.getBoolean("debug", false)
        set(value) = stored.edit().putBoolean("debug", value).apply()

    companion object {
        /** Not plain "Ferry", so it cannot be confused with a Fire TV running Ferry in the same house. */
        const val DEFAULT_NAME = "Ferry PC"
        private const val MAX_NAME = 40

        /** The characters the shared code accepts in a device name, so every place shows the same one. */
        fun clean(name: String): String =
            name.replace(Regex("[^A-Za-z0-9 _-]"), "").trim().take(MAX_NAME).trim().ifEmpty { DEFAULT_NAME }
    }
}

/** Runs the shared AirPlay receiver with the current [preferences]. Call from the window's thread. */
class Receiver(
    dataDirectory: File,
    private val surface: VideoSurface,
    private val onState: (ProtocolState) -> Unit,
    private val onSoundOnly: (Boolean) -> Unit,
) {
    private val context = Context(dataDirectory)
    val preferences = Preferences(context)
    private var running: AirPlayReceiver? = null

    fun start() {
        if (running != null) return
        Settings.deviceName = preferences.name
        val quality = preferences.quality
        lateinit var started: AirPlayReceiver
        started = AirPlayReceiver(
            context = context,
            displayName = preferences.name,
            mirrorWidth = quality.width,
            mirrorHeight = quality.height,
            audioEnabled = preferences.sound,
            forceScreenMirroring = true,
            smoothPlayback = preferences.smoothWifi,
            videoSurfaceProvider = { surface },
            // A receiver that has been replaced still reports that it stopped; that is not news.
            onStateChanged = { state -> if (running === started) onState(state) },
            onNowPlayingChanged = { info -> if (running === started) onSoundOnly(info != null) },
        )
        running = started
        started.start()
    }

    /** Applies changed settings. Ends any mirroring in progress. */
    fun restart() {
        stop()
        start()
    }

    fun stop() {
        running?.also { running = null }?.stop()
    }

    /** Stops and tells the network this PC is gone. Blocks for up to a few seconds. */
    fun shutdown() {
        stop()
        (context.getSystemService(Context.NSD_SERVICE) as NsdManager).shutdown()
    }
}
