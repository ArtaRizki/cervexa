package com.idn.kmed.cervexa

import com.alexvas.utils.VideoCodecUtils
import com.idn.kmed.cervexa.utils.CameraStreamDiagnostics
import com.idn.kmed.cervexa.utils.DeviceTypeDetector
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

    "applyStreamProfileToUrl maps MS2 endpoints cleanly while preserving custom third-party RTSP URLs" {
        val defaultUrl = "rtsp://192.168.1.1:554/264_pcm_rt/XXX.hd"
        DeviceTypeDetector.applyStreamProfileToUrl(
            defaultUrl,
            DeviceTypeDetector.STREAM_PROFILE_VIDEO_HD
        ) shouldBe "rtsp://192.168.1.1:554/264_rt/XXX.hd"

        DeviceTypeDetector.applyStreamProfileToUrl(
            defaultUrl,
            DeviceTypeDetector.STREAM_PROFILE_VIDEO_SD
        ) shouldBe "rtsp://192.168.1.1:554/264_rt/XXX.sd"

        DeviceTypeDetector.applyStreamProfileToUrl(
            "rtsp://192.168.1.1:554/264_rt/XXX.sd",
            DeviceTypeDetector.STREAM_PROFILE_PCM_HD
        ) shouldBe "rtsp://192.168.1.1:554/264_pcm_rt/XXX.hd"

        val customUrl = "rtsp://10.0.1.3:554/axis-media/media.amp"
        DeviceTypeDetector.applyStreamProfileToUrl(
            customUrl,
            DeviceTypeDetector.STREAM_PROFILE_VIDEO_SD
        ) shouldBe customUrl
    }

    "parseH264SpsDimensions and RtpProbeAnalyzer extract 720p and cropped 1080p dimensions accurately" {
        // Standard Baseline 1280x720 SPS NAL
        val sps720p = byteArrayOf(
            0x67, 0x42, 0xC0.toByte(), 0x1F, 0xDA.toByte(),
            0x01, 0x40, 0x16, 0xEC.toByte(), 0x04, 0x40
        )
        CameraStreamDiagnostics.parseH264SpsDimensions(sps720p) shouldBe Pair(1280, 720)

        // High Profile 1920x1080 SPS NAL (1920x1088 cropped by 8px bottom + emulation prevention 0x000003)
        val sps1080p = byteArrayOf(
            0x67, 0x64, 0x00, 0x28, 0xAC.toByte(), 0xD9.toByte(), 0x40, 0x78,
            0x02, 0x27, 0xE5.toByte(), 0xC0.toByte(), 0x44, 0x00, 0x00, 0x03,
            0x00, 0x04, 0x00, 0x00, 0x03, 0x00, 0xF0.toByte(), 0x3C, 0x60, 0xC6.toByte(), 0x58
        )
        CameraStreamDiagnostics.parseH264SpsDimensions(sps1080p) shouldBe Pair(1920, 1080)

        val analyzer = CameraStreamDiagnostics.RtpProbeAnalyzer(videoPayloadType = 96)
        val pkt = makeRtpPacket(1, sps720p, false)
        analyzer.onRawUdpPacket(pkt, pkt.size, 1000L)
        analyzer.finish(1050L).resolution shouldBe "1280x720"
    }

    "buildJieliCtpPacket and parseJieliCtpFrames round-trip multiple CTP messages cleanly" {
        val pkt1 = CameraStreamDiagnostics.buildJieliCtpPacket(
            "APP_ACCESS",
            """{"errno":0,"op":"NOTIFY"}"""
        )
        val pkt2 = CameraStreamDiagnostics.buildJieliCtpPacket(
            "VIDEO_PARAM",
            """{"op":"NOTIFY","param":{"w":1280,"h":720,"format":1}}"""
        )
        val combined = byteArrayOf(0x00, 0xFF.toByte()) + pkt1 + pkt2
        val parsed = CameraStreamDiagnostics.parseJieliCtpFrames(combined)
        parsed shouldHaveSize 2
        parsed[0].topic shouldBe "APP_ACCESS"
        parsed[0].jsonPayload shouldBe """{"errno":0,"op":"NOTIFY"}"""
        parsed[1].topic shouldBe "VIDEO_PARAM"
        parsed[1].jsonPayload shouldBe """{"op":"NOTIFY","param":{"w":1280,"h":720,"format":1}}"""
    }

    "isCtpDateWatermarkDisabledConfirmed only confirms when VIDEO_DATE explicitly reports errno 0 and disabled" {
        val ignoredByCam = listOf(
            CameraStreamDiagnostics.JieliCtpFrame("APP_ACCESS", """{"op":"NOTIFY","param":{"type":"0"}}"""),
            CameraStreamDiagnostics.JieliCtpFrame("SD_STATUS", """{"op":"NOTIFY","param":{"online":"1"}}""")
        )
        CameraStreamDiagnostics.isCtpDateWatermarkDisabledConfirmed(ignoredByCam) shouldBe false

        val errorAck = listOf(
            CameraStreamDiagnostics.JieliCtpFrame("VIDEO_DATE", """{"errno":22,"op":"PUT"}""")
        )
        CameraStreamDiagnostics.isCtpDateWatermarkDisabledConfirmed(errorAck) shouldBe false

        val stillOn = listOf(
            CameraStreamDiagnostics.JieliCtpFrame("VIDEO_DATE", """{"errno":0,"op":"NOTIFY","param":{"dat":"1"}}""")
        )
        CameraStreamDiagnostics.isCtpDateWatermarkDisabledConfirmed(stillOn) shouldBe false

        val confirmedOff = listOf(
            CameraStreamDiagnostics.JieliCtpFrame("APP_ACCESS", """{"op":"NOTIFY","param":{"type":"0"}}"""),
            CameraStreamDiagnostics.JieliCtpFrame("VIDEO_DATE", """{"errno":0,"op":"PUT","param":{"dat":"0"}}""")
        )
        CameraStreamDiagnostics.isCtpDateWatermarkDisabledConfirmed(confirmedOff) shouldBe true
    }
})
