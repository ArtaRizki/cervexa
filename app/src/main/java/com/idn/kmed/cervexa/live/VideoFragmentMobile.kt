package com.idn.kmed.cervexa.live

import android.annotation.SuppressLint
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Context.MODE_PRIVATE
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiInfo
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.*
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.OnBackPressedCallback
import androidx.constraintlayout.widget.ConstraintSet
import androidx.core.content.ContextCompat
import androidx.core.graphics.toColorInt
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.idn.kmed.cervexa.record.RealtimeBitmapEncoder
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.idn.kmed.cervexa.home.HomeActivity
import com.idn.kmed.cervexa.R
import com.idn.kmed.cervexa.settings.SettingsActivity.Companion.KEY_CAMERA_ROTATION_DEG
import com.idn.kmed.cervexa.settings.SettingsActivity.Companion.KEY_USE_HW_DECODER
import com.idn.kmed.cervexa.databinding.FragmentVideoMobileBinding
import com.idn.kmed.cervexa.utils.*
import com.idn.kmed.cervexa.utils.PdfReportHelper
import com.idn.kmed.cervexa.utils.PrintHelper
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import org.json.JSONObject
import com.alexvas.rtsp.codec.VideoDecodeThread
import com.alexvas.rtsp.codec.VideoDecoderSurfaceThread
import com.alexvas.rtsp.widget.RtspProcessor
import com.alexvas.rtsp.widget.RtspStatusListener
import com.limelight.binding.video.MediaCodecHelper
import tv.danmaku.ijk.media.player.IjkMediaPlayer
import tv.danmaku.ijk.media.player.IMediaPlayer
import java.io.File
import java.text.SimpleDateFormat
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * VideoFragmentMobile — OPTIMIZED
 *
 * Fix overlay text: ukuran font + padding + background box diskalakan berdasarkan ukuran frame.
 */
class VideoFragmentMobile : Fragment() {

    private lateinit var binding: FragmentVideoMobileBinding
    private lateinit var liveViewModel: LiveViewModel
 


    // ==== IjkMediaPlayer & RTSP Direct (Ultra Low-Latency MediaCodec) ====
    private var ijkPlayer: IjkMediaPlayer? = null
    private var rtspProcessor: RtspProcessor? = null
    private var useRtspDirectEngine: Boolean = false
    private var useRtspDirectUdpTransport: Boolean = false
    private var useIjkUdpTransport: Boolean = false
    private var rtspDirectFallbackUsed: Boolean = false
    private var rtspDirectFailCount: Int = 0
    private var tvStreamDiag: TextView? = null
    private var diagJob: Job? = null
    private var videoSurface: android.view.Surface? = null
    private var textureView: android.view.TextureView? = null
    private var ivVideoImageResolution = Pair(0, 0)
    private var baseScaleVlc = 1f
    private var baseTxVlc = 0f
    private var baseTyVlc = 0f
    private var panTxVlc = 0f
    private var panTyVlc = 0f

    private var clockJob: Job? = null
    private var liveFrameJob: Job? = null
    private var liveResyncJob: Job? = null
    private var preStartCtpJob: Job? = null
    private var liveStreamStartMs: Long = 0L
    @Volatile
    private var lastVideoFrameAtMs: Long = 0L
    @Volatile
    private var lastSilentRefreshAtMs: Long = 0L
    @Volatile
    private var isCurrentStreamSdAnamorphic: Boolean = false
    @Volatile
    private var cameraOsdHiddenByCtp: Boolean = false
    private var ctpOsdAttemptedInSession: Boolean = false
    private var bluetoothWarnedInSession: Boolean = false
    private var lastSnapshotMs: Long = 0L  // Catat waktu capture terakhir

    // ==== Session / Storage ====
    private var sessionDir: File? = null
    private var patientNama: String = ""
    private var patientNik: String = ""
    private var patientRs: String = ""
    private var patientNrm: String = ""
    private var patientDobUtc: Long = -1L
    private var patientAge: Int = 0
    private var snapshotsDir: File? = null
    private var videosDir: File? = null
    private var isMetadataSaved = false
    private var serverPatientId: Int = -1

    private val apiDelegate by lazy {
        VideoApiDelegate(
            context = requireContext(),
            scope = lifecycleScope,
            onError = { msg ->
                view?.let {
                    com.google.android.material.snackbar.Snackbar
                        .make(it, msg, com.google.android.material.snackbar.Snackbar.LENGTH_SHORT)
                        .show()
                }
            }
        )
    }

    // ==== Encode / Flags ====
    private lateinit var recorder: RealtimeBitmapEncoder
    private val ss = AtomicBoolean(false)
    private val record = AtomicBoolean(false)
    private var videoOutputFile: File? = null
    private var lastFrameSize = Pair(0, 0)
    private var selectionMode = false

    private lateinit var thumbsAdapter: ThumbAdapter
    private var allMediaItems: List<MediaItem> = emptyList()

    private var recordStartElapsedMs = 0L
    private val hudHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private val formattedDate by lazy {
        SimpleDateFormat("yyyy/MM/dd", Locale.getDefault()).format(Date())
    }

    private var currentScale = 1f
    private val minScale = 1f
    private val maxScale = 5f
    private var focusX = 0f
    private var focusY = 0f

    private val prefs by lazy {
        requireContext().getSharedPreferences(getString(R.string.pref_application), MODE_PRIVATE)
    }

    private lateinit var scaleDetector: ScaleGestureDetector
    private lateinit var gestureDetector: GestureDetector

    // =====================================================================
    // Paint di-cache di class level
    // =====================================================================
    private val paintTextStroke = Paint().apply {
        color = Color.BLACK
        isAntiAlias = true
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val paintText = Paint().apply {
        color = Color.WHITE // Putih dengan stroke hitam agar terbaca di objek putih maupun gelap
        // textSize JANGAN hardcode (akan diskalakan berdasarkan frame)
        isAntiAlias = true
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
        style = Paint.Style.FILL
    }
    private val paintBox = Paint().apply {
        color = Color.BLACK
        alpha = 255
        style = Paint.Style.FILL
    }
    private val paintDateBg = Paint().apply {
        color = Color.BLACK
        alpha = 255
        style = Paint.Style.FILL
    }
    private val paintDateText = Paint().apply {
        color = Color.WHITE  // Putih agar kontras di background hitam
        isAntiAlias = true
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }

    // === Overlay scaling cache ===
    private var lastOverlayTargetHeight: Int = -1
    private var lastOverlayTextSizePx: Float = -1f
    private var enteredLandscapeManually: Boolean = false

    private fun isLandscape(): Boolean =
        resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    // =====================================================================
    // LIFECYCLE
    // =====================================================================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enteredLandscapeManually =
            savedInstanceState?.getBoolean(STATE_ENTERED_LANDSCAPE_MANUALLY, false) ?: false

        arguments?.let { args ->
            patientNama = args.getString("patient_nama").orEmpty()
            patientNik = args.getString("patient_nik").orEmpty()
            patientRs = args.getString("patient_rs").orEmpty()
            patientNrm = args.getString("patient_nrm").orEmpty()
            patientDobUtc = args.getLong("patient_dob_utc", -1L)
            patientAge = PatientUtils.calculateAge(patientDobUtc)
            serverPatientId = args.getInt("patient_id", -1)
            sessionDir =
                args.getString("sessionDirPath")?.takeIf { it.isNotBlank() }?.let { File(it) }
        }
        // apiDelegate.createSession(serverPatientId, patientRs) // DIHAPUS - Seperti Commit 1665902

        if (sessionDir == null) {
            val dateFolder = StorageUtils.todayDateFolderWIB()
            val patientFolder = if (patientNik.isNotBlank())
                "${patientNik}_${patientNama.replace(" ", "_")}"
            else "Patient_Unknown_${System.currentTimeMillis()}"
            sessionDir = StorageUtils.ensureSessionDir(requireContext(), dateFolder, patientFolder)
        }

        sessionDir?.let { parent ->
            snapshotsDir = StorageUtils.ensureChildDir(parent, "Snapshots")
            videosDir = StorageUtils.ensureChildDir(parent, "Video")
        }
        loadSavedColorCalibration(requireContext())
        showAppTimestamp = StorageUtils.isAppTimestampEnabled(requireContext())
        useRtspDirectEngine = DeviceTypeDetector.shouldUseRtspDirectEngine(requireContext())
        useRtspDirectUdpTransport = DeviceTypeDetector.shouldUseRtspDirectUdpTransport(requireContext())
        useIjkUdpTransport = DeviceTypeDetector.shouldUseIjkUdpTransport(requireContext())
        if (useRtspDirectEngine) {
            runCatching { MediaCodecHelper.initialize(requireContext().applicationContext, "") }
        }
    }

    override fun onDestroyView() {
        if (allMediaItems.isNotEmpty() && !isMetadataSaved) saveSessionMetadata()

        clockJob?.cancel()
        clockJob = null
        diagJob?.cancel()
        diagJob = null
        tvStreamDiag = null
        liveFrameJob?.cancel()
        liveFrameJob = null
        liveResyncJob?.cancel()
        liveResyncJob = null

        if (record.get()) stopVideoRecording()
        stopVlcStream()
        hudHandler.removeCallbacks(hudTick)
        super.onDestroyView()
    }

    @Volatile
    private var showAppTimestamp: Boolean = true

    override fun onResume() {
        super.onResume()
        toggleSystemUI()
        liveViewModel.loadParams(requireContext())

        if (!isStreamRunning()) startVlcStream()
        startOverlayClock()
        startStreamDiagUpdater()
    }

    override fun onPause() {
        super.onPause()
        diagJob?.cancel()
        diagJob = null
        if (record.get()) stopVideoRecording()
        hudHandler.removeCallbacks(hudTick)
        binding.recordHud.visibility = View.GONE

        liveViewModel.saveParams(requireContext())
        stopVlcStream()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        binding.tvOverlayInfo.text = overlayInfoText()
        toggleSystemUI()
        // Re-apply layout setelah orientasi berubah
        textureView?.post { applyIjkLayout() }
        if (clockJob?.isActive != true) startOverlayClock()
        
        // Debug panel logic
        val btnToggleDebug = binding.root.findViewById<android.view.View>(R.id.btnToggleDebug)
        val svDebugPanel = binding.root.findViewById<android.view.View>(R.id.svDebugPanel)
        if (newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            btnToggleDebug?.visibility = View.VISIBLE
        } else {
            btnToggleDebug?.visibility = View.GONE
            svDebugPanel?.visibility = View.GONE
        }
    }

    // =====================================================================
    // UI INFLATION
    // =====================================================================

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        liveViewModel = ViewModelProvider(this)[LiveViewModel::class.java]
        binding = FragmentVideoMobileBinding.inflate(inflater, container, false)



