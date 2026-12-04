package com.idn.kmed.cervexa

import com.alexvas.rtsp.parser.RtpH264Parser
import com.alexvas.rtsp.parser.RtpHeaderParser
import com.alexvas.rtsp.parser.UdpRtpReorderBuffer
import com.alexvas.rtsp.parser.VideoKeyframeGate
import com.alexvas.utils.VideoCodecUtils
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

class UdpRtspKeyframeGateTest : StringSpec({

    fun makeRtpPacket(
        seq: Int,
        payload: ByteArray,
        marker: Boolean = false,
        payloadType: Int = 96,
        csrcCount: Int = 0,
        extensionWords: Int? = null,
        paddingBytes: Int = 0
    ): ByteArray {
        val extBytes = if (extensionWords != null) 4 + extensionWords * 4 else 0
        val total = 12 + csrcCount * 4 + extBytes + payload.size + paddingBytes
        val buf = ByteArray(total)
        val pBit = if (paddingBytes > 0) 0x20 else 0
        val xBit = if (extensionWords != null) 0x10 else 0
        buf[0] = (0x80 or pBit or xBit or (csrcCount and 0x0F)).toByte()
        buf[1] = ((if (marker) 0x80 else 0) or (payloadType and 0x7F)).toByte()
        buf[2] = ((seq shr 8) and 0xFF).toByte()
        buf[3] = (seq and 0xFF).toByte()
        buf[7] = 90 // timestamp
        var offset = 12 + csrcCount * 4
        if (extensionWords != null) {
            buf[offset] = 0xBE.toByte()
            buf[offset + 1] = 0xDE.toByte()
            buf[offset + 2] = ((extensionWords shr 8) and 0xFF).toByte()
            buf[offset + 3] = (extensionWords and 0xFF).toByte()
            offset += 4 + extensionWords * 4
        }
        System.arraycopy(payload, 0, buf, offset, payload.size)
        if (paddingBytes > 0) {
            buf[total - 1] = paddingBytes.toByte()
        }
        return buf
    }

    fun makeBuffered(seq: Int, payload: ByteArray, arrivalMs: Long, marker: Boolean = false): UdpRtpReorderBuffer.BufferedRtpPacket {
        val raw = makeRtpPacket(seq = seq, payload = payload, marker = marker)
        val hdr = RtpHeaderParser.parseUdpPacket(raw, raw.size)!!
        return UdpRtpReorderBuffer.BufferedRtpPacket(hdr, payload, payload.size, arrivalMs)
    }

    "RtpHeaderParser.parseUdpPacket parses standard, CSRC, extension, and padding packets" {
        val payload = byteArrayOf(0x65, 0x11, 0x22, 0x33)
        val raw = makeRtpPacket(
            seq = 0xABCD,
            payload = payload,
            marker = true,
            payloadType = 96,
            csrcCount = 1,
            extensionWords = 2,
            paddingBytes = 4
        )
        val hdr = RtpHeaderParser.parseUdpPacket(raw, raw.size)
        hdr.shouldNotBeNull()
        hdr.version shouldBe 2
        hdr.cc shouldBe 1
        hdr.extension shouldBe 1
        hdr.padding shouldBe 1
        hdr.marker shouldBe 1
        hdr.payloadType shouldBe 96
        hdr.sequenceNumber shouldBe 0xABCD
        hdr.payloadOffset shouldBe 12 + 4 + (4 + 8)
        hdr.payloadSize shouldBe 4
        raw.copyOfRange(hdr.payloadOffset, hdr.payloadOffset + hdr.payloadSize) shouldBe payload
    }

    "RtpHeaderParser.parseUdpPacket rejects truncated or non-RTP packets" {
        RtpHeaderParser.parseUdpPacket(ByteArray(8), 8).shouldBeNull()
        val badVer = ByteArray(20).apply { this[0] = 0x00 }
        RtpHeaderParser.parseUdpPacket(badVer, badVer.size).shouldBeNull()
    }

    "UdpRtpReorderBuffer rescues out-of-order packets within 20ms and handles 16-bit wraparound" {
        val reorder = UdpRtpReorderBuffer(maxBufferedPackets = 12, maxWaitMs = 20L)
        val delivered = mutableListOf<Int>()
        var gaps = 0
        val cb = object : UdpRtpReorderBuffer.DeliveryCallback {
            override fun onSequenceGap(droppedCount: Int) { gaps += droppedCount }
            override fun onPacketReady(packet: UdpRtpReorderBuffer.BufferedRtpPacket) {
                delivered.add(packet.header.sequenceNumber)
            }
        }

        // Sequence wraps across 65535 -> 0 with out-of-order 0 arriving before 65535
        reorder.push(makeBuffered(65534, byteArrayOf(1), 100L), cb)
        reorder.push(makeBuffered(0, byteArrayOf(3), 105L), cb)
        reorder.push(makeBuffered(65535, byteArrayOf(2), 110L), cb)
        reorder.push(makeBuffered(1, byteArrayOf(4), 112L), cb)

        gaps shouldBe 0
        delivered shouldBe listOf(65534, 65535, 0, 1)
    }

    "UdpRtpReorderBuffer emits sequence gap when a packet is genuinely lost past maxWaitMs" {
        val reorder = UdpRtpReorderBuffer(maxBufferedPackets = 12, maxWaitMs = 20L)
        val delivered = mutableListOf<Int>()
        var gaps = 0
        val cb = object : UdpRtpReorderBuffer.DeliveryCallback {
            override fun onSequenceGap(droppedCount: Int) { gaps += droppedCount }
            override fun onPacketReady(packet: UdpRtpReorderBuffer.BufferedRtpPacket) {
                delivered.add(packet.header.sequenceNumber)
            }
        }

        reorder.push(makeBuffered(10, byteArrayOf(1), 100L), cb)
        // Packet 11 lost!
        reorder.push(makeBuffered(12, byteArrayOf(2), 105L), cb)
        gaps shouldBe 0
        delivered shouldBe listOf(10)

        // 25ms later, packet 13 arrives -> 11 declared lost, 12 & 13 delivered cleanly
        reorder.push(makeBuffered(13, byteArrayOf(3), 130L), cb)
        gaps shouldBe 1
        reorder.totalDroppedPackets shouldBe 1L
        delivered shouldBe listOf(10, 12, 13)
    }

    "VideoKeyframeGate + RtpH264Parser discards corrupted FU-A and suppresses P-frames until clean IDR" {
        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1E)
        val pps = byteArrayOf(0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        val gate = VideoKeyframeGate(initialSps = sps, initialPps = pps)
        val parser = RtpH264Parser()

        // 1. Initial P-frame before first IDR is suppressed
        val pSlice = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte(), 0x01)
        gate.processNalUnit(pSlice, false).shouldBeNull()
        gate.suppressedFramesCount shouldBe 1L

        // 2. First clean IDR unlocks gate and prepends SPS+PPS
        val idrSlice = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte())
        val firstOut = gate.processNalUnit(idrSlice, false)
        firstOut.shouldNotBeNull()
        firstOut.size shouldBe sps.size + pps.size + idrSlice.size
        gate.waitingForKeyFrame shouldBe false

        // 3. Normal P-frame passes through when no packet loss
        gate.processNalUnit(pSlice, false) shouldBe pSlice

        // 4. Simulate FU-A IDR/P-frame where middle packet is dropped -> parser.reset() + gate.onPacketLoss()
        val fuStart = byteArrayOf(0x7C, (0x80 or VideoCodecUtils.NAL_IDR_SLICE.toInt()).toByte(), 0x11, 0x22)
        val fuEnd = byteArrayOf(0x7C, (0x40 or VideoCodecUtils.NAL_IDR_SLICE.toInt()).toByte(), 0x33, 0x44)
        parser.processRtpPacketAndGetNalUnit(fuStart, fuStart.size, false).shouldBeNull()

        // Gap happens before fuEnd!
        parser.reset()
        gate.onPacketLoss()

        // Orphaned fuEnd must return null (never produce half-assembled IDR!)
        parser.processRtpPacketAndGetNalUnit(fuEnd, fuEnd.size, true).shouldBeNull()
        gate.waitingForKeyFrame shouldBe true

        // Subsequent P-frame must be suppressed (zero gray macroblock corruption!)
        gate.processNalUnit(pSlice, false).shouldBeNull()
        gate.suppressedFramesCount shouldBe 2L

        // 5. Next intact FU-A IDR (Start + End, zero loss) recovers cleanly with SPS+PPS prepended!
        parser.processRtpPacketAndGetNalUnit(fuStart, fuStart.size, false).shouldBeNull()
        val intactIdr = parser.processRtpPacketAndGetNalUnit(fuEnd, fuEnd.size, true)
        intactIdr.shouldNotBeNull()

        val recovered = gate.processNalUnit(intactIdr, false)
        recovered.shouldNotBeNull()
        recovered.size shouldBe sps.size + pps.size + intactIdr.size
        gate.waitingForKeyFrame shouldBe false
        gate.keyFrameRecoveriesCount shouldBe 2L
    }

    "VideoKeyframeGate avoids stopping on isolated 1-packet P-frame blip, locks cleanly on burst or IDR loss, and recovers on clean IDR" {
        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1E)
        val pps = byteArrayOf(0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        val idrSlice = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte())
        val pSlice = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte(), 0x01)

        // Default production config (BURST_LOSS_THRESHOLD = 2, maxHoldMs = 0L):
        // - Isolated 1-packet P-frame drop (after parser.reset() discarded broken slice) does NOT freeze stream
        // - Burst loss (>= 2 packets) or damaged IDR locks until next clean IDR (0% pixelation)
        val prodGate = VideoKeyframeGate(initialSps = sps, initialPps = pps)
        prodGate.processNalUnit(idrSlice, false, nowMs = 1000L).shouldNotBeNull()
        prodGate.waitingForKeyFrame shouldBe false

        // Isolated 1-packet P-frame drop does not lock the gate
        val lockedOnSingleP = prodGate.onPacketLoss(droppedCount = 1, inKeyframe = false, nowMs = 1500L)
        lockedOnSingleP shouldBe false
        prodGate.waitingForKeyFrame shouldBe false
        prodGate.processNalUnit(pSlice, false, nowMs = 1533L) shouldBe pSlice

        // Even 1-packet drop inside an IDR MUST lock the gate (zero corrupted keyframe)
        val lockedOnIdrDrop = prodGate.onPacketLoss(droppedCount = 1, inKeyframe = true, nowMs = 2000L)
        lockedOnIdrDrop shouldBe true
        prodGate.waitingForKeyFrame shouldBe true
        prodGate.processNalUnit(pSlice, false, nowMs = 2900L).shouldBeNull()

        // Next clean IDR (~1s later) unlocks cleanly with SPS+PPS prepended
        val recoveredFromIdr = prodGate.processNalUnit(idrSlice, false, nowMs = 3080L)
        recoveredFromIdr.shouldNotBeNull()
        recoveredFromIdr.size shouldBe sps.size + pps.size + idrSlice.size
        prodGate.waitingForKeyFrame shouldBe false

        // Burst loss (>= 2 packets) in P-frame locks indefinitely (maxHoldMs = 0L) until clean IDR
        prodGate.onPacketLoss(droppedCount = 2, inKeyframe = false, nowMs = 3500L) shouldBe true
        prodGate.processNalUnit(pSlice, false, nowMs = 6000L).shouldBeNull()
        val recoveredFromBurst = prodGate.processNalUnit(idrSlice, false, nowMs = 6100L)
        recoveredFromBurst.shouldNotBeNull()
        prodGate.waitingForKeyFrame shouldBe false

        // Optional explicit maxHoldMs still auto-unblocks cleanly when configured
        val timedGate = VideoKeyframeGate(initialSps = sps, initialPps = pps, maxHoldMs = 2000L)
        timedGate.processNalUnit(idrSlice, false, nowMs = 1000L).shouldNotBeNull()
        timedGate.onPacketLoss(droppedCount = 2, inKeyframe = false, nowMs = 2000L) shouldBe true
        timedGate.processNalUnit(pSlice, false, nowMs = 3500L).shouldBeNull()
        timedGate.processNalUnit(pSlice, false, nowMs = 4050L) shouldBe pSlice
        timedGate.waitingForKeyFrame shouldBe false
        timedGate.autoUnblocksCount shouldBe 1L
    }

    "RtpH264Parser.isAssemblingKeyframe detects mid-IDR vs mid-P-frame and 64-slot reorder rescues large bursts" {
        val parser = RtpH264Parser()
        val idrStart = byteArrayOf(0x7C, (0x80 or VideoCodecUtils.NAL_IDR_SLICE.toInt()).toByte(), 0x11, 0x22)
        val pStart = byteArrayOf(0x5C, (0x80 or VideoCodecUtils.NAL_SLICE.toInt()).toByte(), 0x11, 0x22)

        parser.isAssemblingKeyframe() shouldBe false
        parser.processRtpPacketAndGetNalUnit(idrStart, idrStart.size, false).shouldBeNull()
        parser.isAssemblingKeyframe() shouldBe true
        parser.reset()
        parser.isAssemblingKeyframe() shouldBe false

        parser.processRtpPacketAndGetNalUnit(pStart, pStart.size, false).shouldBeNull()
        parser.isAssemblingKeyframe() shouldBe false
        parser.reset()

        // 64-slot / 40ms reorder buffer rescues a 30-packet out-of-order burst with 0 gaps
        val reorder = UdpRtpReorderBuffer(maxBufferedPackets = 64, maxWaitMs = 40L)
        val delivered = mutableListOf<Int>()
        var gaps = 0
        val cb = object : UdpRtpReorderBuffer.DeliveryCallback {
            override fun onSequenceGap(droppedCount: Int) { gaps += droppedCount }
            override fun onPacketReady(packet: UdpRtpReorderBuffer.BufferedRtpPacket) {
                delivered.add(packet.header.sequenceNumber)
            }
        }
        reorder.push(makeBuffered(100, byteArrayOf(1), 1000L), cb)
        // Packet 101 arrives 10ms late, after packets 102..131 have already arrived
        for (s in 102..131) {
            reorder.push(makeBuffered(s, byteArrayOf(2), 1005L), cb)
        }
        reorder.push(makeBuffered(101, byteArrayOf(3), 1010L), cb)

        gaps shouldBe 0
        delivered shouldBe (100..131).toList()
    }

    "UdpRtpReorderBuffer resyncs on backward sequence reset or SSRC change while ignoring normal duplicates" {
        val reorder = UdpRtpReorderBuffer(maxBufferedPackets = 16, maxWaitMs = 20L)
        val delivered = mutableListOf<Int>()
        var gapEvents = 0
        val cb = object : UdpRtpReorderBuffer.DeliveryCallback {
            override fun onSequenceGap(droppedCount: Int) { gapEvents++ }
            override fun onPacketReady(packet: UdpRtpReorderBuffer.BufferedRtpPacket) {
                delivered.add(packet.header.sequenceNumber)
            }
        }

        fun makeBufferedWithSsrc(seq: Int, ssrc: Long, arrivalMs: Long): UdpRtpReorderBuffer.BufferedRtpPacket {
            val raw = makeRtpPacket(seq = seq, payload = byteArrayOf(1))
            raw[8] = ((ssrc ushr 24) and 0xFF).toByte()
            raw[9] = ((ssrc ushr 16) and 0xFF).toByte()
            raw[10] = ((ssrc ushr 8) and 0xFF).toByte()
            raw[11] = (ssrc and 0xFF).toByte()
            val hdr = RtpHeaderParser.parseUdpPacket(raw, raw.size)!!
            return UdpRtpReorderBuffer.BufferedRtpPacket(hdr, byteArrayOf(1), 1, arrivalMs)
        }

        reorder.push(makeBufferedWithSsrc(500, 0x11112222L, 100L), cb)
        reorder.push(makeBufferedWithSsrc(501, 0x11112222L, 105L), cb)
        // Genuine duplicate (diff = -1) is ignored
        reorder.push(makeBufferedWithSsrc(501, 0x11112222L, 106L), cb)
        gapEvents shouldBe 0
        delivered shouldBe listOf(500, 501)

        // Large backward jump (diff = -492 < -128) resyncs immediately instead of dropping forever
        reorder.push(makeBufferedWithSsrc(10, 0x11112222L, 120L), cb)
        reorder.push(makeBufferedWithSsrc(11, 0x11112222L, 125L), cb)
        gapEvents shouldBe 1
        delivered shouldBe listOf(500, 501, 10, 11)

        // SSRC change resyncs even if seq happens to look slightly behind
        reorder.push(makeBufferedWithSsrc(5, 0x9999AAAAL, 140L), cb)
        gapEvents shouldBe 2
        delivered shouldBe listOf(500, 501, 10, 11, 5)
    }

    "VideoKeyframeGate always prepends SPS+PPS on consecutive IDRs so MediaCodec.flush recovery is self-contained" {
        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1E)
        val pps = byteArrayOf(0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        val idrSlice = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte())
        val gate = VideoKeyframeGate(initialSps = sps, initialPps = pps)

        val idr1 = gate.processNalUnit(idrSlice, false, nowMs = 1000L)
        idr1.shouldNotBeNull()
        idr1.size shouldBe sps.size + pps.size + idrSlice.size

        // Second IDR with zero packet loss still carries SPS+PPS for safe MediaCodec.flush() recovery
        val idr2 = gate.processNalUnit(idrSlice, false, nowMs = 2080L)
        idr2.shouldNotBeNull()
        idr2.size shouldBe sps.size + pps.size + idrSlice.size
    }
})
