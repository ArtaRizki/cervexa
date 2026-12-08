package com.idn.kmed.cervexa.live

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context.MODE_PRIVATE
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.*
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.*
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.idn.kmed.cervexa.home.HomeActivity
import com.idn.kmed.cervexa.R
import com.idn.kmed.cervexa.databinding.FragmentVideoTvBinding
import com.idn.kmed.cervexa.utils.*
import com.idn.kmed.cervexa.record.RealtimeBitmapEncoder
import kotlinx.coroutines.*
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IVLCVout
import java.io.File
import java.text.SimpleDateFormat
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.*
import java.util.concurrent.atomic.AtomicBoolean

/**
 * VideoFragmentTv — LibVLC Engine (Hardware-Accelerated & TCP for Zero-Delay TV Stream)
 *
 * Menggunakan LibVLC untuk stabilitas decoder hardware pada Android TV/STB,
 * dilengkapi overlay watermark berorientasi rasio frame, background thread snapshot,
 * serta optimasi perekaman video.
 */
class VideoFragmentTv : Fragment(), IVLCVout.Callback {

    private lateinit var binding: FragmentVideoTvBinding
    private lateinit var liveViewModel: LiveViewModel
    private var ivVideoImageResolution = Pair(0, 0)

    // ==== Session / Storage ====
    private var sessionDir: File? = null
    private var patientNama: String = ""
    private var patientNik: String = ""
    private var patientRs: String = ""
    private var patientNrm: String = ""
    private var patientDobUtc: Long = -1L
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
    private var patientAge: Int = 0
    private var snapshotsDir: File? = null

    private var clockJob: Job? = null
    private var diagJob: Job? = null
    private var preStartCtpJob: Job? = null
    private var tvStreamDiag: TextView? = null
    private var lastSnapshotMs: Long = 0L
    @Volatile
    private var isCurrentStreamSdAnamorphic: Boolean = false
    @Volatile
    private var cameraOsdHiddenByCtp: Boolean = false
    private var ctpOsdAttemptedInSession: Boolean = false

    // ==== VLC Components ====
    private var libVlc: LibVLC? = null
    private var mediaPlayer: MediaPlayer? = null
    private var textureView: TextureView? = null

    // ==== PHONE CAMERA (CameraX) ====
    private var phoneCameraView: PreviewView? = null
    private var usePhoneCamera = false

    // ==== Encode / Flags ====
    private lateinit var recorder: RealtimeBitmapEncoder
    private var recordingJob: Job? = null
    private val record = AtomicBoolean(false)
    private var videoOutputFile: File? = null
    private var videosDir: File? = null

    // === HUD ===
    private var recordStartElapsedMs = 0L
    private val hudHandler = android.os.Handler(android.os.Looper.getMainLooper())

    // === Selection Mode & Media ===
    private var selectionMode = false
    private lateinit var thumbsAdapter: ThumbAdapter
    private var allMediaItems: List<MediaItem> = emptyList()

    // === Tanggal ===
    private val formattedDate by lazy {
        SimpleDateFormat("yyyy/MM/dd", Locale.getDefault()).format(Date())
    }

    // === Gesture / Zoom ===
    private var currentScale = 1f
    private val minScale = 1f
    private val maxScale = 5f
    private var focusX = 0f
    private var focusY = 0f

    // === Image Enhancement ===
    private var brightness = 0f
    private var contrast = 1.0f   // netral — tidak ada enhancement warna
    private var saturation = 0.70f // default saturasi dikurangi
    private val colorMatrix = ColorMatrix()

    // ====== STATE (BASE CENTER + PAN) ======
    private var baseScaleVlc = 1f
    private var baseTxVlc = 0f
    private var baseTyVlc = 0f
    private var panTxVlc = 0f
    private var panTyVlc = 0f
    private var panTxPhone = 0f
    private var panTyPhone = 0f
    private var lastVlcWidth = 0
    private var lastVlcHeight = 0
    private var lastVlcVisibleWidth = 0
    private var lastVlcVisibleHeight = 0
    private var lastVlcSarNum = 0
    private var lastVlcSarDen = 0

    // =====================================================================
    // Paint objects di-cache di class level
    // =====================================================================
    private val paintDateBg = Paint().apply {
        color = 0xFF000000.toInt()
        style = Paint.Style.FILL
    }
    private val paintDateText = Paint().apply {
        color = Color.WHITE  // Putih agar kontras di background hitam
        isAntiAlias = true
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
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
        isAntiAlias = true
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
        style = Paint.Style.FILL
    }
    private val paintBox = Paint().apply {
        color = 0xFF000000.toInt()
        style = Paint.Style.FILL
    }
    private val paintEnhance = Paint().apply { isAntiAlias = false; isDither = false }

    // ===== Overlay Text Scale Cache =====
    private var lastOverlayFontPx: Float = -1f
    private var lastOverlayTargetHeight: Int = -1

    private val prefs by lazy {
        requireContext().getSharedPreferences(getString(R.string.pref_application), MODE_PRIVATE)
    }

    private lateinit var scaleDetector: ScaleGestureDetector
    private lateinit var gestureDetector: GestureDetector

