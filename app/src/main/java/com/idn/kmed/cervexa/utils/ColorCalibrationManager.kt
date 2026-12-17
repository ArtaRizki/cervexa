package com.idn.kmed.cervexa.utils

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.os.Bundle
import android.view.TextureView
import android.view.View
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.idn.kmed.cervexa.R
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Pengelola terpusat kalibrasi warna kamera kolposkopi MS2 untuk Standing Tablet & Smart TV.
 *
 * - 0.0ms tambahan latensi: seluruh perhitungan Exposure Gain + Contrast + Brightness + Saturation
 *   dikompilasi menjadi satu matriks 4x5 tunggal yang dieksekusi langsung di GPU Hardware Layer
 *   pada TextureView, serta dipakai identik (WYSIWYG) pada tangkapan foto & rekaman video.
 * - Mendukung 4 preset klinis 1-klik + penyimpanan Default permanen per perangkat (SharedPreferences).
 */
object ColorCalibrationManager {

    private const val PREFS_NAME = "cervexa_color_calibration"
    private const val KEY_SAVED_DEFAULT_V5 = "device_saved_default_v5"
    private const val KEY_PRESET_ID = "preset_id"
    private const val KEY_EXPOSURE = "exposure"
    private const val KEY_BRIGHTNESS = "brightness"
    private const val KEY_CONTRAST = "contrast"
    private const val KEY_SATURATION = "saturation"
    private const val KEY_HUE = "hue"
    private const val KEY_RED = "red"
    private const val KEY_GREEN = "green"
    private const val KEY_BLUE = "blue"

    const val PRESET_CLINICAL_BRIGHT = "clinical_bright"
    const val PRESET_EXTRA_BRIGHT_RS = "extra_bright_rs"
    const val PRESET_NATURAL_BRIGHT = "natural_bright"
    const val PRESET_NEUTRAL = "neutral"
    const val PRESET_CUSTOM = "custom"

    const val MIN_EXPOSURE = 0.80f
    const val MAX_EXPOSURE = 1.80f
    const val MAX_SATURATION = 1.50f

    data class Config(
        val presetId: String = PRESET_CLINICAL_BRIGHT,
        val exposure: Float = 1.10f,
        val brightness: Float = 14f,
        val contrast: Float = 1.08f,
        val saturation: Float = 0.52f,
        val hue: Float = 0f,
        val red: Float = 1.00f,
        val green: Float = 1.00f,
        val blue: Float = 1.00f
    )

    val CLINICAL_BRIGHT_PRESET = Config(
        presetId = PRESET_CLINICAL_BRIGHT,
        exposure = 1.10f,
        brightness = 14f,
        contrast = 1.08f,
        saturation = 0.52f,
        hue = 0f,
        red = 1.00f,
        green = 1.00f,
        blue = 1.00f
    )

    val EXTRA_BRIGHT_RS_PRESET = Config(
        presetId = PRESET_EXTRA_BRIGHT_RS,
        exposure = 1.14f,
        brightness = 16f,
        contrast = 1.12f,
        saturation = 0.38f,
        hue = 0f,
        red = 1.00f,
        green = 1.00f,
        blue = 1.00f
    )

    val NATURAL_BRIGHT_PRESET = Config(
        presetId = PRESET_NATURAL_BRIGHT,
        exposure = 1.10f,
        brightness = 12f,
        contrast = 1.06f,
        saturation = 0.68f,
        hue = 0f,
        red = 1.00f,
        green = 1.00f,
        blue = 1.00f
    )

    val NEUTRAL_PRESET = Config(
        presetId = PRESET_NEUTRAL,
        exposure = 1.00f,
        brightness = 0f,
        contrast = 1.00f,
        saturation = 1.00f,
        hue = 0f,
        red = 1.00f,
        green = 1.00f,
        blue = 1.00f
    )

    fun presetById(id: String): Config = when (id) {
        PRESET_CLINICAL_BRIGHT -> CLINICAL_BRIGHT_PRESET
        PRESET_EXTRA_BRIGHT_RS -> EXTRA_BRIGHT_RS_PRESET
        PRESET_NATURAL_BRIGHT -> NATURAL_BRIGHT_PRESET
        PRESET_NEUTRAL -> NEUTRAL_PRESET
        else -> CLINICAL_BRIGHT_PRESET
    }