        // Ambil TextureView dari layout & terapkan brightness GPU tanpa delay
        textureView = binding.root.findViewById<android.view.TextureView>(R.id.textureView)?.also { tv ->
            applyHardwareBrightness(tv)
            tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: android.graphics.SurfaceTexture, w: Int, h: Int) {
                    if (isAdded && isResumed && !isStreamRunning()) {
                        tv.postDelayed({
                            if (isAdded && isResumed && !isStreamRunning()) startVlcStream()
                        }, 100)
                    }
                }
                override fun onSurfaceTextureSizeChanged(st: android.graphics.SurfaceTexture, w: Int, h: Int) {}
                override fun onSurfaceTextureDestroyed(st: android.graphics.SurfaceTexture) = false
                override fun onSurfaceTextureUpdated(st: android.graphics.SurfaceTexture) {
                    lastVideoFrameAtMs = android.os.SystemClock.elapsedRealtime()
                }
            }
        }

        // Re-center TextureView setiap kali ukuran videoContainer berubah (misal setelah system bar landscape hilang)
        binding.videoContainer.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val newW = right - left
            val newH = bottom - top
            val oldW = oldRight - oldLeft
            val oldH = oldBottom - oldTop
            if ((newW != oldW || newH != oldH) && newW > 0 && newH > 0) {
                binding.videoContainer.post {
                    if (isAdded && view != null && ivVideoImageResolution.first > 0 && ivVideoImageResolution.second > 0) {
                        applyIjkLayout()
                    }
                }
            }
        }

        setupGestureDetectors()
        setupButtons()
        setupThumbs()
        setupDebugPanel()

        binding.tvMediaTgl?.text = formattedDate
        binding.tvOverlayInfo.text = overlayInfoText()
        refreshThumbs()

        return binding.root
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_ENTERED_LANDSCAPE_MANUALLY, enteredLandscapeManually)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        requireActivity().onBackPressedDispatcher.addCallback(
            viewLifecycleOwner,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    handleBackNavigation()
                }
            })
        startOverlayClock()
    }

    private fun handleBackNavigation() {
        val isTv = DeviceTypeDetector.isTvDevice(requireContext())
        if (DeviceTypeDetector.shouldReturnToPortraitOnBack(isTv, isLandscape(), enteredLandscapeManually)) {
            enteredLandscapeManually = false
            requireActivity().requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            return
        }
        if ((isTv || isLandscape()) && allMediaItems.isNotEmpty()) {
            showSaveConfirmDialog()
        } else {
            showExitConfirmDialog()
        }
    }

    private fun setupGestureDetectors() {
        scaleDetector = ScaleGestureDetector(
            requireContext(),
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(d: ScaleGestureDetector): Boolean {
                    currentScale = (currentScale * d.scaleFactor).coerceIn(minScale, maxScale)
                    focusX = d.focusX; focusY = d.focusY; applyZoomAndPan(); return true
                }
            })
        gestureDetector = GestureDetector(
            requireContext(),
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    currentScale = if (currentScale > 1.01f) 1f else 2f
                    focusX = e.x; focusY = e.y; applyZoomAndPan(); return true
                }

                override fun onScroll(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    dX: Float,
                    dY: Float
                ): Boolean {
                    if (currentScale > 1.01f) {
                        panTxVlc -= dX; panTyVlc -= dY
                        applyZoomAndPan()
                    }; return true
                }
            })

        val touch = View.OnTouchListener { _, ev ->
            scaleDetector.onTouchEvent(ev); gestureDetector.onTouchEvent(ev); true
        }
        binding.videoContainer.setOnTouchListener(touch)
        binding.vShutterImage.setOnTouchListener(touch)
    }

    private fun setupButtons() {
        binding.bnStartStopImage?.setOnClickListener {
            if (isStreamRunning()) stopVlcStream()
            else startVlcStream()
        }
        binding.btnEnterLandscape?.setOnClickListener {
            enteredLandscapeManually = true
            requireActivity().requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
        binding.btnSnapshot.setOnClickListener { onSnapshotClicked() }
        binding.btnRecordVideo.setOnClickListener {
            if (record.get()) stopVideoRecording() else startVideoRecording()
        }
        binding.btnBackLite?.setOnClickListener {
            handleBackNavigation()
        }
        binding.btnSimpanCase.setOnClickListener { showSaveConfirmDialog() }
        binding.topAppBar.setNavigationOnClickListener { showExitConfirmDialog() }
    }

    private fun setupThumbs() {
        binding.rvThumbs.apply {
            layoutManager = androidx.recyclerview.widget.GridLayoutManager(requireContext(), 4)
            thumbsAdapter = ThumbAdapter { _, position ->
                val paths = ArrayList(allMediaItems.map { it.file.absolutePath })
                val types = ArrayList(allMediaItems.map { it.type.name })
                startActivity(
                    Intent(
                        requireContext(),
                        com.idn.kmed.cervexa.gallery.MediaPagerActivity::class.java
                    ).apply {
                        putStringArrayListExtra("paths", paths)
                        putStringArrayListExtra("types", types)
                        putExtra("index", position)
                        putExtra("patient_nama", patientNama)
                        putExtra("patient_name", patientNama)
                        putExtra("patient_nik", patientNik)
                        putExtra("patient_rs", patientRs)
                        putExtra("patient_nrm", patientNrm)
                        putExtra("patient_dob_utc", patientDobUtc)
                        putExtra("session_dir", sessionDir?.absolutePath)
                    })
            }
            thumbsAdapter.selectionListener = object : ThumbAdapter.SelectionListener {
                override fun onSelectionChanged(count: Int) {
                    if (selectionMode) binding.topAppBar.title = "$count dipilih"
                }
            }
            thumbsAdapter.onStartSelectionRequested = { if (!selectionMode) enterSelectionMode() }
            adapter = thumbsAdapter
        }
        binding.topAppBar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_info_pasien -> {
                    showPatientInfoBottomSheet(); true
                }

                R.id.action_pilih -> {
                    enterSelectionMode(); true
                }

                else -> false
            }
        }
    }

    // =====================================================================
    // IJK STREAM  (zero-latency: nobuffer, tcp, framedrop)
    // =====================================================================

    private val ijkEventListener = IMediaPlayer.OnInfoListener { _, what, _ ->
        when (what) {
            IMediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START -> activity?.runOnUiThread {
                if (!isAdded) return@runOnUiThread
                binding.pbLoadingImage.visibility = View.GONE
                binding.vShutterImage.animate().alpha(0f).setDuration(250).withEndAction {
                    binding.vShutterImage.visibility = View.GONE
                    binding.vShutterImage.alpha = 1f
                }.start()
                binding.tvStatusImage?.text = "Connected"
                setKeepScreenOn(true)
            }
        }
        true
    }

    /**
     * Memastikan proses aplikasi ter-bind ke Wi-Fi kamera sebelum membuka socket RTSP.
     * Mencegah traffic RTSP bocor ke paket data seluler (4G/LTE) saat rotasi layar.
     */
    private fun ensureCameraNetworkBound() {
        val ctx = context ?: return
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val camNet = com.idn.kmed.cervexa.utils.WifiMonitor.findCameraWifiNetwork(ctx) ?: return
        if (Build.VERSION.SDK_INT >= 23) {
            if (cm.boundNetworkForProcess != camNet) {
                Log.i(TAG, "[Network] Re-binding process to camera Wi-Fi: $camNet")
                com.idn.kmed.cervexa.utils.WifiMonitor.ensureBoundToCameraNetwork(ctx, camNet)
            }
        } else {
            @Suppress("DEPRECATION")
            runCatching { ConnectivityManager.setProcessDefaultNetwork(camNet) }
        }
    }

    private fun isStreamRunning(): Boolean =
        ijkPlayer?.isPlaying == true || rtspProcessor?.isStarted() == true

    private fun startVlcStream() {
        if (ijkPlayer != null || rtspProcessor != null || preStartCtpJob?.isActive == true) return
        ensureCameraNetworkBound()
        val rawRtspUrl = liveViewModel.rtspRequest.value
        val rtspUrl = rawRtspUrl?.let { DeviceTypeDetector.resolveStreamUrlForDevice(requireContext(), it) }
        if (rtspUrl.isNullOrBlank()) {
            Toast.makeText(requireContext(), "❌ URL RTSP tidak valid", Toast.LENGTH_LONG).show()
            return
        }
        val tv = textureView ?: return
        com.idn.kmed.cervexa.utils.WifiMonitor.isLiveStreamActive = true
        com.idn.kmed.cervexa.utils.WifiMonitor.acquireLowLatencyWifiLock(requireContext())
        if (!bluetoothWarnedInSession && com.idn.kmed.cervexa.utils.WifiMonitor.isBluetoothEnabled(requireContext())) {
            bluetoothWarnedInSession = true
            com.google.android.material.snackbar.Snackbar.make(
                binding.root,
                "⚠️ Bluetooth aktif — matikan agar Wi-Fi kamera 2.4GHz tidak lag/pecah",
                com.google.android.material.snackbar.Snackbar.LENGTH_LONG
            ).setAction("Matikan") {
                runCatching { startActivity(android.content.Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)) }
            }.show()
        }
        binding.pbLoadingImage.visibility = View.VISIBLE
        binding.vShutterImage.visibility = View.VISIBLE

        val shouldTryCtpOsdHide = !ctpOsdAttemptedInSession &&
            !DeviceTypeDetector.isTvDevice(requireContext()) &&
            rtspUrl.contains(".sd", ignoreCase = true)
        if (shouldTryCtpOsdHide) {
            ctpOsdAttemptedInSession = true
            val ctx = requireContext().applicationContext
            preStartCtpJob = viewLifecycleOwner.lifecycleScope.launch {
                val hidden = withContext(Dispatchers.IO) {
                    val camNet = WifiMonitor.findCameraWifiNetwork(ctx)
                    CameraStreamDiagnostics.tryDisableCameraDateWatermarkOverCtp(camNet)
                }
                cameraOsdHiddenByCtp = hidden
                if (isAdded && isResumed && ijkPlayer == null && rtspProcessor == null) {
                    launchActiveStreamEngine(tv, rtspUrl)
                }
            }
            return
        }

        launchActiveStreamEngine(tv, rtspUrl)
    }

    private fun launchActiveStreamEngine(tv: android.view.TextureView, rtspUrl: String) {
        if (useRtspDirectEngine) {
            startRtspDirectStream(tv, rtspUrl)
            return
        }

        runCatching {
            val user = liveViewModel.rtspUsername.value.orEmpty()
            val pass = liveViewModel.rtspPassword.value.orEmpty()
            val finalUrl = if (user.isNotEmpty() && !rtspUrl.contains("//$user"))
                rtspUrl.replace("rtsp://", "rtsp://$user:$pass@") else rtspUrl

            // === KONFIGURASI LOW-LATENCY & ANTI-SMEARING (RTSP UDP/TCP + 512KB BUFFER + DECODER TUNED) ===
            val useHw = DeviceTypeDetector.isHwDecoderEnabled(requireContext())
            val transportMode = if (useIjkUdpTransport) "udp" else "tcp"
            Log.i(TAG, "[IJK] Starting stream (transport=$transportMode, useHw=$useHw)")
            val player = IjkMediaPlayer().apply {
                IjkMediaPlayer.native_setLogLevel(IjkMediaPlayer.IJK_LOG_WARN)

                // ── FORMAT (FFmpeg demuxer) ──
                // Blokir track audio PCM mentah (264_pcm_rt) sejak RTSP SETUP agar bandwidth & TX queue Wi-Fi kamera fokus 100% untuk video
                setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "allowed_media_types", "video")
                setOption(
                    IjkMediaPlayer.OPT_CATEGORY_FORMAT,
                    "fflags",
                    if (useIjkUdpTransport) "nobuffer+discardcorrupt" else "nobuffer"
                )
                setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "flush_packets", 1L)
                // UDP = nol buffer kirim TCP kamera (ultra low-latency); TCP = stabil anti-loss
                setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "rtsp_transport", transportMode)
                if (useIjkUdpTransport) {
                    // 2 MB OS UDP socket receive buffer (0ms delay tambahan, cegah drop paket saat kamera digeser cepat)
                    setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "buffer_size", 2097152L)
                    // 15ms max_delay + reorder_queue_size=8 agar paket out-of-order Wi-Fi disusun tanpa sempat berhenti/menumpuk delay saat 1 paket hilang
                    setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "max_delay", 15000L)
                    setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "reorder_queue_size", 8L)
                    // Timeout socket I/O 5 detik (FFmpeg 3.4 wajib pakai stimeout & rw_timeout; JANGAN pakai 'timeout' karena memicu RTSP listen mode)
                    setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "stimeout", 5000000L)
                    setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "rw_timeout", 5000000L)
                } else {
                    setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "max_delay", 0L)
                    setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "stimeout", 5000000L)
                }
                // Deteksi header stream (SPS/PPS) cepat & stabil — analyzeduration dalam mikrodetik (100000us = 100ms)
                setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "probesize", 32768L)
                setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "analyzeduration", 100000L)

                // ── PLAYER (IjkPlayer internal) ──
                // Batas flush ketat (80ms UDP / 50ms TCP) dengan packet-buffering=0 agar tidak langsung delay setelah gangguan Wi-Fi singkat
                setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "max_cached_duration", if (useIjkUdpTransport) 80L else 50L)
                // 1 MB pada UDP / 512 KB pada TCP agar Keyframe H.264 besar saat kamera digeser cepat tidak terpotong
                setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "max_buffer_size", if (useIjkUdpTransport) 1048576L else 524288L)
                setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "packet-buffering", 0L)    // MATIKAN pre-buffering
                setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "infbuf", 1L)              // Drain aktif + trim via max_cached_duration
                // Pada UDP, framedrop=1 agar tidak membuang frame referensi H.264 (cegah gambar pecah)
                setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "framedrop", if (useIjkUdpTransport) 1L else 5L)
                setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "sync-av-start", 0L)
                setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "fast", 1L)
                // Matikan audio sepenuhnya (tidak ada audio di mikroskop)
                setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "an", 1L)
                setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "start-on-prepared", 1L)

                // ── CODEC (decoder) ──
                // Default HW decoder aktif di semua perangkat agar sanggup 30fps realtime tanpa penumpukan delay
                setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec", if (useHw) 1L else 0L)
                setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-auto-rotate", 1L)
                setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-handle-resolution-change", 1L)
                if (!useHw) {
                    setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC, "threads", "0")
                    setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC, "flags", "low_delay")
                }
                // Jangan skip deblocking/reference frame agar gambar jernih dan bebas korup
                setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC, "skip_loop_filter", 0L)
                setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC, "skip_frame", 0L) // AVDISCARD_DEFAULT

                // HAPUS vfilter brightness — terlalu berat di CPU, menambah 0.3-1 detik delay
                // Brightness bisa diatur di level TextureView (ColorMatrix) tanpa delay
            }

            // Attach ke TextureView yang sudah ada di layout XML
            val st = tv.surfaceTexture ?: run {
                Log.w(TAG, "SurfaceTexture belum tersedia, menunggu callback onSurfaceTextureAvailable...")
                return
            }
            val surface = android.view.Surface(st)
            videoSurface?.release()
            videoSurface = surface
            player.setSurface(surface)
            player.setOnInfoListener(ijkEventListener)
            player.setOnErrorListener { _, _, _ ->
                activity?.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    binding.tvStatusImage?.text = "Menghubungkan ulang..."
                    binding.pbLoadingImage.visibility = View.GONE
                    scheduleStreamRetry()
                }
                true
            }
            player.setOnCompletionListener {
                activity?.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    binding.tvStatusImage?.text = "Terputus — Menghubungkan ulang..."
                    binding.vShutterImage.apply { alpha = 1f; visibility = View.VISIBLE }
                    setKeepScreenOn(false)
                    scheduleStreamRetry()
                }
            }
            player.setOnVideoSizeChangedListener { _, w, h, sarNum, sarDen ->
                if (w > 0 && h > 0) {
                    ivVideoImageResolution = Pair(w, h)
                    tv.post { if (isAdded) applyIjkLayout(w, h, sarNum, sarDen) }
                }
            }

            player.dataSource = finalUrl
            player.prepareAsync()
            ijkPlayer = player
            liveStreamStartMs = android.os.SystemClock.elapsedRealtime()
            startLiveFrameGrabber()
            startLiveResyncWatchdog()
        }.onFailure {
            Log.e(TAG, "IJK start error", it)
            binding.pbLoadingImage.visibility = View.GONE
            Toast.makeText(requireContext(), "❌ Gagal konek: ${it.message}", Toast.LENGTH_SHORT).show()
            scheduleStreamRetry()
        }
    }

    /**
     * Engine RTSP Direct (Ultra Low-Latency TCP Interleaved -> MediaCodec langsung tanpa preroll/clock buffer).
     * Menyetel KEY_LOW_LATENCY + vdec-lowlatency (MediaTek) + SPS num_reorder_frames=0 agar delay <0.3 detik.
     * Jika gagal 3x berturut-turut pada kamera non-standar, otomatis fallback ke IjkPlayer (TCP).
     */
    private fun startRtspDirectStream(tv: android.view.TextureView, rtspUrl: String) {
        val st = tv.surfaceTexture ?: run {
            Log.w(TAG, "[RTSP-Direct] SurfaceTexture belum tersedia, menunggu callback onSurfaceTextureAvailable...")
            return
        }

        runCatching {
            val user = liveViewModel.rtspUsername.value.orEmpty()
            val pass = liveViewModel.rtspPassword.value.orEmpty()
            val useHw = DeviceTypeDetector.isHwDecoderEnabled(requireContext())
            val surface = android.view.Surface(st)
            videoSurface?.release()
            videoSurface = surface

            Log.i(TAG, "[RTSP-Direct] Starting direct MediaCodec stream (udp=$useRtspDirectUdpTransport, useHw=$useHw, url=$rtspUrl)")

            val processor = RtspProcessor { videoMimeType, videoRotation, videoFrameQueue, videoDecoderListener, videoDecoderType ->
                VideoDecoderSurfaceThread(
                    surface = surface,
                    mimeType = videoMimeType,
                    width = 1920,
                    height = 1080,
                    rotation = videoRotation,
                    videoFrameQueue = videoFrameQueue,
                    videoDecoderListener = videoDecoderListener,
                    videoDecoderType = videoDecoderType
                )
            }.apply {
                useUdpTransport = useRtspDirectUdpTransport
                videoDecoderType = if (useHw) {
                    VideoDecodeThread.DecoderType.HARDWARE
                } else {
                    VideoDecodeThread.DecoderType.SOFTWARE
                }
                // Matikan mutasi byte SPS mid-stream (menambah 5 byte 0x00 & mengubah header 0x67->0x27);
                // low-latency decoder sudah disetel aman lewat MediaFormat.KEY_LOW_LATENCY + vdec-lowlatency.
                experimentalUpdateSpsFrameWithLowLatencyParams = false
                statusListener = object : RtspStatusListener {
                    override fun onRtspStatusConnecting() {
                        activity?.runOnUiThread {
                            if (!isAdded) return@runOnUiThread
                            binding.tvStatusImage?.text = "Menghubungkan (Ultra Low-Latency)..."
                        }
                    }

                    override fun onRtspStatusConnected() {
                        rtspDirectFailCount = 0
                        Log.i(TAG, "[RTSP-Direct] Connected to RTSP stream")
                    }

                    override fun onRtspFirstFrameRendered() {
                        rtspDirectFailCount = 0
                        lastVideoFrameAtMs = android.os.SystemClock.elapsedRealtime()
                        activity?.runOnUiThread {
                            if (!isAdded) return@runOnUiThread
                            binding.pbLoadingImage.visibility = View.GONE
                            binding.vShutterImage.animate().alpha(0f).setDuration(180).withEndAction {
                                if (isAdded) {
                                    binding.vShutterImage.visibility = View.GONE
                                    binding.vShutterImage.alpha = 1f
                                }
                            }.start()
                            binding.tvStatusImage?.text = "Connected (RTSP Direct)"
                            setKeepScreenOn(true)
                        }
                    }

                    override fun onRtspFrameSizeChanged(width: Int, height: Int) {
                        if (width > 0 && height > 0) {
                            ivVideoImageResolution = Pair(width, height)
                            tv.post { if (isAdded) applyIjkLayout(width, height) }
                        }
                    }

                    override fun onRtspStatusDisconnected() {
                        activity?.runOnUiThread {
                            if (!isAdded || rtspProcessor == null) return@runOnUiThread
                            binding.tvStatusImage?.text = "Terputus — Menghubungkan ulang..."
                            binding.vShutterImage.apply { alpha = 1f; visibility = View.VISIBLE }
                            setKeepScreenOn(false)
                            scheduleStreamRetry()
                        }
                    }

                    override fun onRtspStatusFailedUnauthorized() {
                        onRtspStatusFailed("Unauthorized")
                    }

                    override fun onRtspStatusFailed(message: String?) {
                        Log.w(TAG, "[RTSP-Direct] Stream failed: $message (failCount=${rtspDirectFailCount + 1})")
                        activity?.runOnUiThread {
                            if (!isAdded || rtspProcessor == null) return@runOnUiThread
                            rtspDirectFailCount++
                            if (rtspDirectFailCount >= 3) {
                                Log.w(TAG, "[RTSP-Direct] 3x gagal, fallback otomatis ke IjkPlayer (udp=$useRtspDirectUdpTransport)")
                                useRtspDirectEngine = false
                                useIjkUdpTransport = useRtspDirectUdpTransport
                                rtspDirectFallbackUsed = true
                                binding.tvStatusImage?.text = "Beralih ke IjkPlayer..."
                            } else {
                                binding.tvStatusImage?.text = "Menghubungkan ulang..."
                            }
                            binding.pbLoadingImage.visibility = View.GONE
                            scheduleStreamRetry()
                        }
                    }
                }
            }

            processor.init(
                Uri.parse(rtspUrl),
                user.ifBlank { null },
                pass.ifBlank { null },
                "Cervexa/1.0"
            )
            rtspProcessor = processor
            liveStreamStartMs = android.os.SystemClock.elapsedRealtime()
            processor.start(requestVideo = true, requestAudio = false, requestApplication = false)
            startLiveFrameGrabber()
            startLiveResyncWatchdog()
        }.onFailure {
            Log.e(TAG, "[RTSP-Direct] Start error", it)
            rtspDirectFailCount++
            if (rtspDirectFailCount >= 3) {
                useRtspDirectEngine = false
                useIjkUdpTransport = useRtspDirectUdpTransport
                rtspDirectFallbackUsed = true
            }
            binding.pbLoadingImage.visibility = View.GONE
            scheduleStreamRetry()
        }
    }

    private var retryStreamJob: Job? = null

    private fun scheduleStreamRetry() {
        if (!isAdded || !isResumed || record.get()) return
        if (retryStreamJob?.isActive == true) return
        retryStreamJob = viewLifecycleOwner.lifecycleScope.launch {
            delay(1500L)
            if (!isAdded || !isResumed || record.get()) return@launch
            // Tunggu player lama benar-benar selesai stop & release sebelum membuka Surface/RTSP baru
            val (oldPlayer, oldRtsp, oldSurface) = detachPlayerForRelease()
            withContext(Dispatchers.IO) {
                runCatching {
                    oldRtsp?.stop()
                    oldRtsp?.stopDecoders()
                    oldPlayer?.setSurface(null)
                    oldPlayer?.stop()
                    oldPlayer?.release()
                    if (oldRtsp != null) Thread.sleep(100L)
                    oldSurface?.release()
                }
            }
            delay(250L)
            if (!isAdded || !isResumed || record.get()) return@launch
            context?.let { com.idn.kmed.cervexa.utils.WifiMonitor.verifyOrProbeCameraNetwork(it) }
            startVlcStream()
        }
    }

    private fun detachPlayerForRelease(): Triple<IjkMediaPlayer?, RtspProcessor?, android.view.Surface?> {
        liveResyncJob?.cancel()
        liveFrameJob?.cancel()
        isCurrentStreamSdAnamorphic = false
        cameraOsdHiddenByCtp = false
        ctpOsdAttemptedInSession = false
        val oldPlayer = ijkPlayer
        val oldRtsp = rtspProcessor
        val oldSurface = videoSurface
        ijkPlayer = null
        rtspProcessor = null
        oldRtsp?.statusListener = null
        videoSurface = null
        setKeepScreenOn(false)
        baseScaleVlc = 1f; baseTxVlc = 0f; baseTyVlc = 0f
        panTxVlc = 0f; panTyVlc = 0f; currentScale = 1f
        return Triple(oldPlayer, oldRtsp, oldSurface)
    }

    private fun releasePlayerOnly() {
        val (oldPlayer, oldRtsp, oldSurface) = detachPlayerForRelease()
        // Hancurkan player lama di background thread agar UI tidak macet (ANR/Freeze)
        Thread {
            runCatching {
                oldRtsp?.stop()
                oldRtsp?.stopDecoders()
                oldPlayer?.setSurface(null)
                oldPlayer?.stop()
                oldPlayer?.release()
                if (oldRtsp != null) Thread.sleep(100L)
                oldSurface?.release()
            }
        }.start()
    }

    private fun stopVlcStream() {
        com.idn.kmed.cervexa.utils.WifiMonitor.isLiveStreamActive = false
        com.idn.kmed.cervexa.utils.WifiMonitor.releaseLowLatencyWifiLock()
        preStartCtpJob?.cancel()
        preStartCtpJob = null
        retryStreamJob?.cancel()
        retryStreamJob = null
        releasePlayerOnly()
    }

    private var resyncJob: Job? = null

    /**
     * Resync halus: merestart player sekedip mata (300ms) untuk mereset delay 
     * yang menumpuk akibat beban CPU saat capture/record berlebihan.
     */
    private fun autoResyncStream() {
        if (!isAdded || ijkPlayer?.isPlaying != true) return
        activity?.runOnUiThread {
            Log.d(TAG, "[Auto-Resync] Restarting stream safely to flush CPU-induced delay")
            stopVlcStream()
            
            // Beri jeda 500ms (bukan 300ms) agar socket UDP RTSP server sempat ter-close
            binding.root.postDelayed({
                if (isAdded && ijkPlayer == null) startVlcStream()
            }, 500)
        }
    }

    /**
     * Jadwalkan resync 3 detik setelah user Selesai klik-klik capture.
     * Jika saat itu sedang merekam video, resync dibatalkan (karena akan merusak file video).
     */
    private fun scheduleAutoResync() {
        resyncJob?.cancel()
        resyncJob = viewLifecycleOwner.lifecycleScope.launch {
            delay(3000L)
            if (record.get() || !isAdded) return@launch
            autoResyncStream()
        }
    }

    /**
     * Silent Fast Refresh khusus RTSP Direct UDP:
     * Menyegarkan sesi RTSP di latar belakang TANPA layar hitam atau spinner agar kamera Elikliv MS2
     * langsung memancarkan IDR Keyframe baru (~0,5 detik) bila frame sempat terhenti.
     */
    private fun silentRefreshRtspDirectStream() {
        if (!isAdded || !isResumed || record.get() || !useRtspDirectEngine) return
        if (retryStreamJob?.isActive == true) return
        val tv = textureView ?: return
        val rtspUrl = liveViewModel.rtspRequest.value
            ?.let { DeviceTypeDetector.resolveStreamUrlForDevice(requireContext(), it) }
            ?: return
        retryStreamJob = viewLifecycleOwner.lifecycleScope.launch {
            liveResyncJob?.cancel()
            val oldRtsp = rtspProcessor
            val oldSurface = videoSurface
            rtspProcessor = null
            oldRtsp?.statusListener = null
            videoSurface = null
            withContext(Dispatchers.IO) {
                runCatching {
                    oldRtsp?.stop()
                    oldRtsp?.stopDecoders()
                    Thread.sleep(80L)
                    oldSurface?.release()
                }
            }
            if (!isAdded || !isResumed || record.get() || rtspProcessor != null) return@launch
            ensureCameraNetworkBound()
            startRtspDirectStream(tv, rtspUrl)
        }
    }

    /**
     * Watchdog frame & anti-drift untuk RTSP Direct maupun IjkPlayer:
     * 1. RTSP Direct UDP: pantau frame nyata di TextureView; jika > 2,8 detik terhenti, lakukan Silent Fast Refresh
     *    (tanpa layar hitam/spinner) untuk memicu IDR baru dari kamera, dan full retry jika > 6,5 detik.
     * 2. IjkPlayer UDP/TCP: jika > 4,5 detik tidak ada frame baru, otomatis reconnect cepat.
     * 3. Anti-drift playback speed (khusus IjkPlayer TCP): percepat sementara bila buffer menumpuk.
     */
    private fun startLiveResyncWatchdog() {
        liveResyncJob?.cancel()
        lastVideoFrameAtMs = android.os.SystemClock.elapsedRealtime()
        liveResyncJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Default) {
            var currentSpeed = 1.0f
            while (isActive) {
                delay(1000L)
                if (!isAdded || !isResumed) continue
                val now = android.os.SystemClock.elapsedRealtime()
                val elapsedSinceStart = now - liveStreamStartMs
                val staleMs = now - maxOf(lastVideoFrameAtMs, liveStreamStartMs)

                if (useRtspDirectEngine) {
                    if (useRtspDirectUdpTransport && elapsedSinceStart > 5000L && !record.get()) {
                        // Jaring pengaman bila soket UDP kamera diam > 3,5 detik (~3 GOP terlewat):
                        // lakukan Silent Fast Refresh tanpa layar hitam/spinner agar segera mendapat IDR baru.
                        if (staleMs > 3500L && (now - lastSilentRefreshAtMs) > 6500L) {
                            lastSilentRefreshAtMs = now
                            Log.w(TAG, "[RTSP-Direct-Watchdog] Frame tertahan ${staleMs}ms -> Silent Fast Refresh")
                            withContext(Dispatchers.Main) {
                                if (isAdded && isResumed) silentRefreshRtspDirectStream()
                            }
                            break
                        } else if (staleMs > 7000L) {
                            Log.w(TAG, "[RTSP-Direct-Watchdog] Tidak ada frame ${staleMs}ms -> full reconnect")
                            withContext(Dispatchers.Main) {
                                if (isAdded && isResumed) {
                                    binding.tvStatusImage?.text = "Menghubungkan ulang..."
                                    scheduleStreamRetry()
                                }
                            }
                            break
                        }
                    }
                    continue
                }

                // Deteksi stream berhenti / unconnection diam-diam pada IjkPlayer UDP/TCP
                if (elapsedSinceStart > 6000L && staleMs > 4500L && !record.get()) {
                    Log.w(TAG, "[Stale-Watchdog] Tidak ada frame baru selama ${staleMs}ms -> auto-reconnect")
                    withContext(Dispatchers.Main) {
                        if (isAdded && isResumed) {
                            binding.tvStatusImage?.text = "Menghubungkan ulang..."
                            scheduleStreamRetry()
                        }
                    }
                    break
                }

                // Speed catch-up hanya untuk IjkPlayer TCP (UDP tidak butuh manipulasi playback speed)
                if (!useIjkUdpTransport) {
                    val player = ijkPlayer ?: continue
                    if (!player.isPlaying) continue
                    val cachedMs = runCatching { player.videoCachedDuration }.getOrDefault(0L)
                    val targetSpeed = when {
                        cachedMs > 300L -> 1.25f
                        cachedMs > 120L -> 1.10f
                        else -> 1.0f
                    }
                    if (targetSpeed != currentSpeed) {
                        currentSpeed = targetSpeed
                        runCatching { player.setSpeed(targetSpeed) }
                        Log.d(TAG, "[Anti-Drift] cached=${cachedMs}ms -> speed=${targetSpeed}x")
                    }
                }
            }
        }
    }

    /**
     * Hitung ukuran TextureView agar video mengisi seluruh container (Center Crop).
     * Dipanggil saat onVideoSizeChanged dan setelah orientasi berubah.
     */
    private fun applyIjkLayout(
        videoW: Int = ivVideoImageResolution.first,
        videoH: Int = ivVideoImageResolution.second,
        sarNum: Int = 0,
        sarDen: Int = 0
    ) {
        val tv = textureView ?: return
        val container = binding.videoContainer
        val cW = container.width; val cH = container.height
        if (cW <= 0 || cH <= 0) {
            container.postDelayed({
                if (isAdded && view != null) applyIjkLayout(videoW, videoH, sarNum, sarDen)
            }, 100); return
        }
        if (videoW <= 0 || videoH <= 0) return

        val activeUrl = context?.let { ctx ->
            liveViewModel.rtspRequest.value?.let { DeviceTypeDetector.resolveStreamUrlForDevice(ctx, it) }
        }
        val vAspect = DeviceTypeDetector.resolveDisplayAspectRatio(videoW, videoH, sarNum, sarDen, activeUrl)
        val isSdStream = DeviceTypeDetector.isMs2AnamorphicSd(videoW, videoH, activeUrl)
        isCurrentStreamSdAnamorphic = isSdStream
        val cAspect = cW.toFloat() / cH.toFloat()
        
        val (finalW, finalH) = if (cAspect > vAspect) {
            // Container is wider than video, match height
            (cH * vAspect).toInt() to cH
        } else {
            // Container is taller than video, match width
            cW to (cW / vAspect).toInt()
        }

        container.clipChildren = true
        container.clipToPadding = true
        val renderH = if (isSdStream) {
            kotlin.math.ceil(finalH / (1f - DeviceTypeDetector.SD_STAMP_BOTTOM_CROP_RATIO)).toInt()
        } else {
            finalH
        }
        tv.layoutParams = android.widget.FrameLayout.LayoutParams(finalW, renderH).also {
            it.gravity = if (isSdStream) (android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL) else android.view.Gravity.CENTER
        }
        val shouldShowClock = showAppTimestamp || isSdStream
        StorageUtils.applyLiveOverlayLayout(
            tvInfo = binding.tvOverlayInfo,
            tvClock = binding.tvOverlayClock,
            containerW = cW,
            containerH = cH,
            videoW = finalW,
            videoH = finalH,
            fontScale = TEXT_SCALE,
            minFontPx = TEXT_MIN_PX,
            maxFontPx = 44f,
            showClock = shouldShowClock,
            maskRightCameraStamp = false
        )
        if (shouldShowClock && clockJob?.isActive != true) {
            startOverlayClock()
        }

        lastFrameSize = Pair(finalW, finalH)
        baseScaleVlc = 1f
        baseTxVlc = 0f; baseTyVlc = 0f; panTxVlc = 0f; panTyVlc = 0f
        if (currentScale <= 1.01f) { focusX = finalW / 2f; focusY = finalH / 2f }
        applyZoomAndPan()
    }


    private fun applyZoomAndPan() {
        val tv = textureView ?: return
        val scale = currentScale.coerceIn(minScale, maxScale)
        tv.pivotX = focusX; tv.pivotY = focusY
        tv.scaleX = baseScaleVlc * scale; tv.scaleY = baseScaleVlc * scale
        if (scale <= 1.01f) { panTxVlc = 0f; panTyVlc = 0f }
        tv.translationX = baseTxVlc + panTxVlc; tv.translationY = baseTyVlc + panTyVlc
    }

    // =====================================================================
    // RECORDING
    // =====================================================================

    private fun startVideoRecording() {
        var dir = videosDir
        if (dir == null || !dir.exists()) {
            sessionDir?.let {
                dir = StorageUtils.ensureChildDir(it, "Video").also { d -> videosDir = d }
            }
        }
        if (dir == null || !dir!!.exists()) {
            Toast.makeText(requireContext(), "❌ Gagal membuat direktori video", Toast.LENGTH_LONG)
                .show(); return
        }

        val activeUrl = context?.let { ctx ->
            liveViewModel.rtspRequest.value?.let { DeviceTypeDetector.resolveStreamUrlForDevice(ctx, it) }
        }
        val isAnamorphicSd = DeviceTypeDetector.isMs2AnamorphicSd(
            ivVideoImageResolution.first,
            ivVideoImageResolution.second,
            activeUrl
        )
        val width = if (isAnamorphicSd) 1280 else
            (ivVideoImageResolution.first.takeIf { it > 0 } ?: lastFrameSize.first.coerceAtLeast(640))
        val height = if (isAnamorphicSd) 720 else
            (ivVideoImageResolution.second.takeIf { it > 0 } ?: lastFrameSize.second.coerceAtLeast(360))
        val out = File(dir, "vid_${StorageUtils.timestampWIB()}.mp4")
        videoOutputFile = out

        runCatching {
            recorder = RealtimeBitmapEncoder(
                context = requireContext(),
                width = width,
                height = height,
                outputFile = out,
                frameRate = 15,
                bitRate = 1_500_000
            )
            recorder.start()
            record.set(true)
            recordStartElapsedMs = android.os.SystemClock.elapsedRealtime()

            binding.recordHud.visibility = View.VISIBLE
            binding.tvRecordTimer.text = "00:00:00"
            hudHandler.removeCallbacks(hudTick)
            hudHandler.post(hudTick)
            binding.btnRecordVideo.setImageResource(R.drawable.ic_btn_stop)
            Toast.makeText(requireContext(), "⏺️ MULAI MEREKAM", Toast.LENGTH_SHORT).show()
        }.onFailure {
            Log.e(TAG, "Recording ERROR", it); record.set(false)
            Toast.makeText(requireContext(), "❌ Gagal merekam: ${it.message}", Toast.LENGTH_LONG)
                .show()
        }
    }

    private fun startLiveFrameGrabber() {
        liveFrameJob?.cancel()
        liveFrameJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Default) {
            val frameIntervalNs = 1_000_000_000L / 15
            var nextFrameNs = System.nanoTime()
            var poolBitmap: Bitmap? = null

            try {
                while (isActive) {
                    val isRecording = record.get()
                    val isSnapshotRequested = ss.get()

                    if (!isRecording && !isSnapshotRequested) {
                        delay(100)
                        continue
                    }

                    val sourceBmp = withContext(Dispatchers.Main) {
                        if (!isAdded || textureView == null) return@withContext null
                        if (poolBitmap == null || poolBitmap!!.isRecycled) {
                            poolBitmap = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)
                        }
                        textureView?.getBitmap(poolBitmap!!)
                        poolBitmap
                    } ?: continue

                    // Prepare Overlay (text only, no AI)
                    val bmWithOverlay = processTextToBitmapSafe(sourceBmp)

                    // 3. Record Video
                    if (isRecording && ::recorder.isInitialized) {
                        runCatching {
                            recorder.submitBitmap(bmWithOverlay.copy(Bitmap.Config.ARGB_8888, false))
                        }.onFailure { Log.e(TAG, "submitBitmap error", it) }
                    }

                    if (isSnapshotRequested && ss.compareAndSet(true, false)) {
                        lastSnapshotMs = System.currentTimeMillis() // catat waktu capture
                        processSnapshot(bmWithOverlay)
                        // autoResync DIHAPUS — menyebabkan stream stuck
                    }

                    if (bmWithOverlay !== sourceBmp && !bmWithOverlay.isRecycled) {
                        bmWithOverlay.recycle()
                    }

                    val loopEndNs = System.nanoTime()
                    if (loopEndNs < nextFrameNs) {
                        val waitMs = (nextFrameNs - loopEndNs) / 1_000_000
                        if (waitMs > 0) delay(waitMs)
                    }
                    nextFrameNs += frameIntervalNs
                    // Cegah nextFrameNs tertinggal jauh yang menyebabkan loop berjalan tanpa delay
                    if (nextFrameNs < System.nanoTime()) nextFrameNs = System.nanoTime() + frameIntervalNs
                }
            } catch (e: Exception) {
                if (e !is CancellationException) Log.e(TAG, "Frame grabber error", e)
            } finally {
                poolBitmap?.recycle()
                poolBitmap = null
            }
        }
    }

    private fun stopVideoRecording() {
        if (!record.get()) return
        record.set(false)
        hudHandler.removeCallbacks(hudTick)
        binding.recordHud.visibility = View.GONE
        binding.btnRecordVideo.setImageResource(R.drawable.ic_video)

        runCatching { if (::recorder.isInitialized) recorder.stop() }
            .onFailure { Log.e(TAG, "Encoder stop error", it) }

        val file = videoOutputFile; videoOutputFile = null
        if (file != null && file.exists()) {
            if (!isMetadataSaved) saveSessionMetadata()
            Toast.makeText(requireContext(), "✅ VIDEO TERSIMPAN!", Toast.LENGTH_SHORT).show()
            binding.rvThumbs.postDelayed({ refreshThumbs() }, 300)
        } else {
            Toast.makeText(requireContext(), "⚠️ File video tidak ditemukan", Toast.LENGTH_SHORT)
                .show()
        }

        // autoResync DIHAPUS — menyebabkan stream stuck di perangkat lemah
    }

    // =====================================================================
    // SNAPSHOT
    // =====================================================================

    private fun onSnapshotClicked() {
        if (!isStreamRunning()) {
            Toast.makeText(requireContext(), "⚠️ Stream belum aktif", Toast.LENGTH_LONG)
                .show(); return
        }
        if (sessionDir == null) {
            Toast.makeText(requireContext(), "❌ Direktori sesi tidak tersedia", Toast.LENGTH_LONG)
                .show(); return
        }
        ss.set(true)
    }

    private fun processSnapshot(bmp: Bitmap) {
        var dir = snapshotsDir
        if (dir == null || !dir.exists()) {
            sessionDir?.let {
                dir = StorageUtils.ensureChildDir(it, "Snapshots").also { d -> snapshotsDir = d }
            }
        }
        if (dir == null || !dir!!.exists()) {
            activity?.runOnUiThread {
                val ctx = context ?: return@runOnUiThread
                if (!isAdded) return@runOnUiThread
                Toast.makeText(
                    ctx,
                    "❌ Gagal membuat direktori snapshot",
                    Toast.LENGTH_LONG
                ).show()
            }; return
        }
        runCatching { StorageUtils.saveJpegWithPrefix(dir!!, bmp, prefix = "ss") }
            .onSuccess {
                if (!isMetadataSaved) saveSessionMetadata()
                activity?.runOnUiThread {
                    val ctx = context ?: return@runOnUiThread
                    if (!isAdded || view == null) return@runOnUiThread
                    Toast.makeText(ctx, "📸 SNAPSHOT TERSIMPAN!", Toast.LENGTH_SHORT)
                        .show()
                    refreshThumbs()
                }
            }
            .onFailure { err ->
                activity?.runOnUiThread {
                    val ctx = context ?: return@runOnUiThread
                    if (!isAdded) return@runOnUiThread
                    Toast.makeText(
                        ctx,
                        "❌ Gagal simpan: ${err.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
    }

    // =====================================================================
    // FIX: overlay scaling berdasarkan ukuran frame
    // =====================================================================

    private fun ensureOverlayTextSize(frameHeight: Int) {
        if (frameHeight <= 0) return
        if (frameHeight == lastOverlayTargetHeight && lastOverlayTextSizePx > 0f) return

        val fontPx = (frameHeight * TEXT_SCALE).coerceIn(TEXT_MIN_PX, TEXT_MAX_PX)
        paintText.textSize = fontPx
        paintTextStroke.textSize = fontPx
        paintTextStroke.strokeWidth = (fontPx * 0.15f).coerceIn(3f, 8f)
        paintDateText.textSize = fontPx

        lastOverlayTargetHeight = frameHeight
        lastOverlayTextSizePx = fontPx
    }

    private fun overlayPadding(frameHeight: Int): Float {
        // padding ikut skala agar box tidak terlalu tebal di resolusi kecil
        return (frameHeight * PADDING_SCALE).coerceIn(PADDING_MIN_PX, PADDING_MAX_PX)
    }

    @Synchronized
    private fun processTextToBitmapSafe(src: Bitmap, aiProb: Float = -1f): Bitmap {
        if (src.isRecycled) return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        
        // Crop 4 pixel di atas untuk membuang garis biru artefak MS2; pada stream SD, crop juga 8.5% bawah
        // agar timestamp bawaan kamera yang besar keluar dari frame tanpa kotak hitam.
        val activeUrl = context?.let { ctx ->
            liveViewModel.rtspRequest.value?.let { DeviceTypeDetector.resolveStreamUrlForDevice(ctx, it) }
        }
        val isSdStream = isCurrentStreamSdAnamorphic || DeviceTypeDetector.isMs2AnamorphicSd(
            ivVideoImageResolution.first,
            ivVideoImageResolution.second,
            activeUrl
        )
        val cropTop = 4
        val cropBottom = if (isSdStream) (src.height * DeviceTypeDetector.SD_STAMP_BOTTOM_CROP_RATIO).toInt() else 0
        val safeSrc = if (src.height > cropTop + cropBottom + 16) {
            Bitmap.createBitmap(src, 0, cropTop, src.width, src.height - cropTop - cropBottom)
        } else src
        
        // Terapkan matriks kalibrasi warna yang sama dengan live preview (WYSIWYG); lewati filter jika netral
        val bitmap = Bitmap.createBitmap(safeSrc.width, safeSrc.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        if (isNeutralCalibration()) {
            canvas.drawBitmap(safeSrc, 0f, 0f, null)
        } else {
            val paintFilter = Paint().apply {
                colorFilter = ColorMatrixColorFilter(buildCalibrationColorMatrix())
                isAntiAlias = false
                isDither = false
            }
            canvas.drawBitmap(safeSrc, 0f, 0f, paintFilter)
        }

        if (safeSrc !== src && !safeSrc.isRecycled) {
            safeSrc.recycle()
        }

        ensureOverlayTextSize(bitmap.height)

        val info = if (patientNrm.isEmpty()) patientRs else "$patientRs/$patientNrm"
        StorageUtils.drawOverlayWatermarkRow(
            canvas = canvas,
            frameWidth = bitmap.width,
            frameHeight = bitmap.height,
            leftText = info,
            paintFill = paintText,
            paintStroke = paintTextStroke,
            showRightTimestamp = showAppTimestamp || isSdStream,
            maxLeftRatio = 0.55f,
            maskRightCameraStamp = false
        )

        // AI overlay is now handled by OverlayRenderer — no inline AI drawing here

        return bitmap
    }

    private fun ellipsizeToWidth(text: String, paint: Paint, maxWidth: Float): String {
        if (maxWidth <= 0f) return ""
        if (paint.measureText(text) <= maxWidth) return text
        val ell = "…"
        val ellW = paint.measureText(ell)
        var lo = 0
        var hi = text.length
        while (lo < hi) {
            val mid = (lo + hi) / 2
            val sub = text.substring(0, mid)
            val w = paint.measureText(sub) + ellW
            if (w <= maxWidth) lo = mid + 1 else hi = mid
        }
        val cut = (lo - 1).coerceAtLeast(0)
        return text.substring(0, cut) + ell
    }

    // =====================================================================
    // AI DETECTION OBSERVERS
    // =====================================================================

    /**
     * Observes AnalysisMode state to update the AI toggle button visual.
     * ON state: green background, green text/icon, "AI ON" label.
     * OFF state: gray background, gray text/icon, "AI OFF" label.
     */


    // =====================================================================
    // STATISTICS (REMOVED)
    // =====================================================================    // =====================================================================
    // SESSION METADATA
    // =====================================================================

    private fun saveSessionMetadata() {
        val dir = sessionDir ?: return
        if (isMetadataSaved) return
        runCatching {
            File(dir, "session.json").writeText(JSONObject().apply {
                put("nama", patientNama); put("nik", patientNik); put("nrm", patientNrm)
                put("rs", patientRs); put("dob_utc", patientDobUtc)
                put("saved_at", System.currentTimeMillis())
            }.toString(2))
            isMetadataSaved = true
        }.onFailure { Log.e(TAG, "session.json error", it) }
    }

    // =====================================================================
    // HELPERS
    // =====================================================================

    private fun overlayInfoText() =
        if (patientNrm.isEmpty()) patientRs else "$patientRs/$patientNrm"


    private fun setKeepScreenOn(enable: Boolean) {
        activity?.apply {
            if (enable) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun toggleSystemUI() {
        val window = requireActivity().window
        if (isLandscape()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            // Landscape: sembunyikan status bar + navigation bar (full immersive)
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
            androidx.core.view.WindowInsetsControllerCompat(window, window.decorView).let {
                it.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                it.systemBarsBehavior =
                    androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                }
            }
            // Portrait: tampilkan kembali status bar + navigation bar
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, true)
            androidx.core.view.WindowInsetsControllerCompat(window, window.decorView)
                .show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            val color = ContextCompat.getColor(requireContext(), R.color.colorButton)
            window.statusBarColor = color
        }
    }

    private fun startOverlayClock() {
        clockJob?.cancel()
        if (!isAdded || view == null) return
        val ctx = context ?: return
        val enabled = StorageUtils.isAppTimestampEnabled(ctx)
        showAppTimestamp = enabled
        val shouldShow = enabled || isCurrentStreamSdAnamorphic
        if (!shouldShow) {
            binding.tvOverlayClock.visibility = View.GONE
            return
        }
        binding.tvOverlayClock.text = StorageUtils.formatOverlayTimestamp()
        binding.tvOverlayClock.visibility = View.VISIBLE
        clockJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {
            while (isActive) {
                binding.tvOverlayClock.text = StorageUtils.formatOverlayTimestamp()
                delay(1000L)
            }
        }
    }

    /**
     * Strip diagnostik 1 baris di pojok kiri-atas videoContainer (tidak ikut terekam di snapshot/video)
     * agar hasil tes di lapangan langsung memperlihatkan Engine, Decoder, Queue/Cache, Resolusi, & Sinyal Wi-Fi.
     */
    private fun ensureStreamDiagView(): TextView {
        tvStreamDiag?.let { return it }
        val ctx = requireContext()
        val density = resources.displayMetrics.density
        val padH = (6 * density).toInt()
        val padV = (2 * density).toInt()
        val marginTop = (6 * density).toInt()
        val marginStart = ((if (isLandscape()) 96 else 6) * density).toInt()
        return TextView(ctx).apply {
            setTextColor(0xEEFFFFFF.toInt())
            setBackgroundColor(0x88000000.toInt())
            typeface = Typeface.MONOSPACE
            textSize = 10f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(padH, padV, padH, padV)
            elevation = 6f
            isClickable = false
            isFocusable = false
            visibility = View.GONE
            layoutParams = android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                setMargins(marginStart, marginTop, (6 * density).toInt(), 0)
            }
            binding.videoContainer.addView(this)
            tvStreamDiag = this
        }
    }

    private fun startStreamDiagUpdater() {
        diagJob?.cancel()
        if (!isAdded || view == null) return
        val diagView = ensureStreamDiagView()
        diagJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {
            while (isActive) {
                if (diagView.visibility != View.VISIBLE) {
                    delay(1000L)
                    continue
                }
                val ctx = context ?: break
                val res = if (ivVideoImageResolution.first > 0) {
                    "${ivVideoImageResolution.first}x${ivVideoImageResolution.second}"
                } else {
                    "..."
                }
                val wifi = WifiMonitor.getWifiLinkDiagnostic(ctx)
                val hwFlag = if (DeviceTypeDetector.isHwDecoderEnabled(ctx)) "HW" else "SW"
                val line = if (useRtspDirectEngine && rtspProcessor != null) {
                    val proc = rtspProcessor!!
                    val st = runCatching { proc.statistics }.getOrNull()
                    val codecShort = st?.videoDecoderName?.substringAfterLast('.')?.take(14) ?: hwFlag
                    val decType = if (st?.videoDecoderType == VideoDecodeThread.DecoderType.SOFTWARE) "SW" else "HW"
                    val decMs = st?.videoDecoderLatencyMsec?.takeIf { it >= 0 }?.let { "${it}ms" } ?: "-"
                    val proto = if (useRtspDirectUdpTransport) "UDP" else "TCP"
                    val udpExtra = if (useRtspDirectUdpTransport) " | Loss:${proc.udpDroppedPackets} Gate:${proc.udpSuppressedFrames}" else ""
                    "RTSP-Direct($proto) | $codecShort($decType) | Q:${proc.videoQueueSize}/${proc.videoQueueCapacity}$udpExtra | Dec:$decMs | $res | $wifi"
                } else {
                    val proto = if (useIjkUdpTransport) "UDP" else "TCP"
                    val fb = if (rtspDirectFallbackUsed) "[FB]" else ""
                    val cacheMs = runCatching { ijkPlayer?.videoCachedDuration ?: -1L }.getOrDefault(-1L)
                    val cacheStr = if (cacheMs >= 0L) "${cacheMs}ms" else "-"
                    "IJK($proto)$fb | $hwFlag | Cache:$cacheStr | $res | $wifi"
                }
                diagView.text = line
                delay(1000L)
            }
        }
    }

    private fun stopStreamAndExit() {
        stopVideoRecording()
        stopVlcStream()
        binding.vShutterImage.apply { alpha = 1f; visibility = View.VISIBLE }
        startActivity(Intent(requireContext(), HomeActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            putExtra("open_tab", "media")
        })
    }

    private val hudTick = object : Runnable {
        override fun run() {
            if (!record.get()) return
            val e = android.os.SystemClock.elapsedRealtime() - recordStartElapsedMs
            binding.tvRecordTimer.text = String.format(
                "%02d:%02d:%02d",
                e / 1000 / 3600, e / 1000 % 3600 / 60, e / 1000 % 60
            )
            hudHandler.postDelayed(this, 1000L)
        }
    }

    // =====================================================================
    // THUMBNAIL / MEDIA
    // =====================================================================

    private fun refreshThumbs() {
        val parent = sessionDir ?: return
        val imgs =
            File(parent, "Snapshots").listFiles { f -> f.isFile && f.extension.equals("jpg", true) }
                .orEmpty()
        val vids =
            File(parent, "Video").listFiles { f -> f.isFile && f.extension.equals("mp4", true) }
                .orEmpty()
        val merged = (imgs.map { MediaItem(it, MediaType.IMAGE) } +
                vids.map { MediaItem(it, MediaType.VIDEO) })
            .sortedByDescending { it.file.lastModified() }
        allMediaItems = merged
        val empty = merged.isEmpty()
        binding.tvEmptyThumbs?.visibility = if (empty) View.VISIBLE else View.GONE
        binding.tvImgNoMedia?.visibility = if (empty) View.VISIBLE else View.GONE
        binding.tvImgSubtitleNoMedia?.visibility = if (empty) View.VISIBLE else View.GONE
        binding.rvThumbs.visibility = if (empty) View.GONE else View.VISIBLE
        binding.tvMedia?.visibility = if (empty) View.GONE else View.VISIBLE
        binding.tvMediaTgl?.visibility = if (empty) View.GONE else View.VISIBLE
        binding.btnSimpanCase.visibility = if (empty) View.GONE else View.VISIBLE
        thumbsAdapter.submitList(merged)
    }

    private fun enterSelectionMode() {
        selectionMode = true
        binding.topAppBar.menu.clear()
        binding.topAppBar.inflateMenu(R.menu.menu_video_fragment_select)
        binding.topAppBar.title = "0 dipilih"
        binding.topAppBar.setOnMenuItemClickListener { mi ->
            when (mi.itemId) {
                R.id.action_delete_selected -> confirmDeleteSelected()
                R.id.action_done_select -> exitSelectionMode()
            }; true
        }
        thumbsAdapter.setSelectionMode(true)
    }

    private fun confirmDeleteSelected() {
        val files = thumbsAdapter.getSelectedItems()
        if (files.isEmpty()) {
            Toast.makeText(requireContext(), "Belum ada yang dipilih", Toast.LENGTH_SHORT)
                .show(); return
        }
        MaterialAlertDialogBuilder(requireContext(), R.style.MyAlertDialogTheme)
            .setTitle("Hapus ${files.size} item?")
            .setMessage("Tindakan ini tidak dapat dibatalkan.")
            .setPositiveButton("Hapus") { _, _ -> deleteFiles(files) }
            .setNegativeButton("Batal", null).show()
    }

    private fun deleteFiles(files: List<File>) {
        var ok = 0
        var fail = 0
        val deleted = mutableListOf<String>()
        files.forEach { f ->
            if (runCatching { f.delete() }.isSuccess) {
                ok++; deleted.add(f.absolutePath)
            } else fail++
        }
        if (deleted.isNotEmpty()) android.media.MediaScannerConnection.scanFile(
            requireContext(),
            deleted.toTypedArray(),
            null,
            null
        )
        refreshThumbs(); exitSelectionMode()
        Toast.makeText(requireContext(), "Hapus: $ok sukses, $fail gagal", Toast.LENGTH_SHORT)
            .show()
    }

    private fun exitSelectionMode() {
        selectionMode = false
        binding.topAppBar.menu.clear()
        binding.topAppBar.inflateMenu(R.menu.menu_video_fragment)
        binding.topAppBar.title = "Cervexa Colposcope"
        binding.topAppBar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_info_pasien -> {
                    showPatientInfoBottomSheet(); true
                }

                R.id.action_pilih -> {
                    enterSelectionMode(); true
                }

                else -> false
            }
        }
        thumbsAdapter.setSelectionMode(false)
    }

    // =====================================================================
    // DIALOGS
    // =====================================================================

    private fun showExitConfirmDialog() {
        MaterialAlertDialogBuilder(requireContext(), R.style.MyAlertDialogTheme)
            .setTitle("Selesaikan Sesi?")
            .setMessage("Apakah Anda yakin ingin keluar dan menyelesaikan sesi sekarang?")
            .setPositiveButton("Selesai") { _, _ -> stopStreamAndExit() }
            .setNegativeButton("Batal", null).create()
            .also { it.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_custom); it.show() }
    }

    private fun showSaveConfirmDialog() {
        MaterialAlertDialogBuilder(requireContext(), R.style.MyAlertDialogTheme)
            .setTitle("Konfirmasi")
            .setMessage("Pastikan pekerjaan telah selesai, sebelum menyimpan media")
            .setNegativeButton("Kembali", null)
            .setPositiveButton("Simpan") { _, _ ->
                showSavingProgressAndExecute()
            }.create()
            .also { it.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_custom); it.show() }
    }

    private fun showSavingProgressAndExecute() {
        val pv = layoutInflater.inflate(R.layout.dialog_progress_saving, null)
        val pd = MaterialAlertDialogBuilder(requireContext(), R.style.MyAlertDialogTheme)
            .setView(pv).setCancelable(false).create()
        pd.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_custom); pd.show()
        val bar = pv.findViewById<LinearProgressIndicator>(R.id.progress)
            .also { it.isIndeterminate = false; it.max = 100 }
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {
            repeat(10) { bar.setProgressCompat((it + 1) * 10, true); delay(50) }
            withContext(Dispatchers.IO) { delay(500); saveSessionMetadata() }
            if (selectionMode) {
                val keep = thumbsAdapter.getSelectedItems().toSet()
                thumbsAdapter.currentList.map { it.file }.filterNot { keep.contains(it) }
                    .forEach { runCatching { it.delete() } }
            }
            pd.dismiss()
            if (selectionMode) {
                exitSelectionMode(); refreshThumbs()
            }
            showSaveSuccessDialog()
        }
    }

    private fun showSaveSuccessDialog() {
        val v = layoutInflater.inflate(R.layout.dialog_save_success, null)
        val d = MaterialAlertDialogBuilder(requireContext(), R.style.MyAlertDialogTheme)
            .setView(v).setCancelable(true).create()
        d.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_custom); d.show()
        v.findViewById<TextView>(R.id.tvAction)?.apply {
            isClickable = true
            requestFocus()
            setOnClickListener {
                d.dismiss()
                stopStreamAndExit()
            }
        }
    }

    private fun showPatientInfoBottomSheet() {
        val dialog = BottomSheetDialog(requireContext())
        dialog.setContentView(layoutInflater.inflate(R.layout.bs_patient_info, null))
        dialog.findViewById<ImageButton>(R.id.btnClose)?.setOnClickListener { dialog.dismiss() }
        val sdf = SimpleDateFormat("d MMMM yyyy, HH:mm", Locale("id", "ID")).apply {
            timeZone = TimeZone.getTimeZone("Asia/Jakarta")
        }
        dialog.findViewById<TextView>(R.id.tvTanggal)?.text = sdf.format(Date())
        val namaSafe = patientNama.ifBlank { "-" }
        dialog.findViewById<TextView>(R.id.tvNama)?.text =
            if (patientAge > 0) "$namaSafe ($patientRs)" else namaSafe
        dialog.findViewById<TextView>(R.id.tvNik)?.text = patientNik.ifBlank { "-" }
        dialog.findViewById<TextView>(R.id.tvDob)?.text =
            if (patientDobUtc > 0L) SimpleDateFormat("dd/MM/yyyy", Locale("id", "ID")).format(
                Date(patientDobUtc)
            ) else "-"
        dialog.findViewById<TextView>(R.id.tvNrm)?.text =
            patientNrm.ifBlank { "Tidak ada nomor rekam medis" }
        dialog.show()
    }

    // =====================================================================
    // PINCH ZOOM (extension pada View)
    // =====================================================================

    private fun View.enablePinchZoom(minSc: Float = 1f, maxSc: Float = 3.5f) {
        var scale = 1f
        val sd = ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(d: ScaleGestureDetector): Boolean {
                    val ns = (scale * d.scaleFactor).coerceIn(minSc, maxSc)
                    pivotX = d.focusX; pivotY = d.focusY
                    scaleX = ns; scaleY = ns; scale = ns; return true
                }
            })
        val td = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                animate().scaleX(1f).scaleY(1f).translationX(0f).translationY(0f).setDuration(150)
                    .start()
                scale = 1f; return true
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                dx: Float,
                dy: Float
            ): Boolean {
                if (scale > 1f) {
                    translationX -= dx; translationY -= dy
                    val mX = width * (scale - 1f) / 2f
                    val mY = height * (scale - 1f) / 2f
                    translationX = translationX.coerceIn(-mX, mX)
                    translationY = translationY.coerceIn(-mY, mY)
                }
                return scale > 1f
            }
        })
        setOnTouchListener { _, ev ->
            sd.onTouchEvent(ev); td.onTouchEvent(ev); sd.isInProgress || scale > 1f
        }
    }

    private var currentBrightness = 0f
    private var currentContrast = 1.00f
    private var currentSaturation = 1.00f
    private var currentRed = 1.00f
    private var currentGreen = 1.00f
    private var currentBlue = 1.00f
    private var currentHue = 0f

    private fun isNeutralCalibration(
        brightnessOffset: Float = currentBrightness,
        contrast: Float = currentContrast,
        saturation: Float = currentSaturation,
        redBoost: Float = currentRed,
        greenBoost: Float = currentGreen,
        blueBoost: Float = currentBlue,
        hueOffset: Float = currentHue
    ): Boolean = brightnessOffset == 0f && contrast == 1.0f && saturation == 1.0f &&
        redBoost == 1.0f && greenBoost == 1.0f && blueBoost == 1.0f && hueOffset == 0f

    private fun buildCalibrationColorMatrix(
        brightnessOffset: Float = currentBrightness,
        contrast: Float = currentContrast,
        saturation: Float = currentSaturation,
        redBoost: Float = currentRed,
        greenBoost: Float = currentGreen,
        blueBoost: Float = currentBlue,
        hueOffset: Float = currentHue
    ): ColorMatrix {
        val cm = ColorMatrix()
        cm.setSaturation(saturation)

        // Hue rotation
        if (hueOffset != 0f) {
            val theta = Math.PI * hueOffset / 180.0
            val c = Math.cos(theta).toFloat()
            val s = Math.sin(theta).toFloat()

            val hueMatrix = ColorMatrix(floatArrayOf(
                0.213f + 0.787f * c - 0.213f * s, 0.715f - 0.715f * c - 0.715f * s, 0.072f - 0.072f * c + 0.928f * s, 0f, 0f,
                0.213f - 0.213f * c + 0.143f * s, 0.715f + 0.285f * c + 0.140f * s, 0.072f - 0.072f * c - 0.283f * s, 0f, 0f,
                0.213f - 0.213f * c - 0.787f * s, 0.715f - 0.715f * c + 0.715f * s, 0.072f + 0.928f * c + 0.072f * s, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
            ))
            cm.postConcat(hueMatrix)
        }

        val contrastOffset = (1f - contrast) * 128f + brightnessOffset
        val brightnessAndContrast = ColorMatrix(floatArrayOf(
            contrast * redBoost, 0f, 0f, 0f, contrastOffset,
            0f, contrast * greenBoost, 0f, 0f, contrastOffset,
            0f, 0f, contrast * blueBoost, 0f, contrastOffset,
            0f, 0f, 0f, 1f, 0f
        ))
        cm.postConcat(brightnessAndContrast)
        return cm
    }

    private var isUserColorCustomized = false

    private fun loadSavedColorCalibration(ctx: Context) {
        val calPrefs = ctx.getSharedPreferences("cervexa_color_calibration", Context.MODE_PRIVATE)
        isUserColorCustomized = calPrefs.getBoolean("user_customized_v3", false)
        if (isUserColorCustomized) {
            currentBrightness = calPrefs.getFloat("brightness", 0f)
            currentContrast = calPrefs.getFloat("contrast", 1.00f)
            currentSaturation = calPrefs.getFloat("saturation", 1.00f)
            currentRed = calPrefs.getFloat("red", 1.00f)
            currentGreen = calPrefs.getFloat("green", 1.00f)
            currentBlue = calPrefs.getFloat("blue", 1.00f)
            currentHue = calPrefs.getFloat("hue", 0f)
        } else {
            // Redam merah pekat bawaan kamera MS2 pada layar IPS/AMOLED menjadi pink lembut & terang
            currentBrightness = SOFT_DEFAULT_BRIGHTNESS
            currentContrast = SOFT_DEFAULT_CONTRAST
            currentSaturation = SOFT_DEFAULT_SATURATION
            currentRed = SOFT_DEFAULT_RED
            currentGreen = SOFT_DEFAULT_GREEN
            currentBlue = SOFT_DEFAULT_BLUE
            currentHue = 0f
        }
    }

    private fun applyHardwareBrightness(
        tv: android.view.TextureView, 
        brightnessOffset: Float = currentBrightness,
        contrast: Float = currentContrast,
        saturation: Float = currentSaturation,
        redBoost: Float = currentRed,
        greenBoost: Float = currentGreen,
        blueBoost: Float = currentBlue,
        hueOffset: Float = currentHue
    ) {
        val neutral = isNeutralCalibration(brightnessOffset, contrast, saturation, redBoost, greenBoost, blueBoost, hueOffset)
        if (neutral) {
            // Bypass GPU ColorMatrix shader saat netral agar nol beban shader & nol noise tambahan
            tv.setLayerType(android.view.View.LAYER_TYPE_NONE, null)
        } else {
            val cm = buildCalibrationColorMatrix(
                brightnessOffset, contrast, saturation, redBoost, greenBoost, blueBoost, hueOffset
            )
            val paint = Paint().apply {
                colorFilter = ColorMatrixColorFilter(cm)
            }
            tv.setLayerType(android.view.View.LAYER_TYPE_HARDWARE, paint)
        }
        context?.getSharedPreferences("cervexa_color_calibration", Context.MODE_PRIVATE)?.edit()?.apply {
            putBoolean("user_customized_v3", isUserColorCustomized)
            putFloat("brightness", brightnessOffset)
            putFloat("contrast", contrast)
            putFloat("saturation", saturation)
            putFloat("red", redBoost)
            putFloat("green", greenBoost)
            putFloat("blue", blueBoost)
            putFloat("hue", hueOffset)
            apply()
        }
    }

    private fun setupDebugPanel() {
        val updateFilter = {
            textureView?.let { 
                applyHardwareBrightness(it) 
            }
        }
        
        val sbContrast = binding.root.findViewById<android.widget.SeekBar>(R.id.sbContrast)
        val tvContrastVal = binding.root.findViewById<android.widget.TextView>(R.id.tvContrastVal)
        val sbBrightness = binding.root.findViewById<android.widget.SeekBar>(R.id.sbBrightness)
        val tvBrightnessVal = binding.root.findViewById<android.widget.TextView>(R.id.tvBrightnessVal)
        val sbSaturation = binding.root.findViewById<android.widget.SeekBar>(R.id.sbSaturation)
        val tvSaturationVal = binding.root.findViewById<android.widget.TextView>(R.id.tvSaturationVal)
        val sbRed = binding.root.findViewById<android.widget.SeekBar>(R.id.sbRed)
        val tvRedVal = binding.root.findViewById<android.widget.TextView>(R.id.tvRedVal)
        val sbGreen = binding.root.findViewById<android.widget.SeekBar>(R.id.sbGreen)
        val tvGreenVal = binding.root.findViewById<android.widget.TextView>(R.id.tvGreenVal)
        val sbBlue = binding.root.findViewById<android.widget.SeekBar>(R.id.sbBlue)
        val tvBlueVal = binding.root.findViewById<android.widget.TextView>(R.id.tvBlueVal)
        val sbHue = binding.root.findViewById<android.widget.SeekBar>(R.id.sbHue)
        val tvHueVal = binding.root.findViewById<android.widget.TextView>(R.id.tvHueVal)

        val syncSlidersFromState = {
            sbBrightness?.progress = (currentBrightness + 100f).toInt().coerceIn(0, 200)
            tvBrightnessVal?.text = currentBrightness.toInt().toString()
            sbContrast?.progress = (currentContrast * 100f).toInt().coerceIn(0, 200)
            tvContrastVal?.text = String.format("%.2f", currentContrast)
            sbSaturation?.progress = (currentSaturation * 100f).toInt().coerceIn(0, 200)
            tvSaturationVal?.text = String.format("%.2f", currentSaturation)
            sbRed?.progress = (currentRed * 100f).toInt().coerceIn(0, 200)
            tvRedVal?.text = String.format("%.2f", currentRed)
            sbGreen?.progress = (currentGreen * 100f).toInt().coerceIn(0, 200)
            tvGreenVal?.text = String.format("%.2f", currentGreen)
            sbBlue?.progress = (currentBlue * 100f).toInt().coerceIn(0, 200)
            tvBlueVal?.text = String.format("%.2f", currentBlue)
            sbHue?.progress = (currentHue + 180f).toInt().coerceIn(0, 360)
            tvHueVal?.text = currentHue.toInt().toString()
        }
        syncSlidersFromState()

        sbContrast?.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                isUserColorCustomized = true
                currentContrast = progress / 100f
                tvContrastVal?.text = String.format("%.2f", currentContrast)
                updateFilter()
            }
            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {}
        })

        sbBrightness?.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                isUserColorCustomized = true
                currentBrightness = (progress - 100).toFloat()
                tvBrightnessVal?.text = currentBrightness.toInt().toString()
                updateFilter()
            }
            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {}
        })

        sbSaturation?.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                isUserColorCustomized = true
                currentSaturation = progress / 100f
                tvSaturationVal?.text = String.format("%.2f", currentSaturation)
                updateFilter()
            }
            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {}
        })

        sbRed?.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                isUserColorCustomized = true
                currentRed = progress / 100f
                tvRedVal?.text = String.format("%.2f", currentRed)
                updateFilter()
            }
            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {}
        })

        sbGreen?.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                isUserColorCustomized = true
                currentGreen = progress / 100f
                tvGreenVal?.text = String.format("%.2f", currentGreen)
                updateFilter()
            }
            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {}
        })

        sbBlue?.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                isUserColorCustomized = true
                currentBlue = progress / 100f
                tvBlueVal?.text = String.format("%.2f", currentBlue)
                updateFilter()
            }
            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {}
        })

        sbHue?.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                isUserColorCustomized = true
                currentHue = (progress - 180).toFloat()
                tvHueVal?.text = currentHue.toInt().toString()
                updateFilter()
            }
            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {}
        })

        val btnResetCalibration = binding.root.findViewById<android.widget.Button>(R.id.btnResetCalibration)
        btnResetCalibration?.setOnClickListener {
            isUserColorCustomized = true
            currentBrightness = 0f
            currentContrast = 1.00f
            currentSaturation = 1.00f
            currentRed = 1.00f
            currentGreen = 1.00f
            currentBlue = 1.00f
            currentHue = 0f
            syncSlidersFromState()
            updateFilter()
            Toast.makeText(requireContext(), "Kalibrasi direset ke netral (zero-delay)", Toast.LENGTH_SHORT).show()
        }

        val btnHideDebug = binding.root.findViewById<android.widget.Button>(R.id.btnHideDebug)
        val btnToggleDebug = binding.root.findViewById<android.view.View>(R.id.btnToggleDebug)
        val svDebugPanel = binding.root.findViewById<android.view.View>(R.id.svDebugPanel)
        val btnExportConfig = binding.root.findViewById<android.widget.Button>(R.id.btnExportConfig)
        
        btnHideDebug?.setOnClickListener {
            svDebugPanel?.visibility = android.view.View.GONE
            tvStreamDiag?.visibility = android.view.View.GONE
        }
        
        btnExportConfig?.setOnClickListener {
            val configJson = """
                {
                    "brightness": $currentBrightness,
                    "contrast": $currentContrast,
                    "saturation": $currentSaturation,
                    "red": $currentRed,
                    "green": $currentGreen,
                    "blue": $currentBlue,
                    "hue": $currentHue
                }
            """.trimIndent()
            
            val clipboard = requireContext().getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            val clip = android.content.ClipData.newPlainText("Color Calibration Config", configJson)
            clipboard.setPrimaryClip(clip)
            android.widget.Toast.makeText(requireContext(), "Pengaturan warna berhasil disalin ke clipboard", android.widget.Toast.LENGTH_SHORT).show()
        }
        
        btnToggleDebug?.setOnClickListener {
            if (svDebugPanel?.visibility == android.view.View.VISIBLE) {
                svDebugPanel?.visibility = android.view.View.GONE
                tvStreamDiag?.visibility = android.view.View.GONE
            } else {
                svDebugPanel?.visibility = android.view.View.VISIBLE
                tvStreamDiag?.visibility = android.view.View.VISIBLE
            }
        }

        // Set initial visibility of toggle button
        if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            btnToggleDebug?.visibility = View.VISIBLE
        }
    }

    companion object {
        private val TAG = VideoFragmentMobile::class.java.simpleName
        private const val STATE_ENTERED_LANDSCAPE_MANUALLY = "entered_landscape_manually"



        // ===== Overlay scaling =====
        // 0.032f = ~3.2% tinggi frame agar RS/NRM dan timestamp kecil proporsional & tidak mendominasi gambar
        private const val TEXT_SCALE = 0.032f
        private const val TEXT_MIN_PX = 14f
        private const val TEXT_MAX_PX = 38f

        // Padding scale
        private const val PADDING_SCALE = 0.016f
        private const val PADDING_MIN_PX = 8f
        private const val PADDING_MAX_PX = 20f

        // Default lembut untuk meredam merah pekat MS2 di layar lebar/IPS
        private const val SOFT_DEFAULT_BRIGHTNESS = 14f
        private const val SOFT_DEFAULT_CONTRAST = 1.00f
        private const val SOFT_DEFAULT_SATURATION = 0.68f
        private const val SOFT_DEFAULT_RED = 0.94f
        private const val SOFT_DEFAULT_GREEN = 1.00f
        private const val SOFT_DEFAULT_BLUE = 1.00f
    }
}               