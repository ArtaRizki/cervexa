package com.idn.kmed.cervexa.video

import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import com.idn.kmed.cervexa.R
import com.idn.kmed.cervexa.live.VideoFragmentMobile
import com.idn.kmed.cervexa.live.VideoFragmentTv
import com.idn.kmed.cervexa.utils.DeviceTypeDetector

class VideoActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_video)

        DeviceTypeDetector.logDeviceInfo(this)
        val isTvDevice = DeviceTypeDetector.isTvDevice(this)
        val effectiveEngine = DeviceTypeDetector.getEffectiveStreamEngine(this)
        val useLibVlcEngine = DeviceTypeDetector.shouldUseLibVlcEngine(this)

        Log.d(
            TAG,
            "Device Type: ${if (isTvDevice) "TV/STB" else "Smartphone/Tablet"}, effectiveEngine=$effectiveEngine"
        )

        // ── Ambil semua extra dari Intent ──────────────────────────────────
        val sessionDirPath = intent.getStringExtra("sessionDirPath")
        val patientNama = intent.getStringExtra("patient_nama")
        val patientNik = intent.getStringExtra("patient_nik")
        val patientRs = intent.getStringExtra("patient_rs")
        val patientNrm = intent.getStringExtra("patient_nrm")
        val patientDobUtc = intent.getLongExtra("patient_dob_utc", -1L)

        // FIX: teruskan patient_id dari server ke fragment agar sesi bisa dibuat via API
        val serverPatientId = intent.getIntExtra("patient_id", -1)

        // ── Bundle ke Fragment ─────────────────────────────────────────────
        val bundle = Bundle().apply {
            putString("sessionDirPath", sessionDirPath)
            putString("patient_nama", patientNama)
            putString("patient_nik", patientNik)
            putString("patient_rs", patientRs)
            putString("patient_nrm", patientNrm)
            putLong("patient_dob_utc", patientDobUtc)
            putInt("patient_id", serverPatientId)   // ← BARU: ID dari server
        }

        // ── Pilih fragment berdasarkan engine streaming (TV / Stand TV -> LibVLC, HP -> IjkPlayer) ──
        val fragment: Fragment = if (useLibVlcEngine) {
            Log.i(TAG, "Loading VideoFragmentTv (LibVLC Engine)")
            VideoFragmentTv().apply { arguments = bundle }
        } else {
            Log.i(TAG, "Loading VideoFragmentMobile (IjkPlayer Engine)")
            VideoFragmentMobile().apply { arguments = bundle }
        }

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.fragment_container, fragment)
                .commit()
        }
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent?): Boolean {
        if (ev != null && handleMouseBackEvent(ev)) return true
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (ev != null && handleMouseBackEvent(ev)) return true
        return super.dispatchTouchEvent(ev)
    }

    private var lastMouseBackAtMs: Long = 0L

    private fun handleMouseBackEvent(ev: MotionEvent): Boolean {
        val isBackButtonPress = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && ev.actionMasked == MotionEvent.ACTION_BUTTON_PRESS) {
            ev.actionButton == MotionEvent.BUTTON_SECONDARY || ev.actionButton == MotionEvent.BUTTON_BACK
        } else if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            (ev.buttonState and (MotionEvent.BUTTON_SECONDARY or MotionEvent.BUTTON_BACK)) != 0
        } else {
            false
        }
        if (isBackButtonPress) {
            val now = SystemClock.uptimeMillis()
            if (now - lastMouseBackAtMs >= 250L) {
                lastMouseBackAtMs = now
                onBackPressedDispatcher.onBackPressed()
            }
            return true
        }
        return false
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) {
            val cm = getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            runCatching { cm?.bindProcessToNetwork(null) }
        }
    }

    companion object {
        private const val TAG = "VideoActivity"
    }
}