package com.ferry.receiver.airplay.handshake

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import com.ferry.receiver.airplay.StreamStats
import com.ferry.receiver.airplay.playout.PlayoutScheduler
import com.ferry.receiver.airplay.playout.RtpClock
import com.ferry.receiver.airplay.playout.SenderTimestamps
import com.ferry.receiver.util.AudioGain
import com.ferry.receiver.util.Logger
import com.ferry.receiver.util.LoudnessBoost
import com.ferry.receiver.util.PcmFade
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AudioStreamServer — receives and plays the AirPlay mirroring/realtime audio stream (type 96).
 *
 * macOS sends AES-128-CBC-encrypted AAC-ELD audio as RTP/UDP. We decrypt each packet (whole
 * 16-byte blocks; the trailing partial block is cleartext — the RAOP scheme), decode AAC-ELD via
 * MediaCodec, and play the PCM through AudioTrack.
 *
 * Architecture — the receiver and the player run on SEPARATE threads, decoupled by a bounded
 * queue (same pattern as [MirrorStreamServer] for video):
 *
 *   • Receive thread: socket.receive → dedup by RTP sequence → enqueue. Never blocks on playback,
 *     so the UDP socket is always drained promptly. (A blocking AudioTrack.write on the receive
 *     thread stalls the socket drain, which destabilises the whole mirror session.)
 *   • Playback thread: dequeue → decrypt → decode → AudioTrack.write(BLOCKING). Blocking here only
 *     paces playback to the audio clock and drops no PCM; it cannot stall the network.
 *
 * Reference: RPiPlay lib/raop_rtp.c + lib/raop_buffer.c (audio key = SHA-512(aesKey‖ecdh)[:16],
 * IV = SETUP eiv, AES-128-CBC per packet).
 */
