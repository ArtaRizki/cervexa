package com.idn.kmed.cervexa.utils

import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.util.Log
import com.idn.kmed.cervexa.R

/**
 * Utility class untuk mendeteksi tipe perangkat Android
 * Membedakan antara:
 * - Smartphone/Tablet (gunakan RTSP library lama)
 * - STB/Android TV (gunakan VLC library baru)
 */
object DeviceTypeDetector {

    private const val TAG = "DeviceTypeDetector"

    const val KEY_STREAM_ENGINE = "stream_engine_mode"
    const val ENGINE_AUTO = "auto"
    const val ENGINE_RTSP_DIRECT_UDP = "rtsp_direct_udp"
    const val ENGINE_RTSP_DIRECT = "rtsp_direct"
    const val ENGINE_IJK_UDP = "ijk_udp"
    const val ENGINE_LIBVLC_UDP = "libvlc_udp"
    const val ENGINE_LIBVLC = "libvlc"
    const val ENGINE_IJK = "ijk"

    const val KEY_STREAM_PROFILE = "camera_stream_profile"
    const val STREAM_PROFILE_VIDEO_HD = "264_rt_hd"
    const val STREAM_PROFILE_VIDEO_SD = "264_rt_sd"
    const val STREAM_PROFILE_PCM_HD = "264_pcm_rt_hd"

    private const val KEY_MIGRATED_RTSP_SD_DEFAULT = "migrated_default_rtsp_sd_v1"

    // Rasio crop tepi bawah khusus sub-stream SD MS2 (640x480) agar timestamp besar bawaan kamera
    // keluar dari frame tanpa layer/kotak hitam, diganti timestamp aplikasi transparan ukuran kecil.
    const val SD_STAMP_BOTTOM_CROP_RATIO = 0.085f
    const val SD_STAMP_MASK_WIDTH_RATIO = 0.55f
    const val SD_STAMP_MASK_HEIGHT_RATIO = 0.095f
    const val SD_WATERMARK_MAX_LEFT_RATIO = 0.55f

    private val MS2_PATH_REGEX = Regex("/264(?:_pcm)?_rt/XXX\\.(?:hd|sd)", RegexOption.IGNORE_CASE)

    enum class DeviceType {
        SMARTPHONE_TABLET,  // Perangkat mobile biasa
        TV_STB             // Android TV atau STB
    }

    /**
     * Deteksi tipe perangkat
     * @return DeviceType.TV_STB jika Android TV/STB, DeviceType.SMARTPHONE_TABLET jika mobile
     */
    fun detectDeviceType(context: Context): DeviceType {
        val isTv = isAndroidTv(context)
        val deviceType = if (isTv) DeviceType.TV_STB else DeviceType.SMARTPHONE_TABLET

        Log.d(TAG, "Device Type Detected: $deviceType")
        Log.d(TAG, "- Is Android TV: $isTv")
        Log.d(TAG, "- UI Mode: ${getUiModeName(context)}")
        Log.d(TAG, "- Has Touchscreen: ${hasTouchscreen(context)}")
        Log.d(TAG, "- Device Model: ${Build.MODEL}")
        Log.d(TAG, "- Device Manufacturer: ${Build.MANUFACTURER}")

        return deviceType
    }

    /**
     * Check apakah perangkat adalah Android TV atau STB
     */
    private fun isAndroidTv(context: Context): Boolean {
        // Method 1: Check UI Mode
        val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        val currentMode = uiModeManager?.currentModeType ?: Configuration.UI_MODE_TYPE_UNDEFINED
        val isTvMode = currentMode == Configuration.UI_MODE_TYPE_TELEVISION

        // Method 2: Check Leanback feature (Android TV feature)
        val hasLeanback = context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)

        // Method 3: Check jika tidak ada touchscreen (karakteristik TV/STB)
        val noTouchscreen = !hasTouchscreen(context)

        // Method 4: Check TV input framework (hanya ada di Android TV)
        val hasTvInput = context.packageManager.hasSystemFeature(PackageManager.FEATURE_LIVE_TV)

        // Method 5: Check manufacturer/model patterns untuk STB terkenal
        val isKnownStb = isKnownStbDevice()

        // Perangkat dianggap TV/STB jika:
        // - UI Mode adalah TV, ATAU
        // - Memiliki Leanback feature, ATAU
        // - Tidak punya touchscreen DAN memiliki live TV feature, ATAU
        // - Adalah STB yang dikenal
        val isTv = isTvMode || hasLeanback || (noTouchscreen && hasTvInput) || isKnownStb

