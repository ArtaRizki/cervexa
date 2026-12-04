package com.alexvas.rtsp.parser

import java.util.HashMap

/**
 * Small 16-bit sequence-aware RTP reorder buffer and packet-loss detector for RTSP-over-UDP.
 *
 * - Normal in-order packets are delivered immediately with 0 ms added latency.
 * - Slightly out-of-order Wi-Fi packets (within [maxWaitMs] / [maxBufferedPackets]) are reordered cleanly.
 * - Genuinely missing packets emit [DeliveryCallback.onSequenceGap] so upstream H.264/H.265 parsers
 *   and keyframe gates can discard partial/orphaned slices instead of rendering corrupted macroblocks.
 */
class UdpRtpReorderBuffer(
    private val maxBufferedPackets: Int = 12,
    private val maxWaitMs: Long = 20L
) {
    class BufferedRtpPacket(
        @JvmField val header: RtpHeaderParser.RtpHeader,
        @JvmField val payload: ByteArray,
        @JvmField val payloadLength: Int,
        @JvmField val arrivalMs: Long
    )

    interface DeliveryCallback {
        fun onSequenceGap(droppedCount: Int)
        fun onPacketReady(packet: BufferedRtpPacket)
    }

    private val pending = HashMap<Int, BufferedRtpPacket>(32)
    private var initialized = false
    private var nextExpectedSeq = 0
    private var lastSsrc: Long = 0L

    var totalDroppedPackets: Long = 0L
        private set

    fun reset() {
        pending.clear()
        initialized = false
        nextExpectedSeq = 0
        lastSsrc = 0L
    }

    fun push(packet: BufferedRtpPacket, callback: DeliveryCallback) {
        val seq = packet.header.sequenceNumber and 0xFFFF
        val pktSsrc = packet.header.ssrc

        if (!initialized) {
            initialized = true
            lastSsrc = pktSsrc
            nextExpectedSeq = (seq + 1) and 0xFFFF
            callback.onPacketReady(packet)
            return
        }

        // Sender restarted RTP stream with a new SSRC -> resync immediately
        if (pktSsrc != 0L && lastSsrc != 0L && pktSsrc != lastSsrc) {
            pending.clear()
            lastSsrc = pktSsrc
            totalDroppedPackets++
            callback.onSequenceGap(MAX_RESYNC_JUMP)
            nextExpectedSeq = (seq + 1) and 0xFFFF
            callback.onPacketReady(packet)
            return
        }
        if (pktSsrc != 0L) lastSsrc = pktSsrc

        val diff = seqDiff(seq, nextExpectedSeq)

        if (diff == 0) {
            // Exact next packet: zero-latency pass-through
            callback.onPacketReady(packet)
            nextExpectedSeq = (nextExpectedSeq + 1) and 0xFFFF
            drainConsecutive(callback)
            flushExpiredIfNeeded(packet.arrivalMs, callback)
            return
        }

        if (diff < 0) {
            // Large backward jump means camera reset RTP sequence counter -> resync instead of dropping forever
            if (diff < -MAX_BACKWARD_STALE) {
                pending.clear()
                totalDroppedPackets++
                callback.onSequenceGap(MAX_RESYNC_JUMP)
                nextExpectedSeq = (seq + 1) and 0xFFFF
                callback.onPacketReady(packet)
                return
            }
            // Genuine stale or duplicate packet already passed
            flushExpiredIfNeeded(packet.arrivalMs, callback)
            return
        }

        // Massive sequence jump (e.g. camera restart / stream reset)
        if (diff > MAX_RESYNC_JUMP) {
            flushAllPending(callback)
            totalDroppedPackets += diff.toLong()
            callback.onSequenceGap(diff)
            nextExpectedSeq = (seq + 1) and 0xFFFF
            callback.onPacketReady(packet)
            return
        }

        // Future packet: buffer briefly in case missing packet is only reordered
        pending[seq] = packet
        flushExpiredIfNeeded(packet.arrivalMs, callback)
    }

    fun flushExpiredIfNeeded(nowMs: Long, callback: DeliveryCallback) {
        while (pending.isNotEmpty()) {
            val oldestArrival = findOldestArrivalMs()
            val timedOut = (nowMs - oldestArrival) >= maxWaitMs
            val overflowed = pending.size > maxBufferedPackets
            if (!timedOut && !overflowed) break

            val minSeq = findSmallestPendingSeq() ?: break
            val skipped = (minSeq - nextExpectedSeq) and 0xFFFF
            if (skipped > 0) {
                totalDroppedPackets += skipped.toLong()
                callback.onSequenceGap(skipped)
            }
            nextExpectedSeq = minSeq
            drainConsecutive(callback)
        }
    }

    private fun drainConsecutive(callback: DeliveryCallback) {
        while (true) {
            val next = pending.remove(nextExpectedSeq) ?: break
            nextExpectedSeq = (nextExpectedSeq + 1) and 0xFFFF
            callback.onPacketReady(next)
        }
    }

    private fun flushAllPending(callback: DeliveryCallback) {
        while (pending.isNotEmpty()) {
            val minSeq = findSmallestPendingSeq() ?: break
            val skipped = (minSeq - nextExpectedSeq) and 0xFFFF
            if (skipped > 0) {
                totalDroppedPackets += skipped.toLong()
                callback.onSequenceGap(skipped)
            }
            nextExpectedSeq = minSeq
            drainConsecutive(callback)
        }
    }

    private fun findOldestArrivalMs(): Long {
        var oldest = Long.MAX_VALUE
        for (pkt in pending.values) {
            if (pkt.arrivalMs < oldest) oldest = pkt.arrivalMs
        }
        return oldest
    }

    private fun findSmallestPendingSeq(): Int? {
        var bestSeq: Int? = null
        var bestDist = Int.MAX_VALUE
        for (seq in pending.keys) {
            val dist = (seq - nextExpectedSeq) and 0xFFFF
            if (dist < bestDist) {
                bestDist = dist
                bestSeq = seq
            }
        }
        return bestSeq
    }

    companion object {
        private const val MAX_RESYNC_JUMP = 512
        private const val MAX_BACKWARD_STALE = 128

        /** Signed 16-bit sequence delta (a - b) in [-32768, 32767]. */
        fun seqDiff(a: Int, b: Int): Int {
            val d = (a - b) and 0xFFFF
            return if (d >= 0x8000) d - 0x10000 else d
        }
    }
}
