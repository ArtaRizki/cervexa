package com.idn.kmed.cervexa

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
})