    fun presetDisplayName(id: String): String = when (id) {
        PRESET_CLINICAL_BRIGHT -> "Aktual Lembut"
        PRESET_EXTRA_BRIGHT_RS -> "Soft Terang RS"
        PRESET_NATURAL_BRIGHT -> "Cerah Seimbang"
        PRESET_NEUTRAL -> "Asli (Netral)"
        else -> "Manual (Custom)"
    }

    fun isNeutral(cfg: Config): Boolean =
        abs(cfg.exposure - 1.0f) < 0.001f &&
            abs(cfg.brightness) < 0.001f &&
            abs(cfg.contrast - 1.0f) < 0.001f &&
            abs(cfg.saturation - 1.0f) < 0.001f &&
            abs(cfg.hue) < 0.001f &&
            abs(cfg.red - 1.0f) < 0.001f &&
            abs(cfg.green - 1.0f) < 0.001f &&
            abs(cfg.blue - 1.0f) < 0.001f

    fun isSameValues(a: Config, b: Config): Boolean =
        abs(a.exposure - b.exposure) < 0.005f &&
            abs(a.brightness - b.brightness) < 0.5f &&
            abs(a.contrast - b.contrast) < 0.005f &&
            abs(a.saturation - b.saturation) < 0.005f &&
            abs(a.hue - b.hue) < 0.5f &&
            abs(a.red - b.red) < 0.005f &&
            abs(a.green - b.green) < 0.005f &&
            abs(a.blue - b.blue) < 0.005f

    /**
     * Menghitung matriks warna 4x5 (20 float) dengan arsitektur Decoupled Luma-Chroma:
     * x' = (Exposure * Contrast - Saturation) * Y + Saturation * x + ((1 - Contrast) * 128 + Brightness)
     *
     * - Exposure & Contrast HANYA mengatur kecerahan & ketajaman kontras luminans (Y),
     *   tanpa pernah ikut memekatkan kepekatan warna (R-G, R-B, G-B).
     * - Saturation menurunkan/menaikkan seluruh warna secara murni & presisi tanpa efek
     *   kebiruan/kehijauan (putih & abu tetap 100% netral R'=G'=B').
     * - Hue & RGB opsional di menu Lanjutan diterapkan bersih hanya bila nilainya diubah dari netral.
     */
    fun computeMatrixArray(cfg: Config): FloatArray {
        val rw = 0.299f
        val gw = 0.587f
        val bw = 0.114f
        val lumaGain = cfg.exposure * cfg.contrast
        val k = lumaGain - cfg.saturation
        val offset = (1f - cfg.contrast) * 128f + cfg.brightness

        var current = floatArrayOf(
            k * rw + cfg.saturation, k * gw,                  k * bw,                  0f, offset,
            k * rw,                  k * gw + cfg.saturation, k * bw,                  0f, offset,
            k * rw,                  k * gw,                  k * bw + cfg.saturation, 0f, offset,
            0f,                      0f,                      0f,                      1f, 0f
        )

        if (abs(cfg.hue) >= 0.001f) {
            val theta = Math.PI * cfg.hue / 180.0
            val c = cos(theta).toFloat()
            val s = sin(theta).toFloat()
            val hueMat = floatArrayOf(
                0.213f + 0.787f * c - 0.213f * s, 0.715f - 0.715f * c - 0.715f * s, 0.072f - 0.072f * c + 0.928f * s, 0f, 0f,
                0.213f - 0.213f * c + 0.143f * s, 0.715f + 0.285f * c + 0.140f * s, 0.072f - 0.072f * c - 0.283f * s, 0f, 0f,
                0.213f - 0.213f * c - 0.787f * s, 0.715f - 0.715f * c + 0.715f * s, 0.072f + 0.928f * c + 0.072f * s, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
            )
            current = postConcat4x5(pre = hueMat, post = current)
        }

        if (abs(cfg.red - 1f) >= 0.001f || abs(cfg.green - 1f) >= 0.001f || abs(cfg.blue - 1f) >= 0.001f) {
            val rgbMat = floatArrayOf(
                cfg.red, 0f, 0f, 0f, 0f,
                0f, cfg.green, 0f, 0f, 0f,
                0f, 0f, cfg.blue, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
            )
            current = postConcat4x5(pre = current, post = rgbMat)
        }

        return current
    }

