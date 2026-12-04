package com.idn.kmed.cervexa

import com.alexvas.utils.VideoCodecUtils
import com.idn.kmed.cervexa.utils.CameraStreamDiagnostics
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe

class CameraStreamDiagnosticsTest : StringSpec({

    fun makeRtpPacket(seq: Int, payload: ByteArray, marker: Boolean = false, pt: Int = 96): ByteArray {
        val buf = ByteArray(12 + payload.size)
        buf[0] = 0x80.toByte()
        buf[1] = ((if (marker) 0x80 else 0) or (pt and 0x7F)).toByte()
        buf[2] = ((seq shr 8) and 0xFF).toByte()
        buf[3] = (seq and 0xFF).toByte()
        buf[7] = 90
        System.arraycopy(payload, 0, buf, 12, payload.size)
        return buf
    }

    "parseSdpSummary extracts video codec, payload type, control URI, and PCM audio track" {
        val sdp = """
            v=0
            o=- 1 1 IN IP4 192.168.1.1
            s=Jieli Stream
            m=video 0 RTP/AVP 96
            a=rtpmap:96 H264/90000
            a=control:track1
            m=audio 0 RTP/AVP 97
            a=rtpmap:97 L16/8000/1
            a=control:track2
        """.trimIndent()

        val summary = CameraStreamDiagnostics.parseSdpSummary(sdp)
        summary.videoPayloadType shouldBe 96
        summary.videoCodec shouldBe "H264/90000"
        summary.videoControl shouldBe "track1"
        summary.audioCodec shouldBe "L16/8000/1"
    }

    "RtpProbeAnalyzer separates reordered packets from genuine drops and measures IDR interval" {
        val analyzer = CameraStreamDiagnostics.RtpProbeAnalyzer(
            videoPayloadType = 96,
            maxReorderPackets = 64,
            maxReorderWaitMs = 40L
        )
        val idrStart = byteArrayOf(0x7C, (0x80 or VideoCodecUtils.NAL_IDR_SLICE.toInt()).toByte(), 1, 2)
        val idrMid = byteArrayOf(0x7C, VideoCodecUtils.NAL_IDR_SLICE, 3, 4)
        val idrEnd = byteArrayOf(0x7C, (0x40 or VideoCodecUtils.NAL_IDR_SLICE.toInt()).toByte(), 5, 6)
        val pFrame = byteArrayOf(0x41, 9, 9, 9)

        // IDR #1 at t=1000ms (3 FU-A packets: seq 10, 12, 11 -> 11 out-of-order by 5ms, rescued!)
        analyzer.onRawUdpPacket(makeRtpPacket(10, idrStart, false), 16, 1000L)
        analyzer.onRawUdpPacket(makeRtpPacket(12, idrEnd, true), 16, 1002L)
        analyzer.onRawUdpPacket(makeRtpPacket(11, idrMid, false), 16, 1005L)

        // P-frame seq 13 arrives, seq 14 is genuinely lost, seq 15 arrives 100ms later
        analyzer.onRawUdpPacket(makeRtpPacket(13, pFrame, true), 16, 1033L)
        analyzer.onRawUdpPacket(makeRtpPacket(15, pFrame, true), 16, 1133L)
        analyzer.onRawUdpPacket(makeRtpPacket(16, pFrame, true), 16, 1200L)

        // Non-video packet (PT=97) ignored from video count
        analyzer.onRawUdpPacket(makeRtpPacket(1, byteArrayOf(1, 2), false, pt = 97), 14, 1210L)

        // IDR #2 at t=5000ms (4000ms GOP interval, 2 packets: seq 17, 18)
        analyzer.onRawUdpPacket(makeRtpPacket(17, idrStart, false), 16, 5000L)
        analyzer.onRawUdpPacket(makeRtpPacket(18, idrEnd, true), 16, 5005L)

        val stats = analyzer.finish(5050L)
        stats.totalPackets shouldBe 8
        stats.nonVideoPackets shouldBe 1
        stats.outOfOrderPackets shouldBe 1
        stats.afterReorderDroppedPackets shouldBe 1L
        stats.maxBurstGap shouldBe 1
        stats.idrCount shouldBe 2
        stats.avgIdrIntervalMs shouldBe 4000L
        stats.maxIdrPackets shouldBe 3
        stats.sampleGaps shouldHaveSize 2 // raw seq jump 10->12 (reordered) and 13->15 (genuine drop)
    }
})
