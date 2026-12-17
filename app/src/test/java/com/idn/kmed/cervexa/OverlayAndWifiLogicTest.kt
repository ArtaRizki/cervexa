package com.idn.kmed.cervexa

import com.idn.kmed.cervexa.utils.ColorCalibrationManager
import com.idn.kmed.cervexa.utils.DeviceTypeDetector
import com.idn.kmed.cervexa.utils.StorageUtils
import com.idn.kmed.cervexa.utils.WifiMonitor
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.floats.plusOrMinus
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldMatch

class OverlayAndWifiLogicTest : StringSpec({
    "formatOverlayTimestamp uses yyyy/MM/dd HH:mm:ss format" {
        val formatted = StorageUtils.formatOverlayTimestamp(1_762_860_000_000L)
        formatted shouldMatch Regex("""\d{4}/\d{2}/\d{2} \d{2}:\d{2}:\d{2}""")
    }

    "isCameraSsid matches default prefix and strips quotes" {
        WifiMonitor.isCameraSsid("\"wifi_camera_MS2_123456\"") shouldBe true
        WifiMonitor.isCameraSsid("wifi_camera_MS2_ABCDEF") shouldBe true
        WifiMonitor.isCameraSsid("KlinikWiFi_5G") shouldBe false
        WifiMonitor.isCameraSsid("<unknown ssid>") shouldBe false
        WifiMonitor.isCameraSsid(null) shouldBe false
    }

    "resolveDisplayAspectRatio expands MS2 anamorphic SD 640x480 to full-view 16:9 without distorting non-MS2 4:3" {
        DeviceTypeDetector.isMs2AnamorphicSd(640, 480, "rtsp://192.168.1.1:554/264_rt/XXX.sd") shouldBe true
        DeviceTypeDetector.isMs2AnamorphicSd(1280, 720, "rtsp://192.168.1.1:554/264_rt/XXX.hd") shouldBe false
        DeviceTypeDetector.isMs2AnamorphicSd(640, 480, "rtsp://10.0.0.5:554/live/cam1") shouldBe false

        DeviceTypeDetector.resolveDisplayAspectRatio(
            640, 480, 0, 0, "rtsp://192.168.1.1:554/264_rt/XXX.sd"
        ) shouldBe ((16f / 9f) plusOrMinus 0.001f)
        DeviceTypeDetector.resolveDisplayAspectRatio(
            640, 480, 1, 1, "rtsp://192.168.1.1:554/264_pcm_rt/XXX.sd"
        ) shouldBe ((16f / 9f) plusOrMinus 0.001f)
        DeviceTypeDetector.resolveDisplayAspectRatio(
            640, 480, 0, 0, "rtsp://10.0.0.5:554/live/cam1"
        ) shouldBe ((4f / 3f) plusOrMinus 0.001f)
    }

    "SD camera timestamp bottom crop ratio safely removes baked-in OSD without over-cropping" {
        (DeviceTypeDetector.SD_STAMP_BOTTOM_CROP_RATIO in 0.05f..0.12f) shouldBe true
        DeviceTypeDetector.SD_WATERMARK_MAX_LEFT_RATIO shouldBe 0.55f
    }

    "shouldReturnToPortraitOnBack never traps Smart TV or fixed-landscape screens in orientation no-op" {
        DeviceTypeDetector.shouldReturnToPortraitOnBack(
            isTvDevice = true,
            isLandscape = true,
            enteredLandscapeManually = false
        ) shouldBe false
        DeviceTypeDetector.shouldReturnToPortraitOnBack(
            isTvDevice = true,
            isLandscape = true,
            enteredLandscapeManually = true
        ) shouldBe false
        DeviceTypeDetector.shouldReturnToPortraitOnBack(
            isTvDevice = false,
            isLandscape = true,
            enteredLandscapeManually = false
        ) shouldBe false
        DeviceTypeDetector.shouldReturnToPortraitOnBack(
            isTvDevice = false,
            isLandscape = true,
            enteredLandscapeManually = true
        ) shouldBe true
        DeviceTypeDetector.shouldReturnToPortraitOnBack(
            isTvDevice = false,
            isLandscape = false,
            enteredLandscapeManually = false
        ) shouldBe false
    }

    "ColorCalibrationManager decoupled Luma-Chroma presets soften strong colors cleanly without cyan cast or boosting chroma on bright contrast" {
        ColorCalibrationManager.isNeutral(ColorCalibrationManager.NEUTRAL_PRESET) shouldBe true
        ColorCalibrationManager.isNeutral(ColorCalibrationManager.CLINICAL_BRIGHT_PRESET) shouldBe false

        // Neutral leaves RGB untouched
        ColorCalibrationManager.transformRgb(185, 50, 55, ColorCalibrationManager.NEUTRAL_PRESET) shouldBe Triple(185, 50, 55)

        // Neutral gray stays 100% pure neutral (R==G==B, zero cyan/green cast) across all presets and low saturation
        for (preset in listOf(
            ColorCalibrationManager.CLINICAL_BRIGHT_PRESET,
            ColorCalibrationManager.EXTRA_BRIGHT_RS_PRESET,
            ColorCalibrationManager.NATURAL_BRIGHT_PRESET,
            ColorCalibrationManager.CLINICAL_BRIGHT_PRESET.copy(saturation = 0.0f)
        )) {
            val (gr, gg, gb) = ColorCalibrationManager.transformRgb(150, 150, 150, preset)
            (gr == gg && gg == gb) shouldBe true
        }

        // True Luma-Chroma decoupling: raising Exposure & Contrast does NOT amplify color strength (R-G)
        val lowExp = ColorCalibrationManager.Config(exposure = 1.00f, contrast = 1.00f, brightness = 0f, saturation = 0.50f)
        val highExpCon = ColorCalibrationManager.Config(exposure = 1.25f, contrast = 1.15f, brightness = 10f, saturation = 0.50f)
        val (r1, g1, _) = ColorCalibrationManager.transformRgb(185, 50, 55, lowExp)
        val (r2, g2, _) = ColorCalibrationManager.transformRgb(185, 50, 55, highExpCon)
        (kotlin.math.abs((r1 - g1) - (r2 - g2)) <= 1) shouldBe true
        (r2 > r1 && g2 > g1) shouldBe true

        // Aktual Lembut tones down strong crimson (R-G: 135 -> ~70) while staying bright with crisp shadow and acetowhite headroom
        val (cr, cg, cb) = ColorCalibrationManager.transformRgb(185, 50, 55, ColorCalibrationManager.CLINICAL_BRIGHT_PRESET)
        ((cr - cg) in 64..76) shouldBe true
        (cg > 85 && cb > 85) shouldBe true
        val (ar, ag, ab) = ColorCalibrationManager.transformRgb(210, 195, 200, ColorCalibrationManager.CLINICAL_BRIGHT_PRESET)
        (ar < 252 && ag < 250 && ab < 250) shouldBe true
        val (sr, sg, sb) = ColorCalibrationManager.transformRgb(30, 22, 24, ColorCalibrationManager.CLINICAL_BRIGHT_PRESET)
        (sr < 42 && sg < 42 && sb < 42) shouldBe true

        // Soft Terang RS tones down color even further while staying brighter than Aktual Lembut
        val (er, eg, _) = ColorCalibrationManager.transformRgb(185, 50, 55, ColorCalibrationManager.EXTRA_BRIGHT_RS_PRESET)
        ((er - eg) < (cr - cg)) shouldBe true
        (eg > cg) shouldBe true
    }
})
