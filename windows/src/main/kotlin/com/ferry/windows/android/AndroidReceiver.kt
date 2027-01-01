package com.ferry.windows.android

import com.ferry.receiver.util.Logger
import com.ferry.windows.Preferences
import com.ferry.windows.Quality
import com.ferry.windows.VideoSurface
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** A phone paired with this PC. [id] is what it announces itself as; [name] is for people. */
data class Phone(val id: String, val name: String)

/** What the Android side is doing, for the window to show. */
internal sealed interface AndroidState {
    /** Waiting for the user. [problem] says what went wrong last, if anything did. */
    data class Idle(val problem: String? = null) : AndroidState
    data object Pairing : AndroidState
    data class Connecting(val name: String) : AndroidState
    data class Mirroring(val name: String) : AndroidState
}

/** A one-time invitation, shown as a QR code for the phone's "Pair device with QR code" to scan. */
internal class Invitation(val name: String, private val password: String) {
    /** The format Android expects: a Wi-Fi code whose type is ADB. */
    val qrText get() = "WIFI:T:ADB;S:$name;P:$password;;"
    fun accepts(announcement: Announcement) = announcement.kind == Announcement.Kind.PAIRING && announcement.name == name
    fun password() = password

    companion object {
        private val CHARACTERS = ('a'..'z') + ('0'..'9')
        fun create(): Invitation {
            val random = java.security.SecureRandom()
            fun text(length: Int) = String(CharArray(length) { CHARACTERS[random.nextInt(CHARACTERS.size)] })
            return Invitation("ferry-${text(10)}", text(12))
        }
    }
}

/**
 * Mirrors Android phones over Wi-Fi: finds them, pairs with them once, and then shows their screen.
 *
 * Android has no built-in way to mirror to a PC that a free program may receive: Google Cast only
 * talks to receivers Google has certified. What it does have is Wireless debugging (Android 11 and
 * later), which is what this uses, with scrcpy's program doing the sending.
 *
 * [onChange] is called, on any thread, when [state], [phones] or [invitation] may have changed.
 */
