package com.idn.kmed.cervexa.settings

import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.idn.kmed.cervexa.R

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.View
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Toast
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.idn.kmed.cervexa.utils.CameraStreamDiagnostics
import com.idn.kmed.cervexa.utils.DeviceTypeDetector
import com.idn.kmed.cervexa.utils.PrintBridgeClient
import com.idn.kmed.cervexa.utils.StorageUtils
import kotlinx.coroutines.launch

class SettingsActivity : AppCompatActivity() {

    private lateinit var swHw: MaterialSwitch
    private lateinit var swAppTimestamp: MaterialSwitch
    private lateinit var rowStreamEngine: LinearLayout
    private lateinit var tvStreamEngineVal: TextView
    private lateinit var rowStreamProfile: LinearLayout
    private lateinit var tvStreamProfileVal: TextView
    private lateinit var dividerStreamProfile: View
    private lateinit var rowCameraDiag: LinearLayout
    private lateinit var tvCameraDiagStatus: TextView
    private lateinit var pbCameraDiag: ProgressBar
    private var isCameraDiagRunning: Boolean = false
    private lateinit var tvRotVal: TextView
    private lateinit var rowRot: LinearLayout
    private var rot: Int = 0

    // Print Bridge UI
    private lateinit var swBridge: MaterialSwitch
    private lateinit var layoutBridgeConfig: LinearLayout
    private lateinit var etBridgeHost: TextInputEditText
    private lateinit var btnTestBridge: MaterialButton
    private lateinit var pbTestingBridge: ProgressBar
    private lateinit var tvBridgeStatus: TextView

    private val prefs by lazy {
        getSharedPreferences(getString(R.string.pref_application), MODE_PRIVATE)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        // Bersihkan process network binding lama agar tidak terkunci di network kamera MS2
        val cm = getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        runCatching { cm?.bindProcessToNetwork(null) }

        // Toolbar
        val top = findViewById<MaterialToolbar>(R.id.topAppBar)
        top.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        swHw = findViewById(R.id.switchHwDecoder)
        rowStreamEngine = findViewById(R.id.rowStreamEngine)
        tvStreamEngineVal = findViewById(R.id.tvStreamEngineValue)
        tvRotVal = findViewById(R.id.tvRotationValue)
        rowRot = findViewById(R.id.rowRotation)

        tvStreamEngineVal.text = DeviceTypeDetector.getStreamEngineSummary(this)
        rowStreamEngine.setOnClickListener { showStreamEnginePicker() }

        rowStreamProfile = findViewById(R.id.rowStreamProfile)
        tvStreamProfileVal = findViewById(R.id.tvStreamProfileValue)
        dividerStreamProfile = findViewById(R.id.dividerStreamProfile)
        if (DeviceTypeDetector.isTvDevice(this)) {
            rowStreamProfile.visibility = View.GONE
            dividerStreamProfile.visibility = View.GONE
        } else {
            tvStreamProfileVal.text = DeviceTypeDetector.getStreamProfileSummary(this)
            rowStreamProfile.setOnClickListener { showStreamProfilePicker() }
        }

        rowCameraDiag = findViewById(R.id.rowCameraDiag)
        tvCameraDiagStatus = findViewById(R.id.tvCameraDiagStatus)
        pbCameraDiag = findViewById(R.id.pbCameraDiag)
        rowCameraDiag.setOnClickListener { runCameraStreamDiagnostics() }

        // Load nilai awal Hardware & Rotasi
        val useHw = DeviceTypeDetector.isHwDecoderEnabled(this)
        rot = prefs.getInt(KEY_CAMERA_ROTATION_DEG, 0)
        swHw.isChecked = useHw
        tvRotVal.text = "${rot}°"

        // Simpan saat di-toggle
        swHw.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(KEY_USE_HW_DECODER, checked).apply()
        }

        // Pilih rotasi (0/90/180/270)
        rowRot.setOnClickListener { showRotationPicker(rot) }

        // Toggle Timestamp Aplikasi (Default ON)
        swAppTimestamp = findViewById(R.id.switchAppTimestamp)
        swAppTimestamp.isChecked = StorageUtils.isAppTimestampEnabled(this)
        swAppTimestamp.setOnCheckedChangeListener { _, checked ->
            StorageUtils.setAppTimestampEnabled(this, checked)
        }

