package com.phairplay.airplay

import com.phairplay.airplay.handshake.BufferedAudioServer
import com.phairplay.airplay.handshake.PtpClock
import com.phairplay.airplay.handshake.PtpTransport
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class BufferedAudioProtocolTest {

    private fun encryptPacket(
        seq: Int,
        rtpTs: Long,
        ssrc: Int,
        plaintext: ByteArray,
        key: ByteArray,
        nonceSuffix: ByteArray,
    ): ByteArray {
        require(nonceSuffix.size == 8)
        val header = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(seq or 0x800000) // marker bit set
            putInt(rtpTs.toInt())
            putInt(ssrc)
        }.array()
        val aad = header.copyOfRange(4, 12)
        val nonce = ByteArray(12).also { System.arraycopy(nonceSuffix, 0, it, 4, 8) }

        val engine = ChaCha20Poly1305()
        engine.init(true, AEADParameters(KeyParameter(key), 128, nonce, aad))
        val sealed = ByteArray(engine.getOutputSize(plaintext.size))
        val n = engine.processBytes(plaintext, 0, plaintext.size, sealed, 0)
        val total = n + engine.doFinal(sealed, n)
        return header + sealed.copyOf(total) + nonceSuffix
    }

    @Test
    fun `decrypts a valid ChaCha20-Poly1305 buffered audio packet`() {
        val key = ByteArray(32) { (it * 7 + 3).toByte() }
        val nonceSuffix = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val payload = "simulated-aac-frame-payload-123456".toByteArray()
        val packet = encryptPacket(
            seq = 42,
            rtpTs = 88200L,
            ssrc = BufferedAudioServer.SSRC_AAC_44100_F24_2,
            plaintext = payload,
            key = key,
            nonceSuffix = nonceSuffix,
        )

        val decrypted = BufferedAudioServer.decryptPacket(packet, packet.size, key)
        assertArrayEquals(payload, decrypted)
    }

    @Test(expected = Exception::class)
    fun `rejects tampered AAD (timestamp)`() {
        val key = ByteArray(32) { it.toByte() }
        val packet = encryptPacket(
            seq = 1,
            rtpTs = 44100L,
            ssrc = BufferedAudioServer.SSRC_ALAC_44100_S16_2,
            plaintext = "audio".toByteArray(),
            key = key,
            nonceSuffix = ByteArray(8) { 9 },
        )
        packet[7] = (packet[7].toInt() xor 0x01).toByte() // flip 1 bit in timestamp (AAD)
        BufferedAudioServer.decryptPacket(packet, packet.size, key)
    }

    @Test
    fun `mod23 sequence comparison wraps cleanly`() {
        assertEquals(2, BufferedAudioServer.seqDiffMod23(1, 0x7FFFFF))
        assertEquals(-2, BufferedAudioServer.seqDiffMod23(0x7FFFFF, 1))
        assertEquals(0, BufferedAudioServer.seqDiffMod23(100, 100))
    }

    @Test
    fun `recognises AirPlay 2 buffered audio SSRCs`() {
        val alac = BufferedAudioServer.formatForSsrc(BufferedAudioServer.SSRC_ALAC_44100_S16_2)
        assertNotNull(alac)
        assertEquals(44100, alac!!.sampleRate)
        assertEquals(352, alac.framesPerPacket)

        val aac48 = BufferedAudioServer.formatForSsrc(BufferedAudioServer.SSRC_AAC_48000_F24_2)
        assertNotNull(aac48)
        assertTrue(aac48!!.isAac)
        assertEquals(48000, aac48.sampleRate)
        assertEquals(1024, aac48.framesPerPacket)

        assertNull(BufferedAudioServer.formatForSsrc(0x00000000))
    }

    @Test
    fun `builds valid 7-byte ADTS header for AAC-LC 48kHz stereo`() {
        val adts = BufferedAudioServer.buildAdtsHeader(aacPayloadLen = 200, sampleRate = 48000, channels = 2)
        assertEquals(7, adts.size)
        assertEquals(0xFF.toByte(), adts[0])
        assertEquals(0xF9.toByte(), adts[1])
        // total frame length = 207 encoded across bytes 3..5
        val len = ((adts[3].toInt() and 0x03) shl 11) or
            ((adts[4].toInt() and 0xFF) shl 3) or
            ((adts[5].toInt() and 0xE0) ushr 5)
        assertEquals(207, len)
    }

    @Test
    fun `bridge request and reply round-trip and drive PtpClock`() {
        val req = PtpTransport.buildBridgeRequest(seq = 7, clientSendNanos = 1_000_000_000L)
        assertEquals(20, req.size)

        val gmNow = 50_000_000_000L
        val reply = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN).apply {
            put("PHRP".toByteArray(Charsets.US_ASCII))
            putInt(7)
            putLong(1_000_000_000L)
            putLong(0x0011223344556677L)
            putLong(gmNow)
        }.array()

        val parsed = PtpTransport.parseBridgeReply(reply)
        assertNotNull(parsed)
        assertEquals(7, parsed!!.seq)
        assertEquals(0x0011223344556677L, parsed.gmIdentity)

        val clock = PtpClock()
        // 2ms RTT => midpoint is 1_001_000_000L => offset = 48_999_000_000L
        clock.onBridgeSample(parsed.gmIdentity, parsed.gmNowNanos, 1_000_000_000L, 1_002_000_000L)
        assertTrue(clock.synchronised)
        assertEquals(1_000_000L, clock.pathDelayNanos)
        assertEquals(48_999_000_000L, clock.offsetNanos)
        assertEquals(1_001_000_000L, clock.localNanosAt(gmNow))
    }
}
