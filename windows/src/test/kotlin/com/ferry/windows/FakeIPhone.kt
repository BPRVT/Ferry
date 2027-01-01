package com.ferry.windows

import com.ferry.receiver.airplay.handshake.FairPlay
import com.ferry.receiver.airplay.handshake.MirrorCrypto
import com.ferry.receiver.airplay.handshake.PlistCodec
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.io.BufferedInputStream
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Plays the iPhone's side of an AirPlay mirroring session, over real sockets: pairing, FairPlay,
 * encrypted H.264 and encrypted AAC-ELD sound.
 *
 * It follows the same protocol an iPhone does, but it is written from the same understanding of that
 * protocol as the receiver is. So it proves the Windows pieces work together; it cannot prove that a
 * real iPhone agrees.
 */
class FakeIPhone(private val host: String = "127.0.0.1", port: Int = 7000) : Closeable {

    private val random = SecureRandom()
    private val control = Socket(host, port).also { it.soTimeout = 10_000 }
    private val input = BufferedInputStream(control.getInputStream())
    private var sequence = 0
    private val sessionKey: ByteArray
    private val sharedSecret: ByteArray
    private val audioIv = ByteArray(16).also(random::nextBytes)
    private val timing = DatagramSocket()

    private var video: Socket? = null
    private var videoCipher: Cipher? = null
    private val audio = DatagramSocket()
    private var audioPort = 0
    private var audioSequence = 100

    val info: Map<String, Any?> = PlistCodec.decode(request("GET", "/info"))

    init {
        sharedSecret = pair()
        sessionKey = fairPlay()
    }

