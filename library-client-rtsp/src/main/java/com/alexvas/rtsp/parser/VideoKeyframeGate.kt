package com.alexvas.rtsp.parser

import com.alexvas.utils.VideoCodecUtils

/**
 * Keyframe Gate for RTSP-over-UDP video decoding.
 *
 * After any RTP packet loss ([onPacketLoss]), drops all dependent inter-frames (P/B slices)
 * until a complete, intact keyframe (H.264 IDR or H.265 IRAP/IDR) arrives.
 * Always keeps the latest SPS/PPS (and VPS for H.265) cached so MediaCodec recovers cleanly
 * without ever rendering gray/green corrupted macroblocks.
 */
class VideoKeyframeGate(
    initialSps: ByteArray? = null,
    initialPps: ByteArray? = null,
    initialVps: ByteArray? = null
) {
    private var cachedSps: ByteArray? = initialSps
    private var cachedPps: ByteArray? = initialPps
    private var cachedVps: ByteArray? = initialVps
    private var freshCodecConfig: Boolean = (initialSps != null && initialPps != null)

    private var pendingAud: ByteArray = EMPTY
    private var pendingSei: ByteArray = EMPTY

    var waitingForKeyFrame: Boolean = true
        private set

    var suppressedFramesCount: Long = 0L
        private set

    var keyFrameRecoveriesCount: Long = 0L
        private set

    fun onPacketLoss() {
        waitingForKeyFrame = true
        pendingAud = EMPTY
        pendingSei = EMPTY
    }

    fun processNalUnit(nalUnit: ByteArray, isH265: Boolean): ByteArray? {
        if (nalUnit.isEmpty()) return null
        val type = VideoCodecUtils.getNalUnitType(nalUnit, 0, nalUnit.size, isH265)

        if (!isH265) {
            return processH264(nalUnit, type)
        }
        return processH265(nalUnit, type)
    }

    private fun processH264(nalUnit: ByteArray, type: Byte): ByteArray? {
        return when (type) {
            VideoCodecUtils.NAL_SPS -> {
                cachedSps = nalUnit
                freshCodecConfig = true
                // Some cameras bundle SPS+PPS+IDR in a single NAL buffer
                if (nalUnit.size > VideoCodecUtils.MAX_NAL_SPS_SIZE &&
                    VideoCodecUtils.isAnyKeyFrame(nalUnit, 0, minOf(nalUnit.size, 1000), false)
                ) {
                    if (waitingForKeyFrame) keyFrameRecoveriesCount++
                    waitingForKeyFrame = false
                    freshCodecConfig = false
                    nalUnit
                } else {
                    null
                }
            }

            VideoCodecUtils.NAL_PPS -> {
                cachedPps = nalUnit
                freshCodecConfig = true
                if (nalUnit.size > VideoCodecUtils.MAX_NAL_SPS_SIZE &&
                    VideoCodecUtils.isAnyKeyFrame(nalUnit, 0, minOf(nalUnit.size, 1000), false)
                ) {
                    if (waitingForKeyFrame) keyFrameRecoveriesCount++
                    waitingForKeyFrame = false
                    freshCodecConfig = false
                    nalUnit
                } else {
                    null
                }
            }

            VideoCodecUtils.NAL_AUD -> {
                pendingAud = nalUnit
                null
            }

            VideoCodecUtils.NAL_SEI -> {
                pendingSei = nalUnit
                null
            }

            VideoCodecUtils.NAL_IDR_SLICE -> {
                val wasWaiting = waitingForKeyFrame
                waitingForKeyFrame = false
                if (wasWaiting) keyFrameRecoveriesCount++

                val sps = cachedSps
                val pps = cachedPps
                val out = if ((wasWaiting || freshCodecConfig) && sps != null && pps != null) {
                    freshCodecConfig = false
                    combine(sps, pps, pendingAud, pendingSei, nalUnit)
                } else if (pendingAud.isNotEmpty() || pendingSei.isNotEmpty()) {
                    combine(pendingAud, pendingSei, nalUnit)
                } else {
                    nalUnit
                }
                pendingAud = EMPTY
                pendingSei = EMPTY
                out
            }

            else -> {
                if (waitingForKeyFrame) {
                    suppressedFramesCount++
                    pendingAud = EMPTY
                    pendingSei = EMPTY
                    null
                } else {
                    val out = if (pendingAud.isNotEmpty() || pendingSei.isNotEmpty()) {
                        combine(pendingAud, pendingSei, nalUnit)
                    } else {
                        nalUnit
                    }
                    pendingAud = EMPTY
                    pendingSei = EMPTY
                    out
                }
            }
        }
    }

    private fun processH265(nalUnit: ByteArray, type: Byte): ByteArray? {
        return when (type) {
            VideoCodecUtils.H265_NAL_VPS -> {
                cachedVps = nalUnit
                freshCodecConfig = true
                null
            }

            VideoCodecUtils.H265_NAL_SPS -> {
                cachedSps = nalUnit
                freshCodecConfig = true
                null
            }

            VideoCodecUtils.H265_NAL_PPS -> {
                cachedPps = nalUnit
                freshCodecConfig = true
                null
            }

            VideoCodecUtils.H265_NAL_AUD -> {
                pendingAud = nalUnit
                null
            }

            VideoCodecUtils.H265_NAL_SEI_PREFIX -> {
                pendingSei = nalUnit
                null
            }

            VideoCodecUtils.H265_NAL_IDR_W_RADL,
            VideoCodecUtils.H265_NAL_IDR_N_LP,
            VideoCodecUtils.H265_NAL_CRA_NUT -> {
                val wasWaiting = waitingForKeyFrame
                waitingForKeyFrame = false
                if (wasWaiting) keyFrameRecoveriesCount++

                val vps = cachedVps
                val sps = cachedSps
                val pps = cachedPps
                val out = if ((wasWaiting || freshCodecConfig) && sps != null && pps != null) {
                    freshCodecConfig = false
                    if (vps != null) {
                        combine(vps, sps, pps, pendingAud, pendingSei, nalUnit)
                    } else {
                        combine(sps, pps, pendingAud, pendingSei, nalUnit)
                    }
                } else if (pendingAud.isNotEmpty() || pendingSei.isNotEmpty()) {
                    combine(pendingAud, pendingSei, nalUnit)
                } else {
                    nalUnit
                }
                pendingAud = EMPTY
                pendingSei = EMPTY
                out
            }

            else -> {
                if (waitingForKeyFrame) {
                    suppressedFramesCount++
                    pendingAud = EMPTY
                    pendingSei = EMPTY
                    null
                } else {
                    val out = if (pendingAud.isNotEmpty() || pendingSei.isNotEmpty()) {
                        combine(pendingAud, pendingSei, nalUnit)
                    } else {
                        nalUnit
                    }
                    pendingAud = EMPTY
                    pendingSei = EMPTY
                    out
                }
            }
        }
    }

    companion object {
        private val EMPTY = ByteArray(0)

        private fun combine(vararg parts: ByteArray): ByteArray {
            var total = 0
            for (p in parts) total += p.size
            val out = ByteArray(total)
            var offset = 0
            for (p in parts) {
                if (p.isNotEmpty()) {
                    System.arraycopy(p, 0, out, offset, p.size)
                    offset += p.size
                }
            }
            return out
        }
    }
}
