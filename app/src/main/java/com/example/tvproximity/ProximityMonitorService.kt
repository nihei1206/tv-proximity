package com.example.tvproximity

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.util.Size
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class ProximityMonitorService : LifecycleService() {

    private lateinit var windowManager: WindowManager
    private lateinit var powerManager: PowerManager
    private lateinit var audioManager: AudioManager
    private lateinit var usageStatsManager: UsageStatsManager
    private lateinit var cameraManager: CameraManager
    private lateinit var cameraThread: HandlerThread
    private lateinit var cameraHandler: Handler
    private lateinit var faceDetector: FaceDetector
    private val mainHandler = Handler(Looper.getMainLooper())

    private var blackoutView: View? = null
    private var telemetryServer: LocalTelemetryServer? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null

    private val isProcessing = AtomicBoolean(false)
    private val cameraOpenInFlight = AtomicBoolean(false)
    private val serviceStartElapsedMs: Long = SystemClock.elapsedRealtime()

    @Volatile
    private var isCameraOpen: Boolean = false
    @Volatile
    private var activeCameraId: String? = null
    @Volatile
    private var activeSensorOrientation: Int = 0
    @Volatile
    private var cameraOpenElapsedMs: Long = 0L
    @Volatile
    private var cameraOpenStartElapsedMs: Long = 0L
    @Volatile
    private var lastFrameReceivedElapsedMs: Long = 0L
    @Volatile
    private var lastCameraStateLabel: String = "CLOSED"
    @Volatile
    private var lastAnalyzedElapsedMs: Long = 0L
    @Volatile
    private var tooCloseStartElapsedMs: Long = 0L
    @Volatile
    private var lastTooCloseElapsedMs: Long = 0L
    @Volatile
    private var isBlackoutActive: Boolean = false
    @Volatile
    private var proximityThreshold: Float = DEFAULT_PROXIMITY_THRESHOLD
    @Volatile
    private var youtubeOnly: Boolean = true
    @Volatile
    private var requirePlayback: Boolean = true

    @Volatile
    private var lastForegroundPackage: String? = null
    private var lastUsageQueryWallMs: Long = 0L
    @Volatile
    private var usageStatsAvailable: Boolean = false
    @Volatile
    private var lastActivePlaybackElapsedMs: Long = 0L
    private var lastLoggedStateSummary: String = ""
    @Volatile
    private var lastScreenInteractive: Boolean = false
    @Volatile
    private var lastIsYouTubeForeground: Boolean = false
    @Volatile
    private var lastIsMediaPlaying: Boolean = false
    @Volatile
    private var lastAudioIsMusicActive: Boolean = false
    @Volatile
    private var lastActivePlaybackCount: Int = 0
    @Volatile
    private var lastShouldMonitor: Boolean = false
    @Volatile
    private var lastIdleReason: String = "INIT"
    @Volatile
    private var lastCameraError: String? = null
    @Volatile
    private var lastPolicyRecoveryElapsedMs: Long = 0L
    @Volatile
    private var cachedCameraIds: List<String> = emptyList()
    @Volatile
    private var lastFacesCount: Int = 0
    @Volatile
    private var lastTargetsCount: Int = 0
    @Volatile
    private var lastTargetRatio: Float = 0f
    @Volatile
    private var lastBoxesJson: JSONArray = JSONArray()

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    recordLog("D", "screen", "Screen OFF -> releasing camera immediately")
                    closeCameraAndResetOverlay()
                }
                Intent.ACTION_SCREEN_ON -> {
                    recordLog("D", "screen", "Screen ON -> evaluating playback state")
                    refreshCameraIdListAsync()
                    evaluateMonitoringState()
                }
            }
        }
    }

    private val cameraAvailabilityCallback = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(cameraId: String) {
            recordLog("I", "camera", "CameraManager: camera available id=$cameraId", mapOf("cameraId" to cameraId))
            refreshCameraIdListAsync()
            mainHandler.post { evaluateMonitoringState() }
        }

        override fun onCameraUnavailable(cameraId: String) {
            // Note: Android also fires onCameraUnavailable when THIS app opens the camera.
            // Real disconnects are handled by CameraDevice.StateCallback.onDisconnected / onError.
            recordLog("D", "camera", "CameraManager: camera unavailable id=$cameraId (in-use or removed)", mapOf("cameraId" to cameraId))
            refreshCameraIdListAsync()
        }
    }

    private val statePollRunnable = object : Runnable {
        override fun run() {
            evaluateMonitoringState()
            mainHandler.postDelayed(this, STATE_POLL_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        powerManager = getSystemService(POWER_SERVICE) as PowerManager
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        usageStatsManager = getSystemService(USAGE_STATS_SERVICE) as UsageStatsManager
        cameraManager = getSystemService(CAMERA_SERVICE) as CameraManager
        cameraThread = HandlerThread("TvProximityCamera").apply { start() }
        cameraHandler = Handler(cameraThread.looper)

        val detectorOptions = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
            .setMinFaceSize(0.03f)
            .build()
        faceDetector = FaceDetection.getClient(detectorOptions)

        if (!hasCameraPermission()) {
            Log.e(TAG, "CAMERA permission is not granted. Run: adb shell pm grant $packageName android.permission.CAMERA")
            stopSelf()
            return
        }

        startAsCameraForegroundService()
        setupOverlayViews()

        telemetryServer = LocalTelemetryServer(
            port = LocalTelemetryServer.DEFAULT_PORT,
            statusProvider = { buildStatusSnapshot() },
            configUpdater = { params -> applyRemoteConfig(params) }
        ).also { it.start() }
        recordLog("I", "lifecycle", "ProximityMonitorService created (Camera2 dynamic ID, telemetry port=${LocalTelemetryServer.DEFAULT_PORT})")

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        registerReceiver(screenStateReceiver, filter)
        cameraHandler.post {
            refreshCameraIdListNow()
            runCatching { cameraManager.registerAvailabilityCallback(cameraAvailabilityCallback, cameraHandler) }
                .onFailure { e -> recordLog("W", "camera", "Failed to register AvailabilityCallback", throwable = e) }
        }
        mainHandler.post(statePollRunnable)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (!hasCameraPermission()) {
            stopSelf()
            return START_NOT_STICKY
        }

        intent?.let {
            if (it.hasExtra(EXTRA_THRESHOLD)) {
                val requested = it.getFloatExtra(EXTRA_THRESHOLD, DEFAULT_PROXIMITY_THRESHOLD)
                if (requested in 0.03f..0.95f) {
                    proximityThreshold = requested
                }
            }
        }

        recordLog(
            "I",
            "lifecycle",
            String.format(
                Locale.US,
                "Service active (camera2=dynamic, target=%dx%d, youtubeOnly=%b, requirePlayback=%b, threshold=%.3f, intervalMs=%d, enterDebounceMs=%d, releaseDebounceMs=%d)",
                TARGET_WIDTH,
                TARGET_HEIGHT,
                youtubeOnly,
                requirePlayback,
                proximityThreshold,
                ANALYSIS_INTERVAL_MS,
                ENTER_DEBOUNCE_MS,
                RELEASE_DEBOUNCE_MS
            )
        )

        evaluateMonitoringState()
        return START_STICKY
    }

    private fun recordLog(
        level: String,
        type: String,
        message: String,
        data: Map<String, Any?>? = null,
        throwable: Throwable? = null
    ) {
        when (level) {
            "E" -> if (throwable != null) Log.e(TAG, message, throwable) else Log.e(TAG, message)
            "W" -> if (throwable != null) Log.w(TAG, message, throwable) else Log.w(TAG, message)
            "I" -> Log.i(TAG, message)
            else -> Log.d(TAG, message)
        }
        val enriched = if (throwable != null) {
            val map = LinkedHashMap<String, Any?>()
            if (data != null) map.putAll(data)
            map["error"] = "${throwable.javaClass.simpleName}: ${throwable.message}"
            map
        } else {
            data
        }
        telemetryServer?.publishEvent(level, type, message, enriched)
    }

    private fun refreshCameraIdListAsync() {
        cameraHandler.post { refreshCameraIdListNow() }
    }

    private fun refreshCameraIdListNow(): List<String> {
        return runCatching {
            val ids = cameraManager.cameraIdList.toList()
            cachedCameraIds = ids
            ids
        }.onFailure { e ->
            lastCameraError = "cameraIdList: ${e.message}"
        }.getOrDefault(cachedCameraIds)
    }

    private fun buildStatusSnapshot(): JSONObject {
        val nowElapsed = SystemClock.elapsedRealtime()
        val lastAnalyzedAgo = if (lastAnalyzedElapsedMs > 0L) nowElapsed - lastAnalyzedElapsedMs else -1L
        return JSONObject().apply {
            put("cameraPermission", hasCameraPermission())
            put("overlayPermission", Settings.canDrawOverlays(this@ProximityMonitorService))
            put("usageStatsAvailable", usageStatsAvailable)
            put("screenInteractive", lastScreenInteractive)
            put("foregroundPackage", lastForegroundPackage ?: JSONObject.NULL)
            put("isYouTubeForeground", lastIsYouTubeForeground)
            put("isMediaPlaying", lastIsMediaPlaying)
            put("audioIsMusicActive", lastAudioIsMusicActive)
            put("activePlaybackCount", lastActivePlaybackCount)
            put("shouldMonitor", lastShouldMonitor)
            put("idleReason", lastIdleReason)
            put("isCameraBound", isCameraOpen)
            put("cameraBindInFlight", cameraOpenInFlight.get())
            put("activeCameraId", activeCameraId ?: JSONObject.NULL)
            put("cameraState", lastCameraStateLabel)
            put("cameraManagerIds", JSONArray(cachedCameraIds))
            put("lastCameraError", lastCameraError ?: JSONObject.NULL)
            put("threshold", proximityThreshold.toDouble())
            put("youtubeOnly", youtubeOnly)
            put("requirePlayback", requirePlayback)
            put("lastFacesCount", lastFacesCount)
            put("lastTargetsCount", lastTargetsCount)
            put("lastRatio", lastTargetRatio.toDouble())
            put("lastBoxes", lastBoxesJson)
            put("isBlackoutActive", isBlackoutActive)
            put("lastAnalyzedAgoMs", lastAnalyzedAgo)
            put("uptimeSec", (nowElapsed - serviceStartElapsedMs) / 1000L)
            put("telemetryPort", LocalTelemetryServer.DEFAULT_PORT)
            put("sseClients", telemetryServer?.sseClientCount ?: 0)
        }
    }

    private fun applyRemoteConfig(params: Map<String, String>): JSONObject {
        val changes = mutableListOf<String>()
        params["threshold"]?.toFloatOrNull()?.let { requested ->
            if (requested in 0.03f..0.95f) {
                proximityThreshold = requested
                changes.add(String.format(Locale.US, "threshold=%.3f", requested))
            }
        }
        params["youtubeOnly"]?.let { raw ->
            val enabled = raw.equals("true", ignoreCase = true) || raw == "1"
            youtubeOnly = enabled
            changes.add("youtubeOnly=$enabled")
        }
        params["requirePlayback"]?.let { raw ->
            val enabled = raw.equals("true", ignoreCase = true) || raw == "1"
            requirePlayback = enabled
            changes.add("requirePlayback=$enabled")
        }
        when (params["action"]) {
            "reconnect_camera" -> {
                recordLog("I", "config", "Remote action: reconnect_camera")
                lastCameraError = null
                closeCameraAndResetOverlay()
                refreshCameraIdListAsync()
                mainHandler.postDelayed({ evaluateMonitoringState() }, 400L)
                return buildStatusSnapshot()
            }
            "restart_service" -> {
                recordLog("I", "config", "Remote action: restart_service (refresh foreground camera access)")
                lastCameraError = null
                closeCameraAndResetOverlay()
                refreshCameraIdListAsync()
                triggerForegroundPermissionRefresh("remote_restart_service")
                return buildStatusSnapshot()
            }
        }
        if (changes.isNotEmpty() || params["action"] == "reevaluate") {
            recordLog(
                "I",
                "config",
                "Remote config updated: ${if (changes.isEmpty()) "reevaluate" else changes.joinToString(", ")}",
                params
            )
            refreshCameraIdListAsync()
            mainHandler.post { evaluateMonitoringState() }
        }
        return buildStatusSnapshot()
    }

    private fun triggerForegroundPermissionRefresh(reason: String) {
        if (!Settings.canDrawOverlays(this)) {
            recordLog("W", "recovery", "Cannot auto-refresh foreground access ($reason): SYSTEM_ALERT_WINDOW not granted")
            return
        }
        mainHandler.post {
            runCatching {
                val intent = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                }
                startActivity(intent)
                recordLog("I", "recovery", "Launched transparent MainActivity to refresh camera FGS access ($reason)")
            }.onFailure { e ->
                recordLog("E", "recovery", "Failed to launch MainActivity for recovery ($reason)", throwable = e)
            }
        }
    }

    private fun maybeRecoverCameraPolicyError(reason: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastPolicyRecoveryElapsedMs < POLICY_RECOVERY_COOLDOWN_MS) {
            return
        }
        lastPolicyRecoveryElapsedMs = now
        triggerForegroundPermissionRefresh(reason)
    }

    private fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun startAsCameraForegroundService() {
        val notificationManager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)

        val notification: Notification = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .setSilent(true)
            .build()

        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        )
    }

    private fun setupOverlayViews() {
        if (!Settings.canDrawOverlays(this)) {
            recordLog(
                "E",
                "permission",
                "SYSTEM_ALERT_WINDOW is not allowed. Run: adb shell appops set $packageName SYSTEM_ALERT_WINDOW allow"
            )
            return
        }

        if (blackoutView == null) {
            val view = View(this).apply {
                setBackgroundColor(Color.BLACK)
                visibility = View.GONE
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            )
            try {
                windowManager.addView(view, params)
                blackoutView = view
                recordLog("D", "overlay", "Blackout overlay view attached")
            } catch (e: Exception) {
                recordLog("E", "overlay", "Failed to attach blackout overlay view", throwable = e)
            }
        }
    }

    private fun evaluateMonitoringState() {
        if (blackoutView == null && Settings.canDrawOverlays(this)) {
            setupOverlayViews()
        }

        val screenInteractive = powerManager.isInteractive
        val foregroundPkg = resolveForegroundPackage()
        val isYouTubeForeground = foregroundPkg in YOUTUBE_PACKAGES
        val isMediaPlaying = isMediaPlaybackActive()
        val nowElapsed = SystemClock.elapsedRealtime()

        val appConditionMet = !youtubeOnly || isYouTubeForeground
        val playbackConditionMet = !requirePlayback || isMediaPlaying

        if (screenInteractive && appConditionMet && playbackConditionMet) {
            lastActivePlaybackElapsedMs = nowElapsed
        }

        val withinPlaybackGrace = isCameraOpen &&
            screenInteractive &&
            appConditionMet &&
            requirePlayback &&
            (nowElapsed - lastActivePlaybackElapsedMs) < PLAYBACK_IDLE_GRACE_MS

        val shouldMonitor = screenInteractive &&
            appConditionMet &&
            (playbackConditionMet || withinPlaybackGrace)

        val hasAnyCamera = cachedCameraIds.isNotEmpty()
        val idleReason = when {
            shouldMonitor && !hasAnyCamera -> "WAIT_CAMERA_DEVICE"
            shouldMonitor -> "ACTIVE"
            !screenInteractive -> "SCREEN_OFF"
            !appConditionMet -> "WAIT_YOUTUBE(fg=${foregroundPkg ?: "unknown"})"
            else -> "WAIT_PLAYBACK"
        }

        lastScreenInteractive = screenInteractive
        lastIsYouTubeForeground = isYouTubeForeground
        lastIsMediaPlaying = isMediaPlaying
        lastShouldMonitor = shouldMonitor
        lastIdleReason = idleReason

        val summary = "screen=$screenInteractive fg=${foregroundPkg ?: "unknown"} playing=$isMediaPlaying ytOnly=$youtubeOnly reqPlay=$requirePlayback monitor=$shouldMonitor reason=$idleReason"
        if (summary != lastLoggedStateSummary) {
            lastLoggedStateSummary = summary
            recordLog(
                "I",
                "state",
                "State -> $summary",
                mapOf(
                    "screen" to screenInteractive,
                    "fg" to foregroundPkg,
                    "playing" to isMediaPlaying,
                    "musicActive" to lastAudioIsMusicActive,
                    "activePlaybackCount" to lastActivePlaybackCount,
                    "youtubeOnly" to youtubeOnly,
                    "requirePlayback" to requirePlayback,
                    "monitor" to shouldMonitor,
                    "reason" to idleReason
                )
            )
            telemetryServer?.publishStatusSnapshot()
        }

        if (shouldMonitor) {
            if (!hasAnyCamera) {
                refreshCameraIdListAsync()
                if (isCameraOpen) {
                    closeCameraAndResetOverlay()
                }
                lastCameraError = "No camera device in CameraManager (USB camera disconnected or HAL reported 0 devices)"
                return
            }
            if (cameraOpenInFlight.get() && cameraOpenStartElapsedMs > 0L &&
                (nowElapsed - cameraOpenStartElapsedMs) >= CAMERA_OPEN_TIMEOUT_MS
            ) {
                lastCameraError = "Camera2 open timed out after ${CAMERA_OPEN_TIMEOUT_MS / 1000L}s (state=$lastCameraStateLabel)"
                recordLog("E", "watchdog", lastCameraError!!)
                closeCameraAndResetOverlay()
                refreshCameraIdListAsync()
            }
            if (isCameraOpen && isCameraStalled(nowElapsed)) {
                val stalledSec = (nowElapsed - maxOf(cameraOpenElapsedMs, lastFrameReceivedElapsedMs)) / 1000L
                lastCameraError = "Camera watchdog: no frames for ${stalledSec}s (id=$activeCameraId, state=$lastCameraStateLabel)"
                recordLog(
                    "W",
                    "watchdog",
                    "Camera stalled for ${stalledSec}s (id=$activeCameraId) -> reopening dynamically",
                    mapOf("stalledSec" to stalledSec, "cameraId" to activeCameraId, "cameraState" to lastCameraStateLabel)
                )
                closeCameraAndResetOverlay()
                refreshCameraIdListAsync()
            }
            openCameraIfNeeded()
        } else {
            closeCameraAndResetOverlay()
        }
    }

    private fun resolveForegroundPackage(): String? {
        val nowWall = System.currentTimeMillis()
        val queryStart = if (lastUsageQueryWallMs == 0L) {
            nowWall - INITIAL_USAGE_LOOKBACK_MS
        } else {
            (lastUsageQueryWallMs - 1000L).coerceAtLeast(0L)
        }

        runCatching {
            val events = usageStatsManager.queryEvents(queryStart, nowWall)
            val event = UsageEvents.Event()
            var latestPkg: String? = null
            var sawAnyEvent = false
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                sawAnyEvent = true
                @Suppress("DEPRECATION")
                if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED ||
                    event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
                ) {
                    val pkg = event.packageName
                    if (!pkg.isNullOrBlank() && pkg != packageName) {
                        latestPkg = pkg
                    }
                }
            }
            if (sawAnyEvent) {
                usageStatsAvailable = true
            }
            if (latestPkg != null) {
                lastForegroundPackage = latestPkg
            } else if (lastForegroundPackage == null) {
                val stats = usageStatsManager.queryUsageStats(
                    UsageStatsManager.INTERVAL_DAILY,
                    nowWall - INITIAL_USAGE_LOOKBACK_MS,
                    nowWall
                )
                if (!stats.isNullOrEmpty()) {
                    usageStatsAvailable = true
                }
                lastForegroundPackage = stats
                    ?.filter { it.packageName != packageName && it.lastTimeUsed > 0L }
                    ?.maxByOrNull { it.lastTimeUsed }
                    ?.packageName
            }
            lastUsageQueryWallMs = nowWall
        }.onFailure { e ->
            usageStatsAvailable = false
            recordLog("W", "permission", "Failed to query UsageStats (grant GET_USAGE_STATS via adb)", throwable = e)
        }

        return lastForegroundPackage
    }

    private fun isMediaPlaybackActive(): Boolean {
        val musicActive = audioManager.isMusicActive
        lastAudioIsMusicActive = musicActive
        val mediaConfigCount = runCatching {
            audioManager.activePlaybackConfigurations.count { config ->
                config.audioAttributes.usage == AudioAttributes.USAGE_MEDIA
            }
        }.getOrDefault(0)
        lastActivePlaybackCount = mediaConfigCount
        return musicActive || mediaConfigCount > 0
    }

    private fun isCameraStalled(nowElapsed: Long): Boolean {
        if (cameraOpenElapsedMs <= 0L) return false
        val lastActivity = maxOf(cameraOpenElapsedMs, lastFrameReceivedElapsedMs)
        return (nowElapsed - lastActivity) >= CAMERA_STALL_TIMEOUT_MS
    }

    @SuppressLint("MissingPermission")
    private fun openCameraIfNeeded() {
        if (isCameraOpen || !cameraOpenInFlight.compareAndSet(false, true)) {
            return
        }
        cameraOpenStartElapsedMs = SystemClock.elapsedRealtime()
        lastCameraStateLabel = "OPENING"

        cameraHandler.post {
            try {
                if (!hasCameraPermission()) {
                    cameraOpenInFlight.set(false)
                    lastCameraStateLabel = "NO_PERMISSION"
                    return@post
                }

                // Dynamically pick whichever camera ID is currently attached right now
                val currentIds = refreshCameraIdListNow()
                val chosenId = currentIds.firstOrNull()
                if (chosenId == null) {
                    cameraOpenInFlight.set(false)
                    cameraOpenStartElapsedMs = 0L
                    lastCameraStateLabel = "NO_CAMERA"
                    lastCameraError = "No camera device in CameraManager (0 devices)"
                    telemetryServer?.publishStatusSnapshot()
                    return@post
                }

                val characteristics = cameraManager.getCameraCharacteristics(chosenId)
                val sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
                val configMap = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val yuvSizes = configMap?.getOutputSizes(ImageFormat.YUV_420_888)
                val targetSize = chooseBestSize(yuvSizes)

                activeCameraId = chosenId
                activeSensorOrientation = sensorOrientation
                lastCameraStateLabel = "OPENING(id=$chosenId)"

                recordLog(
                    "I",
                    "camera",
                    "Opening Camera2 id=$chosenId size=${targetSize.width}x${targetSize.height} orientation=$sensorOrientation (available=${currentIds.joinToString(",")})",
                    mapOf(
                        "cameraId" to chosenId,
                        "width" to targetSize.width,
                        "height" to targetSize.height,
                        "orientation" to sensorOrientation,
                        "availableIds" to currentIds.joinToString(",")
                    )
                )

                val reader = ImageReader.newInstance(
                    targetSize.width,
                    targetSize.height,
                    ImageFormat.YUV_420_888,
                    2
                ).apply {
                    setOnImageAvailableListener({ r -> onImageAvailable(r) }, cameraHandler)
                }
                imageReader?.close()
                imageReader = reader

                cameraManager.openCamera(
                    chosenId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            if (!lastShouldMonitor || !cameraOpenInFlight.get()) {
                                runCatching { camera.close() }
                                cameraOpenInFlight.set(false)
                                return
                            }
                            cameraDevice = camera
                            lastCameraStateLabel = "OPENED(id=${camera.id})"
                            startCaptureSession(camera, reader)
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            recordLog("W", "camera", "Camera2 disconnected id=${camera.id}", mapOf("cameraId" to camera.id))
                            lastCameraError = "Camera2 disconnected (id=${camera.id})"
                            runCatching { camera.close() }
                            closeCameraInternal()
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            recordLog("E", "camera", "Camera2 error=$error id=${camera.id}", mapOf("cameraId" to camera.id, "error" to error))
                            lastCameraError = "Camera2 error=$error (id=${camera.id})"
                            runCatching { camera.close() }
                            closeCameraInternal()
                            if (error == CameraDevice.StateCallback.ERROR_CAMERA_DISABLED) {
                                maybeRecoverCameraPolicyError("camera_error_3_disabled")
                            }
                        }
                    },
                    cameraHandler
                )
            } catch (e: CameraAccessException) {
                cameraOpenInFlight.set(false)
                cameraOpenStartElapsedMs = 0L
                lastCameraStateLabel = "ERROR"
                lastCameraError = "CameraAccessException(${e.reason}): ${e.message}"
                recordLog("E", "camera", "Failed to open Camera2", throwable = e)
                telemetryServer?.publishStatusSnapshot()
                if (e.reason == CameraAccessException.CAMERA_DISABLED) {
                    maybeRecoverCameraPolicyError("camera_access_disabled_by_policy")
                }
            } catch (e: Exception) {
                cameraOpenInFlight.set(false)
                cameraOpenStartElapsedMs = 0L
                lastCameraStateLabel = "ERROR"
                lastCameraError = "${e.javaClass.simpleName}: ${e.message}"
                recordLog("E", "camera", "Failed to open Camera2", throwable = e)
                telemetryServer?.publishStatusSnapshot()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun startCaptureSession(camera: CameraDevice, reader: ImageReader) {
        try {
            val surface = reader.surface
            camera.createCaptureSession(
                listOf(surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cameraDevice !== camera || !lastShouldMonitor) {
                            runCatching { session.close() }
                            return
                        }
                        try {
                            captureSession = session
                            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(surface)
                            }.build()
                            session.setRepeatingRequest(request, null, cameraHandler)
                            isCameraOpen = true
                            cameraOpenInFlight.set(false)
                            cameraOpenStartElapsedMs = 0L
                            cameraOpenElapsedMs = SystemClock.elapsedRealtime()
                            lastCameraError = null
                            lastCameraStateLabel = "STREAMING(id=${camera.id})"
                            recordLog("I", "camera", "Camera2 streaming started (id=${camera.id})", mapOf("cameraId" to camera.id))
                            telemetryServer?.publishStatusSnapshot()
                        } catch (e: Exception) {
                            lastCameraError = "setRepeatingRequest: ${e.message}"
                            recordLog("E", "camera", "Failed to start Camera2 repeating request", throwable = e)
                            closeCameraInternal()
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        lastCameraError = "Camera2 capture session configure failed (id=${camera.id})"
                        recordLog("E", "camera", lastCameraError!!)
                        closeCameraInternal()
                    }
                },
                cameraHandler
            )
        } catch (e: Exception) {
            lastCameraError = "createCaptureSession: ${e.message}"
            recordLog("E", "camera", "Failed to create Camera2 capture session", throwable = e)
            closeCameraInternal()
        }
    }

    private fun chooseBestSize(sizes: Array<Size>?): Size {
        if (sizes.isNullOrEmpty()) return Size(TARGET_WIDTH, TARGET_HEIGHT)
        val exact = sizes.firstOrNull { it.width == TARGET_WIDTH && it.height == TARGET_HEIGHT }
        if (exact != null) return exact
        return sizes.minByOrNull { size ->
            val areaDiff = abs(size.width * size.height - TARGET_WIDTH * TARGET_HEIGHT)
            // Prefer sizes >= 320x240 slightly over tiny ones
            val penalty = if (size.width < TARGET_WIDTH || size.height < TARGET_HEIGHT) 50_000 else 0
            areaDiff + penalty
        } ?: Size(TARGET_WIDTH, TARGET_HEIGHT)
    }

    private fun closeCameraAndResetOverlay() {
        tooCloseStartElapsedMs = 0L
        lastTooCloseElapsedMs = 0L
        if (isBlackoutActive) {
            isBlackoutActive = false
            setBlackoutVisible(false)
        }
        val needsClose = isCameraOpen || cameraOpenInFlight.get() || cameraDevice != null || imageReader != null
        if (needsClose) {
            cameraHandler.post { closeCameraInternal() }
        }
    }

    private fun closeCameraInternal() {
        val wasOpen = isCameraOpen || cameraOpenInFlight.get() || cameraDevice != null
        isCameraOpen = false
        cameraOpenInFlight.set(false)
        cameraOpenStartElapsedMs = 0L
        cameraOpenElapsedMs = 0L
        activeCameraId = null
        lastCameraStateLabel = "CLOSED"
        lastBoxesJson = JSONArray()
        telemetryServer?.updateDebugFrame(null)

        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null

        if (wasOpen) {
            recordLog("I", "camera", "Camera2 closed (idle / webcam LED OFF)")
            telemetryServer?.publishStatusSnapshot()
        }
    }

    private fun onImageAvailable(reader: ImageReader) {
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return
        if (!isCameraOpen) {
            image.close()
            return
        }
        val now = SystemClock.elapsedRealtime()
        lastFrameReceivedElapsedMs = now
        if (now - lastAnalyzedElapsedMs < ANALYSIS_INTERVAL_MS || !isProcessing.compareAndSet(false, true)) {
            image.close()
            return
        }
        lastAnalyzedElapsedMs = now

        val rotationDegrees = activeSensorOrientation
        val uprightWidth = if (rotationDegrees == 90 || rotationDegrees == 270) image.height else image.width
        val uprightHeight = if (rotationDegrees == 90 || rotationDegrees == 270) image.width else image.height

        if (telemetryServer?.isDebugFrameRecentlyRequested() == true) {
            runCatching { yuv420ToJpeg(image, rotationDegrees) }
                .onSuccess { jpeg -> telemetryServer?.updateDebugFrame(jpeg) }
                .onFailure { e -> Log.w(TAG, "Failed to encode debug JPEG", e) }
        } else {
            telemetryServer?.updateDebugFrame(null)
        }

        try {
            val inputImage = InputImage.fromMediaImage(image, rotationDegrees)
            faceDetector.process(inputImage)
                .addOnSuccessListener { faces ->
                    if (!isCameraOpen) {
                        return@addOnSuccessListener
                    }
                    handleDetectionResult(
                        faces = faces,
                        imageWidth = uprightWidth,
                        imageHeight = uprightHeight,
                        nowElapsedMs = SystemClock.elapsedRealtime()
                    )
                }
                .addOnFailureListener { e ->
                    recordLog("E", "mlkit", "ML Kit face detection failed", throwable = e)
                }
                .addOnCompleteListener {
                    isProcessing.set(false)
                    image.close()
                }
        } catch (e: Exception) {
            isProcessing.set(false)
            image.close()
            recordLog("E", "mlkit", "Failed to create InputImage from Camera2 frame", throwable = e)
        }
    }

    private fun yuv420ToJpeg(image: Image, rotationDegrees: Int): ByteArray? {
        val width = image.width
        val height = image.height
        val ySize = width * height
        val nv21 = ByteArray(ySize + ySize / 2)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        var dstPos = 0
        for (row in 0 until height) {
            val rowStart = row * yRowStride
            if (yPixelStride == 1) {
                yBuf.position(rowStart)
                yBuf.get(nv21, dstPos, width)
                dstPos += width
            } else {
                for (col in 0 until width) {
                    nv21[dstPos++] = yBuf.get(rowStart + col * yPixelStride)
                }
            }
        }

        val uvHeight = height / 2
        val uvWidth = width / 2
        val vRowStride = vPlane.rowStride
        val vPixelStride = vPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        for (row in 0 until uvHeight) {
            for (col in 0 until uvWidth) {
                nv21[dstPos++] = vBuf.get(row * vRowStride + col * vPixelStride)
                nv21[dstPos++] = uBuf.get(row * uRowStride + col * uPixelStride)
            }
        }

        val out = ByteArrayOutputStream()
        YuvImage(nv21, ImageFormat.NV21, width, height, null)
            .compressToJpeg(Rect(0, 0, width, height), 72, out)
        val rawJpeg = out.toByteArray()
        if (rotationDegrees == 0) return rawJpeg

        val raw = BitmapFactory.decodeByteArray(rawJpeg, 0, rawJpeg.size) ?: return rawJpeg
        val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
        val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, false)
        if (rotated !== raw) raw.recycle()
        val rotOut = ByteArrayOutputStream()
        rotated.compress(Bitmap.CompressFormat.JPEG, 72, rotOut)
        rotated.recycle()
        return rotOut.toByteArray()
    }

    /**
     * When multiple faces are detected, prioritize faces positioned lower in the frame
     * (shorter viewers / children) and pick the closest (largest width ratio) among them.
     */
    private fun selectTargetFaces(faces: List<Face>, imageHeight: Int): Set<Face> {
        if (faces.size <= 1 || imageHeight <= 0) {
            return faces.toSet()
        }
        val lowestCenterYNorm = faces.maxOf { it.boundingBox.exactCenterY() / imageHeight.toFloat() }
        return faces.filter { face ->
            val centerYNorm = face.boundingBox.exactCenterY() / imageHeight.toFloat()
            (lowestCenterYNorm - centerYNorm) <= LOWER_FACE_BAND_NORM
        }.toSet()
    }

    private fun handleDetectionResult(
        faces: List<Face>,
        imageWidth: Int,
        imageHeight: Int,
        nowElapsedMs: Long
    ) {
        val threshold = proximityThreshold
        val targetFaces = selectTargetFaces(faces, imageHeight)

        val targetRatio = if (imageWidth > 0 && targetFaces.isNotEmpty()) {
            targetFaces.maxOf { face ->
                face.boundingBox.width().toFloat() / imageWidth.toFloat()
            }
        } else {
            0f
        }

        lastFacesCount = faces.size
        lastTargetsCount = targetFaces.size
        lastTargetRatio = targetRatio

        val isTooClose = targetRatio >= threshold
        var isPendingDark = false
        var blackoutChanged = false
        if (isTooClose) {
            lastTooCloseElapsedMs = nowElapsedMs
            if (tooCloseStartElapsedMs == 0L) {
                tooCloseStartElapsedMs = nowElapsedMs
            }
            val sustainedMs = nowElapsedMs - tooCloseStartElapsedMs
            if (!isBlackoutActive) {
                if (sustainedMs >= ENTER_DEBOUNCE_MS) {
                    isBlackoutActive = true
                    blackoutChanged = true
                    setBlackoutVisible(true)
                } else {
                    isPendingDark = true
                }
            }
        } else {
            tooCloseStartElapsedMs = 0L
            if (isBlackoutActive) {
                val elapsedSinceLastNear = nowElapsedMs - lastTooCloseElapsedMs
                if (elapsedSinceLastNear >= RELEASE_DEBOUNCE_MS) {
                    isBlackoutActive = false
                    blackoutChanged = true
                    setBlackoutVisible(false)
                }
            }
        }

        val boxesJson = JSONArray()
        if (imageWidth > 0 && imageHeight > 0) {
            for (face in faces) {
                val rect = face.boundingBox
                val ratio = rect.width().toFloat() / imageWidth.toFloat()
                val isTarget = face in targetFaces
                val state = when {
                    !isTarget -> "IGNORED"
                    ratio < threshold -> "OK"
                    isBlackoutActive -> "DARK"
                    else -> "PENDING_DARK"
                }
                boxesJson.put(
                    JSONObject().apply {
                        put("left", (rect.left.toFloat() / imageWidth.toFloat()).toDouble())
                        put("top", (rect.top.toFloat() / imageHeight.toFloat()).toDouble())
                        put("right", (rect.right.toFloat() / imageWidth.toFloat()).toDouble())
                        put("bottom", (rect.bottom.toFloat() / imageHeight.toFloat()).toDouble())
                        put("ratio", String.format(Locale.US, "%.3f", ratio).toDouble())
                        put("state", state)
                    }
                )
            }
        }
        lastBoxesJson = boxesJson

        recordLog(
            "D",
            "detect",
            String.format(
                Locale.US,
                "faces=%d targets=%d ratio=%.3f threshold=%.3f near=%b pending=%b blackout=%b",
                faces.size,
                targetFaces.size,
                targetRatio,
                threshold,
                isTooClose,
                isPendingDark,
                isBlackoutActive
            ),
            mapOf(
                "faces" to faces.size,
                "targets" to targetFaces.size,
                "ratio" to String.format(Locale.US, "%.3f", targetRatio).toDouble(),
                "threshold" to String.format(Locale.US, "%.3f", threshold).toDouble(),
                "near" to isTooClose,
                "pending" to isPendingDark,
                "blackout" to isBlackoutActive,
                "imageW" to imageWidth,
                "imageH" to imageHeight,
                "boxes" to boxesJson
            )
        )
        if (blackoutChanged) {
            telemetryServer?.publishStatusSnapshot()
        }
    }

    private fun setBlackoutVisible(visible: Boolean) {
        mainHandler.post {
            blackoutView?.visibility = if (visible) View.VISIBLE else View.GONE
            recordLog(
                "I",
                "blackout",
                "Blackout overlay visibility -> ${if (visible) "VISIBLE" else "GONE"}",
                mapOf("visible" to visible)
            )
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(statePollRunnable)
        runCatching { unregisterReceiver(screenStateReceiver) }
        runCatching { cameraManager.unregisterAvailabilityCallback(cameraAvailabilityCallback) }
        closeCameraAndResetOverlay()
        telemetryServer?.stop()
        telemetryServer = null
        blackoutView?.let { view ->
            runCatching { windowManager.removeView(view) }
            blackoutView = null
        }
        runCatching { faceDetector.close() }
        cameraThread.quitSafely()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "TvProximity"
        private const val NOTIFICATION_CHANNEL_ID = "tv_proximity_monitor"
        private const val NOTIFICATION_ID = 1001

        const val EXTRA_THRESHOLD = "threshold"

        const val DEFAULT_PROXIMITY_THRESHOLD = 0.065f
        private const val TARGET_WIDTH = 640
        private const val TARGET_HEIGHT = 480
        private const val LOWER_FACE_BAND_NORM = 0.15f
        private const val ANALYSIS_INTERVAL_MS = 700L
        private const val ENTER_DEBOUNCE_MS = 1200L
        private const val RELEASE_DEBOUNCE_MS = 2500L

        private const val STATE_POLL_INTERVAL_MS = 2000L
        private const val PLAYBACK_IDLE_GRACE_MS = 10_000L
        private const val CAMERA_OPEN_TIMEOUT_MS = 12_000L
        private const val CAMERA_STALL_TIMEOUT_MS = 12_000L
        private const val POLICY_RECOVERY_COOLDOWN_MS = 15_000L
        private const val INITIAL_USAGE_LOOKBACK_MS = 6L * 60L * 60L * 1000L

        private val YOUTUBE_PACKAGES = setOf(
            "com.google.android.youtube.tv",
            "com.google.android.youtube.tvkids"
        )
    }
}
