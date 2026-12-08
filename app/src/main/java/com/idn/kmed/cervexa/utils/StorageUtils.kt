package com.idn.kmed.cervexa.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Environment
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.idn.kmed.cervexa.R
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.*

object StorageUtils {

    const val KEY_SHOW_APP_TIMESTAMP = "show_app_timestamp"

    private val tzJakarta = TimeZone.getTimeZone("Asia/Jakarta")
    private val overlayTimestampFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.US)
    }

    fun isAppTimestampEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(
            context.getString(R.string.pref_application),
            Context.MODE_PRIVATE
        )
        return prefs.getBoolean(KEY_SHOW_APP_TIMESTAMP, false)
    }

    fun setAppTimestampEnabled(context: Context, enabled: Boolean) {
        val prefs = context.getSharedPreferences(
            context.getString(R.string.pref_application),
            Context.MODE_PRIVATE
        )
        prefs.edit().putBoolean(KEY_SHOW_APP_TIMESTAMP, enabled).apply()
    }

    fun formatOverlayTimestamp(millis: Long = System.currentTimeMillis()): String {
        val fmt = overlayTimestampFmt.get() ?: SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.US)
        fmt.timeZone = TimeZone.getDefault()
        return fmt.format(Date(millis))
    }

    /** Menggambar baris watermark RS/NRM (kiri-bawah) dan timestamp aplikasi opsional (kanan-bawah) transparan. */
    fun drawOverlayWatermarkRow(
        canvas: Canvas,
        frameWidth: Int,
        frameHeight: Int,
        leftText: String,
        paintFill: Paint,
        paintStroke: Paint,
        showRightTimestamp: Boolean,
        rightText: String = if (showRightTimestamp) formatOverlayTimestamp() else "",
        maxLeftRatio: Float = 0.55f,
        maskRightCameraStamp: Boolean = false,
        maskWidthRatio: Float = DeviceTypeDetector.SD_STAMP_MASK_WIDTH_RATIO,
        maskHeightRatio: Float = DeviceTypeDetector.SD_STAMP_MASK_HEIGHT_RATIO
    ) {
        val sideMargin = (frameWidth * 0.008f).coerceAtLeast(6f)
        val bottomMargin = (frameHeight * 0.012f).coerceAtLeast(8f)
        val baselineY = frameHeight - bottomMargin

        var maxLeftW = (frameWidth * maxLeftRatio.coerceIn(0.25f, 0.80f) - sideMargin).coerceAtLeast(0f)
        if (maskRightCameraStamp) {
            val maskLeft = (frameWidth * (1f - maskWidthRatio.coerceIn(0.25f, 0.65f))).coerceAtLeast(sideMargin)
            val maskHeight = maxOf(
                frameHeight * maskHeightRatio.coerceIn(0.05f, 0.16f),
                paintFill.textSize + bottomMargin * 2f
            )
            val maskTop = (frameHeight - maskHeight).coerceAtLeast(0f)
            val maskPaint = Paint().apply {
                color = Color.BLACK
                style = Paint.Style.FILL
            }
            canvas.drawRect(maskLeft, maskTop, frameWidth.toFloat(), frameHeight.toFloat(), maskPaint)
            maxLeftW = minOf(maxLeftW, (maskLeft - sideMargin * 2f).coerceAtLeast(0f))
        }
        if ((showRightTimestamp || maskRightCameraStamp) && rightText.isNotBlank()) {
            val tsW = paintFill.measureText(rightText)
            val tsX = (frameWidth - sideMargin - tsW).coerceAtLeast(sideMargin)
            canvas.drawText(rightText, tsX, baselineY, paintStroke)
            canvas.drawText(rightText, tsX, baselineY, paintFill)
            maxLeftW = minOf(maxLeftW, (tsX - sideMargin * 2f).coerceAtLeast(0f))
        }

        val infoDraw = if (paintFill.measureText(leftText) > maxLeftW && maxLeftW > 0f) {
            TextUtils.ellipsize(leftText, TextPaint(paintFill), maxLeftW, TextUtils.TruncateAt.END).toString()
        } else {
            leftText
        }
        canvas.drawText(infoDraw, sideMargin, baselineY, paintStroke)
        canvas.drawText(infoDraw, sideMargin, baselineY, paintFill)
    }

    /**
     * Menyelaraskan posisi, ukuran font, visibilitas, serta penutup opsional timestamp bawaan kamera SD
     * pada pasangan overlay Live (kiri: RS/NRM, kanan: jam aplikasi).
     */
    fun applyLiveOverlayLayout(
        tvInfo: TextView,
        tvClock: TextView,
        containerW: Int,
        containerH: Int,
        videoW: Int,
        videoH: Int,
        fontScale: Float,
        minFontPx: Float,
        maxFontPx: Float,
        showClock: Boolean,
        maskRightCameraStamp: Boolean
    ) {
        val videoLeftOffset = ((containerW - videoW) / 2f).coerceAtLeast(0f)
        val videoBottomOffset = ((containerH - videoH) / 2f).coerceAtLeast(0f)
        val liveFontPx = (videoH * fontScale).coerceIn(minFontPx, maxFontPx)
        val maxLeftRatio = if (maskRightCameraStamp) DeviceTypeDetector.SD_WATERMARK_MAX_LEFT_RATIO else 0.55f

        tvInfo.translationX = videoLeftOffset
        tvInfo.translationY = -videoBottomOffset
        tvInfo.maxWidth = (videoW * maxLeftRatio).toInt()
        tvInfo.setTextSize(TypedValue.COMPLEX_UNIT_PX, liveFontPx)

        tvClock.translationX = -videoLeftOffset
        tvClock.translationY = -videoBottomOffset
        tvClock.setTextSize(TypedValue.COMPLEX_UNIT_PX, liveFontPx)

        if (maskRightCameraStamp) {
            tvClock.setBackgroundColor(Color.BLACK)
            val targetW = kotlin.math.ceil(videoW * DeviceTypeDetector.SD_STAMP_MASK_WIDTH_RATIO).toInt()
            val minTextBoxH = kotlin.math.ceil(liveFontPx * 1.45f).toInt() + tvClock.paddingTop + tvClock.paddingBottom
            val targetH = kotlin.math.ceil(videoH * DeviceTypeDetector.SD_STAMP_MASK_HEIGHT_RATIO)
                .toInt()
                .coerceAtLeast(minTextBoxH)
            val lp = tvClock.layoutParams
            if (lp.width != targetW || lp.height != targetH) {
                lp.width = targetW
                lp.height = targetH
                tvClock.layoutParams = lp
            }
        } else {
            tvClock.setBackgroundColor(Color.TRANSPARENT)
            val targetW = kotlin.math.ceil(tvClock.paint.measureText("8888/88/88 88:88:88")).toInt() +
                tvClock.paddingStart + tvClock.paddingEnd + 20
            val lp = tvClock.layoutParams
            if (lp.width != targetW || lp.height != ViewGroup.LayoutParams.WRAP_CONTENT) {
                lp.width = targetW
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                tvClock.layoutParams = lp
            }
        }

        if (showClock && tvClock.text.toString().startsWith("0000")) {
            tvClock.text = formatOverlayTimestamp()
        }
        tvClock.visibility = if (showClock) View.VISIBLE else View.GONE
    }

    /** Folder tanggal harian: yyyy-MM-dd (WIB). */
    fun todayDateFolderWIB(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale("id", "ID")).apply { timeZone = tzJakarta }
        return sdf.format(Date())
    }

    /** Base: /Android/data/<pkg>/files/Pictures/Scans/ */
    fun getBaseScanDir(context: Context): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES)
        return File(base, "Scans").apply { if (!exists()) mkdirs() }
    }

    /** Pastikan folder sesi (tanggal/pasien) ada. */
    fun ensureSessionDir(context: Context, dateFolder: String, patientFolder: String): File {
        val dateDir = File(getBaseScanDir(context), dateFolder).apply { if (!exists()) mkdirs() }
        return File(dateDir, patientFolder).apply { if (!exists()) mkdirs() }
    }

    /** Simpan bitmap JPEG ke sessionDir dengan nama result_<ts>.jpg (WIB). */
    fun saveJpeg(sessionDir: File, bitmap: Bitmap, quality: Int = 100): File {
        val out = File(sessionDir, "result_${timestampWIB()}.jpg")
        FileOutputStream(out).use { fos ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, fos)
            fos.flush()
        }
        return out
    }

    /** Tulis metadata sesi sebagai JSON kecil. */
    fun writeSessionMetadata(sessionDir: File, json: String) {
        File(sessionDir, "session.json").writeText(json)
    }

    /** Timestamp untuk nama file: yyyyMMdd_HHmmss (WIB). */
    fun timestampWIB(): String {
        val sdf = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply { timeZone = tzJakarta }
        return sdf.format(Date())
    }

    fun ensureChildDir(parent: File, name: String): File =
        File(parent, name).apply { if (!exists()) mkdirs() }

    fun saveJpegWithPrefix(targetDir: File, bitmap: Bitmap, prefix: String = "img", quality: Int = 100): File {
        val out = File(targetDir, "${prefix}_${timestampWIB()}.jpg")
        FileOutputStream(out).use { fos ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, fos)
            fos.flush()
        }
        return out
    }
}