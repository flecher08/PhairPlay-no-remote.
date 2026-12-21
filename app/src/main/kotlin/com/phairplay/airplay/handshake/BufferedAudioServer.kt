package com.phairplay.airplay.handshake

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import com.phairplay.util.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.io.DataInputStream
import java.io.EOFException
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.pow

/**
 * BufferedAudioServer — AirPlay 2 *buffered* (audio-only) stream receiver (stream type 103).
 *
 * Wire format (verified against Shairport Sync `ap2_buffered_audio_processor.c` and `player.h`):
 *
 *   TCP stream of length-prefixed packets:
 *     - `uint16_be totalLen` (includes the 2-byte length field itself)
 *     - `packet[0..3]` big-endian: flags + 23-bit sequence number (`& 0x7FFFFF`)
 *     - `packet[4..7]` big-endian: 32-bit RTP timestamp
 *     - `packet[8..11]` big-endian: SSRC identifying codec / sample rate / channel layout
 *     - `packet[12 .. n-8]`: ChaCha20-Poly1305-IETF ciphertext + 16-byte tag
 *     - `packet[n-8 .. n]`: 8-byte nonce suffix (front-padded with 4 zero bytes to 12 bytes)
 *     - AAD: `packet[4..11]` (timestamp + SSRC, 8 bytes)
 *     - Key: 32-byte `shk` from the `SETUP` stream dictionary
 *
 * Playback scheduling:
 *   When [ptpClock] is synchronised and [group] has a playing anchor from `SETRATEANCHORTIME`,
 *   each packet is held until its local deadline approaches [TARGET_LEAD_NANOS] before being
 *   decrypted, decoded, and written to [AudioTrack]. Packets that arrive already past their
 *   deadline are dropped so the TV stays aligned with Shairport Sync peers.
 *
 *   When PTP is NOT synchronised (e.g., non-rooted Android TV without the LAN bridge running),
 *   we log a single clear warning and fall back to immediate playback so audio is still heard.
 */