    /**
     * Helper pengujian piksel RGB [0..255] terhadap matriks 4x5.
     */
    fun transformRgb(r: Int, g: Int, b: Int, cfg: Config): Triple<Int, Int, Int> {
        val m = computeMatrixArray(cfg)
        val rf = (m[0] * r + m[1] * g + m[2] * b + m[4]).roundToInt().coerceIn(0, 255)
        val gf = (m[5] * r + m[6] * g + m[7] * b + m[9]).roundToInt().coerceIn(0, 255)
        val bf = (m[10] * r + m[11] * g + m[12] * b + m[14]).roundToInt().coerceIn(0, 255)
        return Triple(rf, gf, bf)
    }

    private fun postConcat4x5(pre: FloatArray, post: FloatArray): FloatArray {
        val out = FloatArray(20)
        for (i in 0..3) {
            val row = i * 5
            for (j in 0..3) {
                out[row + j] =
                    post[row + 0] * pre[j] +
                    post[row + 1] * pre[5 + j] +
                    post[row + 2] * pre[10 + j] +
                    post[row + 3] * pre[15 + j]
            }
            out[row + 4] =
                post[row + 0] * pre[4] +
                post[row + 1] * pre[9] +
                post[row + 2] * pre[14] +
                post[row + 3] * pre[19] +
                post[row + 4]
        }
        return out
    }

    fun buildColorMatrix(cfg: Config): ColorMatrix = ColorMatrix(computeMatrixArray(cfg))

