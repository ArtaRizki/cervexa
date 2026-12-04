package com.alexvas.rtsp.parser

import com.alexvas.utils.VideoCodecUtils

/**
 * Severity-aware, time-capped Keyframe Gate for RTSP-over-UDP video decoding.
 *
 * - Always waits for an intact initial keyframe (IDR/IRAP) so MediaCodec starts cleanly.
 * - On an isolated 1-packet P-frame drop (after RtpParser.reset() already discarded the broken slice),
 *   does NOT freeze the remaining 4-second GOP — avoids "Stopped" stalls on minor Wi-Fi blips.
 * - On a burst loss (>= 2 dropped packets) or a damaged keyframe, holds the last crisp frame
 *   until the next clean IDR arrives, capped at [maxHoldMs] so long-GOP cameras (4-8s) can never
 *   permanently freeze the display.
 */
class VideoKeyframeGate(
    initialSps: ByteArray? = null,
    initialPps: ByteArray? = null,
    initialVps: ByteArray? = null,
    private val maxHoldMs: Long = DEFAULT_MAX_HOLD_MS
) {
    private var cachedSps: ByteArray? = initialSps
    private var cachedPps: ByteArray? = initialPps
    private var cachedVps: ByteArray? = initialVps
    private var freshCodecConfig: Boolean = (initialSps != null && initialPps != null)

    private var pendingAud: ByteArray = EMPTY
    private var pendingSei: ByteArray = EMPTY

    private var hasHadFirstKeyFrame: Boolean = false
    private var lockedSinceMs: Long = 0L

    var waitingForKeyFrame: Boolean = true
        private set

    var suppressedFramesCount: Long = 0L
        private set

    var keyFrameRecoveriesCount: Long = 0L
        private set

    var autoUnblocksCount: Long = 0L
        private set

    /** Unconditional packet-loss lock (used for burst/unknown loss or legacy callers). */
    fun onPacketLoss() {
        onPacketLoss(droppedCount = 2, inKeyframe = true, nowMs = System.currentTimeMillis())
    }

    /**
     * Severity-aware packet-loss handler.
     * Returns true if the gate is now locked waiting for a fresh keyframe (caller may send RTCP PLI).
     */
    fun onPacketLoss(droppedCount: Int, inKeyframe: Boolean, nowMs: Long): Boolean {
        pendingAud = EMPTY
        pendingSei = EMPTY

        val shouldLock = inKeyframe || droppedCount >= BURST_LOSS_THRESHOLD || waitingForKeyFrame
        if (shouldLock) {
            if (!waitingForKeyFrame || lockedSinceMs == 0L) {
                lockedSinceMs = nowMs
            }
            waitingForKeyFrame = true
        }
        return waitingForKeyFrame
    }

    fun processNalUnit(nalUnit: ByteArray, isH265: Boolean): ByteArray? =
        processNalUnit(nalUnit, isH265, System.currentTimeMillis())

    fun processNalUnit(nalUnit: ByteArray, isH265: Boolean, nowMs: Long): ByteArray? {
        if (nalUnit.isEmpty()) return null
        val type = VideoCodecUtils.getNalUnitType(nalUnit, 0, nalUnit.size, isH265)

        if (!isH265) {
            return processH264(nalUnit, type, nowMs)
        }
        return processH265(nalUnit, type, nowMs)
    }

    private fun processH264(nalUnit: ByteArray, type: Byte, nowMs: Long): ByteArray? {
        return when (type) {
            VideoCodecUtils.NAL_SPS -> {
                cachedSps = nalUnit
                freshCodecConfig = true
                if (nalUnit.size > VideoCodecUtils.MAX_NAL_SPS_SIZE &&
                    VideoCodecUtils.isAnyKeyFrame(nalUnit, 0, minOf(nalUnit.size, 1000), false)
                ) {
                    unlockOnCleanKeyFrame()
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
                    unlockOnCleanKeyFrame()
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
                unlockOnCleanKeyFrame()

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
                    if (shouldAutoUnblock(nowMs)) {
                        waitingForKeyFrame = false
                        lockedSinceMs = 0L
                        autoUnblocksCount++
                        deliverInterFrame(nalUnit)
                    } else {
                        suppressedFramesCount++
                        pendingAud = EMPTY
                        pendingSei = EMPTY
                        null
                    }
                } else {
                    deliverInterFrame(nalUnit)
                }
            }
        }
    }

    private fun processH265(nalUnit: ByteArray, type: Byte, nowMs: Long): ByteArray? {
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
                unlockOnCleanKeyFrame()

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
                    if (shouldAutoUnblock(nowMs)) {
                        waitingForKeyFrame = false
                        lockedSinceMs = 0L
                        autoUnblocksCount++
                        deliverInterFrame(nalUnit)
                    } else {
                        suppressedFramesCount++
                        pendingAud = EMPTY
                        pendingSei = EMPTY
                        null
                    }
                } else {
                    deliverInterFrame(nalUnit)
                }
            }
        }
    }

    private fun unlockOnCleanKeyFrame() {
        if (waitingForKeyFrame) keyFrameRecoveriesCount++
        waitingForKeyFrame = false
        hasHadFirstKeyFrame = true
        lockedSinceMs = 0L
    }

    private fun shouldAutoUnblock(nowMs: Long): Boolean {
        return hasHadFirstKeyFrame &&
            maxHoldMs > 0L &&
            lockedSinceMs > 0L &&
            (nowMs - lockedSinceMs) >= maxHoldMs
    }

    private fun deliverInterFrame(nalUnit: ByteArray): ByteArray {
        val out = if (pendingAud.isNotEmpty() || pendingSei.isNotEmpty()) {
            combine(pendingAud, pendingSei, nalUnit)
        } else {
            nalUnit
        }
        pendingAud = EMPTY
        pendingSei = EMPTY
        return out
    }

    companion object {
        private val EMPTY = ByteArray(0)
        // Abaikan drop terisolasi 1 paket P-frame (slice rusak tetap dibuang oleh videoParser.reset(),
        // lalu IDR alami ~1,08 dtk menyegarkan gambar) agar video tidak berhenti/stop pada blip Wi-Fi ringan.
        // Kunci penuh pada burst loss (>= 2 paket) atau paket hilang di tengah IDR (0% kotak-kotak).
        const val BURST_LOSS_THRESHOLD = 2
        // 0L = selalu tunggu IDR utuh berikutnya saat terkunci agar 0% gambar pecah/kotak-kotak
        const val DEFAULT_MAX_HOLD_MS = 0L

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
