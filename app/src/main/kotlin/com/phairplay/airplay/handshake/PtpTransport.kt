package com.phairplay.airplay.handshake

import android.content.Context
import android.net.wifi.WifiManager
import com.phairplay.util.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

/**
 * PtpTransport — connects [PtpClock] to real IEEE 1588-2008 (PTPv2) traffic on the LAN.
 *
 * Two operating modes:
 *
 * 1. **Direct PTPv2 (`DIRECT_PTP`)**: binds UDP ports 319 (event) and 320 (general) and joins
 *    the standard PTP multicast group `224.0.1.129`. Works on rooted devices or ROMs that allow
 *    unprivileged low-port binds.
 *
 * 2. **NQPTP LAN Bridge (`BRIDGE`)**: on standard (non-rooted) Android TV devices, binding UDP
 *    ports < 1024 fails with `EACCES`. In that case, this transport automatically falls back to
 *    sending lightweight round-trip probes (`PHRQ` → `PHRP`) to UDP port [BRIDGE_PORT] (3320) on
 *    any peer announced via `SETPEERS` / `SETPEERSX` (for example, a Zorin OS host running
 *    `tools/nqptp-android-bridge.py` alongside NQPTP) or broadcast on the LAN.
 */
class PtpTransport(
    private val context: Context?,
    val clock: PtpClock = PtpClock(),
    private val ourClockIdentity: Long = defaultClockIdentity(),
    private val ourPortNumber: Int = 1,
) {
    enum class Mode { STOPPED, DIRECT_PTP, BRIDGE, UNAVAILABLE }

    @Volatile var mode: Mode = Mode.STOPPED
        private set

    @Volatile private var running = false
    @Volatile private var eventSocket: DatagramSocket? = null
    @Volatile private var generalSocket: DatagramSocket? = null
    @Volatile private var bridgeSocket: DatagramSocket? = null
    @Volatile private var multicastLock: WifiManager.MulticastLock? = null
    @Volatile private var peerAddresses: List<InetAddress> = emptyList()
    @Volatile private var lastMasterAddress: InetAddress? = null
    @Volatile private var discoveredBridgeAddress: InetAddress? = null

    private val delayReqSeq = AtomicInteger(1)
    private val bridgeSeq = AtomicInteger(1)

    fun start(scope: CoroutineScope) {
        if (running) return
        running = true
        acquireMulticastLock()

        val directOk = tryBindDirectPtp()
        if (directOk) {
            mode = Mode.DIRECT_PTP
            Logger.i("PTP transport started in DIRECT_PTP mode (UDP ${PtpMessage.PORT_EVENT}/${PtpMessage.PORT_GENERAL})")
            scope.launch(Dispatchers.IO) { runDirectEventLoop() }
            scope.launch(Dispatchers.IO) { runDirectGeneralLoop() }
            scope.launch(Dispatchers.IO) { runDelayReqLoop() }
            return
        }

        // Non-rooted Android TV path: fall back to the unprivileged NQPTP LAN bridge.
        val bridgeOk = tryBindBridgeSocket()
        if (bridgeOk) {
            mode = Mode.BRIDGE
            Logger.i(
                "PTP direct ports 319/320 unavailable (normal on non-rooted Android) — " +
                    "listening for NQPTP bridge on UDP $BRIDGE_PORT"
            )
            scope.launch(Dispatchers.IO) { runBridgeReceiveLoop() }
            scope.launch(Dispatchers.IO) { runBridgeProbeLoop() }
        } else {
            mode = Mode.UNAVAILABLE
            Logger.w("PTP transport unavailable — buffered audio will run without group clock sync")
        }
    }

    fun stop() {
        running = false
        mode = Mode.STOPPED
        runCatching { eventSocket?.close() }
        runCatching { generalSocket?.close() }
        runCatching { bridgeSocket?.close() }
        eventSocket = null
        generalSocket = null
        bridgeSocket = null
        releaseMulticastLock()
    }

    /** Updates peer IP addresses learned from `SETPEERS` / `SETPEERSX`. */
    fun setPeers(peers: List<MultiRoomGroup.Peer>) {
        val resolved = peers.mapNotNull { peer ->
            runCatching { InetAddress.getByName(peer.address) }.getOrNull()
        }
        peerAddresses = resolved
        if (lastMasterAddress == null) lastMasterAddress = resolved.firstOrNull()

        // If SETPEERSX provided a single explicit clock identity, hint the clock state machine.
        val firstClockId = peers.firstOrNull { it.clockIdentity != null }?.clockIdentity
        if (firstClockId != null && clock.grandmasterIdentity == null) {
            clock.setPreferredGrandmaster(firstClockId)
        }
    }

    /** Records the sender's address from RTSP SETUP (first timing target before SETPEERS). */
    fun setSenderAddress(address: InetAddress) {
        if (lastMasterAddress == null) lastMasterAddress = address
    }

    // ─── Direct PTPv2 (ports 319 / 320) ──────────────────────────────────────

    private fun tryBindDirectPtp(): Boolean {
        return try {
            val ev = createPtpSocket(PtpMessage.PORT_EVENT)
            val gen = createPtpSocket(PtpMessage.PORT_GENERAL)
            eventSocket = ev
            generalSocket = gen
            true
        } catch (e: Exception) {
            Logger.i("PTP direct bind failed (${e.javaClass.simpleName}: ${e.message})")
            runCatching { eventSocket?.close() }
            runCatching { generalSocket?.close() }
            eventSocket = null
            generalSocket = null
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun createPtpSocket(port: Int): MulticastSocket =
        MulticastSocket(null).apply {
            reuseAddress = true
            soTimeout = SOCKET_TIMEOUT_MS
            bind(InetSocketAddress(port))
            runCatching { joinGroup(InetAddress.getByName(PTP_MULTICAST_GROUP)) }
        }

    private fun runDirectEventLoop() {
        val buf = ByteArray(512)
        val pkt = DatagramPacket(buf, buf.size)
        while (running) {
            val sock = eventSocket ?: break
            pkt.length = buf.size
            try {
                sock.receive(pkt)
                val recvNanos = System.nanoTime()
                val header = PtpMessage.parse(pkt.data, pkt.length) ?: continue
                when (header.messageType) {
                    PtpMessage.TYPE_SYNC -> {
                        lastMasterAddress = pkt.address
                        clock.onSync(header, recvNanos)
                    }
                }
            } catch (_: SocketTimeoutException) {
            } catch (e: Exception) {
                if (running) Logger.w("PTP event receive error: ${e.message}")
            }
        }
    }

    private fun runDirectGeneralLoop() {
        val buf = ByteArray(512)
        val pkt = DatagramPacket(buf, buf.size)
        while (running) {
            val sock = generalSocket ?: break
            pkt.length = buf.size
            try {
                sock.receive(pkt)
                val header = PtpMessage.parse(pkt.data, pkt.length) ?: continue
                when (header.messageType) {
                    PtpMessage.TYPE_FOLLOW_UP -> {
                        lastMasterAddress = pkt.address
                        clock.onFollowUp(header)
                    }
                    PtpMessage.TYPE_DELAY_RESP -> {
                        clock.onDelayResp(header, ourClockIdentity, ourPortNumber)
                    }
                    PtpMessage.TYPE_ANNOUNCE -> {
                        if (lastMasterAddress == null) lastMasterAddress = pkt.address
                    }
                }
            } catch (_: SocketTimeoutException) {
            } catch (e: Exception) {
                if (running) Logger.w("PTP general receive error: ${e.message}")
            }
        }
    }

    private suspend fun runDelayReqLoop() {
        while (running) {
            delay(DELAY_REQ_INTERVAL_MS)
            val sock = eventSocket ?: continue
            val target = lastMasterAddress ?: continue
            val seq = delayReqSeq.getAndIncrement() and 0xFFFF
            val frame = PtpMessage.buildDelayReq(ourClockIdentity, ourPortNumber, seq)
            val sendNanos = System.nanoTime()
            runCatching {
                sock.send(DatagramPacket(frame, frame.size, target, PtpMessage.PORT_EVENT))
                clock.onDelayReqSent(seq, sendNanos)
            }
        }
    }

    // ─── Unprivileged NQPTP LAN Bridge fallback (UDP 3320) ───────────────────

    private fun tryBindBridgeSocket(): Boolean {
        return try {
            bridgeSocket = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = SOCKET_TIMEOUT_MS
                bind(InetSocketAddress(BRIDGE_PORT))
            }
            true
        } catch (e: Exception) {
            Logger.w("PTP bridge bind on UDP $BRIDGE_PORT failed: ${e.message}")
            false
        }
    }

    /**
     * Wire format for the optional NQPTP LAN bridge (`tools/nqptp-android-bridge.py`):
     * - Request  (20B): `"PHRQ"` (4B) + `seq` (u32 BE) + `clientSendNanos` (i64 BE) + reserved (4B)
     * - Response (32B): `"PHRP"` (4B) + `seq` (u32 BE) + `clientSendNanos` (i64 BE)
     *                   + `grandmasterClockId` (i64 BE) + `grandmasterNowNanos` (i64 BE)
     */
    private fun runBridgeReceiveLoop() {
        val buf = ByteArray(128)
        val pkt = DatagramPacket(buf, buf.size)
        while (running) {
            val sock = bridgeSocket ?: break
            pkt.length = buf.size
            try {
                sock.receive(pkt)
                val recvNanos = System.nanoTime()
                val parsed = parseBridgeReply(pkt.data, pkt.length) ?: continue
                if (discoveredBridgeAddress == null) {
                    discoveredBridgeAddress = pkt.address
                    Logger.i("PTP bridge discovered at ${pkt.address.hostAddress}:$BRIDGE_PORT (gm=${parsed.gmIdentity.toString(16)})")
                }
                clock.onBridgeSample(
                    gmIdentity = parsed.gmIdentity,
                    gmNowNanos = parsed.gmNowNanos,
                    localSendNanos = parsed.clientSendNanos,
                    localRecvNanos = recvNanos,
                )
            } catch (_: SocketTimeoutException) {
            } catch (e: Exception) {
                if (running) Logger.w("PTP bridge receive error: ${e.message}")
            }
        }
    }

    private fun CoroutineScope.runBridgeProbeLoop() {
        launch(Dispatchers.IO) {
            val broadcastAddr = runCatching { InetAddress.getByName("255.255.255.255") }.getOrNull()
            while (running && isActive) {
                val sock = bridgeSocket ?: break
                val seq = bridgeSeq.getAndIncrement()
                val targets = buildSet {
                    discoveredBridgeAddress?.let { add(it) }
                    addAll(peerAddresses)
                    lastMasterAddress?.let { add(it) }
                    if (discoveredBridgeAddress == null && broadcastAddr != null) add(broadcastAddr)
                }
                for (target in targets) {
                    val sendNanos = System.nanoTime()
                    val req = buildBridgeRequest(seq, sendNanos)
                    runCatching {
                        sock.send(DatagramPacket(req, req.size, target, BRIDGE_PORT))
                    }
                }
                delay(if (clock.synchronised) BRIDGE_POLL_MS else BRIDGE_DISCOVERY_MS)
            }
        }
    }

    private fun acquireMulticastLock() {
        val ctx = context ?: return
        runCatching {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            multicastLock = wm.createMulticastLock("phairplay-ptp").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseMulticastLock() {
        runCatching { multicastLock?.release() }
        multicastLock = null
    }

    internal data class BridgeReply(
        val seq: Int,
        val clientSendNanos: Long,
        val gmIdentity: Long,
        val gmNowNanos: Long,
    )

    companion object {
        const val PTP_MULTICAST_GROUP = "224.0.1.129"
        const val BRIDGE_PORT = 3320
        private const val SOCKET_TIMEOUT_MS = 1_000
        private const val DELAY_REQ_INTERVAL_MS = 500L
        private const val BRIDGE_DISCOVERY_MS = 2_000L
        private const val BRIDGE_POLL_MS = 250L

        private val REQ_MAGIC = byteArrayOf('P'.code.toByte(), 'H'.code.toByte(), 'R'.code.toByte(), 'Q'.code.toByte())
        private val RSP_MAGIC = byteArrayOf('P'.code.toByte(), 'H'.code.toByte(), 'R'.code.toByte(), 'P'.code.toByte())

        internal fun buildBridgeRequest(seq: Int, clientSendNanos: Long): ByteArray =
            ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN).apply {
                put(REQ_MAGIC)
                putInt(seq)
                putLong(clientSendNanos)
                putInt(0)
            }.array()

        internal fun parseBridgeReply(data: ByteArray, length: Int = data.size): BridgeReply? {
            if (length < 32) return null
            if (data[0] != RSP_MAGIC[0] || data[1] != RSP_MAGIC[1] ||
                data[2] != RSP_MAGIC[2] || data[3] != RSP_MAGIC[3]
            ) return null
            val bb = ByteBuffer.wrap(data, 4, 28).order(ByteOrder.BIG_ENDIAN)
            return BridgeReply(
                seq = bb.int,
                clientSendNanos = bb.long,
                gmIdentity = bb.long,
                gmNowNanos = bb.long,
            )
        }

        private fun defaultClockIdentity(): Long =
            java.util.Random().nextLong() and 0x00FFFFFFFFFFFFFFL or 0x0200000000000000L
    }
}