        Log.d(TAG, "TV Detection Details:")
        Log.d(TAG, "  - TV Mode: $isTvMode")
        Log.d(TAG, "  - Has Leanback: $hasLeanback")
        Log.d(TAG, "  - No Touchscreen: $noTouchscreen")
        Log.d(TAG, "  - Has TV Input: $hasTvInput")
        Log.d(TAG, "  - Known STB: $isKnownStb")
        Log.d(TAG, "  - Final Decision: TV = $isTv")

        return isTv
    }

    /**
     * Check apakah perangkat memiliki touchscreen
     */
    private fun hasTouchscreen(context: Context): Boolean {
        return context.packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
    }

    /**
     * Check apakah perangkat adalah STB yang dikenal berdasarkan manufacturer/model
     */
    private fun isKnownStbDevice(): Boolean {
        val manufacturer = Build.MANUFACTURER.lowercase()
        val model = Build.MODEL.lowercase()
        val brand = Build.BRAND.lowercase()

        // Daftar manufacturer STB terkenal
        val stbManufacturers = listOf(
            "rockchip",     // Banyak STB China
            "amlogic",      // STB chip populer
            "allwinner",    // STB chip
            "hisilicon",    // Huawei STB
            "broadcom",     // Set-top box chips
            "mediatek"      // Beberapa STB menggunakan MTK
        )

        // Daftar model/brand STB terkenal
        val stbModels = listOf(
            "stb",
            "settopbox",
            "set-top-box",
            "androidtv",
            "tvbox",
            "tv box",
            "x96",          // STB populer
            "t95",          // STB populer
            "h96",          // STB populer
            "mecool",       // STB brand
            "minix",        // STB brand
            "xiaomi mi box", // Xiaomi TV box
            "nvidia shield", // NVIDIA Shield TV
            "chromecast"    // Google Chromecast with Google TV
        )

        val matchManufacturer = stbManufacturers.any { manufacturer.contains(it) }
        val matchModel = stbModels.any { model.contains(it) || brand.contains(it) }

        if (matchManufacturer || matchModel) {
            Log.d(TAG, "Detected known STB device: $manufacturer $model")
        }

        return matchManufacturer || matchModel
    }

    /**
     * Get UI mode name untuk logging
     */
    private fun getUiModeName(context: Context): String {
        val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        return when (uiModeManager?.currentModeType) {
            Configuration.UI_MODE_TYPE_TELEVISION -> "TELEVISION"
            Configuration.UI_MODE_TYPE_CAR -> "CAR"
            Configuration.UI_MODE_TYPE_DESK -> "DESK"
            Configuration.UI_MODE_TYPE_APPLIANCE -> "APPLIANCE"
            Configuration.UI_MODE_TYPE_WATCH -> "WATCH"
            Configuration.UI_MODE_TYPE_VR_HEADSET -> "VR_HEADSET"
            Configuration.UI_MODE_TYPE_NORMAL -> "NORMAL"
            else -> "UNDEFINED"
        }
    }

    /**
     * Helper function untuk log device info
     */
    fun logDeviceInfo(context: Context) {
        Log.d(TAG, "=== Device Information ===")
        Log.d(TAG, "Manufacturer: ${Build.MANUFACTURER}")
        Log.d(TAG, "Brand: ${Build.BRAND}")
        Log.d(TAG, "Model: ${Build.MODEL}")
        Log.d(TAG, "Device: ${Build.DEVICE}")
        Log.d(TAG, "Product: ${Build.PRODUCT}")
        Log.d(TAG, "Android Version: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        Log.d(TAG, "UI Mode: ${getUiModeName(context)}")
        Log.d(TAG, "Has Touchscreen: ${hasTouchscreen(context)}")
        Log.d(TAG, "Has Leanback: ${context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)}")
        Log.d(TAG, "Screen Size: ${getScreenSizeCategory(context)}")
        Log.d(TAG, "=========================")
    }

    /**
     * Get screen size category
     */
    private fun getScreenSizeCategory(context: Context): String {
        val screenLayout = context.resources.configuration.screenLayout
        return when (screenLayout and Configuration.SCREENLAYOUT_SIZE_MASK) {
            Configuration.SCREENLAYOUT_SIZE_SMALL -> "SMALL"
            Configuration.SCREENLAYOUT_SIZE_NORMAL -> "NORMAL"
            Configuration.SCREENLAYOUT_SIZE_LARGE -> "LARGE"
            Configuration.SCREENLAYOUT_SIZE_XLARGE -> "XLARGE"
            else -> "UNDEFINED"
        }
    }

    /**
     * Quick check function - return true jika TV/STB
     */
    fun isTvDevice(context: Context): Boolean {
        return detectDeviceType(context) == DeviceType.TV_STB
    }

    /**
     * Quick check function - return true jika Smartphone/Tablet
     */
    fun isMobileDevice(context: Context): Boolean {
        return detectDeviceType(context) == DeviceType.SMARTPHONE_TABLET
    }

    /**
     * Deteksi apakah perangkat merupakan Standing TV / Smart Screen / Tablet Layar Besar
     * (misal Amdox MV4 27" Android 14 touchscreen) yang memiliki layanan PrintManager normal
     * namun jauh lebih stabil menggunakan engine streaming LibVLC seperti Smart TV.
     */
    fun isStandingTabletOrLargeScreen(context: Context): Boolean {
        if (isAndroidTv(context)) return false

        val manufacturer = Build.MANUFACTURER.lowercase()
        val model = Build.MODEL.lowercase()
        val brand = Build.BRAND.lowercase()
        val product = Build.PRODUCT.lowercase()

        val standingKeywords = listOf(
            "amdox",
            "mv4",
            "mv 4",
            "i-custom",
            "icustom",
            "prospera",
            "smart screen",
            "stanbyme",
            "standbyme",
            "kiosk"
        )
        val matchStandingModel = standingKeywords.any {
            manufacturer.contains(it) || model.contains(it) || brand.contains(it) || product.contains(it)
        }

        val cfg = context.resources.configuration
        val swDp = cfg.smallestScreenWidthDp
        val screenSizeMask = cfg.screenLayout and Configuration.SCREENLAYOUT_SIZE_MASK
        val isLargeLayout = swDp >= 600 ||
            screenSizeMask == Configuration.SCREENLAYOUT_SIZE_LARGE ||
            screenSizeMask == Configuration.SCREENLAYOUT_SIZE_XLARGE

        // Perangkat Wi-Fi tanpa modul telepon seluler (seperti Standing Smart Screen / Wi-Fi Tablet)
        val hasTelephony = context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)

        val result = matchStandingModel || isLargeLayout || !hasTelephony
        Log.d(
            TAG,
            "Standing/Tablet check: result=$result (matchModel=$matchStandingModel, swDp=$swDp, largeLayout=$isLargeLayout, hasTelephony=$hasTelephony)"
        )
        return result
    }

    /**
     * Memastikan Tablet & Smartphone yang melakukan upgrade dari versi uji sebelumnya otomatis
     * beralih sekali ke default final (RTSP Direct UDP + Profil SD Anti-Loss), sementara Smart TV/STB
     * 100% tidak tersentuh. Perubahan manual pengguna setelah upgrade tetap dipertahankan.
     */
    @Synchronized
    fun ensureMobileDefaultRtspSdIfNeeded(context: Context) {
        if (isTvDevice(context)) return
        val prefs = context.getSharedPreferences(
            context.getString(R.string.pref_application),
            Context.MODE_PRIVATE
        )
        if (!prefs.getBoolean(KEY_MIGRATED_RTSP_SD_DEFAULT, false)) {
            prefs.edit()
                .remove(KEY_STREAM_ENGINE)
                .remove(KEY_STREAM_PROFILE)
                .putBoolean(KEY_MIGRATED_RTSP_SD_DEFAULT, true)
                .apply()
        }
    }

    /**
     * Mengembalikan engine streaming aktif berdasarkan pilihan Pengaturan (atau otomatis).
     * - Smart TV / STB: LibVLC (TCP 0ms cache)
     * - Standing Tablet / Layar Besar & Smartphone: RTSP Direct (UDP Anti-Pecah + Keyframe Gate + 25s Keep-Alive)
     */
    fun getEffectiveStreamEngine(context: Context): String {
        ensureMobileDefaultRtspSdIfNeeded(context)
        val prefs = context.getSharedPreferences(
            context.getString(R.string.pref_application),
            Context.MODE_PRIVATE
        )
        return when (prefs.getString(KEY_STREAM_ENGINE, ENGINE_AUTO)) {
            ENGINE_RTSP_DIRECT_UDP -> ENGINE_RTSP_DIRECT_UDP
            ENGINE_RTSP_DIRECT -> ENGINE_RTSP_DIRECT
            ENGINE_IJK_UDP -> ENGINE_IJK_UDP
            ENGINE_LIBVLC_UDP -> ENGINE_LIBVLC_UDP
            ENGINE_LIBVLC -> ENGINE_LIBVLC
            ENGINE_IJK -> ENGINE_IJK
            else -> if (isTvDevice(context)) ENGINE_LIBVLC else ENGINE_RTSP_DIRECT_UDP
        }
    }

    /**
     * Menentukan apakah live stream harus memakai engine LibVLC (VideoFragmentTv) — baik TCP maupun UDP.
     */
    fun shouldUseLibVlcEngine(context: Context): Boolean {
        val eff = getEffectiveStreamEngine(context)
        return eff == ENGINE_LIBVLC || eff == ENGINE_LIBVLC_UDP
    }

    /**
     * Menentukan apakah LibVLC memakai transport RTSP UDP (Ultra Low-Latency + keep-alive live555).
     */
    fun shouldUseLibVlcUdpTransport(context: Context): Boolean {
        return getEffectiveStreamEngine(context) == ENGINE_LIBVLC_UDP
    }

    /**
     * Menentukan apakah live stream harus memakai engine RTSP Direct (MediaCodec Ultra Low-Latency) — TCP atau UDP.
     */
    fun shouldUseRtspDirectEngine(context: Context): Boolean {
        val eff = getEffectiveStreamEngine(context)
        return eff == ENGINE_RTSP_DIRECT || eff == ENGINE_RTSP_DIRECT_UDP
    }

    /**
     * Menentukan apakah RTSP Direct memakai transport RTSP UDP Anti-Pecah (Sequence Gap + Keyframe Gate).
     */
    fun shouldUseRtspDirectUdpTransport(context: Context): Boolean {
        return getEffectiveStreamEngine(context) == ENGINE_RTSP_DIRECT_UDP
    }

    /**
     * Menentukan apakah IjkPlayer menggunakan transport RTSP UDP (Ultra Low-Latency tanpa buffer TCP kamera).
     */
    fun shouldUseIjkUdpTransport(context: Context): Boolean {
        return getEffectiveStreamEngine(context) == ENGINE_IJK_UDP
    }

    fun getStreamEngineSummary(context: Context): String {
        ensureMobileDefaultRtspSdIfNeeded(context)
        val prefs = context.getSharedPreferences(
            context.getString(R.string.pref_application),
            Context.MODE_PRIVATE
        )
        return when (prefs.getString(KEY_STREAM_ENGINE, ENGINE_AUTO)) {
            ENGINE_RTSP_DIRECT_UDP -> "RTSP Direct (UDP Anti-Pecah)"
            ENGINE_IJK_UDP -> "IjkPlayer (Ultra Low-Latency UDP)"
            ENGINE_LIBVLC_UDP -> "LibVLC (Ultra Low-Latency UDP)"
            ENGINE_RTSP_DIRECT -> "RTSP Direct (Ultra Low-Latency TCP)"
            ENGINE_LIBVLC -> "LibVLC (Smart TV & STB TCP)"
            ENGINE_IJK -> "IjkPlayer (Stabil TCP)"
            else -> when (getEffectiveStreamEngine(context)) {
                ENGINE_RTSP_DIRECT_UDP -> "Otomatis (Aktif: RTSP Direct — UDP Anti-Pecah)"
                ENGINE_IJK_UDP -> "Otomatis (Aktif: IjkPlayer — Ultra Low-Latency UDP)"
                ENGINE_LIBVLC_UDP -> "Otomatis (Aktif: LibVLC — Ultra Low-Latency UDP)"
                ENGINE_RTSP_DIRECT -> "Otomatis (Aktif: RTSP Direct — Ultra Low-Latency TCP)"
                ENGINE_LIBVLC -> "Otomatis (Aktif: LibVLC — Smart TV / STB)"
                else -> "Otomatis (Aktif: IjkPlayer — Stabil TCP)"
            }
        }
    }

    /**
     * Menentukan apakah Hardware Decoder aktif.
     * Default ON (true) di semua perangkat termasuk Standing Tablet agar decoder hardware
     * selalu sanggup mengejar 30fps realtime tanpa penumpukan delay 5 detik/menit.
     * Pilihan manual user di Pengaturan selalu diprioritaskan.
     */
    fun isHwDecoderEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(
            context.getString(R.string.pref_application),
            Context.MODE_PRIVATE
        )
        return prefs.getBoolean("use_hw_decoder", true)
    }

    /**
     * Mengembalikan profil endpoint stream kamera MS2 untuk Tablet/Smartphone.
     * Default: STREAM_PROFILE_VIDEO_SD (/264_rt/XXX.sd) — Video-Only SD Anti-Loss tanpa pecah/stop di Wi-Fi 2.4GHz.
     */
    fun getStreamProfile(context: Context): String {
        ensureMobileDefaultRtspSdIfNeeded(context)
        val prefs = context.getSharedPreferences(
            context.getString(R.string.pref_application),
            Context.MODE_PRIVATE
        )
        return when (prefs.getString(KEY_STREAM_PROFILE, STREAM_PROFILE_VIDEO_SD)) {
            STREAM_PROFILE_VIDEO_HD -> STREAM_PROFILE_VIDEO_HD
            STREAM_PROFILE_PCM_HD -> STREAM_PROFILE_PCM_HD
            else -> STREAM_PROFILE_VIDEO_SD
        }
    }

    fun getStreamProfileSummary(context: Context): String {
        if (isTvDevice(context)) return "Smart TV Default (/264_pcm_rt/XXX.hd)"
        return when (getStreamProfile(context)) {
            STREAM_PROFILE_VIDEO_SD -> "Video-Only SD Anti-Loss (/264_rt/XXX.sd)"
            STREAM_PROFILE_PCM_HD -> "Standar HD + Audio (/264_pcm_rt/XXX.hd)"
            else -> "Video-Only HD (/264_rt/XXX.hd)"
        }
    }

    /**
     * Memetakan URL RTSP kamera MS2 sesuai profil endpoint tanpa menyentuh URL kustom non-MS2.
     */
    fun applyStreamProfileToUrl(rawUrl: String, profile: String): String {
        if (rawUrl.isBlank() || !MS2_PATH_REGEX.containsMatchIn(rawUrl)) return rawUrl
        val targetPath = when (profile) {
            STREAM_PROFILE_VIDEO_HD -> "/264_rt/XXX.hd"
            STREAM_PROFILE_PCM_HD -> "/264_pcm_rt/XXX.hd"
            else -> "/264_rt/XXX.sd"
        }
        return MS2_PATH_REGEX.replaceFirst(rawUrl, targetPath)
    }

    /**
     * Menghasilkan URL RTSP efektif sesuai jenis perangkat:
     * - Smart TV / STB: 100% tidak diubah (tetap URL bawaan).
     * - Standing Tablet & Smartphone: terapkan profil endpoint MS2 yang dipilih.
     */
    fun resolveStreamUrlForDevice(context: Context, rawUrl: String): String {
        if (isTvDevice(context)) return rawUrl
        return applyStreamProfileToUrl(rawUrl, getStreamProfile(context))
    }

    /**
     * Mengecek apakah frame berasal dari sub-stream SD anamorfik kamera Elikliv MS2 (640x480 / <16:9),
     * yang merupakan hasil downscale sensor 16:9 (1280x720) tanpa metadata SAR di H.264 SPS.
     */
    fun isMs2AnamorphicSd(videoW: Int, videoH: Int, rtspUrl: String? = null): Boolean {
        if (videoW !in 1..959 || videoH <= 0) return false
        if (videoW * 9 >= videoH * 16) return false
        return rtspUrl.isNullOrBlank() || MS2_PATH_REGEX.containsMatchIn(rtspUrl)
    }

    /**
     * Menghasilkan Display Aspect Ratio (DAR) tampilan video agar sub-stream SD kamera MS2
     * (/264_rt/XXX.sd, 640x480) tetap tampil 16:9 penuh (full view) tanpa margin kosong kiri-kanan,
     * sementara stream non-MS2 atau stream dengan SAR eksplisit tetap proporsional sesuai aslinya.
     */
    fun resolveDisplayAspectRatio(
        videoW: Int,
        videoH: Int,
        sarNum: Int = 0,
        sarDen: Int = 0,
        rtspUrl: String? = null
    ): Float {
        if (videoW <= 0 || videoH <= 0) return 16f / 9f
        var vW = videoW.toFloat()
        val vH = videoH.toFloat()
        if ((sarNum > 1 || sarDen > 1) && sarNum > 0 && sarDen > 0) {
            vW = vW * sarNum / sarDen
            return vW / vH
        }
        if (isMs2AnamorphicSd(videoW, videoH, rtspUrl)) {
            return 16f / 9f
        }
        return vW / vH
    }

    /**
     * Menentukan apakah aksi Back (klik kanan mouse, tombol Back remote/sistem, atau panah kiri atas)
     * harus merotasi layar kembali ke Portrait atau langsung membuka dialog simpan/keluar sesi.
     * Pada Smart TV/STB (selalu landscape) atau perangkat yang sejak awal dibuka dalam posisi landscape
     * tanpa menekan tombol fullscreen dari Portrait, Back tidak boleh terjebak merotasi ke Portrait.
     */
    fun shouldReturnToPortraitOnBack(
        isTvDevice: Boolean,
        isLandscape: Boolean,
        enteredLandscapeManually: Boolean
    ): Boolean = !isTvDevice && isLandscape && enteredLandscapeManually
}