    private val requestCameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) startPhoneCamera()
        else {
            Toast.makeText(requireContext(), "Izin kamera diperlukan", Toast.LENGTH_SHORT).show()
            usePhoneCamera = false
        }
    }

    private fun isLandscape(): Boolean =
        resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    // =====================================================================
    // LIFECYCLE
    // =====================================================================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        arguments?.let { args ->
            patientNama = args.getString("patient_nama").orEmpty()
            patientNik = args.getString("patient_nik").orEmpty()
            patientRs = args.getString("patient_rs").orEmpty()
            patientNrm = args.getString("patient_nrm").orEmpty()
            patientDobUtc = args.getLong("patient_dob_utc", -1L)
            patientAge = PatientUtils.calculateAge(patientDobUtc)
            sessionDir =
                args.getString("sessionDirPath")?.takeIf { it.isNotBlank() }?.let { File(it) }
            serverPatientId = args.getInt("patient_id", -1)
        }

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

            val sessionJson = File(parent, "session.json")
            if (!sessionJson.exists()) {
                runCatching {
                    val json = org.json.JSONObject().apply {
                        put("nama", patientNama); put("nik", patientNik)
                        put("rs", patientRs); put("nrm", patientNrm)
                        put("dob_utc", patientDobUtc)
                        put(
                            "created_at",
                            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                        )
                        put("session_type", "colposcopy"); put("app_version", "1.0")
                    }
                    StorageUtils.writeSessionMetadata(parent, json.toString(2))
                }.onFailure { Log.e(TAG, "session.json error", it) }
            }
        }

        brightness = prefs.getFloat("image_brightness", 0f)
        contrast = prefs.getFloat("image_contrast", 1.2f)
        saturation = prefs.getFloat("image_saturation", 0.70f)
        loadSavedColorCalibration(requireContext())
        showAppTimestamp = StorageUtils.isAppTimestampEnabled(requireContext())
    }

    override fun onDestroyView() {
        clockJob?.cancel()
        clockJob = null
        diagJob?.cancel()
        diagJob = null
        tvStreamDiag = null
        stopPhoneCamera()
        stopVlcStream()
        val cm = requireContext().applicationContext.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        runCatching { cm?.bindProcessToNetwork(null) }
        prefs.edit().apply {
            putFloat("image_brightness", brightness)
            putFloat("image_contrast", contrast)
            putFloat("image_saturation", saturation)
            apply()
        }
        super.onDestroyView()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        requireActivity().onBackPressedDispatcher.addCallback(
            viewLifecycleOwner,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (!DeviceTypeDetector.isTvDevice(requireContext()) && isLandscape()) {
                        requireActivity().requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    } else {
                        showSaveConfirmDialog()
                    }
                }
            })
        val infoText = if (patientNrm.isEmpty()) patientRs else "$patientRs/$patientNrm"
        binding.tvOverlayInfo.text = infoText
        startOverlayClock()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        toggleSystemUI()
        binding.tvOverlayInfo.text =
            if (patientNrm.isEmpty()) patientRs else "$patientRs/$patientNrm"
        if (clockJob?.isActive != true) startOverlayClock()
        binding.videoContainer.postDelayed({ reattachVlcViews() }, 300)
        view?.post {
            if (usePhoneCamera && phoneCameraView != null) {
                currentScale = 1f; applyZoomAndPan()
            }
            if (::thumbsAdapter.isInitialized) binding.rvThumbs.adapter = thumbsAdapter
            ensureResourcesAvailable()
        }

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

    @Volatile
    private var showAppTimestamp: Boolean = true

    override fun onResume() {
        super.onResume()
        toggleSystemUI()
        liveViewModel.loadParams(requireContext())
        if (usePhoneCamera) checkAndStartPhoneCamera()
        else if (mediaPlayer == null || mediaPlayer?.isPlaying == false) startVlcStream()
        startOverlayClock()
        startStreamDiagUpdater()
    }

    override fun onPause() {
        super.onPause()
        diagJob?.cancel()
        diagJob = null
        updateStatusBarColor()
        liveViewModel.saveParams(requireContext())
        if (record.get()) stopVideoRecording()
        if (!usePhoneCamera) stopVlcStream()
    }

    // =====================================================================
    // UI INFLATION
    // =====================================================================

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        liveViewModel = ViewModelProvider(this)[LiveViewModel::class.java]
        binding = FragmentVideoTvBinding.inflate(inflater, container, false)

        textureView = binding.textureView
        textureView?.apply {
            scaleX = 1f; scaleY = 1f; translationX = 0f; translationY = 0f
            applyHardwareBrightness(this)
        }

        // Re-center TextureView & VLC viewport setiap kali ukuran videoContainer berubah
        // (misal setelah status bar / taskbar Android 14 selesai disembunyikan di landscape)
        binding.videoContainer.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val newW = right - left
            val newH = bottom - top
            val oldW = oldRight - oldLeft
            val oldH = oldBottom - oldTop
            if ((newW != oldW || newH != oldH) && newW > 0 && newH > 0) {
                binding.videoContainer.post {
                    if (!isAdded || view == null) return@post
                    if (lastVlcWidth > 0 && lastVlcHeight > 0) {
                        applyVlcLayoutAndBaseTransform(
                            lastVlcWidth,
                            lastVlcHeight,
                            lastVlcVisibleWidth,
                            lastVlcVisibleHeight,
                            lastVlcSarNum,
                            lastVlcSarDen
                        )
                    } else if (!usePhoneCamera) {
                        runCatching { mediaPlayer?.vlcVout?.setWindowSize(newW, newH) }
                    }
                }
            }
        }

        scaleDetector = ScaleGestureDetector(
            requireContext(),
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    currentScale =
                        (currentScale * detector.scaleFactor).coerceIn(minScale, maxScale)
                    focusX = detector.focusX; focusY = detector.focusY
                    applyZoomAndPan(); return true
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
                        if (usePhoneCamera) {
                            panTxPhone -= dX; panTyPhone -= dY
                        } else {
                            panTxVlc -= dX; panTyVlc -= dY
                        }
                        applyZoomAndPan()
                    }
                    return true
                }
            })

        val touchListener = View.OnTouchListener { _, ev ->
            scaleDetector.onTouchEvent(ev); gestureDetector.onTouchEvent(ev); true
        }
        textureView?.setOnTouchListener(touchListener)
        binding.videoContainer.setOnTouchListener(touchListener)

        binding.bnStartStopImage?.setOnClickListener {
            if (usePhoneCamera) stopPhoneCamera()
            else if (mediaPlayer?.isPlaying == true) stopVlcStream()
            else startVlcStream()
        }
        binding.bnStartStopImage?.setOnLongClickListener { toggleSourceMode(); true }
        binding.btnEnterLandscape?.setOnClickListener {
            val isPortrait =
                resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
            requireActivity().requestedOrientation =
                if (isPortrait) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        binding.btnSnapshot.setOnClickListener { takeSnapshot() }
        binding.btnRecordVideo.setOnClickListener {
            if (record.get()) stopVideoRecording() else startVideoRecording()
        }
        binding.btnBackLite?.setOnLongClickListener { showImageEnhancementDialog(); true }

        binding.topAppBar.setNavigationOnClickListener { showSaveConfirmDialog() }
        binding.btnBackLite?.setOnClickListener {
            if (!DeviceTypeDetector.isTvDevice(requireContext()) && isLandscape()) {
                requireActivity().requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            } else {
                showSaveConfirmDialog()
            }
        }

        binding.rvThumbs.apply {
            layoutManager = androidx.recyclerview.widget.GridLayoutManager(requireContext(), 4)
            thumbsAdapter = ThumbAdapter { _, position -> openPreview(position) }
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

        binding.btnSimpanCase.setOnClickListener { showSaveConfirmDialog() }
        binding.tvMediaTgl?.text = formattedDate

        refreshThumbs()
        binding.tvOverlayInfo.text =
            if (patientNrm.isEmpty()) patientRs else "$patientRs/$patientNrm"

        setupDebugPanel()
        return binding.root
    }

    // =====================================================================
    // ZOOM / PAN / COLOR
    // =====================================================================

    private fun applyZoomAndPan() {
        if (!isAdded) return
        if (usePhoneCamera) {
            val pv = phoneCameraView ?: return
            val scale = currentScale.coerceIn(minScale, maxScale)
            pv.pivotX = focusX; pv.pivotY = focusY
            pv.scaleX = scale; pv.scaleY = scale
            if (scale <= 1.01f) {
                panTxPhone = 0f; panTyPhone = 0f
            }
            pv.translationX = panTxPhone; pv.translationY = panTyPhone
            return
        }
        val tv = textureView ?: return
        val scale = currentScale.coerceIn(minScale, maxScale)
        tv.pivotX = focusX; tv.pivotY = focusY
        tv.scaleX = baseScaleVlc * scale; tv.scaleY = baseScaleVlc * scale
        if (scale <= 1.01f) {
            panTxVlc = 0f; panTyVlc = 0f
        }
        tv.translationX = baseTxVlc + panTxVlc; tv.translationY = baseTyVlc + panTyVlc
    }

    private fun applyColorEnhancement() {
        val tv = textureView ?: return
        val bm =
            ColorMatrix().apply { setScale(1f + brightness, 1f + brightness, 1f + brightness, 1f) }
        val cm = ColorMatrix().apply {
            val t = (1f - contrast) / 2f * 255f
            set(
                floatArrayOf(
                    contrast,
                    0f,
                    0f,
                    0f,
                    t,
                    0f,
                    contrast,
                    0f,
                    0f,
                    t,
                    0f,
                    0f,
                    contrast,
                    0f,
                    t,
                    0f,
                    0f,
                    0f,
                    1f,
                    0f
                )
            )
        }
        val sm = ColorMatrix().apply { setSaturation(saturation) }
        colorMatrix.reset(); colorMatrix.postConcat(bm); colorMatrix.postConcat(cm); colorMatrix.postConcat(
            sm
        )
        paintEnhance.colorFilter = ColorMatrixColorFilter(colorMatrix)
        tv.post { tv.invalidate() }
    }

    // =====================================================================
    // PHONE CAMERA
    // =====================================================================

    private fun checkAndStartPhoneCamera() {
        if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) startPhoneCamera()
        else requestCameraPermissionLauncher.launch(Manifest.permission.CAMERA)
    }

    private fun startPhoneCamera() {
        textureView?.visibility = View.GONE
        binding.pbLoadingImage.visibility = View.GONE
        binding.vShutterImage.visibility = View.GONE

        phoneCameraView?.let { binding.videoContainer.removeView(it) }

        val pv = PreviewView(requireContext()).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        phoneCameraView = pv
        binding.videoContainer.addView(pv, 0)

        currentScale = 1f; panTxPhone = 0f; panTyPhone = 0f
        focusX = binding.videoContainer.width / 2f; focusY = binding.videoContainer.height / 2f

        ProcessCameraProvider.getInstance(requireContext()).also { future ->
            future.addListener({
                runCatching {
                    val cp = future.get()
                    val preview =
                        Preview.Builder().build().also { it.setSurfaceProvider(pv.surfaceProvider) }
                    cp.unbindAll()
                    cp.bindToLifecycle(
                        viewLifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview
                    )
                    binding.tvStatusImage?.text = "Mode: Kamera Smartphone"
                }.onFailure {
                    Log.e(TAG, "CameraX gagal", it)
                    Toast.makeText(
                        requireContext(),
                        "Gagal buka kamera HP: ${it.message}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }, ContextCompat.getMainExecutor(requireContext()))
        }
    }

    private fun stopPhoneCamera() {
        runCatching { ProcessCameraProvider.getInstance(requireContext()).get().unbindAll() }
        phoneCameraView?.let { binding.videoContainer.removeView(it) }
        phoneCameraView = null
        textureView?.visibility = View.VISIBLE
        currentScale = 1f; panTxPhone = 0f; panTyPhone = 0f
    }

    private fun toggleSourceMode() {
        if (usePhoneCamera) {
            usePhoneCamera = false; stopPhoneCamera()
            binding.videoContainer.postDelayed({ startVlcStream() }, 300)
            Toast.makeText(requireContext(), "Mode: Alat (RTSP)", Toast.LENGTH_SHORT).show()
        } else {
            usePhoneCamera = true; stopVlcStream(); checkAndStartPhoneCamera()
            Toast.makeText(requireContext(), "Mode: Kamera HP", Toast.LENGTH_SHORT).show()
        }
    }

    // =====================================================================
    // VLC STREAM
    // =====================================================================

    private var retryStreamJob: Job? = null

    private fun ensureCameraNetworkBound() {
        val ctx = context ?: return
        com.idn.kmed.cervexa.utils.WifiMonitor.ensureBoundToCameraNetwork(ctx)
    }

    private fun startVlcStream() {
        if (usePhoneCamera || mediaPlayer != null || preStartCtpJob?.isActive == true) return
        ensureCameraNetworkBound()
        com.idn.kmed.cervexa.utils.WifiMonitor.isLiveStreamActive = true
        com.idn.kmed.cervexa.utils.WifiMonitor.acquireLowLatencyWifiLock(requireContext())
        binding.pbLoadingImage.visibility = View.VISIBLE
        binding.vShutterImage.visibility = View.VISIBLE

        val resolvedPreviewUrl = DeviceTypeDetector.resolveStreamUrlForDevice(
            requireContext(),
            liveViewModel.rtspRequest.value ?: ""
        )
        val shouldTryCtpOsdHide = !ctpOsdAttemptedInSession &&
            !DeviceTypeDetector.isTvDevice(requireContext()) &&
            resolvedPreviewUrl.contains(".sd", ignoreCase = true)
        if (shouldTryCtpOsdHide) {
            ctpOsdAttemptedInSession = true
            val ctx = requireContext().applicationContext
            preStartCtpJob = viewLifecycleOwner.lifecycleScope.launch {
                val hidden = withContext(Dispatchers.IO) {
                    val camNet = WifiMonitor.findCameraWifiNetwork(ctx)
                    CameraStreamDiagnostics.tryDisableCameraDateWatermarkOverCtp(camNet)
                }
                cameraOsdHiddenByCtp = hidden
                if (isAdded && isResumed && !usePhoneCamera && mediaPlayer == null) {
                    launchLibVlcPlayer()
                }
            }
            return
        }

        launchLibVlcPlayer()
    }

    private fun launchLibVlcPlayer() {
        runCatching {
            val useHwDecoder = DeviceTypeDetector.isHwDecoderEnabled(requireContext())
            val useUdp = DeviceTypeDetector.shouldUseLibVlcUdpTransport(requireContext())
            // LibVLC UDP: 120ms jitter/RTP reordering + 500KB frame buffer + keep-alive live555 otomatis (anti-disconnect & minim pecah)
            // LibVLC TCP (Smart TV/STB): pertahankan 0ms cache + TCP yang sudah terbukti stabil di Smart TV
            val cacheMs = if (useUdp) 120 else 0
            val frameBufBytes = if (useUdp) 500000 else 100000
            val options = arrayListOf(
                if (useUdp) "--no-rtsp-tcp" else "--rtsp-tcp",
                "--network-caching=$cacheMs",
                "--live-caching=$cacheMs",
                "--file-caching=0",
                "--clock-jitter=0",
                "--clock-synchro=0",
                "--rtsp-frame-buffer-size=$frameBufBytes",
                "--no-audio",
                "--no-stats",
                "--drop-late-frames",
                "--skip-frames",
                "--avcodec-skiploopfilter=${if (useUdp) 0 else 4}",
                "--avcodec-fast"
            )
            if (!useHwDecoder) {
                // Jika user mematikan HW decoder manual, pakai multi-thread auto (0) agar sanggup 30fps tanpa drift
                options.add("--avcodec-hw=none")
                options.add("--avcodec-threads=0")
            }
            Log.i(TAG, "Starting LibVLC stream (useUdp=$useUdp, useHwDecoder=$useHwDecoder, cacheMs=$cacheMs)")
            libVlc = LibVLC(requireContext(), options)
            mediaPlayer = MediaPlayer(libVlc)

            val vout = mediaPlayer!!.vlcVout
            vout.setVideoView(textureView)
            val initW = binding.videoContainer.width
            val initH = binding.videoContainer.height
            if (initW > 0 && initH > 0) {
                vout.setWindowSize(initW, initH)
            }
            vout.addCallback(this)
            vout.attachViews(newVideoLayoutListener)

            val rawUrl = DeviceTypeDetector.resolveStreamUrlForDevice(
                requireContext(),
                liveViewModel.rtspRequest.value ?: ""
            )
            val user = liveViewModel.rtspUsername.value ?: ""
            val pass = liveViewModel.rtspPassword.value ?: ""
            val finalUrl = if (user.isNotEmpty() && !rawUrl.contains("//$user"))
                rawUrl.replace("rtsp://", "rtsp://$user:$pass@") else rawUrl

            val media = Media(libVlc, Uri.parse(finalUrl))
            media.setHWDecoderEnabled(useHwDecoder, false)
            media.addOption(if (useUdp) ":no-rtsp-tcp" else ":rtsp-tcp")
            media.addOption(":network-caching=$cacheMs")
            media.addOption(":live-caching=$cacheMs")
            media.addOption(":clock-jitter=0")
            media.addOption(":clock-synchro=0")
            media.addOption(":rtsp-frame-buffer-size=$frameBufBytes")
            media.addOption(":no-audio")
            if (!useHwDecoder) {
                media.addOption(":avcodec-hw=none")
                media.addOption(":avcodec-threads=0")
            }
            mediaPlayer?.media = media
            media.release()

            mediaPlayer?.setEventListener { event ->
                when (event.type) {
                    MediaPlayer.Event.Playing -> activity?.runOnUiThread {
                        if (!isAdded) return@runOnUiThread
                        binding.pbLoadingImage.visibility = View.GONE
                        binding.vShutterImage.visibility = View.GONE
                        binding.tvStatusImage?.text = "RTSP Connected"
                        setKeepScreenOn(true)
                    }

                    MediaPlayer.Event.EncounteredError -> activity?.runOnUiThread {
                        if (!isAdded) return@runOnUiThread
                        binding.tvStatusImage?.text = "Error — Retrying..."
                        binding.pbLoadingImage.visibility = View.GONE
                        scheduleStreamRetry()
                    }

                    MediaPlayer.Event.EndReached -> activity?.runOnUiThread {
                        if (!isAdded) return@runOnUiThread
                        binding.tvStatusImage?.text = "Disconnected — Retrying..."
                        binding.vShutterImage.visibility = View.VISIBLE
                        setKeepScreenOn(false)
                        scheduleStreamRetry()
                    }

                    else -> Unit
                }
            }

            mediaPlayer?.play()

            binding.pbLoadingImage.postDelayed({
                if (isAdded) {
                    binding.pbLoadingImage.visibility = View.GONE
                    binding.vShutterImage.visibility = View.GONE
                }
            }, 3000)
            setKeepScreenOn(true)
        }.onFailure {
            Log.e(TAG, "VLC start error", it)
            binding.pbLoadingImage.visibility = View.GONE
            Toast.makeText(requireContext(), "Gagal konek: ${it.message}", Toast.LENGTH_SHORT)
                .show()
            scheduleStreamRetry()
        }
    }

    private fun scheduleStreamRetry() {
        if (!isAdded || !isResumed || usePhoneCamera) return
        if (retryStreamJob?.isActive == true) return
        retryStreamJob = viewLifecycleOwner.lifecycleScope.launch {
            delay(1500L)
            if (!isAdded || !isResumed || usePhoneCamera) return@launch
            val (oldPlayer, oldVlc) = detachVlcForRelease()
            withContext(Dispatchers.IO) {
                runCatching {
                    oldPlayer?.stop()
                    oldPlayer?.release()
                    oldVlc?.release()
                }
            }
            delay(250L)
            if (!isAdded || !isResumed || usePhoneCamera) return@launch
            context?.let { com.idn.kmed.cervexa.utils.WifiMonitor.verifyOrProbeCameraNetwork(it) }
            startVlcStream()
        }
    }

    /** Lambda extracted so it can be reused in both startVlcStream & reattachVlcViews. */
    private val newVideoLayoutListener =
        IVLCVout.OnNewVideoLayoutListener { _, w, h, vw, vh, sn, sd ->
            if (w * h == 0) return@OnNewVideoLayoutListener
            ivVideoImageResolution = Pair(w, h)
            textureView?.post {
                if (!isAdded || textureView == null) return@post
                applyVlcLayoutAndBaseTransform(w, h, vw, vh, sn, sd)
            }
        }

    private fun reattachVlcViews() {
        if (usePhoneCamera) return
        val player = mediaPlayer ?: return
        val w = binding.videoContainer.width
        val h = binding.videoContainer.height
        if (w == 0 || h == 0) return
        runCatching {
            val vout = player.vlcVout
            vout.detachViews()
            vout.setVideoView(textureView)
            vout.setWindowSize(w, h)
            vout.addCallback(this)
            vout.attachViews(newVideoLayoutListener)
        }.onFailure { Log.e(TAG, "reattachVlcViews error", it) }
    }

    private fun applyVlcLayoutAndBaseTransform(
        width: Int, height: Int, visibleWidth: Int, visibleHeight: Int, sarNum: Int, sarDen: Int
    ) {
        lastVlcWidth = width
        lastVlcHeight = height
        lastVlcVisibleWidth = visibleWidth
        lastVlcVisibleHeight = visibleHeight
        lastVlcSarNum = sarNum
        lastVlcSarDen = sarDen

        val tv = textureView ?: return
        val cW = binding.videoContainer.width
        val cH = binding.videoContainer.height
        if (cW <= 0 || cH <= 0) {
            binding.videoContainer.postDelayed({
                if (isAdded && view != null) {
                    applyVlcLayoutAndBaseTransform(
                        width,
                        height,
                        visibleWidth,
                        visibleHeight,
                        sarNum,
                        sarDen
                    )
                }
            }, 100); return
        }
        val rawW = if (visibleWidth > 0) visibleWidth else width
        val rawH = if (visibleHeight > 0) visibleHeight else height
        val activeUrl = context?.let { ctx ->
            liveViewModel.rtspRequest.value?.let { DeviceTypeDetector.resolveStreamUrlForDevice(ctx, it) }
        }
        val vAspect = DeviceTypeDetector.resolveDisplayAspectRatio(rawW, rawH, sarNum, sarDen, activeUrl)
        val isSdStream = DeviceTypeDetector.isMs2AnamorphicSd(rawW, rawH, activeUrl)
        isCurrentStreamSdAnamorphic = isSdStream
        val cAspect = cW.toFloat() / cH.toFloat()
        // Fit Center di portrait maupun landscape agar video selalu simetris tepat di tengah layar (16:9 penuh pada MS2 HD & SD)
        val (finalW, finalH) = if (cAspect > vAspect) {
            (cH * vAspect).toInt() to cH
        } else {
            cW to (cW / vAspect).toInt()
        }

        binding.videoContainer.clipChildren = true
        binding.videoContainer.clipToPadding = true
        val renderH = if (isSdStream) {
            kotlin.math.ceil(finalH / (1f - DeviceTypeDetector.SD_STAMP_BOTTOM_CROP_RATIO)).toInt()
        } else {
            finalH
        }
        tv.layoutParams = FrameLayout.LayoutParams(finalW, renderH).apply {
            gravity = if (isSdStream) (Gravity.TOP or Gravity.CENTER_HORIZONTAL) else Gravity.CENTER
        }
        runCatching {
            mediaPlayer?.vlcVout?.setWindowSize(finalW, renderH)
            mediaPlayer?.aspectRatio = if (isSdStream) "16:9" else null
            mediaPlayer?.scale = 0f
        }
        val isTv = context?.let { DeviceTypeDetector.isTvDevice(it) } ?: false
        val fontScale = if (isTv) TEXT_SCALE else MOBILE_TEXT_SCALE
        val minPx = if (isTv) TEXT_MIN_PX else MOBILE_TEXT_MIN_PX
        val maxPx = if (isTv) 64f else 44f
        val shouldShowClock = showAppTimestamp || isSdStream
        StorageUtils.applyLiveOverlayLayout(
            tvInfo = binding.tvOverlayInfo,
            tvClock = binding.tvOverlayClock,
            containerW = cW,
            containerH = cH,
            videoW = finalW,
            videoH = finalH,
            fontScale = fontScale,
            minFontPx = minPx,
            maxFontPx = maxPx,
            showClock = shouldShowClock,
            maskRightCameraStamp = false
        )
        if (shouldShowClock && clockJob?.isActive != true) {
            startOverlayClock()
        }

        baseScaleVlc = 1f
        baseTxVlc = 0f
        baseTyVlc = 0f
        panTxVlc = 0f; panTyVlc = 0f
        if (currentScale <= 1.01f) {
            focusX = finalW / 2f; focusY = finalH / 2f
        }
        applyZoomAndPan()
    }

    private fun detachVlcForRelease(): Pair<MediaPlayer?, LibVLC?> {
        isCurrentStreamSdAnamorphic = false
        cameraOsdHiddenByCtp = false
        ctpOsdAttemptedInSession = false
        val player = mediaPlayer
        val vlc = libVlc
        mediaPlayer = null
        libVlc = null
        lastVlcWidth = 0
        lastVlcHeight = 0

        player?.setEventListener(null)
        runCatching { player?.vlcVout?.detachViews() }

        binding.tvStatusImage?.text = "Disconnected"
        binding.vShutterImage.visibility = View.VISIBLE
        setKeepScreenOn(false)
        baseScaleVlc = 1f; baseTxVlc = 0f; baseTyVlc = 0f
        panTxVlc = 0f; panTyVlc = 0f; currentScale = 1f
        return Pair(player, vlc)
    }

    private fun releaseVlcOnly() {
        val (player, vlc) = detachVlcForRelease()
        Thread {
            runCatching {
                player?.stop()
                player?.release()
                vlc?.release()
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
        releaseVlcOnly()
    }

    override fun onSurfacesCreated(vlcVout: IVLCVout?) {}
    override fun onSurfacesDestroyed(vlcVout: IVLCVout?) {}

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
            Toast.makeText(requireContext(), "Gagal membuat direktori video", Toast.LENGTH_LONG)
                .show(); return
        }

        val out = File(dir, "vid_${StorageUtils.timestampWIB()}.mp4")
        videoOutputFile = out

        val isPureTvStb = DeviceTypeDetector.isTvDevice(requireContext())
        val activeUrl = context?.let { ctx ->
            liveViewModel.rtspRequest.value?.let { DeviceTypeDetector.resolveStreamUrlForDevice(ctx, it) }
        }
        val isAnamorphicSd = DeviceTypeDetector.isMs2AnamorphicSd(
            ivVideoImageResolution.first,
            ivVideoImageResolution.second,
            activeUrl
        )
        val recW = if (isPureTvStb || isAnamorphicSd) REC_WIDTH else (ivVideoImageResolution.first.takeIf { it > 0 } ?: 1280)
        val recH = if (isPureTvStb || isAnamorphicSd) REC_HEIGHT else (ivVideoImageResolution.second.takeIf { it > 0 } ?: 720)

        runCatching {
            recorder = RealtimeBitmapEncoder(
                context = requireContext(),
                width = recW,
                height = recH,
                outputFile = out,
                frameRate = STB_FPS,
                bitRate = STB_BITRATE
            )
            recorder.start()
            record.set(true)
            recordStartElapsedMs = android.os.SystemClock.elapsedRealtime()
            startFrameGrabber(recW, recH)

            binding.recordHud.visibility = View.VISIBLE
            hudHandler.post(hudTick)
            binding.btnRecordVideo.imageTintList =
                android.content.res.ColorStateList.valueOf(Color.RED)
            Toast.makeText(requireContext(), "⏺️ MULAI MEREKAM", Toast.LENGTH_SHORT).show()
        }.onFailure {
            Log.e(TAG, "Recording ERROR", it)
            record.set(false)
            Toast.makeText(requireContext(), "Gagal merekam: ${it.message}", Toast.LENGTH_LONG)
                .show()
        }
    }

    private fun startFrameGrabber(grabWidth: Int = REC_WIDTH, grabHeight: Int = REC_HEIGHT) {
        recordingJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Default) {
            val frameIntervalNs = 1_000_000_000L / STB_FPS
            var nextFrameNs = System.nanoTime()

            var poolBitmap: Bitmap? = null

            try {
                while (record.get() && isActive) {

                    val sourceBmp: Bitmap? = withContext(Dispatchers.Main) {
                        if (!isAdded) return@withContext null
                        if (usePhoneCamera) {
                            phoneCameraView?.bitmap
                        } else {
                            val tv = textureView ?: return@withContext null
                            if (poolBitmap == null || poolBitmap!!.isRecycled) {
                                poolBitmap = Bitmap.createBitmap(
                                    grabWidth,
                                    grabHeight,
                                    Bitmap.Config.ARGB_8888
                                )
                            }
                            tv.getBitmap(poolBitmap!!)
                            poolBitmap
                        }
                    }

                    if (sourceBmp != null && !sourceBmp.isRecycled) {
                        val finalBmp = processTextToBitmapSafe(sourceBmp)
                        recorder.submitBitmap(finalBmp)
                        if (finalBmp !== sourceBmp && sourceBmp !== poolBitmap && !sourceBmp.isRecycled) {
                            sourceBmp.recycle()
                        }
                    }

                    val loopEndNs = System.nanoTime()
                    if (loopEndNs < nextFrameNs) {
                        val waitMs = (nextFrameNs - loopEndNs) / 1_000_000L
                        if (waitMs > 0) delay(waitMs)
                    } else {
                        // Jeda kooperatif minimal 10ms agar UI thread & decoder TV tidak tercekik
                        delay(10L)
                    }
                    nextFrameNs = System.nanoTime() + frameIntervalNs
                }
            } finally {
                poolBitmap?.recycle()
                poolBitmap = null
            }
        }
    }

    private fun stopVideoRecording() {
        if (!record.get()) return
        recordingJob?.cancel()
        runCatching { recorder.stop() }
        record.set(false)
        hudHandler.removeCallbacks(hudTick)
        binding.recordHud.visibility = View.GONE
        binding.btnRecordVideo.imageTintList =
            android.content.res.ColorStateList.valueOf(Color.WHITE)

        val file = videoOutputFile; videoOutputFile = null
        if (file != null && file.exists()) {
            Toast.makeText(requireContext(), "🎥 VIDEO TERSIMPAN!", Toast.LENGTH_SHORT).show()
            binding.rvThumbs.postDelayed({ refreshThumbs() }, 300)
        } else {
            Toast.makeText(requireContext(), "Gagal menyimpan video", Toast.LENGTH_SHORT).show()
        }
    }

    // =====================================================================
    // FIX: Skalakan ukuran text berdasarkan tinggi frame (bitmap.height)
    // =====================================================================
    private fun ensureOverlayTextSize(targetHeight: Int) {
        if (targetHeight <= 0) return
        if (targetHeight == lastOverlayTargetHeight && lastOverlayFontPx > 0f) {
            return
        }

        val isTv = context?.let { DeviceTypeDetector.isTvDevice(it) } ?: true
        val scale = if (isTv) TEXT_SCALE else MOBILE_TEXT_SCALE
        val minPx = if (isTv) TEXT_MIN_PX else MOBILE_TEXT_MIN_PX
        val maxPx = if (isTv) TEXT_MAX_PX else MOBILE_TEXT_MAX_PX

        // === Atur proporsi text terhadap tinggi video ===
        val fontPx = (targetHeight * scale)
            .coerceIn(minPx, maxPx)

        paintText.textSize = fontPx
        paintTextStroke.textSize = fontPx
        paintTextStroke.strokeWidth = (fontPx * 0.15f).coerceIn(3f, 8f)
        paintDateText.textSize = fontPx
        lastOverlayFontPx = fontPx
        lastOverlayTargetHeight = targetHeight
    }

    @Synchronized
    private fun processTextToBitmapSafe(src: Bitmap): Bitmap {
        if (src.isRecycled) return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)

        // Crop 4 pixel di atas untuk membuang garis biru artefak MS2; pada stream SD, crop juga 8.5% bawah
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

        return bitmap
    }

    // =====================================================================
    // SNAPSHOT
    // =====================================================================

    private fun takeSnapshot() {
        var dir = snapshotsDir
        if (dir == null || !dir.exists()) {
            sessionDir?.let {
                dir = StorageUtils.ensureChildDir(it, "Snapshots").also { d -> snapshotsDir = d }
            }
        }
        if (dir == null || !dir!!.exists()) {
            Toast.makeText(requireContext(), "Gagal membuat direktori snapshot", Toast.LENGTH_LONG)
                .show(); return
        }
        // Capture bitmap di main thread (harus dari TextureView di UI thread)
        val bmp = if (usePhoneCamera) phoneCameraView?.bitmap else textureView?.bitmap
        if (bmp == null) {
            Toast.makeText(requireContext(), "Gagal capture bitmap", Toast.LENGTH_SHORT)
                .show(); return
        }
        // Salin bitmap agar aman diproses di background thread
        val bmpCopy = bmp.copy(Bitmap.Config.ARGB_8888, true)
        lastSnapshotMs = System.currentTimeMillis()
        val saveDir = dir!!

        // Pindahkan SEMUA heavy work ke background thread agar UI tidak freeze:
        // - Canvas overlay drawing (processTextToBitmapSafe)
        // - Disk I/O (saveJpegWithPrefix)
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                val outBmp = processTextToBitmapSafe(bmpCopy)
                try {
                    StorageUtils.saveJpegWithPrefix(saveDir, outBmp, prefix = "ss")
                } finally {
                    if (outBmp !== bmpCopy && !outBmp.isRecycled) outBmp.recycle()
                }
            }.onSuccess {
                withContext(Dispatchers.Main) {
                    if (isAdded) {
                        Toast.makeText(requireContext(), "📸 SNAPSHOT TERSIMPAN!", Toast.LENGTH_SHORT).show()
                        refreshThumbs()
                    }
                }
            }.onFailure { err ->
                withContext(Dispatchers.Main) {
                    if (isAdded) {
                        Toast.makeText(requireContext(), "Gagal menyimpan: ${err.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }

            // Recycle copy setelah selesai
            if (!bmpCopy.isRecycled) bmpCopy.recycle()
        }
    }

    // =====================================================================
    // HELPERS
    // =====================================================================

    private fun toggleSystemUI() {
        val window = requireActivity().window
        if (isLandscape()) {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
            androidx.core.view.WindowInsetsControllerCompat(window, window.decorView).let {
                it.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                it.systemBarsBehavior =
                    androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                }
            }
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, true)
            androidx.core.view.WindowInsetsControllerCompat(window, window.decorView)
                .show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            updateStatusBarColor()
        }
    }

    private fun updateStatusBarColor() {
        val color = if (isLandscape()) R.color.colorBlack else R.color.colorButton
        requireActivity().window.statusBarColor = ContextCompat.getColor(requireContext(), color)
    }

    private fun ensureResourcesAvailable() {
        if (!isAdded) return
        runCatching {
            if (usePhoneCamera) {
                if (phoneCameraView?.display == null) view?.post { if (isAdded) startPhoneCamera() }
            } else {
                val mp = mediaPlayer
                if (mp != null && !mp.isPlaying) view?.post { if (isAdded) runCatching { mp.play() } }
            }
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
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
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
        if (!isAdded || view == null || DeviceTypeDetector.isTvDevice(requireContext())) return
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
                val proto = if (DeviceTypeDetector.shouldUseLibVlcUdpTransport(ctx)) "UDP" else "TCP"
                diagView.text = "LibVLC($proto) | $hwFlag | $res | $wifi"
                delay(1000L)
            }
        }
    }

    private fun setKeepScreenOn(enable: Boolean) {
        activity?.apply {
            if (enable) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun stopStreamAndExit() {
        startActivity(Intent(requireContext(), HomeActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            putExtra("open_tab", "media")
        })
        requireActivity().finish()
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
            File(parent, "Snapshots").listFiles { f -> f.extension.equals("jpg", true) }.orEmpty()
        val vids =
            File(parent, "Video").listFiles { f -> f.extension.equals("mp4", true) }.orEmpty()
        val merged = (imgs.map { MediaItem(it, MediaType.IMAGE) } +
                vids.map { MediaItem(it, MediaType.VIDEO) })
            .sortedByDescending { it.file.lastModified() }
        allMediaItems = merged
        val empty = merged.isEmpty()
        binding.tvEmptyThumbs?.visibility = if (empty) View.VISIBLE else View.GONE
        binding.tvImgNoMedia?.visibility = if (empty) View.VISIBLE else View.GONE
        binding.tvImgSubtitleNoMedia?.visibility = if (empty) View.VISIBLE else View.GONE
        binding.rvThumbs.visibility = if (empty) View.GONE else View.VISIBLE
        binding.btnSimpanCase.visibility = if (empty) View.GONE else View.VISIBLE
        thumbsAdapter.submitList(merged)
    }

    private fun enterSelectionMode() {
        selectionMode = true
        binding.topAppBar.menu.clear()
        binding.topAppBar.inflateMenu(R.menu.menu_video_fragment_select)
        binding.topAppBar.title = "0 dipilih"
        binding.topAppBar.setOnMenuItemClickListener {
            when (it.itemId) {
                R.id.action_delete_selected -> confirmDeleteSelected()
                R.id.action_done_select -> exitSelectionMode()
            }; true
        }
        thumbsAdapter.setSelectionMode(true)
    }

    private fun confirmDeleteSelected() {
        val files = thumbsAdapter.getSelectedItems()
        if (files.isEmpty()) return
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Hapus ${files.size} item?")
            .setPositiveButton("Hapus") { _, _ -> files.forEach { runCatching { it.delete() } }; refreshThumbs(); exitSelectionMode() }
            .setNegativeButton("Batal", null).show()
    }

    private fun exitSelectionMode() {
        selectionMode = false
        binding.topAppBar.menu.clear()
        binding.topAppBar.inflateMenu(R.menu.menu_video_fragment)
        binding.topAppBar.title = "Cervexa Colposcope"
        binding.topAppBar.setOnMenuItemClickListener {
            when (it.itemId) {
                R.id.action_info_pasien -> showPatientInfoBottomSheet()
                R.id.action_pilih -> enterSelectionMode()
            }; true
        }
        thumbsAdapter.setSelectionMode(false)
    }

    private fun openPreview(position: Int) {
        val paths = ArrayList(allMediaItems.map { it.file.absolutePath })
        val types = ArrayList(allMediaItems.map { it.type.name })
        val target = if (isLandscape())
            com.idn.kmed.cervexa.gallery.MediaPagerActivityLand::class.java
        else
            com.idn.kmed.cervexa.gallery.MediaPagerActivity::class.java
        startActivity(Intent(requireContext(), target).apply {
            putStringArrayListExtra("paths", paths); putStringArrayListExtra("types", types)
            putExtra("index", position); putExtra("forceLandscape", isLandscape())
            putExtra("patient_nama", patientNama)
            putExtra("patient_name", patientNama)
            putExtra("patient_nik", patientNik)
            putExtra("patient_rs", patientRs)
            putExtra("patient_nrm", patientNrm)
            putExtra("patient_dob_utc", patientDobUtc)
            putExtra("session_dir", sessionDir?.absolutePath)
        })
    }

    // =====================================================================
    // DIALOGS
    // =====================================================================

    private fun showSaveConfirmDialog() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Konfirmasi").setMessage("Simpan media dan tutup sesi?")
            .setPositiveButton("Simpan") { _, _ ->
                showSavingProgressAndExecute()
            }
            .setNegativeButton("Batal", null).show()
    }

    private fun showSavingProgressAndExecute() {
        val pv = layoutInflater.inflate(R.layout.dialog_progress_saving, null)
        val pd =
            MaterialAlertDialogBuilder(requireContext()).setView(pv).setCancelable(false).create()
        pd.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_custom)
        pd.show()
        val bar = pv.findViewById<LinearProgressIndicator>(R.id.progress)
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {
            repeat(10) { bar.setProgressCompat((it + 1) * 10, true); delay(50) }
            withContext(Dispatchers.IO) { delay(500) }
            pd.dismiss(); showSaveSuccessDialog()
        }
    }

    private fun showSaveSuccessDialog() {
        val v = layoutInflater.inflate(R.layout.dialog_save_success, null)
        val d = MaterialAlertDialogBuilder(requireContext()).setView(v).create()
        d.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_custom); d.show()
        v.findViewById<TextView>(R.id.tvAction)?.apply {
            isClickable = true; requestFocus()
            setOnClickListener {
                d.dismiss()
                requireActivity().requestedOrientation =
                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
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
                Date(
                    patientDobUtc
                )
            ) else "-"
        dialog.findViewById<TextView>(R.id.tvNrm)?.text =
            patientNrm.ifBlank { "Tidak ada nomor rekam medis" }
        dialog.show()
    }

    private fun showImageEnhancementDialog() {
        Toast.makeText(
            requireContext(),
            "Enhancement: B=$brightness C=$contrast S=$saturation", Toast.LENGTH_LONG
        ).show()
    }

    // =====================================================================
    // SAVED STATE
    // =====================================================================

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putFloat("currentScale", currentScale)
        outState.putFloat("panTxVlc", panTxVlc); outState.putFloat("panTyVlc", panTyVlc)
        outState.putFloat("panTxPhone", panTxPhone); outState.putFloat("panTyPhone", panTyPhone)
        outState.putBoolean("usePhoneCamera", usePhoneCamera)
        outState.putBoolean("recording", record.get())
    }

    override fun onViewStateRestored(savedInstanceState: Bundle?) {
        super.onViewStateRestored(savedInstanceState)
        savedInstanceState?.let {
            currentScale = it.getFloat("currentScale", 1f)
            panTxVlc = it.getFloat("panTxVlc", 0f); panTyVlc = it.getFloat("panTyVlc", 0f)
            panTxPhone = it.getFloat("panTxPhone", 0f); panTyPhone = it.getFloat("panTyPhone", 0f)
            usePhoneCamera = it.getBoolean("usePhoneCamera", false)
            view?.post { applyZoomAndPan() }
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

    private fun loadSavedColorCalibration(ctx: android.content.Context) {
        val calPrefs = ctx.getSharedPreferences("cervexa_color_calibration", android.content.Context.MODE_PRIVATE)
        isUserColorCustomized = calPrefs.getBoolean("user_customized_v3", false)
        if (isUserColorCustomized) {
            currentBrightness = calPrefs.getFloat("brightness", 0f)
            currentContrast = calPrefs.getFloat("contrast", 1.00f)
            currentSaturation = calPrefs.getFloat("saturation", 1.00f)
            currentRed = calPrefs.getFloat("red", 1.00f)
            currentGreen = calPrefs.getFloat("green", 1.00f)
            currentBlue = calPrefs.getFloat("blue", 1.00f)
            currentHue = calPrefs.getFloat("hue", 0f)
        } else if (DeviceTypeDetector.isTvDevice(ctx)) {
            // Smart TV murni: pertahankan netral yang sudah sesuai di TV
            currentBrightness = 0f
            currentContrast = 1.00f
            currentSaturation = 1.00f
            currentRed = 1.00f
            currentGreen = 1.00f
            currentBlue = 1.00f
            currentHue = 0f
        } else {
            // Standing Tablet / layar lebar IPS: redam merah pekat bawaan MS2 agar jadi pink lembut & terang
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
        context?.getSharedPreferences("cervexa_color_calibration", android.content.Context.MODE_PRIVATE)?.edit()?.apply {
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
            btnToggleDebug?.visibility = android.view.View.VISIBLE
        } else {
            btnToggleDebug?.visibility = android.view.View.GONE
        }
    }

    companion object {
        private val TAG = VideoFragmentTv::class.java.simpleName

        /** Resolusi & fps rekaman — turunkan untuk STB KitKat-Nougat */
        const val REC_WIDTH = 640
        const val REC_HEIGHT = 480
        const val STB_FPS = 15
        const val STB_BITRATE = 1_500_000 // 1.5 Mbps cukup untuk 640×480

        // ===== Overlay Text Scaling =====
        // Smart TV/STB dipertahankan (0.042f); Tablet/HP lebih ringkas (0.032f)
        private const val TEXT_SCALE = 0.042f
        private const val TEXT_MIN_PX = 18f
        private const val TEXT_MAX_PX = 48f
        private const val MOBILE_TEXT_SCALE = 0.032f
        private const val MOBILE_TEXT_MIN_PX = 14f
        private const val MOBILE_TEXT_MAX_PX = 38f

        // Default lembut untuk meredam merah pekat MS2 di layar lebar/IPS standing tablet
        private const val SOFT_DEFAULT_BRIGHTNESS = 14f
        private const val SOFT_DEFAULT_CONTRAST = 1.00f
        private const val SOFT_DEFAULT_SATURATION = 0.68f
        private const val SOFT_DEFAULT_RED = 0.94f
        private const val SOFT_DEFAULT_GREEN = 1.00f
        private const val SOFT_DEFAULT_BLUE = 1.00f
    }
}