        // Setup Print Bridge UI
        setupPrintBridgeSection()
    }

    private fun setupPrintBridgeSection() {
        swBridge = findViewById(R.id.switchPrintBridge)
        layoutBridgeConfig = findViewById(R.id.layoutBridgeConfig)
        etBridgeHost = findViewById(R.id.etBridgeHost)
        btnTestBridge = findViewById(R.id.btnTestBridge)
        pbTestingBridge = findViewById(R.id.pbTestingBridge)
        tvBridgeStatus = findViewById(R.id.tvBridgeStatus)

        val isBridgeEnabled = PrintBridgeClient.isBridgeEnabled(this)
        val savedHost = PrintBridgeClient.getBridgeHost(this)

        swBridge.isChecked = isBridgeEnabled
        layoutBridgeConfig.visibility = if (isBridgeEnabled) View.VISIBLE else View.GONE
        etBridgeHost.setText(savedHost)

        swBridge.setOnCheckedChangeListener { _, checked ->
            PrintBridgeClient.setBridgeEnabled(this, checked)
            layoutBridgeConfig.visibility = if (checked) View.VISIBLE else View.GONE
        }

        etBridgeHost.doAfterTextChanged { s ->
            val hostStr = s?.toString()?.trim().orEmpty()
            PrintBridgeClient.setBridgeHost(this, hostStr)
            tvBridgeStatus.text = ""
        }

        btnTestBridge.setOnClickListener {
            val inputHost = etBridgeHost.text?.toString()?.trim().orEmpty()
            if (inputHost.isEmpty()) {
                Toast.makeText(this, "Masukkan alamat IP Print Bridge terlebih dahulu", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            PrintBridgeClient.setBridgeHost(this, inputHost)
            btnTestBridge.isEnabled = false
            pbTestingBridge.visibility = View.VISIBLE
            tvBridgeStatus.text = "Menghubungi Print Bridge..."
            tvBridgeStatus.setTextColor(Color.parseColor("#6B7280"))

            lifecycleScope.launch {
                val result = PrintBridgeClient.checkStatus(this@SettingsActivity, inputHost)
                val transport = PrintBridgeClient.getActiveTransportName(this@SettingsActivity)
                pbTestingBridge.visibility = View.GONE
                btnTestBridge.isEnabled = true

                result.onSuccess { status ->
                    if (status.isReady) {
                        tvBridgeStatus.text = "✓ Terhubung [$transport]: ${status.defaultPrinter}"
                        tvBridgeStatus.setTextColor(Color.parseColor("#10B981"))
                    } else {
                        tvBridgeStatus.text = "⚠️ Terhubung [$transport], status printer belum siap"
                        tvBridgeStatus.setTextColor(Color.parseColor("#F59E0B"))
                    }
                }.onFailure { err ->
                    val extra = if (err.message?.contains("ENONET", ignoreCase = true) == true) " (Pastikan Wi-Fi atau kabel LAN terhubung)" else ""
                    tvBridgeStatus.text = "✕ Gagal [$transport]: ${err.localizedMessage ?: err.message}$extra"
                    tvBridgeStatus.setTextColor(Color.parseColor("#EF4444"))
                }
            }
        }
    }

    private fun showStreamEnginePicker() {
        val options = arrayOf(
            "Otomatis (Rekomendasi)",
            "RTSP Direct (UDP Anti-Pecah)",
            "IjkPlayer (Ultra Low-Latency UDP)",
            "LibVLC (Ultra Low-Latency UDP)",
            "RTSP Direct (Ultra Low-Latency TCP)",
            "IjkPlayer (Stabil TCP)",
            "LibVLC (Smart TV & STB TCP)"
        )
        val values = arrayOf(
            DeviceTypeDetector.ENGINE_AUTO,
            DeviceTypeDetector.ENGINE_RTSP_DIRECT_UDP,
            DeviceTypeDetector.ENGINE_IJK_UDP,
            DeviceTypeDetector.ENGINE_LIBVLC_UDP,
            DeviceTypeDetector.ENGINE_RTSP_DIRECT,
            DeviceTypeDetector.ENGINE_IJK,
            DeviceTypeDetector.ENGINE_LIBVLC
        )
        val current = prefs.getString(DeviceTypeDetector.KEY_STREAM_ENGINE, DeviceTypeDetector.ENGINE_AUTO)
            ?: DeviceTypeDetector.ENGINE_AUTO
        val checked = values.indexOf(current).coerceAtLeast(0)

        val engineDialog = MaterialAlertDialogBuilder(this, R.style.MyAlertDialogTheme)
            .setTitle("Pilih Engine Streaming Video")
            .setSingleChoiceItems(options, checked) { dialog, which ->
                prefs.edit().putString(DeviceTypeDetector.KEY_STREAM_ENGINE, values[which]).apply()
                tvStreamEngineVal.text = DeviceTypeDetector.getStreamEngineSummary(this)
                dialog.dismiss()
            }
            .setNegativeButton("Batal", null)
            .create()
        engineDialog.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_custom)
        engineDialog.show()
    }

    private fun showStreamProfilePicker() {
        val options = arrayOf(
            "Video-Only SD Anti-Loss — /264_rt/XXX.sd (Rekomendasi)",
            "Video-Only HD — /264_rt/XXX.hd (Tajam, butuh Wi-Fi sepi)",
            "Standar HD + Audio — /264_pcm_rt/XXX.hd"
        )
        val values = arrayOf(
            DeviceTypeDetector.STREAM_PROFILE_VIDEO_SD,
            DeviceTypeDetector.STREAM_PROFILE_VIDEO_HD,
            DeviceTypeDetector.STREAM_PROFILE_PCM_HD
        )
        val current = DeviceTypeDetector.getStreamProfile(this)
        val checked = values.indexOf(current).coerceAtLeast(0)

        val profileDialog = MaterialAlertDialogBuilder(this, R.style.MyAlertDialogTheme)
            .setTitle("Pilih Profil Stream Kamera")
            .setSingleChoiceItems(options, checked) { dialog, which ->
                prefs.edit().putString(DeviceTypeDetector.KEY_STREAM_PROFILE, values[which]).apply()
                tvStreamProfileVal.text = DeviceTypeDetector.getStreamProfileSummary(this)
                dialog.dismiss()
            }
            .setNegativeButton("Batal", null)
            .create()
        profileDialog.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_custom)
        profileDialog.show()
    }

    private fun runCameraStreamDiagnostics() {
        if (isCameraDiagRunning) return
        isCameraDiagRunning = true
        rowCameraDiag.isEnabled = false
        pbCameraDiag.visibility = View.VISIBLE
        tvCameraDiagStatus.text = "Memulai diagnostik kamera..."
        tvCameraDiagStatus.setTextColor(Color.parseColor("#2563EB"))

        lifecycleScope.launch {
            val report = runCatching {
                CameraStreamDiagnostics.runFullDiagnostics(this@SettingsActivity) { stepMsg ->
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            tvCameraDiagStatus.text = stepMsg
                        }
                    }
                }
            }.getOrElse { err ->
                "Diagnostik gagal: ${err.message ?: err.javaClass.simpleName}"
            }

            isCameraDiagRunning = false
            if (isFinishing || isDestroyed) return@launch
            rowCameraDiag.isEnabled = true
            pbCameraDiag.visibility = View.GONE
            tvCameraDiagStatus.text = "Diagnostik selesai — ketuk untuk jalankan ulang."
            tvCameraDiagStatus.setTextColor(Color.parseColor("#10B981"))

            showCameraDiagReportDialog(report)
        }
    }

    private fun showCameraDiagReportDialog(report: String) {
        val density = resources.displayMetrics.density
        val padH = (16 * density).toInt()
        val padV = (12 * density).toInt()
        val tv = TextView(this).apply {
            text = report
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#111827"))
            setTextIsSelectable(true)
            setPadding(padH, padV, padH, padV)
        }
        val scroll = ScrollView(this).apply {
            addView(tv)
        }
        val dialog = MaterialAlertDialogBuilder(this, R.style.MyAlertDialogTheme)
            .setTitle("Hasil Diagnostik Kamera MS2")
            .setView(scroll)
            .setPositiveButton("Salin Laporan") { _, _ ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                clipboard?.setPrimaryClip(ClipData.newPlainText("Cervexa Camera Diagnostics", report))
                Toast.makeText(this, "Laporan disalin — tinggal tempel di WhatsApp", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("Tutup", null)
            .create()
        dialog.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_custom)
        dialog.show()
    }

    private fun showRotationPicker(current: Int) {
        val options = arrayOf("0°", "90°", "180°", "270°")
        val values = intArrayOf(0, 90, 180, 270)
        val checked = values.indexOf(current).coerceAtLeast(0)

        val rotateDialog = MaterialAlertDialogBuilder(this, R.style.MyAlertDialogTheme)
            .setTitle("Pilih Rotasi Kamera")
            .setSingleChoiceItems(options, checked) { dialog, which ->
                val v = values[which]
                prefs.edit().putInt(KEY_CAMERA_ROTATION_DEG, v).apply()
                rot = v
                tvRotVal.text = "${v}°"
                dialog.dismiss()
            }
            .setNegativeButton("Batal", null)
            .create()
        rotateDialog.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_custom)
        rotateDialog.show()
    }

    companion object {
        const val KEY_USE_HW_DECODER = "use_hw_decoder"
        const val KEY_CAMERA_ROTATION_DEG = "camera_rotation_deg"
        const val KEY_SHOW_APP_TIMESTAMP = StorageUtils.KEY_SHOW_APP_TIMESTAMP
    }
}