class AudioStreamServer(
    aesKey: ByteArray,
    ecdhSecret: ByteArray,
    aesIv: ByteArray,
    private val sampleRate: Int,
    private val channels: Int,
    private val codecType: Int = CT_AAC_ELD,   // SETUP ct: 8 = AAC-ELD (mirror), 4 = AAC-LC (audio-only)
    private val framesPerPacket: Int = DEFAULT_ALAC_FRAMES,   // SETUP spf — ALAC frameLength (352)
    /**
     * Settings → Weak Wi-Fi → Smooth playback. When true the audio buffer holds a cushion sized to
     * how late packets have recently been (and to the video buffer's delay, so the two stay in sync),
     * refills before resuming after a stall, and fades the edges of any gap. When false it plays
     * packets as soon as they arrive, as through 8.0.0.
     */
    private val smoothPlayback: Boolean = false,
) {
    private val key = SecretKeySpec(MirrorCrypto.audioKey(aesKey, ecdhSecret), "AES")
    private val iv = IvParameterSpec(aesIv.copyOf(16))

    // Playback gain (0..1), set from the sender's AirPlay volume. Applied to the AudioTrack and
    // re-applied if the track is recreated. Starts at full.
    @Volatile private var volumeGain = 1f

    // Optional user boost (Settings → Audio boost). Owned and touched only by the playback thread,
    // which is also the sole owner of [audioTrack] — see [runPlayback].
    private val boost = LoudnessBoost()

    // Reused across packets: decryptPacket runs only on the playback thread, so one Cipher
    // instance is safe and avoids a Cipher.getInstance allocation on every packet (~92/s).
    private val cbcCipher = Cipher.getInstance("AES/CBC/NoPadding")

    // Playback-thread scratch, reused across frames for the same reason as [cbcCipher]. Neither
    // outlives the call that fills it — see [decodeFrame] and [decryptPacket].
    private val bufferInfo = MediaCodec.BufferInfo()
    private var pcmBuffer = ByteArray(0)

    // Bind to the IPv6 wildcard (dual-stack) — macOS sends the audio RTP over the session's
    // IPv6 link-local address; a default DatagramSocket binds IPv4-only and never receives it.
    private val socket = ipv6Socket()
    private val controlSocket = ipv6Socket()   // realtime-audio control channel (drained)

    @Volatile private var running = false
    private var codec: MediaCodec? = null
    private var alac: AlacDecoder? = null      // software ALAC decoder (ct=2 system-audio path)
    private var audioTrack: AudioTrack? = null
    private var firstPcm = true

    /**
     * Whether the playback rate is currently nudged up to drain accumulated latency.
     * Playback thread only — [applyLatencyCatchUp] is its sole reader and writer.
     */
    private var catchingUpLatency = false

    // Decoded-audio jitter buffer: raw (post-dedup) RTP payloads handed from the receive thread to
    // the playback thread. Bounded so a stalled player can't grow latency unboundedly — if it fills
    // we drop the oldest frame (a brief glitch is better than ever-growing audio lag).
    private val frameQueue = ArrayBlockingQueue<ByteArray>(
        if (smoothPlayback) SMOOTH_AUDIO_QUEUE_CAPACITY else AUDIO_QUEUE_CAPACITY
    )

    // ─── Lateness and smooth playback (the cushion is unused when it is off) ──
    /** Milliseconds of audio in one packet, from the codec's fixed frame size. */
    private val packetMs: Double = when (codecType) {
        CT_AAC_ELD -> 480.0
        CT_AAC_LC -> 1024.0
        else -> framesPerPacket.toDouble()
    } * 1000.0 / sampleRate.coerceAtLeast(1)

    /**
     * Measures how late packets arrive. Receive thread only. Runs with smooth playback off too: the
     * measurement also drives the "Weak Wi-Fi" notice.
     */
    private val lateness = PlayoutScheduler(minDelayMs = SMOOTH_MIN_DELAY_MS, maxDelayMs = SMOOTH_MAX_DELAY_MS)
    private val rtpClock = RtpClock(sampleRate)
    /** Receive thread only: when the last packet arrived, for [AUDIO_SILENCE_RESET_MS]. */
    private var lastPacketMs = Long.MIN_VALUE

    /** Packets to hold before playing; written by the receive thread, read by playback. */
    @Volatile private var targetDepth = if (smoothPlayback) depthFor(SMOOTH_MIN_DELAY_MS, packetMs) else 0

    /** Playback thread only: the speed the track is currently set to, as a fraction of nominal. */
    private var smoothRate = 1.0

    /** Playback thread only: waiting for the buffer to refill after it ran dry. */
    private var rebuffering = smoothPlayback
    /** Playback thread only: the next PCM written should fade in from silence. */
    private var fadeInNext = false
    /** Playback thread only: the PCM about to be written should fade out to silence. */
    private var fadeOutThis = false

    // RTP duplicate suppression. macOS sends each realtime-audio packet 2–3× for redundancy
    // (same 16-bit sequence number). Decoding every copy feeds the AAC decoder duplicate frames
    // and pushes 2–3× real-time data into AudioTrack — the buffer overflows, chunks get dropped,
    // and playback both glitches and lags video. We process each sequence number exactly once,
    // remembering a sliding window of recent seqs (well under the 65536 wrap and ~11 s deep).
    private val seenSeqs = java.util.ArrayDeque<Int>()
    private val seenSeqSet = HashSet<Int>()

    // ─── Reorder buffer + packet-loss retransmit ─────────────────────────────
    // macOS's `redundantAudio` (each packet sent 2–3×) covers most loss, but a burst that drops
    // all copies leaves a gap. We hold packets in a small seq-keyed reorder buffer and, on a gap,
    // ask the sender to resend the missing range (RAOP control type 0x55) — the resent packet comes
    // back on the control socket (type 0x56) and fills the hole. Common case (in-order) releases
    // immediately with ZERO added latency; only an actual gap briefly holds, bounded by
    // MAX_REORDER_HOLD, so A/V sync is preserved. Touched by both the data-receive and control
    // threads (resend replies), so all access is under [reorderLock].
    private val reorderLock = Any()
    private val sendLock = Any()                       // serialises control-socket resend sends
    private val reorder = HashMap<Int, ByteArray>()   // seq → decrypted-pending RTP payload
    private var nextSeq = -1                            // next seq to release in order (-1 = uninit)
    private var maxSeq = -1                             // highest seq seen (for gap detection)
    private var resendCtr = 0                           // sequence counter for our resend requests
    @Volatile private var senderCtrlAddr: java.net.SocketAddress? = null
    @Volatile private var dupCount = 0
    @Volatile private var qDropCount = 0
    @Volatile private var resendReqCount = 0
    @Volatile private var resendFillCount = 0

    /** UDP port macOS sends the audio RTP stream to (returned in the SETUP response). */
    val dataPort: Int get() = socket.localPort

    /** UDP control port (returned in the SETUP response; macOS won't send audio without it). */
    val controlPort: Int get() = controlSocket.localPort

    /**
     * This server's own three threads, for the same reason [MirrorStreamServer] owns its own: all
     * three loops live inside blocking socket or AudioTrack calls, and on the shared `Dispatchers.IO`
     * pool they compete for its 64-thread budget with every other blocking call in the process —
     * including any that leaked and will never give a thread back. The playback thread in particular
     * must not wait to be scheduled: it is the one writing to the DAC, and late is audible.
     */
    private val threads = java.util.concurrent.Executors.newFixedThreadPool(WORKER_THREADS) { runnable ->
        Thread({
            runCatching {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            }
            runnable.run()
        }, "FerryAudio").apply { isDaemon = true }
    }
    private val dispatcher = threads.asCoroutineDispatcher()

    fun start(scope: CoroutineScope) {
        running = true
        StreamStats.audioActive = true
        StreamStats.audioPlayoutDelayMs = 0
        scope.launch(dispatcher) { runPlayback() }   // decode + play (may block on AudioTrack)
        scope.launch(dispatcher) { runReceive() }    // drain socket fast (never blocks on audio)
        scope.launch(dispatcher) { runControl() }    // capture sender addr + handle resend replies
    }

    /**
     * Control channel: the sender posts periodic timing/sync packets here (RTP type 0x54, marker →
     * 0xD4), and — after we ask — resent audio packets (RTP type 0x56 → 0xD6). We learn the sender's
     * control address from whatever arrives (resend requests go back to it) and splice any resent
     * audio packet back into the reorder buffer.
     */
    private fun runControl() {
        val buf = ByteArray(2048)
        val pkt = DatagramPacket(buf, buf.size)
        var ctrlCount = 0
        try {
            while (running) {
                pkt.length = buf.size     // reset capacity before each receive (see runReceive)
                controlSocket.receive(pkt)
                senderCtrlAddr = pkt.socketAddress   // where to send resend requests
                if (ctrlCount < 6) {
                    Logger.i("Audio CTRL[$ctrlCount] ${pkt.length}B: ${hex(pkt.data, minOf(20, pkt.length))}")
                    ctrlCount++
                }
                // RTP payload type is bits 0–6 of byte 1 (byte 1 = marker<<7 | type).
                val payloadType = pkt.data[1].toInt() and 0x7F
                if (payloadType == RTP_TYPE_RESEND_REPLY && pkt.length > RESEND_REPLY_HEADER + RTP_HEADER) {
                    // bytes [4..] are the original audio RTP packet — feed it through the normal path.
                    resendFillCount++
                    handleRtpPacket(pkt.data, RESEND_REPLY_HEADER, pkt.length - RESEND_REPLY_HEADER)
                }
            }
        } catch (_: Exception) { /* closed */ }
    }

    fun stop() {
        running = false
        StreamStats.audioActive = false
        runCatching { socket.close() }
        runCatching { controlSocket.close() }
        frameQueue.clear()
        synchronized(reorderLock) { reorder.clear() }
        // NOTE: codec + audioTrack are deliberately NOT released here. They are owned and released
        // exclusively by the playback thread (see runPlayback's finally). Releasing MediaCodec from
        // this thread races decodeFrame on the playback thread and crashes the whole process with a
        // native SIGABRT ("pthread_mutex_destroy called on a destroyed mutex" inside libstagefright).
        // Flipping `running` makes the playback loop exit within one poll timeout and clean up safely.
        //
        // shutdown(), never shutdownNow(), for exactly that reason: an interrupt here would land in
        // the middle of the playback thread's release sequence, which is the race the note above
        // exists to avoid. The pool terminates by itself once the three loops return, and its threads
        // are daemons, so it can never hold the process open.
        runCatching { threads.shutdown() }
    }

    /** Receive thread: pull RTP packets off the data socket and feed them to the reorder buffer. */
    private fun runReceive() {
        try {
            Logger.i("AudioStreamServer listening on UDP $dataPort (ct=$codecType ${sampleRate}Hz x$channels)")
            val buf = ByteArray(2048)
            val packet = DatagramPacket(buf, buf.size)
            var rtpCount = 0
            var recv = 0
            while (running) {
                packet.length = buf.size      // reset capacity — receive() shrinks length to the last datagram
                socket.receive(packet)
                recv++
                if (rtpCount < 6) {
                    Logger.i("Audio RTP[$rtpCount] ${packet.length}B hdr: ${hex(packet.data, minOf(20, packet.length))}")
                    rtpCount++
                }
                handleRtpPacket(packet.data, 0, packet.length, fromDataSocket = true)
                StreamStats.audioQueue = frameQueue.size
                if (recv % 500 == 0) {
                    // recv already counts EVERY datagram, duplicates included — it is
                    // incremented before the dedup runs. Adding dupCount to the denominator
                    // counted them twice and under-reported the rate badly: a real log showed
                    // "39% dup" for recv=8000 dup=5331, which is 67%. That is the difference
                    // between the sender sending each packet about 1.6x and about 3x, and the
                    // second is a materially different picture of what the link is carrying.
                    StreamStats.audioDupPct = (dupCount.toLong() * 100 / recv).toInt()
                    Logger.i("Audio stats: recv=$recv dup=$dupCount (${StreamStats.audioDupPct}% dup) " +
                        "qDrop=$qDropCount resendReq=$resendReqCount resendFill=$resendFillCount queue=${frameQueue.size}")
                }
            }
        } catch (e: Exception) {
            if (running) Logger.e("Audio stream error", e)
        }
    }

    /**
     * Parses one RTP audio packet (from the data socket or a resend reply) and routes it through the
     * reorder buffer. [src] may be a reused receive buffer, so the payload is copied out before any
     * cross-thread handoff. Thread-safe: the reorder buffer + dedup are accessed under [reorderLock].
     */
    private fun handleRtpPacket(src: ByteArray, offset: Int, length: Int, fromDataSocket: Boolean = false) {
        if (length <= RTP_HEADER) return
        val seq = ((src[offset + 2].toInt() and 0xFF) shl 8) or (src[offset + 3].toInt() and 0xFF)
        val resend: IntArray? = synchronized(reorderLock) {
            // Dedup BEFORE copying. macOS sends each realtime-audio packet 2–3× for redundancy, so
            // two thirds of everything arriving here is discarded one line later — and the copy used
            // to happen first, which meant two thirds of these allocations existed only to be thrown
            // away. At ~92 packets/s of real audio that is ~180 pointless copies a second on the
            // socket-receive thread, whose entire job is to get back to `receive()` quickly.
            if (isDuplicateSeq(seq)) { dupCount++; return }
            // RAOP RTP: 12-byte header, then AES-128-CBC-encrypted audio payload. Copied out of
            // [src] because that is a reused receive buffer and this outlives the current receive.
            enqueueInOrder(seq, src.copyOfRange(offset + RTP_HEADER, offset + length))
        }
        // Send the resend request OUTSIDE the reorder lock — never hold it across socket I/O.
        resend?.let { requestResend(it[0], it[1]) }
        // Only first copies straight off the data socket say anything about the link: redundant copies
        // (dropped above) and resend replies are late by design, and counting them would read as a storm.
        if (fromDataSocket) measureLateness(src, offset)
    }

    /**
     * Updates the cushion the audio buffer holds, from how late this packet was. Receive thread only.
     *
     * The cushion is the larger of what the audio link needs and the delay the video buffer is
     * adding. Matching the video is what keeps lips in sync: both pipelines then run the same
     * distance behind the sender.
     */
    private fun measureLateness(src: ByteArray, offset: Int) {
        val rtp = SenderTimestamps.rtpTimestamp(src, offset) ?: return
        val nowMs = System.nanoTime() / 1_000_000
        // A full second with no audio at all is the sender going quiet, not the link — and whether
        // its RTP clock kept running through that silence is the sender's business. Start the
        // measurement over rather than risk reading a paused clock as a second of lateness. Network
        // stalls of that length are still caught: the video clock is wall time and cannot pause,
        // and the cushion below follows the video's delay.
        if (lastPacketMs != Long.MIN_VALUE && nowMs - lastPacketMs > AUDIO_SILENCE_RESET_MS) lateness.reset()
        lastPacketMs = nowMs
        lateness.schedule(rtpClock.toMs(rtp), nowMs)
        StreamStats.noteLateness(lateness.lastLatenessMs)
        if (!smoothPlayback) return
        val videoMs = StreamStats.videoPlayoutDelayMs.toLong()
        val targetMs = maxOf(lateness.targetDelayMs, videoMs).coerceAtMost(SMOOTH_MAX_DELAY_MS)
        targetDepth = Companion.depthFor(targetMs, packetMs)
        StreamStats.audioPlayoutDelayMs = targetMs.toInt()
    }

    /**
     * Inserts [seq]/[payload] into the reorder buffer and releases all now-contiguous packets to the
     * player in order. Returns the [startSeq, count] of a missing range to resend (or null). Under [reorderLock].
     */
    private fun enqueueInOrder(seq: Int, payload: ByteArray): IntArray? {
        if (nextSeq < 0) { nextSeq = seq; maxSeq = seq }      // first packet anchors the stream
        // Ignore packets older than what we've already released (a late resend we gave up on).
        if (seqDiff(seq, nextSeq) < 0) return null
        reorder[seq] = payload
        // New forward gap → ask the sender to resend the packets between the old high-water mark and here.
        val resend = if (maxSeq >= 0 && seqDiff(seq, maxSeq) > 1)
            intArrayOf((maxSeq + 1) and 0xFFFF, seqDiff(seq, maxSeq) - 1) else null
        if (seqDiff(seq, maxSeq) > 0) maxSeq = seq
        releaseContiguous()
        // If a hole stays unfilled and the buffer runs too far ahead, skip past it so playback never
        // stalls (a brief glitch beats indefinite silence).
        if (reorder.isNotEmpty() && seqDiff(maxSeq, nextSeq) > MAX_REORDER_HOLD) {
            while (seqDiff(maxSeq, nextSeq) > MAX_REORDER_HOLD && !reorder.containsKey(nextSeq)) {
                nextSeq = (nextSeq + 1) and 0xFFFF
            }
            releaseContiguous()
        }
        return resend
    }

    /** Hands every packet contiguous from [nextSeq] to the player, advancing [nextSeq]. Under [reorderLock]. */
    private fun releaseContiguous() {
        while (true) {
            val p = reorder.remove(nextSeq) ?: break
            if (!frameQueue.offer(p)) { frameQueue.poll(); frameQueue.offer(p); qDropCount++ }
            nextSeq = (nextSeq + 1) and 0xFFFF
        }
    }

    /**
     * Sends a RAOP resend request (control type 0x55) for [count] packets starting at [startSeq].
     * Guarded by [sendLock] (separate from [reorderLock]) so two receive threads don't send + bump
     * [resendCtr] concurrently. Runs outside the reorder lock — never blocks the decode path on I/O.
     */
    private fun requestResend(startSeq: Int, count: Int) {
        if (count <= 0 || count > MAX_RESEND_RANGE) return
        synchronized(sendLock) {
            val addr = senderCtrlAddr ?: return    // unknown until the sender's first control packet
            val req = ByteArray(8)
            req[0] = 0x80.toByte()
            req[1] = (RTP_TYPE_RESEND_REQUEST or 0x80).toByte()   // marker bit set, per RAOP
            req[2] = (resendCtr ushr 8).toByte(); req[3] = resendCtr.toByte()
            req[4] = (startSeq ushr 8).toByte();   req[5] = startSeq.toByte()
            req[6] = (count ushr 8).toByte();      req[7] = count.toByte()
            resendCtr = (resendCtr + 1) and 0xFFFF
            resendReqCount++
            runCatching { controlSocket.send(DatagramPacket(req, req.size, addr)) }
        }
    }

    /** Signed 16-bit sequence distance a − b in (−32768, 32767], so wraparound compares correctly. */
    private fun seqDiff(a: Int, b: Int): Int = (((a - b) and 0xFFFF) xor 0x8000) - 0x8000

    /**
     * Playback thread: decrypt + decode queued frames and write PCM to AudioTrack. This thread is
     * the SOLE owner of [codec] and [audioTrack] — it creates them here and releases them in the
     * finally block, so no other thread ever touches the codec concurrently (see [stop]).
     */
    private fun runPlayback() {
        try {
            initDecoder()
            initAudioTrack()
            while (running) {
                // Smooth playback: after running dry, wait for the cushion to refill before playing
                // again, instead of trickling out each packet as it arrives and running dry again.
                if (rebuffering) {
                    if (frameQueue.size < targetDepth.coerceAtLeast(1)) {
                        Thread.sleep(REBUFFER_POLL_MS)
                        continue
                    }
                    rebuffering = false
                    fadeInNext = true
                }
                val payload = frameQueue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                // Ran dry: this is the last audio before a gap, so fade it out rather than stopping on
                // a step, and refill before resuming. Off when smooth playback is off — at the shallow
                // default depth the queue empties routinely and that is not a gap.
                if (smoothPlayback && frameQueue.isEmpty()) {
                    rebuffering = true
                    fadeOutThis = true
                }
                // Cheap no-op unless the user just changed the setting, so the boost applies to
                // audio already playing rather than at the next session.
                audioTrack?.let { boost.sync(it.audioSessionId, StreamStats.audioBoostDb) }
                applyLatencyCatchUp()
                try {
                    val decrypted = decryptPacket(payload)
                    if (alac != null) playAlacFrame(decrypted) else decodeFrame(decrypted)
                } catch (e: Exception) {
                    if (running) Logger.e("Audio: frame decode error", e)
                }
            }
        } catch (e: Exception) {
            if (running) Logger.e("Audio playback error", e)
        } finally {
            // Release on the same thread that used the codec — never cross-thread (avoids SIGABRT).
            // The boost effect is attached to the track's session, so it goes first.
            boost.release()
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { alac?.close() }
            runCatching { audioTrack?.stop() }
            runCatching { audioTrack?.release() }
            codec = null
            alac = null
            audioTrack = null
            Logger.i("AudioStreamServer stopped")
        }
    }

    /** Decode one decrypted ALAC frame to PCM and write it to AudioTrack (blocking, paces playback). */
    private fun playAlacFrame(frame: ByteArray) {
        val pcm = alac?.decode(frame) ?: return
        if (firstPcm) { Logger.i("Audio: first decoded ALAC PCM (${pcm.size}B) → AudioTrack"); firstPcm = false }
        shapeGapEdges(pcm, pcm.size)
        audioTrack?.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
    }

    /** True if this RTP sequence was already processed (a redundant retransmission). */
    private fun isDuplicateSeq(seq: Int): Boolean {
        if (!seenSeqSet.add(seq)) return true          // add() returns false when already present
        seenSeqs.addLast(seq)
        if (seenSeqs.size > SEQ_WINDOW) seenSeqSet.remove(seenSeqs.removeFirst())
        return false
    }

    /** AES-128-CBC decrypt the whole-block portion; the trailing < 16 bytes stay cleartext. */
    private fun decryptPacket(payload: ByteArray): ByteArray {
        val encryptedLen = (payload.size / 16) * 16
        if (encryptedLen == 0) return payload
        cbcCipher.init(Cipher.DECRYPT_MODE, key, iv)   // fresh IV per packet (RAOP)
        val out = payload.copyOf()
        cbcCipher.doFinal(payload, 0, encryptedLen, out, 0)
        return out
    }

    private fun decodeFrame(aac: ByteArray) {
        val mc = codec ?: return
        val inIdx = mc.dequeueInputBuffer(10_000)
        if (inIdx >= 0) {
            mc.getInputBuffer(inIdx)!!.apply { clear(); put(aac) }
            mc.queueInputBuffer(inIdx, 0, aac.size, 0, 0)
        }
        // [bufferInfo] and [pcmBuffer] are reused across calls rather than allocated per decoded
        // frame. Both are safe to reuse because neither outlives this method: the info is consumed
        // immediately, and the PCM is handed to a blocking AudioTrack.write that has copied it by
        // the time it returns. Playback thread only, like everything else that touches the codec.
        var outIdx = mc.dequeueOutputBuffer(bufferInfo, 0)
        while (outIdx >= 0) {
            val outBuf: ByteBuffer = mc.getOutputBuffer(outIdx)!!
            val pcm = pcmBufferFor(bufferInfo.size)
            outBuf.position(bufferInfo.offset); outBuf.get(pcm, 0, bufferInfo.size)
            if (firstPcm) { Logger.i("Audio: first decoded PCM (${bufferInfo.size}B) → AudioTrack"); firstPcm = false }
            shapeGapEdges(pcm, bufferInfo.size)
            // Blocking write paces playback to the audio clock and drops no PCM. Safe here because
            // this runs on the dedicated playback thread, not the socket-receive thread.
            audioTrack?.write(pcm, 0, bufferInfo.size, AudioTrack.WRITE_BLOCKING)
            mc.releaseOutputBuffer(outIdx, false)
            outIdx = mc.dequeueOutputBuffer(bufferInfo, 0)
        }
    }

    /** Applies any pending gap fade to PCM about to be written. Playback thread only. */
    private fun shapeGapEdges(pcm: ByteArray, length: Int) {
        if (!fadeInNext && !fadeOutThis) return
        val ramp = PcmFade.framesFor(GAP_FADE_MS, sampleRate)
        if (fadeInNext) { PcmFade.fadeIn(pcm, length, channels, ramp); fadeInNext = false }
        if (fadeOutThis) { PcmFade.fadeOut(pcm, length, channels, ramp); fadeOutThis = false }
    }

    /** Reusable PCM staging buffer, grown on demand. See [decodeFrame] for why reuse is safe. */
    private fun pcmBufferFor(size: Int): ByteArray {
        if (size > pcmBuffer.size) pcmBuffer = ByteArray(size)
        return pcmBuffer
    }

    private fun initDecoder() {
        if (codecType == CT_ALAC) {
            // macOS sends ALAC (lossless) for system-audio AirPlay regardless of our advertised
            // formats, and this TV has no hardware ALAC codec — so we decode in software via the
            // bundled Apple ALAC decoder (libalac.so). frameLength comes from the SETUP spf.
            alac = AlacDecoder(sampleRate, channels, framesPerPacket)
            Logger.i("Audio decoder: ALAC ${sampleRate}Hz x$channels spf=$framesPerPacket (ct=2)")
            return
        }
        // ct=8 AAC-ELD (mirroring, spf 480) vs ct=4 AAC-LC (audio-only / Apple Music, spf 1024).
        val isAacLc = codecType == CT_AAC_LC
        val profile = if (isAacLc) MediaCodecInfo.CodecProfileLevel.AACObjectLC
                      else MediaCodecInfo.CodecProfileLevel.AACObjectELD
        val asc = if (isAacLc) buildAacLcAsc(sampleRate, channels) else buildAacEldAsc(sampleRate, channels)
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, profile)
            setByteBuffer("csd-0", ByteBuffer.wrap(asc))
        }
        codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            configure(format, null, null, 0)
            start()
        }
        Logger.i("Audio decoder: ${if (isAacLc) "AAC-LC" else "AAC-ELD"} ${sampleRate}Hz x$channels (ct=$codecType)")
    }

    /**
     * Sets playback volume from the sender's AirPlay volume (−30 dB … 0 dB, or ≤ −144 = mute).
     *
     * The dB → amplitude conversion lives in [AudioGain]; it used to be a linear remap here, which
     * made the middle of the sender's slider roughly 9 dB too loud. See [AudioGain] for the table.
     */
    fun setVolume(airplayVolume: Float) {
        volumeGain = AudioGain.amplitudeFor(airplayVolume)
        runCatching { audioTrack?.setVolume(volumeGain) }
    }

    /**
     * Drains accumulated audio latency by playing marginally fast until the queue is back to target.
     *
     * The queue depth *is* the audio's lag behind the video, and until now it was a ratchet: bursts
     * pushed it up, and nothing brought it down, because producer and consumer both run at real
     * time. See [AUDIO_CATCHUP_HIGH_WATER] for why, and [AUDIO_CATCHUP_RATE] for why this speeds up
     * rather than dropping packets.
     *
     * Called once per packet, but only touches the AudioTrack when the state actually changes —
     * `setPlaybackRate` is a real call into the audio HAL and has no business running at 90 Hz.
     */
    private fun applyLatencyCatchUp() {
        val track = audioTrack ?: return
        if (smoothPlayback) { applySmoothRate(track); return }
        val target = Companion.shouldCatchUp(frameQueue.size, catchingUpLatency)
        if (target == catchingUpLatency) return
        val rate = if (target) (sampleRate * AUDIO_CATCHUP_RATE).toInt() else sampleRate
        // A device may refuse a rate it considers out of range. Failing to catch up is a latency
        // problem; a thrown exception here would be a silence problem, so it is caught and the
        // controller stays where it was rather than pretending the change took.
        val applied = runCatching { track.playbackRate = rate }
            .onFailure { Logger.w("Audio: playback rate $rate rejected — ${it.message}") }
            .isSuccess
        if (!applied) return
        catchingUpLatency = target
        StreamStats.audioCatchUp = target
        Logger.i(
            if (target) "Audio: draining ${frameQueue.size} queued packets of latency at " +
                "${(AUDIO_CATCHUP_RATE * 100).toInt()}% speed"
            else "Audio: latency back to target (${frameQueue.size} queued) — nominal speed"
        )
    }

    /**
     * Smooth playback's version of [applyLatencyCatchUp]: steer the queue toward the cushion from
     * either side. Too deep → play 2% fast; too shallow → 2% slow, which is how the cushion grows when
     * the Wi-Fi gets worse without inserting silence. Both are inaudible for the same reason
     * [AUDIO_CATCHUP_RATE] is.
     */
    private fun applySmoothRate(track: AudioTrack) {
        val desired = Companion.smoothRateFor(frameQueue.size, targetDepth, smoothRate)
        if (desired == smoothRate) return
        val applied = runCatching { track.playbackRate = (sampleRate * desired).toInt() }
            .onFailure { Logger.w("Audio: playback rate ${desired}x rejected — ${it.message}") }
            .isSuccess
        if (!applied) return
        smoothRate = desired
        StreamStats.audioCatchUp = desired > 1.0
    }

    private fun initAudioTrack() {
        val channelMask = if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        val bytesPerSec = sampleRate * channels * 2
        Logger.i("AudioTrack: minBuf=${minBuf}B (~${minBuf * 1000 / bytesPerSec}ms), " +
            "buffer=${minBuf * 2}B (~${minBuf * 2 * 1000 / bytesPerSec}ms latency)")
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .build()
            )
            // Minimum buffer for LOW LATENCY so audio lines up with the (immediately-rendered)
            // video. The upstream dedup jitter queue absorbs network jitter, so AudioTrack itself
            // only needs the floor. (If this underruns/crackles on load, raise toward minBuf*2.)
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .also { it.setVolume(volumeGain); it.play() }
    }

    companion object {
        const val CT_ALAC = 2      // SETUP ct for ALAC (system-audio AirPlay; decoded in software)
        const val CT_AAC_LC = 4    // SETUP ct for AAC-LC (audio-only / Apple Music)
        const val CT_AAC_ELD = 8   // SETUP ct for AAC-ELD (screen-mirroring realtime audio)

        // ALAC frameLength macOS uses for realtime system-audio AirPlay (SETUP spf). Used to size
        // the ALAC magic cookie + decode buffers when the sender omits spf.
        private const val DEFAULT_ALAC_FRAMES = 352

        private const val RTP_HEADER = 12

        // RAOP control-channel RTP payload types for packet-loss recovery.
        private const val RTP_TYPE_RESEND_REQUEST = 0x55   // we → sender: "resend these seqs"
        private const val RTP_TYPE_RESEND_REPLY = 0x56     // sender → us: a resent audio packet
        private const val RESEND_REPLY_HEADER = 4          // 4-byte resend header before the embedded RTP

        // Max packets to hold while waiting for a gap to fill before skipping it (bounds the worst-case
        // added latency to ~this many frames; in-order traffic adds zero). ~32 ≈ 0.25–0.35 s.
        private const val MAX_REORDER_HOLD = 32

        // Don't ask for an absurd resend range (a huge gap = a real stall, not a few lost packets).
        private const val MAX_RESEND_RANGE = 128

        /**
         * Jitter buffer depth between the receive and playback threads, ~350 ms at 92 frames/s.
         *
         * Was 96 (~1 s). Same reasoning as the video queue: against a live sender a deep queue is
         * permanent latency, not headroom, because it never gets a chance to drain. It also has to
         * stay in the same range as MirrorStreamServer.QUEUE_CAPACITY (~267 ms) — when the two
         * pipelines sit at different depths, that difference *is* the A/V desync, and it moves as
         * their fill levels move.
         *
         * Deliberately the deeper of the two: an underrun here is an audible crackle, whereas a
         * late video frame is invisible.
         */
        /** Receive, control, playback — one thread each, and no more. See [threads]. */
        private const val WORKER_THREADS = 3

        private const val AUDIO_QUEUE_CAPACITY = 32

        /**
         * Queue depth that triggers latency catch-up, and the depth it drains back to.
         *
         * These exist because [AUDIO_QUEUE_CAPACITY] alone cannot fix what its own comment
         * describes. Bounding the queue stops latency growing *without limit*; it does nothing about
         * latency that has already accumulated, and nothing ever drained it. The producer delivers
         * at the sender's real-time rate and the consumer writes with `WRITE_BLOCKING`, which paces
         * at the DAC's real-time rate — so **whatever depth the queue reaches, it keeps**. A burst
         * that pushed it to 27 packets left roughly 290 ms of audio permanently behind the video,
         * with no path back. Reported from hardware after a 6.7.0 link recovery: the queue sat near
         * capacity and stayed there.
         *
         * The band is wide so the controller cannot flap: engage at 12 (~130 ms), disengage at 4
         * (~45 ms). Steady state on a healthy stream is a packet or two — anything deep enough to
         * reach the high-water mark is accumulated burst, not headroom being used.
         */
        private const val AUDIO_CATCHUP_HIGH_WATER = 12
        private const val AUDIO_CATCHUP_TARGET = 4

        /**
         * How much faster than nominal to play while draining. 2%.
         *
         * Chosen to be inaudible rather than quick. Resampling shifts pitch by about 34 cents, which
         * is imperceptible on speech and marginal on sustained musical notes, and it lasts only as
         * long as the drain — a 290 ms backlog clears in roughly 12 seconds.
         *
         * The alternative, dropping packets, would clear it instantly and is what "fix the latency"
         * usually means. It was rejected: each packet is ~10 ms of audio, so dropping a 290 ms
         * backlog means either one large hole or a rapid series of clicks. Trading an audible defect
         * for an inaudible one is the entire point, and A/V sync recovering over ten seconds is not
         * something anybody notices happening.
         */
        private const val AUDIO_CATCHUP_RATE = 1.02

        /**
         * Whether to be draining latency right now, given the queue depth and whether we already
         * are. Pure, so the hysteresis is unit-testable — a controller that flaps would modulate the
         * pitch continuously, which is exactly the audible artifact this is trying to avoid.
         */
        internal fun shouldCatchUp(depth: Int, currentlyCatchingUp: Boolean): Boolean =
            if (currentlyCatchingUp) depth > AUDIO_CATCHUP_TARGET
            else depth >= AUDIO_CATCHUP_HIGH_WATER

        /** Packets of cushion needed to hold [delayMs] of audio, at [packetMs] per packet. */
        internal fun depthFor(delayMs: Long, packetMs: Double): Int =
            if (packetMs <= 0.0) 0 else kotlin.math.ceil(delayMs / packetMs).toInt()

        /**
         * Queue depth with smooth playback: [SMOOTH_MAX_DELAY_MS] of AAC-ELD (~11 ms a packet) plus
         * room for the burst at the end of a stall.
         */
        private const val SMOOTH_AUDIO_QUEUE_CAPACITY = 160

        /** Matches MirrorStreamServer's floor, so audio and video start the same distance behind. */
        private const val SMOOTH_MIN_DELAY_MS = 60L
        private const val SMOOTH_MAX_DELAY_MS = 1_000L

        /** Silence after which audio lateness is measured afresh. See [measureLateness]. */
        private const val AUDIO_SILENCE_RESET_MS = 1_000L

        /** How far past the cushion the queue may grow before playback speeds up to drain it. */
        private const val SMOOTH_CATCHUP_SLACK = 10

        private const val SMOOTH_SLOW_RATE = 0.98

        /**
         * Playback speed for smooth playback, given the queue [depth], the cushion [target] and the
         * speed now. Hysteresis on both sides so the pitch never wobbles: once speeding up it keeps
         * going until the cushion is reached, likewise slowing down, and it only starts either when
         * the queue is clearly off — [SMOOTH_CATCHUP_SLACK] over, or under half.
         */
        internal fun smoothRateFor(depth: Int, target: Int, current: Double): Double = when {
            current > 1.0 -> if (depth > target) current else 1.0
            current < 1.0 -> if (depth < target) current else 1.0
            depth >= target + SMOOTH_CATCHUP_SLACK -> AUDIO_CATCHUP_RATE
            target >= 4 && depth < target / 2 -> SMOOTH_SLOW_RATE
            else -> 1.0
        }

        /** Poll interval while refilling after a stall. */
        private const val REBUFFER_POLL_MS = 5L

        /** Length of the fade on each side of a gap. Long enough to kill the click, short enough to miss. */
        private const val GAP_FADE_MS = 5

        // Sliding window of recently-played RTP sequence numbers for duplicate suppression.
        // ~11 s at 92 packets/s — far longer than any retransmit gap, far shorter than the
        // 65536-packet (~12 min) sequence-number wrap, so no false positives from wraparound.
        private const val SEQ_WINDOW = 1024

        private fun hex(b: ByteArray, len: Int): String =
            (0 until minOf(len, b.size)).joinToString(" ") { "%02x".format(b[it]) }

        /**
         * A UDP socket bound to the IPv6 wildcard (dual-stack), OS-assigned port.
         *
         * Falls back to IPv4 on a machine with IPv6 switched off (seen on PCs, for the Windows
         * build). The sender can only have reached us over IPv4 there, so nothing is lost; without
         * the fallback the bind throws and takes the whole mirroring session down with it.
         */
        private fun ipv6Socket(): DatagramSocket = try {
            boundSocket(java.net.InetAddress.getByName("::"))
        } catch (e: java.net.SocketException) {
            Logger.w("IPv6 unavailable (${e.message}) — receiving audio over IPv4")
            boundSocket(null)
        }

        /** Binds to [address], or to the default wildcard when null. Closes the socket if that fails. */
        private fun boundSocket(address: java.net.InetAddress?): DatagramSocket {
            val socket = DatagramSocket(null)
            try {
                socket.reuseAddress = true
                socket.bind(java.net.InetSocketAddress(address, 0))
                return socket
            } catch (e: java.net.SocketException) {
                socket.close()
                throw e
            }
        }

        @Suppress("unused")
        private val AUDIO_MANAGER_HINT = AudioManager.STREAM_MUSIC

        /**
         * Builds the AAC-ELD AudioSpecificConfig (csd-0) for the negotiated [sampleRate] and
         * [channels], instead of hardcoding 44.1 kHz/stereo. Layout: AOT escape(5)=31 + ext(6)=7
         * (AOT 39 = ELD), samplingFrequencyIndex(4), channelConfiguration(4), then the fixed
         * ELDSpecificConfig tail (frameLengthFlag=1 for 480 samples; resilience/SBR flags 0;
         * ELDEXT_TERM). For 44.1 kHz stereo this yields the canonical bytes F8 E8 50 00.
         */
        /** ISO 14496-3 sampling-frequency index for an AAC AudioSpecificConfig. */
        private fun freqIndexFor(sampleRate: Int): Int = when (sampleRate) {
            96000 -> 0; 88200 -> 1; 64000 -> 2; 48000 -> 3; 44100 -> 4; 32000 -> 5
            24000 -> 6; 22050 -> 7; 16000 -> 8; 12000 -> 9; 11025 -> 10; 8000 -> 11; 7350 -> 12
            else -> 4   // default to 44.1 kHz
        }

        /**
         * Builds the AAC-LC AudioSpecificConfig (csd-0): AOT(5)=2 (LC), samplingFrequencyIndex(4),
         * channelConfiguration(4), GASpecificConfig flags(3)=0. For 44.1 kHz stereo → bytes 12 10.
         */
        fun buildAacLcAsc(sampleRate: Int, channels: Int): ByteArray {
            val freqIndex = freqIndexFor(sampleRate)
            var bits = 0
            var n = 0
            fun put(value: Int, width: Int) { bits = (bits shl width) or (value and ((1 shl width) - 1)); n += width }
            put(2, 5); put(freqIndex, 4); put(channels, 4); put(0, 3)   // 16 bits total
            bits = bits shl (16 - n)
            return byteArrayOf((bits ushr 8).toByte(), bits.toByte())
        }

        fun buildAacEldAsc(sampleRate: Int, channels: Int): ByteArray {
            val freqIndex = freqIndexFor(sampleRate)
            var bits = 0L
            var n = 0
            fun put(value: Int, width: Int) {
                bits = (bits shl width) or (value.toLong() and ((1L shl width) - 1))
                n += width
            }
            put(31, 5); put(7, 6)                 // AOT escape → 39 (ELD)
            put(freqIndex, 4); put(channels, 4)
            put(1, 1); put(0, 4); put(0, 4)       // frameLengthFlag=1, resilience/SBR=0, ELDEXT_TERM=0
            bits = bits shl (32 - n)              // left-align into 4 bytes
            return byteArrayOf(
                (bits ushr 24).toByte(),
                (bits ushr 16).toByte(),
                (bits ushr 8).toByte(),
                bits.toByte()
            )
        }
    }
}