    private fun pair(): ByteArray {
        val identity = Ed25519PrivateKeyParameters(random)
        val identityPublic = identity.generatePublicKey().encoded
        val receiverIdentity = request("POST", "/pair-setup", identityPublic)

        val ours = X25519PrivateKeyParameters(random)
        val oursPublic = ours.generatePublicKey().encoded
        val reply = request("POST", "/pair-verify", byteArrayOf(1, 0, 0, 0) + oursPublic + identityPublic)
        val theirsPublic = reply.copyOfRange(0, 32)
        val secret = ByteArray(32)
        X25519Agreement().apply { init(ours) }.calculateAgreement(X25519PublicKeyParameters(theirsPublic, 0), secret, 0)

        val cipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, aes(derive("Pair-Verify-AES-Key", secret)), IvParameterSpec(derive("Pair-Verify-AES-IV", secret)))
        }
        val signed = cipher.update(reply, 32, 64)
        val genuine = Ed25519Signer().run {
            init(false, Ed25519PublicKeyParameters(receiverIdentity, 0))
            update(theirsPublic + oursPublic, 0, 64)
            verifySignature(signed)
        }
        check(genuine) { "the receiver's pairing signature is wrong" }
        val signature = Ed25519Signer().run { init(true, identity); update(oursPublic + theirsPublic, 0, 64); generateSignature() }
        request("POST", "/pair-verify", byteArrayOf(0, 0, 0, 0) + cipher.update(signature))
        return secret
    }

    private fun fairPlay(): ByteArray {
        val hello = ByteArray(16).also { "FPLY".toByteArray().copyInto(it); it[4] = 3; it[5] = 1; it[6] = 1; it[11] = 4; it[14] = 1 }
        check(request("POST", "/fp-setup", hello).size == 142)
        check(request("POST", "/fp-setup", KEY_MESSAGE).size == 32)
        // A real iPhone chooses the key and wraps it. We go the other way: send a wrapped key and
        // unwrap it with the same library to learn what the receiver will have.
        return FairPlay().run { handshake(KEY_MESSAGE); decrypt(WRAPPED_KEY) }
    }

    /** Agrees on a session, then opens the video connection and the sound port. */
    fun startMirroring() {
        setup(mapOf("ekey" to WRAPPED_KEY, "eiv" to audioIv, "timingPort" to timing.localPort.toLong()))
        openVideo()
        val stream = setup(mapOf("streams" to listOf(
            mapOf("type" to 96L, "ct" to 8L, "sr" to 44100L, "channels" to 2L, "spf" to 480L)
        )))
        audioPort = (stream["dataPort"] as Long).toInt()
        request("RECORD", "rtsp://$host/1")
    }

    private fun openVideo() {
        val id = random.nextLong()
        val stream = setup(mapOf("streams" to listOf(mapOf("type" to 110L, "streamConnectionID" to id))))
        video = Socket(host, (stream["dataPort"] as Long).toInt())
        // AES-CTR runs the same both ways, so the receiver's own key setup serves for encrypting.
        videoCipher = MirrorCrypto.streamCipher(sessionKey, sharedSecret, id)
    }

    private fun setup(body: Map<String, Any?>): Map<*, *> {
        val reply = PlistCodec.decode(request("SETUP", "rtsp://$host/1", PlistCodec.encode(body), "application/x-apple-binary-plist"))
        return (reply["streams"] as? List<*>)?.single() as? Map<*, *> ?: reply
    }

    /** Announces a picture size, as an iPhone does at the start and whenever it is turned. */
    fun sendHeaders(clip: Clip) {
        val body = byteArrayOf(1, 0x64, 0, 0x28, -1, -31) +
            short(clip.sps.size) + clip.sps + byteArrayOf(1) + short(clip.pps.size) + clip.pps
        sendVideo(1, body)
    }

    /** Sends a whole clip at 60 frames a second. Any faster and the receiver rightly drops frames to keep up. */
    fun play(clip: Clip) {
        sendHeaders(clip)
        val started = System.nanoTime()
        clip.frames.forEachIndexed { i, frame ->
            val waitMs = i * 1000L / 60 - (System.nanoTime() - started) / 1_000_000
            if (waitMs > 0) Thread.sleep(waitMs)
            sendFrame(frame)
        }
    }

    fun sendFrame(nal: ByteArray) {
        val plain = ByteBuffer.allocate(4 + nal.size).putInt(nal.size).put(nal).array()
        sendVideo(0, videoCipher!!.update(plain))
    }

    private fun sendVideo(type: Int, payload: ByteArray) {
        val now = System.nanoTime()
        val timestamp = ((now / 1_000_000_000) shl 32) or (((now % 1_000_000_000) shl 32) / 1_000_000_000)
        val header = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(payload.size).putShort(type.toShort()).putShort(0).putLong(timestamp).array()
        video!!.getOutputStream().apply { write(header + payload); flush() }
    }

    fun sendSound(packet: ByteArray) {
        val encrypted = packet.copyOf()
        val whole = packet.size / 16 * 16
        Cipher.getInstance("AES/CBC/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, aes(MirrorCrypto.audioKey(sessionKey, sharedSecret)), IvParameterSpec(audioIv))
            doFinal(packet, 0, whole, encrypted, 0)
        }
        val rtp = ByteBuffer.allocate(12 + encrypted.size)
            .put(0x80.toByte()).put(0x60).putShort(audioSequence.toShort()).putInt(audioSequence * 480).putInt(1)
            .put(encrypted).array()
        audioSequence++
        // Twice, as iPhones do to survive lost packets; the receiver must play it once.
        repeat(2) { audio.send(DatagramPacket(rtp, rtp.size, InetAddress.getByName(host), audioPort)) }
    }

    fun stopMirroring() {
        request("TEARDOWN", "rtsp://$host/1")
    }

    private fun request(method: String, uri: String, body: ByteArray = ByteArray(0), type: String = "application/octet-stream"): ByteArray {
        val head = "$method $uri RTSP/1.0\r\nCSeq: ${++sequence}\r\nUser-Agent: AirPlay/715.2\r\n" +
            "Content-Type: $type\r\nContent-Length: ${body.size}\r\n\r\n"
        control.getOutputStream().apply { write(head.toByteArray() + body); flush() }
        val status = readLine()
        var length = 0
        while (true) {
            val line = readLine()
            if (line.isEmpty()) break
            if (line.startsWith("Content-Length:", ignoreCase = true)) length = line.substringAfter(':').trim().toInt()
        }
        val reply = input.readNBytes(length)
        check(" 200 " in status) { "$method $uri was refused: $status" }
        return reply
    }

    private fun readLine(): String = buildString {
        while (true) {
            val c = input.read()
            check(c != -1) { "the receiver closed the connection" }
            if (c == '\n'.code) break
            if (c != '\r'.code) append(c.toChar())
        }
    }

    override fun close() {
        listOfNotNull(video, control, audio, timing).forEach { runCatching { it.close() } }
    }

    private fun short(value: Int) = byteArrayOf((value shr 8).toByte(), value.toByte())
    private fun aes(key: ByteArray) = SecretKeySpec(key, "AES")
    private fun derive(salt: String, secret: ByteArray) =
        MessageDigest.getInstance("SHA-512").digest(salt.toByteArray() + secret).copyOf(16)

    companion object {
        /** Fixed inputs in the right shape, so that what they unwrap to can be checked on every platform. */
        val KEY_MESSAGE = ByteArray(164) { (it * 7 + 3).toByte() }
            .also { "FPLY".toByteArray().copyInto(it); it[4] = 3; it[5] = 1; it[6] = 3; it[12] = 1 }
        val WRAPPED_KEY = ByteArray(72) { (it * 13 + 5).toByte() }
            .also { "FPLY".toByteArray().copyInto(it); it[4] = 1; it[5] = 2; it[6] = 1 }
    }
}