class BufferedAudioServer(
    private val sessionKey: ByteArray? = null,
    private val group: MultiRoomGroup = MultiRoomGroup(),
    private val ptpClock: PtpClock = PtpClock(),
    private val onAudioIdle: (Boolean) -> Unit = {},
) {
    /** Describes one buffered-audio SSRC format. */
    data class StreamFormat(
        val ssrc: Int,
        val isAac: Boolean,
        val sampleRate: Int,
        val channels: Int,
        val framesPerPacket: Int,
        val bitDepth: Int,
        val label: String,
    )

    private data class DeferredFlush(
        val fromSeq: Int,
        val untilSeq: Int,
        @Volatile var active: Boolean = false,
    )

    private val serverSocket = ServerSocket(0)
    @Volatile private var running = false
    @Volatile private var client: Socket? = null
    @Volatile private var volumeGain = 1f
    @Volatile private var playEnabled = true
    @Volatile private var loggedFallback = false

    // Flush state (written from RTSP thread via FLUSHBUFFERED, read on receive thread).
    @Volatile private var immediateFlushActive = false
    @Volatile private var immediateFlushUntilSeq = 0
    private val deferredFlushes = CopyOnWriteArrayList<DeferredFlush>()

    private var alac: AlacDecoder? = null
    private var codec: MediaCodec? = null
    private var audioTrack: AudioTrack? = null
    private var activeFormat: StreamFormat? = null
    private var lastDeadlineNanos = Long.MIN_VALUE

    /** TCP port returned in the SETUP response for stream type 103. */
    val dataPort: Int get() = serverSocket.localPort

    /** Advertised buffer capacity in bytes (returned as `audioBufferSize` in SETUP). */
    val bufferSizeBytes: Long = BUFFER_SIZE_BYTES

    fun start(scope: CoroutineScope) {
        running = true
        scope.launch(Dispatchers.IO) { runReceive() }
    }

    fun stop() {
        running = false
        runCatching { client?.close() }
        runCatching { serverSocket.close() }
        Logger.i("BufferedAudioServer stopped")
    }

    fun setVolume(airplayVolume: Float) {
        volumeGain = when {
            airplayVolume <= -144f -> 0f
            airplayVolume >= 0f -> 1f
            else -> 10.0.pow((airplayVolume / 20.0)).toFloat().coerceIn(0f, 1f)
        }
        runCatching { audioTrack?.setVolume(volumeGain) }
    }

    /** Called by `SETRATEANCHORTIME` when rate switches between 0 (paused) and >0 (playing). */
    fun onAnchorChanged(anchor: MultiRoomGroup.Anchor) {
        playEnabled = anchor.playing
        onAudioIdle(!anchor.playing)
        if (!anchor.playing) {
            runCatching { audioTrack?.pause(); audioTrack?.flush() }
            lastDeadlineNanos = Long.MIN_VALUE
        } else {
            runCatching { audioTrack?.play() }
        }
    }

    /** Immediate `FLUSHBUFFERED` (no `flushFromSeq`). */
    fun requestImmediateFlush(untilSeq: Int) {
        immediateFlushUntilSeq = untilSeq and SEQ_MASK
        immediateFlushActive = true
        playEnabled = false
        lastDeadlineNanos = Long.MIN_VALUE
        deferredFlushes.clear()
        runCatching { audioTrack?.pause(); audioTrack?.flush() }
        Logger.i("BufferedAudio: immediate flush until seq=$immediateFlushUntilSeq")
    }

    /** Deferred `FLUSHBUFFERED` (has both `flushFromSeq` and `flushUntilSeq`). */
    fun requestDeferredFlush(fromSeq: Int, untilSeq: Int) {
        deferredFlushes.add(DeferredFlush(fromSeq and SEQ_MASK, untilSeq and SEQ_MASK))
        Logger.i("BufferedAudio: deferred flush ${fromSeq and SEQ_MASK}..${untilSeq and SEQ_MASK}")
    }

    private fun runReceive() {
        try {
            Logger.i(
                "BufferedAudioServer listening on TCP $dataPort " +
                    "(hasKey=${sessionKey?.size == SESSION_KEY_BYTES} ptpSync=${ptpClock.synchronised})"
            )
            val socket = serverSocket.accept().also { client = it }
            Logger.i("Buffered audio connection from ${socket.inetAddress.hostAddress}")
            val dis = DataInputStream(socket.getInputStream())
            var packets = 0L
            var decryptErrors = 0L
            var droppedLate = 0L

            while (running) {
                val totalLen = try {
                    dis.readUnsignedShort()
                } catch (_: EOFException) {
                    break
                }
                if (totalLen < 2 + MIN_PACKET_BYTES) {
                    val skip = (totalLen - 2).coerceAtLeast(0)
                    if (skip > 0) dis.skipBytes(skip)
                    continue
                }
                val bodyLen = totalLen - 2
                if (bodyLen > MAX_PACKET_BYTES) {
                    Logger.w("BufferedAudio: rejecting oversized packet (${bodyLen}B)")
                    break
                }
                val packet = ByteArray(bodyLen)
                dis.readFully(packet)
                packets++

                val seq = readBe32(packet, 0) and SEQ_MASK
                val rtpTs = readBe32(packet, 4).toLong() and 0xFFFFFFFFL
                val ssrc = readBe32(packet, 8)

                if (shouldFlush(seq)) continue

                val format = formatForSsrc(ssrc)
                if (format == null) {
                    if (packets <= 5L) {
                        Logger.i("BufferedAudio: skipping unsupported SSRC 0x${ssrc.toUInt().toString(16)} (${bodyLen}B)")
                    }
                    continue
                }

                // Wait until playback is enabled by SETRATEANCHORTIME.
                while (running && !playEnabled && group.anchor?.playing != true) {
                    Thread.sleep(10)
                    if (shouldFlush(seq)) break
                }
                if (!running || shouldFlush(seq)) continue

                // Switch decoder/AudioTrack when the stream format changes dynamically.
                if (activeFormat?.ssrc != format.ssrc) {
                    configureDecoder(format)
                }

                // Synchronised playout scheduling against PTP + SETRATEANCHORTIME.
                if (!waitForPlayWindow(rtpTs, format)) {
                    droppedLate++
                    if (droppedLate <= 5L || droppedLate % 50L == 0L) {
                        Logger.i("BufferedAudio: dropped late packet seq=$seq rtp=$rtpTs (totalLate=$droppedLate)")
                    }
                    continue
                }

                val key = sessionKey
                if (key == null || key.size != SESSION_KEY_BYTES) {
                    if (packets == 1L) {
                        Logger.w("BufferedAudio: missing 32-byte 'shk' session key — cannot decrypt stream")
                    }
                    continue
                }

                val plaintext = try {
                    decryptPacket(packet, bodyLen, key)
                } catch (e: Exception) {
                    decryptErrors++
                    if (decryptErrors <= 5L) {
                        Logger.w("BufferedAudio: decrypt failed on seq=$seq (${bodyLen}B): ${e.message}")
                    }
                    continue
                }
                if (plaintext.isEmpty()) continue

                if (format.isAac) {
                    decodeAacFrame(plaintext)
                } else if (format.bitDepth == 16) {
                    val pcm = alac?.decode(plaintext) ?: continue
                    writePcm(pcm)
                }
            }
            Logger.i("Buffered audio ended (packets=$packets decryptErrors=$decryptErrors droppedLate=$droppedLate)")
        } catch (e: Exception) {
            if (running) Logger.e("Buffered audio stream error", e)
        } finally {
            releaseDecoder()
        }
    }

    /**
     * Checks immediate and deferred `FLUSHBUFFERED` rules using 23-bit modular sequence numbers.
     * Returns true if [seq] should be discarded.
     */
    private fun shouldFlush(seq: Int): Boolean {
        if (immediateFlushActive) {
            val until = immediateFlushUntilSeq
            if (until == 0 || seqDiffMod23(seq, until) >= 0) {
                immediateFlushActive = false
            } else {
                return true
            }
        }
        var drop = false
        for (f in deferredFlushes) {
            if (f.fromSeq == seq && f.untilSeq != seq) {
                f.active = true
            }
            if (f.untilSeq == seq || seqDiffMod23(seq, f.untilSeq) > 0) {
                deferredFlushes.remove(f)
            } else if (f.active) {
                drop = true
            }
        }
        return drop
    }

    /**
     * Holds early packets until their deadline is within [TARGET_LEAD_NANOS].
     * Returns false if the packet is already too late to play.
     */
    private fun waitForPlayWindow(rtpTs: Long, format: StreamFormat): Boolean {
        if (!ptpClock.synchronised || !group.ready) {
            if (!loggedFallback && ptpClock.synchronised.not()) {
                loggedFallback = true
                Logger.w(
                    "BufferedAudio: PTP not synchronised — playing without multi-room lock " +
                        "(run tools/nqptp-android-bridge.py on a Zorin host to sync non-rooted Android TV)"
                )
            }
            return true
        }
        if (!group.anchorTimelineMatches(ptpClock)) {
            return true
        }
        val deadline = group.localDeadlineNanos(rtpTs, format.sampleRate, ptpClock) ?: return true
        if (lastDeadlineNanos != Long.MIN_VALUE && deadline <= lastDeadlineNanos) {
            return false
        }
        while (running) {
            val lead = deadline - System.nanoTime()
            if (lead < -LATE_DROP_NANOS) return false
            if (lead <= TARGET_LEAD_NANOS) break
            val sleepMs = ((lead - TARGET_LEAD_NANOS) / 1_000_000L).coerceIn(1L, 20L)
            Thread.sleep(sleepMs)
        }
        lastDeadlineNanos = deadline
        return running
    }

    private fun configureDecoder(format: StreamFormat) {
        releaseDecoder()
        activeFormat = format
        Logger.i("BufferedAudio: switching decoder to ${format.label}")

        if (format.channels > 2) {
            Logger.w("BufferedAudio: ${format.channels}ch not supported by stereo AudioTrack output yet")
            return
        }

        if (format.isAac) {
            val asc = AudioStreamServer.buildAacLcAsc(format.sampleRate, format.channels)
            val mf = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, format.sampleRate, format.channels).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setByteBuffer("csd-0", ByteBuffer.wrap(asc))
            }
            codec = runCatching {
                MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                    configure(mf, null, null, 0)
                    start()
                }
            }.onFailure { Logger.e("BufferedAudio: AAC decoder init failed", it) }.getOrNull()
        } else if (format.bitDepth == 16) {
            alac = runCatching {
                AlacDecoder(format.sampleRate, format.channels, format.framesPerPacket)
            }.onFailure { Logger.e("BufferedAudio: ALAC decoder init failed", it) }.getOrNull()
        } else {
            Logger.w("BufferedAudio: ${format.label} (24-bit ALAC) not yet supported by libalac")
            return
        }

        val chMask = AudioFormat.CHANNEL_OUT_STEREO
        val minBuf = AudioTrack.getMinBufferSize(format.sampleRate, chMask, AudioFormat.ENCODING_PCM_16BIT)
        val targetBytes = format.sampleRate * format.channels * 2 * TRACK_BUFFER_MS / 1000
        val bufBytes = maxOf(minBuf, targetBytes)
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(format.sampleRate)
                    .setChannelMask(chMask)
                    .build()
            )
            .setBufferSizeInBytes(bufBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .also {
                it.setVolume(volumeGain)
                if (playEnabled) it.play()
            }
    }

    private fun decodeAacFrame(rawAac: ByteArray) {
        val mc = codec ?: return
        val inIdx = mc.dequeueInputBuffer(10_000)
        if (inIdx >= 0) {
            mc.getInputBuffer(inIdx)!!.apply { clear(); put(rawAac) }
            mc.queueInputBuffer(inIdx, 0, rawAac.size, 0, 0)
        }
        val info = MediaCodec.BufferInfo()
        var outIdx = mc.dequeueOutputBuffer(info, 0)
        while (outIdx >= 0) {
            val outBuf = mc.getOutputBuffer(outIdx)!!
            val pcm = ByteArray(info.size)
            outBuf.position(info.offset)
            outBuf.get(pcm)
            writePcm(pcm)
            mc.releaseOutputBuffer(outIdx, false)
            outIdx = mc.dequeueOutputBuffer(info, 0)
        }
    }

    private fun writePcm(pcm: ByteArray) {
        audioTrack?.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
    }

    private fun releaseDecoder() {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { alac?.close() }
        runCatching { audioTrack?.stop() }
        runCatching { audioTrack?.release() }
        codec = null
        alac = null
        audioTrack = null
        activeFormat = null
    }

    companion object {
        const val SESSION_KEY_BYTES = 32
        const val BUFFER_SIZE_BYTES = 8L * 1024L * 1024L
        private const val HEADER_BYTES = 12
        private const val TAG_BYTES = 16
        private const val NONCE_SUFFIX_BYTES = 8
        private const val MIN_PACKET_BYTES = HEADER_BYTES + TAG_BYTES + NONCE_SUFFIX_BYTES
        private const val MAX_PACKET_BYTES = 32 * 1024
        private const val SEQ_MASK = 0x7FFFFF
        private const val TRACK_BUFFER_MS = 100
        private const val TARGET_LEAD_NANOS = 120_000_000L
        private const val LATE_DROP_NANOS = 50_000_000L

        // SSRC identifiers from AirPlay 2 buffered audio (matches Shairport Sync player.h).
        const val SSRC_ALAC_44100_S16_2 = 0x12000000
        const val SSRC_ALAC_48000_S24_2 = 0x15000000
        const val SSRC_AAC_44100_F24_2 = 0x16000000
        const val SSRC_AAC_48000_F24_2 = 0x17000000
        const val SSRC_AAC_48000_F24_5P1 = 0x27000000
        const val SSRC_AAC_48000_F24_7P1 = 0x28000000

        /** Looks up codec parameters for an AirPlay 2 buffered-audio SSRC. */
        fun formatForSsrc(ssrc: Int): StreamFormat? = when (ssrc) {
            SSRC_ALAC_44100_S16_2 -> StreamFormat(ssrc, false, 44100, 2, 352, 16, "ALAC/44100/S16/2")
            SSRC_ALAC_48000_S24_2 -> StreamFormat(ssrc, false, 48000, 2, 352, 24, "ALAC/48000/S24/2")
            SSRC_AAC_44100_F24_2 -> StreamFormat(ssrc, true, 44100, 2, 1024, 24, "AAC/44100/F24/2")
            SSRC_AAC_48000_F24_2 -> StreamFormat(ssrc, true, 48000, 2, 1024, 24, "AAC/48000/F24/2")
            SSRC_AAC_48000_F24_5P1 -> StreamFormat(ssrc, true, 48000, 6, 1024, 24, "AAC/48000/F24/5.1")
            SSRC_AAC_48000_F24_7P1 -> StreamFormat(ssrc, true, 48000, 8, 1024, 24, "AAC/48000/F24/7.1")
            else -> null
        }

        /**
         * Decrypts one AirPlay 2 buffered-audio packet (ChaCha20-Poly1305-IETF).
         * Layout: `[header:12][ciphertext+tag:n-20][nonceSuffix:8]`, AAD = `header[4..11]`.
         */
        fun decryptPacket(packet: ByteArray, length: Int = packet.size, key: ByteArray): ByteArray {
            require(key.size == SESSION_KEY_BYTES) { "expected 32-byte shk, got ${key.size}" }
            require(length >= MIN_PACKET_BYTES) { "packet too short: $length" }
            val nonce = ByteArray(12)
            System.arraycopy(packet, length - NONCE_SUFFIX_BYTES, nonce, 4, NONCE_SUFFIX_BYTES)
            val aad = packet.copyOfRange(4, HEADER_BYTES)
            val cipherLen = length - HEADER_BYTES - NONCE_SUFFIX_BYTES

            val engine = ChaCha20Poly1305()
            engine.init(false, AEADParameters(KeyParameter(key), TAG_BYTES * 8, nonce, aad))
            val out = ByteArray(engine.getOutputSize(cipherLen))
            val n = engine.processBytes(packet, HEADER_BYTES, cipherLen, out, 0)
            val total = n + engine.doFinal(out, n)
            return if (total == out.size) out else out.copyOf(total)
        }

        /** Signed 23-bit modular sequence difference `(a - b) mod 2^23`. */
        fun seqDiffMod23(a: Int, b: Int): Int =
            (((a - b) and SEQ_MASK) shl 9) shr 9

        /** Builds a 7-byte ADTS header for a raw AAC-LC frame (for debugging/compatibility). */
        fun buildAdtsHeader(aacPayloadLen: Int, sampleRate: Int, channels: Int): ByteArray {
            val packetLen = aacPayloadLen + 7
            val profile = 2 // AAC-LC
            val freqIdx = if (sampleRate == 48000) 3 else 4
            val chanCfg = channels
            return byteArrayOf(
                0xFF.toByte(),
                0xF9.toByte(),
                (((profile - 1) shl 6) + (freqIdx shl 2) + (chanCfg shr 2)).toByte(),
                (((chanCfg and 3) shl 6) + (packetLen shr 11)).toByte(),
                ((packetLen and 0x7FF) shr 3).toByte(),
                (((packetLen and 7) shl 5) + 0x1F).toByte(),
                0xFC.toByte(),
            )
        }

        private fun readBe32(b: ByteArray, o: Int): Int =
            ((b[o].toInt() and 0xFF) shl 24) or
                ((b[o + 1].toInt() and 0xFF) shl 16) or
                ((b[o + 2].toInt() and 0xFF) shl 8) or
                (b[o + 3].toInt() and 0xFF)
    }
}