    /**
     * Memuat konfigurasi warna Default perangkat.
     * Bila perangkat belum pernah menekan "Simpan Default Device" pada skema v5,
     * baik Standing Tablet maupun Smart TV otomatis memakai preset `Aktual Lembut`.
     */
    fun loadDeviceDefault(ctx: Context): Config {
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_SAVED_DEFAULT_V5, false)) {
            return CLINICAL_BRIGHT_PRESET
        }
        val presetId = prefs.getString(KEY_PRESET_ID, PRESET_CLINICAL_BRIGHT) ?: PRESET_CLINICAL_BRIGHT
        return Config(
            presetId = presetId,
            exposure = prefs.getFloat(KEY_EXPOSURE, CLINICAL_BRIGHT_PRESET.exposure).coerceIn(MIN_EXPOSURE, MAX_EXPOSURE),
            brightness = prefs.getFloat(KEY_BRIGHTNESS, CLINICAL_BRIGHT_PRESET.brightness).coerceIn(-100f, 100f),
            contrast = prefs.getFloat(KEY_CONTRAST, CLINICAL_BRIGHT_PRESET.contrast).coerceIn(0f, 2f),
            saturation = prefs.getFloat(KEY_SATURATION, CLINICAL_BRIGHT_PRESET.saturation).coerceIn(0f, MAX_SATURATION),
            hue = prefs.getFloat(KEY_HUE, 0f).coerceIn(-180f, 180f),
            red = prefs.getFloat(KEY_RED, CLINICAL_BRIGHT_PRESET.red).coerceIn(0f, 2f),
            green = prefs.getFloat(KEY_GREEN, CLINICAL_BRIGHT_PRESET.green).coerceIn(0f, 2f),
            blue = prefs.getFloat(KEY_BLUE, CLINICAL_BRIGHT_PRESET.blue).coerceIn(0f, 2f)
        )
    }

    fun saveDeviceDefault(ctx: Context, cfg: Config) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().apply {
            putBoolean(KEY_SAVED_DEFAULT_V5, true)
            putString(KEY_PRESET_ID, cfg.presetId)
            putFloat(KEY_EXPOSURE, cfg.exposure)
            putFloat(KEY_BRIGHTNESS, cfg.brightness)
            putFloat(KEY_CONTRAST, cfg.contrast)
            putFloat(KEY_SATURATION, cfg.saturation)
            putFloat(KEY_HUE, cfg.hue)
            putFloat(KEY_RED, cfg.red)
            putFloat(KEY_GREEN, cfg.green)
            putFloat(KEY_BLUE, cfg.blue)
            apply()
        }
    }

    fun saveToBundle(outState: Bundle, cfg: Config) {
        outState.putString("calib_$KEY_PRESET_ID", cfg.presetId)
        outState.putFloat("calib_$KEY_EXPOSURE", cfg.exposure)
        outState.putFloat("calib_$KEY_BRIGHTNESS", cfg.brightness)
        outState.putFloat("calib_$KEY_CONTRAST", cfg.contrast)
        outState.putFloat("calib_$KEY_SATURATION", cfg.saturation)
        outState.putFloat("calib_$KEY_HUE", cfg.hue)
        outState.putFloat("calib_$KEY_RED", cfg.red)
        outState.putFloat("calib_$KEY_GREEN", cfg.green)
        outState.putFloat("calib_$KEY_BLUE", cfg.blue)
    }

    fun restoreFromBundle(bundle: Bundle?): Config? {
        val b = bundle ?: return null
        val presetId = b.getString("calib_$KEY_PRESET_ID") ?: return null
        return Config(
            presetId = presetId,
            exposure = b.getFloat("calib_$KEY_EXPOSURE", CLINICAL_BRIGHT_PRESET.exposure).coerceIn(MIN_EXPOSURE, MAX_EXPOSURE),
            brightness = b.getFloat("calib_$KEY_BRIGHTNESS", CLINICAL_BRIGHT_PRESET.brightness).coerceIn(-100f, 100f),
            contrast = b.getFloat("calib_$KEY_CONTRAST", CLINICAL_BRIGHT_PRESET.contrast).coerceIn(0f, 2f),
            saturation = b.getFloat("calib_$KEY_SATURATION", CLINICAL_BRIGHT_PRESET.saturation).coerceIn(0f, MAX_SATURATION),
            hue = b.getFloat("calib_$KEY_HUE", 0f).coerceIn(-180f, 180f),
            red = b.getFloat("calib_$KEY_RED", CLINICAL_BRIGHT_PRESET.red).coerceIn(0f, 2f),
            green = b.getFloat("calib_$KEY_GREEN", CLINICAL_BRIGHT_PRESET.green).coerceIn(0f, 2f),
            blue = b.getFloat("calib_$KEY_BLUE", CLINICAL_BRIGHT_PRESET.blue).coerceIn(0f, 2f)
        )
    }

    fun applyToTextureView(tv: TextureView?, cfg: Config) {
        val target = tv ?: return
        if (isNeutral(cfg)) {
            target.setLayerType(View.LAYER_TYPE_NONE, null)
        } else {
            val paint = Paint().apply {
                colorFilter = ColorMatrixColorFilter(buildColorMatrix(cfg))
            }
            target.setLayerType(View.LAYER_TYPE_HARDWARE, paint)
        }
    }

    fun toJson(cfg: Config): String = """
        {
            "preset": "${cfg.presetId}",
            "exposure": ${String.format(Locale.US, "%.2f", cfg.exposure)},
            "brightness": ${cfg.brightness.roundToInt()},
            "contrast": ${String.format(Locale.US, "%.2f", cfg.contrast)},
            "saturation": ${String.format(Locale.US, "%.2f", cfg.saturation)},
            "red": ${String.format(Locale.US, "%.2f", cfg.red)},
            "green": ${String.format(Locale.US, "%.2f", cfg.green)},
            "blue": ${String.format(Locale.US, "%.2f", cfg.blue)},
            "hue": ${cfg.hue.roundToInt()}
        }
    """.trimIndent()

    /**
     * Menghubungkan seluruh kontrol UI pada `view_color_calibration_panel.xml` + tombol `btnToggleDebug`.
     */
    fun bindPanel(
        rootView: View,
        getConfig: () -> Config,
        onConfigChanged: (Config) -> Unit,
        onDiagVisibilityChanged: ((Boolean) -> Unit)? = null
    ) {
        val ctx = rootView.context
        val svDebugPanel = rootView.findViewById<View>(R.id.svDebugPanel) ?: return
        val btnToggleDebug = rootView.findViewById<View>(R.id.btnToggleDebug)
        val btnHideDebug = rootView.findViewById<View>(R.id.btnHideDebug)
        val tvStatus = rootView.findViewById<TextView>(R.id.tvCalibrationStatus)

        val btnPresetClinical = rootView.findViewById<Button>(R.id.btnPresetClinical)
        val btnPresetExtraBright = rootView.findViewById<Button>(R.id.btnPresetExtraBright)
        val btnPresetNatural = rootView.findViewById<Button>(R.id.btnPresetNatural)
        val btnPresetNeutral = rootView.findViewById<Button>(R.id.btnPresetNeutral)
        val btnSaveDefault = rootView.findViewById<Button>(R.id.btnSaveDefaultCalibration)
        val btnExportConfig = rootView.findViewById<Button>(R.id.btnExportConfig)
        val btnToggleAdvanced = rootView.findViewById<Button>(R.id.btnToggleAdvancedColor)
        val layoutAdvanced = rootView.findViewById<View>(R.id.layoutAdvancedColor)

        val sbExposure = rootView.findViewById<SeekBar>(R.id.sbExposure)
        val tvExposureVal = rootView.findViewById<TextView>(R.id.tvExposureVal)
        val sbBrightness = rootView.findViewById<SeekBar>(R.id.sbBrightness)
        val tvBrightnessVal = rootView.findViewById<TextView>(R.id.tvBrightnessVal)
        val sbSaturation = rootView.findViewById<SeekBar>(R.id.sbSaturation)
        val tvSaturationVal = rootView.findViewById<TextView>(R.id.tvSaturationVal)
        val sbContrast = rootView.findViewById<SeekBar>(R.id.sbContrast)
        val tvContrastVal = rootView.findViewById<TextView>(R.id.tvContrastVal)
        val sbHue = rootView.findViewById<SeekBar>(R.id.sbHue)
        val tvHueVal = rootView.findViewById<TextView>(R.id.tvHueVal)
        val sbRed = rootView.findViewById<SeekBar>(R.id.sbRed)
        val tvRedVal = rootView.findViewById<TextView>(R.id.tvRedVal)
        val sbGreen = rootView.findViewById<SeekBar>(R.id.sbGreen)
        val tvGreenVal = rootView.findViewById<TextView>(R.id.tvGreenVal)
        val sbBlue = rootView.findViewById<SeekBar>(R.id.sbBlue)
        val tvBlueVal = rootView.findViewById<TextView>(R.id.tvBlueVal)

        btnToggleDebug?.visibility = View.VISIBLE

        var savedDefaultSnapshot = loadDeviceDefault(ctx)
        val activeTint = ColorStateList.valueOf(0xFF2E7D5B.toInt())
        val inactiveTint = ColorStateList.valueOf(0xFF2B313D.toInt())

        fun syncUiFromConfig(cfg: Config) {
            val expProgress = ((cfg.exposure - MIN_EXPOSURE) * 100f).roundToInt().coerceIn(0, 100)
            sbExposure?.progress = expProgress
            tvExposureVal?.text = String.format(Locale.US, "%.2fx", cfg.exposure)

            val bInt = cfg.brightness.roundToInt()
            sbBrightness?.progress = (bInt + 100).coerceIn(0, 200)
            tvBrightnessVal?.text = if (bInt > 0) "+$bInt" else bInt.toString()

            sbSaturation?.progress = (cfg.saturation * 100f).roundToInt().coerceIn(0, 150)
            tvSaturationVal?.text = String.format(Locale.US, "%.2f", cfg.saturation)

            sbContrast?.progress = (cfg.contrast * 100f).roundToInt().coerceIn(0, 200)
            tvContrastVal?.text = String.format(Locale.US, "%.2f", cfg.contrast)

            sbHue?.progress = (cfg.hue.roundToInt() + 180).coerceIn(0, 360)
            tvHueVal?.text = cfg.hue.roundToInt().toString()

            sbRed?.progress = (cfg.red * 100f).roundToInt().coerceIn(0, 200)
            tvRedVal?.text = String.format(Locale.US, "%.2f", cfg.red)

            sbGreen?.progress = (cfg.green * 100f).roundToInt().coerceIn(0, 200)
            tvGreenVal?.text = String.format(Locale.US, "%.2f", cfg.green)

            sbBlue?.progress = (cfg.blue * 100f).roundToInt().coerceIn(0, 200)
            tvBlueVal?.text = String.format(Locale.US, "%.2f", cfg.blue)

            btnPresetClinical?.backgroundTintList =
                if (cfg.presetId == PRESET_CLINICAL_BRIGHT) activeTint else inactiveTint
            btnPresetExtraBright?.backgroundTintList =
                if (cfg.presetId == PRESET_EXTRA_BRIGHT_RS) activeTint else inactiveTint
            btnPresetNatural?.backgroundTintList =
                if (cfg.presetId == PRESET_NATURAL_BRIGHT) activeTint else inactiveTint
            btnPresetNeutral?.backgroundTintList =
                if (cfg.presetId == PRESET_NEUTRAL) activeTint else inactiveTint

            val label = presetDisplayName(cfg.presetId)
            if (isSameValues(cfg, savedDefaultSnapshot)) {
                tvStatus?.text = "✓ Default aktif: $label"
                tvStatus?.setTextColor(0xFF7EE2A8.toInt())
            } else {
                tvStatus?.text = "$label — klik Simpan Default agar permanen"
                tvStatus?.setTextColor(0xFFFFD580.toInt())
            }
        }

        fun applyPreset(preset: Config) {
            onConfigChanged(preset)
            syncUiFromConfig(preset)
        }

        syncUiFromConfig(getConfig())

        btnPresetClinical?.setOnClickListener { applyPreset(CLINICAL_BRIGHT_PRESET) }
        btnPresetExtraBright?.setOnClickListener { applyPreset(EXTRA_BRIGHT_RS_PRESET) }
        btnPresetNatural?.setOnClickListener { applyPreset(NATURAL_BRIGHT_PRESET) }
        btnPresetNeutral?.setOnClickListener { applyPreset(NEUTRAL_PRESET) }

        btnSaveDefault?.setOnClickListener {
            val current = getConfig()
            saveDeviceDefault(ctx, current)
            savedDefaultSnapshot = current
            syncUiFromConfig(current)
            Toast.makeText(
                ctx,
                "✅ Warna (${presetDisplayName(current.presetId)}) dikunci sebagai Default perangkat ini",
                Toast.LENGTH_SHORT
            ).show()
        }

        btnExportConfig?.setOnClickListener {
            val json = toJson(getConfig())
            val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText("Color Calibration Config", json))
            Toast.makeText(ctx, "Konfigurasi warna disalin ke clipboard", Toast.LENGTH_SHORT).show()
        }

        btnToggleAdvanced?.setOnClickListener {
            val willShow = layoutAdvanced?.visibility != View.VISIBLE
            layoutAdvanced?.visibility = if (willShow) View.VISIBLE else View.GONE
            btnToggleAdvanced.text = if (willShow) {
                "Sembunyikan Lanjutan ▴"
            } else {
                "Lanjutan (Hue & RGB) ▾"
            }
        }

        fun bindSeekBar(seekBar: SeekBar?, updater: (Config, Int) -> Config) {
            seekBar?.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val updated = updater(getConfig(), progress).copy(presetId = PRESET_CUSTOM)
                    onConfigChanged(updated)
                    syncUiFromConfig(updated)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        bindSeekBar(sbExposure) { cfg, p ->
            cfg.copy(exposure = (MIN_EXPOSURE + p / 100f).coerceIn(MIN_EXPOSURE, MAX_EXPOSURE))
        }
        bindSeekBar(sbBrightness) { cfg, p ->
            cfg.copy(brightness = (p - 100).toFloat())
        }
        bindSeekBar(sbSaturation) { cfg, p ->
            cfg.copy(saturation = p / 100f)
        }
        bindSeekBar(sbContrast) { cfg, p ->
            cfg.copy(contrast = p / 100f)
        }
        bindSeekBar(sbHue) { cfg, p ->
            cfg.copy(hue = (p - 180).toFloat())
        }
        bindSeekBar(sbRed) { cfg, p ->
            cfg.copy(red = p / 100f)
        }
        bindSeekBar(sbGreen) { cfg, p ->
            cfg.copy(green = p / 100f)
        }
        bindSeekBar(sbBlue) { cfg, p ->
            cfg.copy(blue = p / 100f)
        }

        btnHideDebug?.setOnClickListener {
            svDebugPanel.visibility = View.GONE
            onDiagVisibilityChanged?.invoke(false)
        }

        btnToggleDebug?.setOnClickListener {
            val show = svDebugPanel.visibility != View.VISIBLE
            if (show) syncUiFromConfig(getConfig())
            svDebugPanel.visibility = if (show) View.VISIBLE else View.GONE
            onDiagVisibilityChanged?.invoke(show)
        }
    }
}