/** A short H.264 test video: red, green / blue, white quarters, with a small grey square moving. */
class Clip(name: String) {
    val sps: ByteArray
    val pps: ByteArray
    val frames: List<ByteArray>

    init {
        val nals = splitNals(resource(name))
        sps = nals.first { it[0].toInt() and 0x1F == 7 }
        pps = nals.first { it[0].toInt() and 0x1F == 8 }
        frames = nals.filter { it[0].toInt() and 0x1F in setOf(1, 5) }
    }

    private fun splitNals(data: ByteArray): List<ByteArray> {
        val starts = (0..data.size - 4).filter { data[it].toInt() == 0 && data[it + 1].toInt() == 0 && data[it + 2].toInt() == 1 }
        return starts.mapIndexed { i, start ->
            var end = starts.getOrNull(i + 1) ?: data.size
            if (i + 1 < starts.size) while (data[end - 1].toInt() == 0) end--
            data.copyOfRange(start + 3, end)
        }
    }
}

/** Length-prefixed sound packets, as the sender's encoder produced them. */
fun soundPackets(name: String): List<ByteArray> {
    val data = ByteBuffer.wrap(resource(name))
    return buildList { while (data.hasRemaining()) add(ByteArray(data.short.toInt() and 0xFFFF).also(data::get)) }
}

private fun resource(name: String): ByteArray = FakeIPhone::class.java.getResourceAsStream("/$name")!!.use { it.readBytes() }

/** `./gradlew -p windows fakeIPhone`: mirrors test video and sound to a Ferry running on this PC. */
fun main(args: Array<String>) {
    val seconds = args.firstOrNull()?.toInt() ?: 20
    FakeIPhone().use { phone ->
        println("Connected to ${phone.info["name"]}")
        phone.startMirroring()
        val clips = listOf(Clip("portrait.h264"), Clip("landscape.h264"))
        val sound = soundPackets("sine-aac-eld.packets")
        val started = System.nanoTime()
        var frame = 0
        var packet = 0
        while (true) {
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            if (elapsedMs > seconds * 1000L) break
            if (frame * 33L <= elapsedMs) {
                // Turned on its side for the second half.
                val clip = clips[if (elapsedMs < seconds * 500L) 0 else 1]
                if (frame % clip.frames.size == 0) phone.sendHeaders(clip)
                phone.sendFrame(clip.frames[frame % clip.frames.size])
                frame++
            }
            while (packet * 480_000L / 44_100 <= elapsedMs) phone.sendSound(sound[packet++ % sound.size])
            Thread.sleep(3)
        }
        phone.stopMirroring()
        println("Sent $frame frames and $packet sound packets")
    }
}