internal class AndroidReceiver(
    private val tools: AndroidTools,
    private val preferences: Preferences,
    private val surface: VideoSurface,
    private val onChange: () -> Unit,
) {
    /** One thing at a time: pairing and connecting happen here. */
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "FerryAndroid").apply { isDaemon = true } }
    private var finder: PhoneFinder? = null
    private var session: AndroidSession? = null
    @Volatile private var closing: Thread? = null
    /** Connects to the phone last mirrored. */
    private var again: (() -> Unit)? = null
    /** Counts [start]s and [disconnect]s, so that work begun before one of them stops when it notices. */
    @Volatile private var round = 0

    @Volatile var state: AndroidState = AndroidState.Idle()
        private set
    @Volatile var invitation: Invitation = Invitation.create()
        private set

    /** Paired phones, and whether each is on the network with Wireless debugging turned on. */
    val phones: List<Pair<Phone, Boolean>> get() = preferences.phones.map { it to (addressOf(it.id) != null) }

    /** Where a phone showing "Pair with device" is, if one can be found, as host:port. */
    val pairingAddress: String?
        get() = finder?.announcements?.lastOrNull { it.kind == Announcement.Kind.PAIRING && !it.name.startsWith("ferry-") }?.address?.text()

    fun start() {
        if (finder != null) return
        round++
        state = AndroidState.Idle()
        invitation = Invitation.create()
        finder = PhoneFinder(::announcementsChanged)
        // Ahead of time, as the first start takes a second or two.
        worker.execute { runCatching { tools.start() }.onFailure { failed("Ferry could not start its Android connection", it) } }
        onChange()
    }

    fun stop() {
        finder?.close()
        finder = null
        disconnect()
    }

    /** Ends mirroring, or gives up connecting. */
    fun disconnect() {
        round++
        tools.interrupt()
        // Not on the worker: that may be the one waiting for this very session to start.
        synchronized(this) { session.also { session = null } }?.let { ended ->
            closing = thread(name = "FerryPhoneClose") { ended.close() }
        }
        state = AndroidState.Idle()
        onChange()
    }

    /** Applies changed settings, which the phone is told as it starts. Does nothing when not mirroring. */
    fun reconnect() {
        val last = again
        if (state !is AndroidState.Mirroring || last == null) return
        disconnect()
        last()
    }

    /** Ends everything for good. Blocks for a moment. */
    fun shutdown() {
        stop()
        closing?.join(2_000)
        worker.shutdown()
        runCatching { worker.awaitTermination(3, TimeUnit.SECONDS) }
        tools.close()
    }

    fun forget(phone: Phone) {
        preferences.phones = preferences.phones.filter { it.id != phone.id }
        onChange()
    }

    private fun announcementsChanged() {
        val current = invitation
        val scanned = finder?.announcements?.firstOrNull(current::accepts)
        if (scanned != null && state is AndroidState.Idle) pair(scanned.address.text(), current.password()) else onChange()
    }

    private fun addressOf(id: String): InetSocketAddress? = finder?.announcements
        // Android may add " (2)" when it thinks the name is taken, such as by its own previous announcement.
        ?.lastOrNull { it.kind == Announcement.Kind.READY && (it.name == id || it.name.startsWith("$id (")) }?.address

    /**
     * Pairs with the phone at [address] (host:port, from its pairing page) and then mirrors it.
     * [code] is the six digits it shows, or the password from our QR code.
     */
    fun pair(address: String, code: String) = attempt(AndroidState.Pairing) { isCurrent ->
        val answer = tools.run("pair", address, code, timeoutS = 20)
        // An invitation is for one use, whether or not it worked.
        invitation = Invitation.create()
        if (!isCurrent()) return@attempt
        val id = PAIRED.find(answer.text)?.groupValues?.get(1)
        if (id == null) {
            Logger.w("Android: pairing failed: ${answer.text}")
            throw Problem(
                if ("Wrong password" in answer.text) "The phone did not accept that code – try again"
                else "Could not reach the phone to pair – is it on the same Wi-Fi?"
            )
        }
        Logger.i("Android: paired with $id")
        remember(Phone(id, preferences.phones.find { it.id == id }?.name ?: "Android phone"))
        // It announces that it is ready a moment after pairing.
        val ready = waitFor(isCurrent) { addressOf(id) }
            ?: throw Problem("Paired. Now choose your phone below to mirror it")
        mirror(id, ready.text(), isCurrent)
    }

    /** Mirrors a phone that has been paired. */
    fun connect(phone: Phone) = attempt(AndroidState.Connecting(phone.name)) { isCurrent ->
        val address = addressOf(phone.id)
            ?: throw Problem("${phone.name} was not found – turn on Wireless debugging on it")
        try {
            mirror(phone.id, address.text(), isCurrent)
        } catch (e: Unreachable) {
            // Perhaps that was an old address. Look again, once.
            finder?.searchAgain()
            val fresh = waitFor(isCurrent) { addressOf(phone.id)?.takeIf { it != address } } ?: throw e
            mirror(phone.id, fresh.text(), isCurrent)
        }
    }

    /** For networks where phones cannot be found: [address] is on the phone's Wireless debugging page. */
    fun connect(address: String) = attempt(AndroidState.Connecting(address)) { isCurrent -> mirror(null, address, isCurrent) }

    private fun mirror(id: String?, serial: String, isCurrent: () -> Boolean) {
        reach(serial, isCurrent)
        if (!isCurrent()) return
        val name = nameOf(serial)
        state = AndroidState.Connecting(name ?: "your phone")
        onChange()

        val quality = preferences.quality
        val settings = StreamSettings(maxOf(quality.width, quality.height), bitRate(quality), preferences.sound)
        lateinit var starting: AndroidSession
        starting = AndroidSession(tools, serial, settings, surface, onEnded = { ended(starting) })
        synchronized(this) { if (!isCurrent()) return; session = starting }
        starting.start()
        if (!isCurrent()) return starting.close()
        val shown = name ?: starting.model
        Logger.i("Android: mirroring ${starting.model}")
        if (id != null) remember(Phone(id, shown))
        again = if (id != null) ({ connect(Phone(id, shown)) }) else ({ connect(serial) })
        synchronized(this) {
            // It may have ended already.
            if (session !== starting) return
            state = AndroidState.Mirroring(shown)
        }
        onChange()
    }

    /** Sees to it that adb is connected to [serial]. */
    private fun reach(serial: String, isCurrent: () -> Boolean) {
        // Still connected from last time? adb can believe so long after the phone has left, so ask the phone.
        if (tools.run("-s", serial, "shell", "echo here", timeoutS = 3).let { it.ok && it.text == "here" }) return
        tools.run("disconnect", serial)
        var tries = 0
        while (isCurrent()) {
            val answer = tools.run("connect", serial)
            if (answer.text.contains("connected to $serial") && "failed" !in answer.text) return
            if (!isCurrent()) return
            Logger.w("Android: connecting failed: ${answer.text}")
            if ("authenticate" in answer.text) throw Unreachable("The phone no longer knows this PC – pair it again")
            // With no reason after it, the phone did answer, but turned the connection down. Soon after
            // another has ended, Android does that for a moment.
            if (answer.text != "failed to connect to $serial" || ++tries == CONNECT_TRIES) throw Unreachable("Could not reach the phone")
            Thread.sleep(700)
        }
    }

    private fun ended(which: AndroidSession) {
        synchronized(this) {
            if (session !== which) return
            session = null
            // While still connecting, the attempt itself reports what went wrong.
            if (state is AndroidState.Mirroring) state = AndroidState.Idle()
        }
        finder?.searchAgain()
        onChange()
    }

    /** What the owner calls the phone, or its model. */
    private fun nameOf(serial: String): String? = listOf("settings get global device_name", "getprop ro.product.model")
        .firstNotNullOfOrNull { question ->
            val answer = tools.run("-s", serial, "shell", question)
            answer.text.lines().last().filter { it >= ' ' && it != '|' }.trim().take(40).takeIf { answer.ok && it.isNotEmpty() && it != "null" }
        }

    private fun remember(phone: Phone) {
        preferences.phones = listOf(phone) + preferences.phones.filter { it.id != phone.id }
    }

    private open class Problem(message: String) : Exception(message)
    private class Unreachable(message: String) : Problem(message)

    private fun attempt(during: AndroidState, work: (isCurrent: () -> Boolean) -> Unit) {
        val mine = synchronized(this) {
            if (state !is AndroidState.Idle) return
            state = during
            round
        }
        onChange()
        worker.execute {
            val isCurrent = { round == mine }
            try {
                if (isCurrent()) work(isCurrent)
            } catch (e: Exception) {
                if (isCurrent()) failed((e as? Problem)?.message ?: "The phone did not start mirroring – try again", e)
            }
        }
    }

    private fun failed(message: String, cause: Throwable) {
        if (cause is Problem) Logger.w("Android: $message") else Logger.w("Android: $message: $cause")
        synchronized(this) {
            session = null
            state = AndroidState.Idle(message)
        }
        onChange()
    }

    private fun <T : Any> waitFor(isCurrent: () -> Boolean, get: () -> T?): T? {
        val deadline = System.nanoTime() + FIND_TIMEOUT_S * 1_000_000_000L
        while (isCurrent() && System.nanoTime() < deadline) {
            get()?.let { return it }
            Thread.sleep(100)
        }
        return null
    }

    companion object {
        private const val FIND_TIMEOUT_S = 12
        private const val CONNECT_TRIES = 8
        private val PAIRED = Regex("""Successfully paired to .*\[guid=(.+?)]""")

        private val ADDRESS = Regex("""[A-Za-z0-9][A-Za-z0-9._-]*:(\d{1,5})(?!\d)""")

        /**
         * The address in what someone copied off the phone's screen, or null. Up to Android 16 that is
         * "192.168.1.20:37123", and after it can be "Android_ABC123.local:37123 and 4 more".
         */
        fun addressIn(text: String): String? =
            ADDRESS.find(text.trim())?.takeIf { it.range.first == 0 && it.groupValues[1].toInt() in 1..65_535 }?.value

        internal fun InetSocketAddress.text() = "${address.hostAddress}:$port"

        private fun bitRate(quality: Quality) = when (quality) {
            Quality.SMOOTH -> 5_000_000
            Quality.STANDARD -> 10_000_000
            Quality.SHARP -> 16_000_000
        }
    }
}
