package com.tnibler.system.video

import android.Manifest
import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.SensorManager
import android.hardware.camera2.CaptureRequest
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.*
import android.os.StatFs
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import android.hardware.camera2.CameraCharacteristics
import android.widget.Toast
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.*
import androidx.camera.core.ExperimentalCameraFilter
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.*
import androidx.preference.PreferenceManager
import com.tnibler.system.*
import com.tnibler.system.R
import com.tnibler.system.keys.KeyManager
import com.tnibler.system.preference.SettingsFragment
import com.zhuinden.simplestackextensions.servicesktx.get
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.util.*

@ExperimentalCameraFilter
@ExperimentalCamera2Interop
class RecordingService : Service(), LifecycleOwner {
    private val TAG = javaClass.simpleName
    private val HEVC_BITRATE_REDUCTION_PERCENT = 40
    private val sharedPreferences by lazy { PreferenceManager.getDefaultSharedPreferences(this) }
    private val binder = RecordingServiceBinder()
    private var isBound = false
    private val notificationManager by lazy { NotificationManagerCompat.from(this) }
    private val notificationId = 1
    private val lowMemoryNotificationId = 2
    private val notificationBuilder by lazy { notificationBuilder(this) }
    private var recordingManager: RecordingManager? = null
    private val _state: MutableStateFlow<State> = MutableStateFlow(State.NotReadyToRecord(false, SelectedCamera.BACK, flashOn = false))
    val state = _state.asStateFlow()
    private var cameraSelector = CameraSelector.Builder().requireLensFacing(CameraSelector.LENS_FACING_BACK).build()
    private val lifecycleRegistry = LifecycleRegistry(this)
    private var cameraProvider: ProcessCameraProvider? = null
    private var videoCapture: VideoStreamCapture? = null
    private var camera: Camera? = null
    private lateinit var resolution: Size
    private val orientationEventListener by lazy { buildOrientationEventListener() }
    private var lastHandledOrientation: Orientation = Orientation.LAND_LEFT
    private var surfaceRotation: Int = Surface.ROTATION_90
    private var isInForeground = false
    private var startRecordingAction = false
    private var stopServiceAfterRecording = false
    private val vibrator by lazy { ContextCompat.getSystemService(this, Vibrator::class.java)!! }
    @Volatile private var isStopping = false
    private var pendingStartIntent: Intent? = null
    private var currentParams: RecordingParams? = null

    // Упрощенное решение для восстановления камеры
    private var isCameraRecoveryInProgress = false
    private val cameraRecoveryHandler = Handler(Looper.getMainLooper())
    private var cameraRecoveryAttempts = 0
    private val MAX_CAMERA_RECOVERY_ATTEMPTS = 3
    private var wasRecordingBeforeInterruption = false
    private var lastCameraCheckTime = 0L
    private val CAMERA_CHECK_INTERVAL = 2000L // Проверка каждые 2 секунды

    @SuppressLint("MissingPermission")
    private fun vibrateOnStart() {
        if (!sharedPreferences.getBoolean(SettingsFragment.PREF_VIBRATE_ON_START, true)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createOneShot(50, VibrationEffect.DEFAULT_AMPLITUDE))
        } else { @Suppress("DEPRECATION") vibrator.vibrate(50) }
    }

    @SuppressLint("MissingPermission")
    private fun vibrateOnStop() {
        if (!sharedPreferences.getBoolean(SettingsFragment.PREF_VIBRATE_ON_STOP, true)) return
        val pattern = longArrayOf(0, 100, 80, 100)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
        } else { @Suppress("DEPRECATION") vibrator.vibrate(pattern, -1) }
    }

    @SuppressLint("MissingPermission")
    private fun vibrateWhileRecording() {
        if (!sharedPreferences.getBoolean(SettingsFragment.PREF_VIBRATE_WHILE_RECORDING, true)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createOneShot(50, VibrationEffect.DEFAULT_AMPLITUDE))
        } else { @Suppress("DEPRECATION") vibrator.vibrate(50) }
    }

    // Упрощенный мониторинг состояния камеры
    private fun setupSimpleCameraMonitoring() {
        val cameraCheckHandler = Handler(Looper.getMainLooper())
        val cameraCheckRunnable = object : Runnable {
            override fun run() {
                checkCameraAvailability()
                cameraCheckHandler.postDelayed(this, 1000) // Проверяем каждую секунду
            }
        }

        cameraCheckHandler.postDelayed(cameraCheckRunnable, 1000)
    }

    private fun checkCameraAvailability() {
        if (state.value is State.Recording) {
            // Проверяем, активна ли еще запись видео
            if (!isVideoStreamActive()) {
                Log.w(TAG, "Video stream interrupted, attempting to restore...")
                restoreVideoStream()
            }
        }
    }

    private fun isVideoStreamActive(): Boolean {
        // Простая проверка - если прошло больше 2 секунд без обновления времени записи,
        // считаем что видео поток не активен
        return System.currentTimeMillis() - lastCameraCheckTime < 2000
    }

    @SuppressLint("RestrictedApi")
    private fun restoreVideoStream() {
        if (isCameraRecoveryInProgress) return

        Log.d(TAG, "Attempting to restore video stream...")
        isCameraRecoveryInProgress = true

        try {
            // Не освобождаем камеру полностью, просто переинициализируем VideoCapture
            videoCapture?.let { vc ->
                cameraProvider?.unbind(vc)
            }

            // Создаем новый VideoCapture с теми же параметрами
            reinitializeVideoCapture()

            // Подключаем к существующему RecordingManager
            recordingManager?.replaceVideoCapture(videoCapture!!)

            Log.d(TAG, "Video stream restored successfully")
            isCameraRecoveryInProgress = false

        } catch (e: Exception) {
            Log.e(TAG, "Failed to restore video stream: ${e.message}")
            isCameraRecoveryInProgress = false
            // Если не получилось, пробуем полное восстановление
            scheduleFullRecovery()
        }
    }

    private fun scheduleFullRecovery() {
        Handler(Looper.getMainLooper()).postDelayed({
            if (state.value is State.Recording) {
                performFullCameraRecovery()
            }
        }, 2000)
    }

    private fun buildOrientationEventListener(): OrientationEventListener {
        return object : OrientationEventListener(this, SensorManager.SENSOR_DELAY_NORMAL) {
            override fun onOrientationChanged(orientation: Int) {
                val newSurfaceRotation = when (orientation) {
                    in 45..135 -> Surface.ROTATION_270
                    in 135..225 -> Surface.ROTATION_180
                    in 225..315 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }

                if (newSurfaceRotation != surfaceRotation) {
                    surfaceRotation = newSurfaceRotation
                    Log.d(TAG, "Orientation changed: $orientation -> Surface.ROTATION_$surfaceRotation")

                    if (state.value !is State.Recording && state.value is State.ReadyToRecord) {
                        Log.d(TAG, "Reinitializing recording with new orientation")
                        initRecording()
                    }
                }
            }
        }
    }

    // Упрощенный мониторинг состояния камеры через периодическую проверку
    private fun startCameraHealthMonitoring() {
        cameraRecoveryHandler.postDelayed(cameraHealthRunnable, CAMERA_CHECK_INTERVAL)
    }

    private fun stopCameraHealthMonitoring() {
        cameraRecoveryHandler.removeCallbacks(cameraHealthRunnable)
    }

    private val cameraHealthRunnable = object : Runnable {
        override fun run() {
            checkCameraHealth()
            cameraRecoveryHandler.postDelayed(this, CAMERA_CHECK_INTERVAL)
        }
    }

    private fun checkCameraHealth() {
        if (state.value !is State.Recording || isCameraRecoveryInProgress) return

        val currentTime = System.currentTimeMillis()

        // Проверяем, не "зависла" ли камера
        if (currentTime - lastCameraCheckTime > 5000) { // 5 секунд без обновлений
            Log.w(TAG, "Camera appears to be stuck, attempting recovery")
            handleCameraFailure()
        }

        lastCameraCheckTime = currentTime
    }

    // Обработка сбоя камеры
    private fun handleCameraFailure() {
        if (isCameraRecoveryInProgress) return

        Log.w(TAG, "Camera failure detected, initiating recovery")
        wasRecordingBeforeInterruption = (state.value is State.Recording)
        isCameraRecoveryInProgress = true
        cameraRecoveryAttempts = 0

        performCameraRecovery()
    }

    // Восстановление камеры
    private fun performCameraRecovery() {
        if (cameraRecoveryAttempts >= MAX_CAMERA_RECOVERY_ATTEMPTS) {
            Log.e(TAG, "Max camera recovery attempts reached")
            isCameraRecoveryInProgress = false
            wasRecordingBeforeInterruption = false
            return
        }

        cameraRecoveryAttempts++

        try {
            Log.d(TAG, "Performing camera recovery (attempt $cameraRecoveryAttempts)")

            // Полная переинициализация камеры
            cleanupCameraResources()
            reinitializeCamera { success ->
                if (success) {
                    Log.d(TAG, "Camera recovery successful")
                    isCameraRecoveryInProgress = false

                    // Если была активна запись, перезапускаем ее
                    if (wasRecordingBeforeInterruption) {
                        wasRecordingBeforeInterruption = false
                        Log.d(TAG, "Restarting recording after camera recovery")
                        Handler(Looper.getMainLooper()).postDelayed({
                            startRecording()
                        }, 1000)
                    }
                } else {
                    Log.w(TAG, "Camera recovery failed, retrying...")
                    // Повторная попытка с экспоненциальной задержкой
                    val delayMs = 2000L * cameraRecoveryAttempts
                    cameraRecoveryHandler.postDelayed({
                        performCameraRecovery()
                    }, delayMs)
                }
            }

        } catch (e: Exception) {
            Log.e(TAG, "Error during camera recovery", e)
            isCameraRecoveryInProgress = false
            wasRecordingBeforeInterruption = false
        }
    }

    // Переинициализация камеры
    private fun reinitializeCamera(onComplete: (Boolean) -> Unit) {
        try {
            ProcessCameraProvider.getInstance(this).addListener({
                try {
                    cameraProvider = ProcessCameraProvider.getInstance(this).get()
                    initUseCases()
                    Log.d(TAG, "Camera reinitialized successfully")
                    onComplete(true)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to reinitialize camera", e)
                    onComplete(false)
                }
            }, ContextCompat.getMainExecutor(this))
        } catch (e: Exception) {
            Log.e(TAG, "Error initiating camera reinitialization", e)
            onComplete(false)
        }
    }

    // Очистка ресурсов камеры
    private fun cleanupCameraResources() {
        Log.d(TAG, "Cleaning up camera resources")

        // Останавливаем запись если активна
        if (state.value is State.Recording) {
            recordingManager?.recordButtonClicked()
            updateRecordingStateHandler.removeCallbacks(updateRecordingStateRunnable)

            // Обновляем состояние
            val currentState = state.value as State.Recording
            _state.value = State.ReadyToRecord(currentState.resolution, currentState.surfaceRotation, currentState.selectedCamera, currentState.flashOn)
        }

        // Освобождаем use cases
        videoCapture?.let { vc ->
            cameraProvider?.unbind(vc)
        }
        videoCapture = null
        camera = null
    }

    // Расчет битрейта
    private fun calculateBitrate(resolution: Size, codec: String): Int {
        val rawBitRate = when {
            resolution.width >= 3840 -> 60_000_000
            resolution.width >= 2560 -> 40_000_000
            resolution.width >= 1920 -> 25_000_000
            else -> 15_000_000
        }

        return if (codec == MediaFormat.MIMETYPE_VIDEO_HEVC) {
            (rawBitRate * (1.0 - HEVC_BITRATE_REDUCTION_PERCENT / 100.0)).toInt()
        } else {
            rawBitRate
        }
    }




    override fun onCreate() {
        super.onCreate()
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
        resolution = getVideoResolutionFromPrefs()

        if (orientationEventListener.canDetectOrientation()) {
            orientationEventListener.enable()
            Log.d(TAG, "Orientation listener enabled")
        } else {
            Log.w(TAG, "Cannot detect orientation")
        }

        lifecycleRegistry.currentState = Lifecycle.State.STARTED
        (applicationContext as App).recordingService = this
    }

    override fun onDestroy() {
        // Очищаем все обработчики
        updateRecordingStateHandler.removeCallbacksAndMessages(null)
        cameraRecoveryHandler.removeCallbacksAndMessages(null)
        stopCameraHealthMonitoring()
        orientationEventListener.disable()

        // Очищаем ресурсы камеры
        cleanupCameraResources()
        cameraProvider?.unbindAll()

        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        (applicationContext as App).recordingService = null
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == null) return START_NOT_STICKY

        when (intent.action) {
            ApiConstants.ACTION_START -> handleStartCommand(intent)
            ApiConstants.ACTION_STOP -> handleStopCommand()
        }
        return START_REDELIVER_INTENT
    }

    private fun handleStartCommand(intent: Intent) {
        foreground()

        if (state.value is State.Recording) {
            Log.w(TAG, "Start command received, but recording is already in progress. Ignoring.")
            return
        }
        if (isStopping) {
            Log.w(TAG, "Start command received while stopping. Queuing command.")
            pendingStartIntent = intent
            return
        }

        Log.d(TAG, "===> STEP 1: handleStartCommand CALLED")

        val mode = intent.getStringExtra(ApiConstants.EXTRA_MODE) ?: ApiConstants.MODE_DAY
        val resStr = intent.getStringExtra(ApiConstants.EXTRA_RESOLUTION) ?: "FHD"
        val codec = intent.getStringExtra(ApiConstants.EXTRA_CODEC) ?: ApiConstants.CODEC_AVC
        val useUltraWide: Boolean; val fps: Int; var oisEnabled: Boolean; val eisEnabled: Boolean
        when (mode) {
            ApiConstants.MODE_DAY -> { useUltraWide = true; fps = 60; oisEnabled = false; eisEnabled = false }
            ApiConstants.MODE_NIGHT -> { useUltraWide = false; fps = 30; oisEnabled = true; eisEnabled = false }
            ApiConstants.MODE_FRONT -> { useUltraWide = false; fps = 30; oisEnabled = false; eisEnabled = false }
            else -> { useUltraWide = false; fps = 30; oisEnabled = true; eisEnabled = true }
        }
        val resolution = when (resStr.uppercase()) {
            "HD" -> Size(1280, 720); "FHD" -> Size(1920, 1080); "2K" -> Size(2560, 1440); "4K" -> Size(3840, 2160); else -> Size(1920, 1080)
        }

        if (resolution.width >= 2560) {
            if (oisEnabled) {
                oisEnabled = false
                Log.d(TAG, "OIS disabled for high resolution: ${resolution}")
            }
            if (mode == ApiConstants.MODE_NIGHT && resolution.width >= 3840) {
                Log.d(TAG, "4K NIGHT mode: Using configured camera for 4K support")
            }
        }
        currentParams = RecordingParams(mode, resolution, codec, fps, useUltraWide, oisEnabled, eisEnabled)
        startRecordingAction = true
        if (cameraProvider == null) initCamera() else initUseCases()
    }


    // Добавьте эти методы в класс RecordingService:

    @SuppressLint("RestrictedApi")
    private fun reinitializeVideoCapture() {
        val params = currentParams ?: return
        val localCameraProvider = cameraProvider ?: return

        Log.d(TAG, "Reinitializing video capture")

        val portraitResolution = if (params.resolution.width > params.resolution.height) {
            Size(params.resolution.height, params.resolution.width)
        } else {
            params.resolution
        }

        val targetCodec = if (params.codec.equals(ApiConstants.CODEC_HEVC, true) && isHevcSupported()) {
            MediaFormat.MIMETYPE_VIDEO_HEVC
        } else {
            MediaFormat.MIMETYPE_VIDEO_AVC
        }

        val rawBitRate = calculateBitrate(params.resolution, targetCodec)
        val adjustedBitRate = if (targetCodec == MediaFormat.MIMETYPE_VIDEO_HEVC) {
            (rawBitRate * (1.0 - HEVC_BITRATE_REDUCTION_PERCENT / 100.0)).toInt()
        } else {
            rawBitRate
        }

        val builder = VideoStreamCapture.Builder()
            .setVideoFrameRate(params.fps)
            .setCameraSelector(cameraSelector)
            .setTargetResolution(portraitResolution)
            .setBitRate(adjustedBitRate)
            .setTargetRotation(Surface.ROTATION_0)
            .setIFrameInterval(1)
            .setVideoCodec(targetCodec)
            .setAudioBitRate(256000)
            .setAudioSampleRate(48000)
            .setAudioChannelCount(2)

        val extender = Camera2Interop.Extender(builder)

        val fpsRange = when {
            params.mode == ApiConstants.MODE_DAY -> Range(50, 60)
            params.mode == ApiConstants.MODE_NIGHT -> Range(24, 30)
            else -> Range(24, 30)
        }

        if (params.resolution.width >= 2560 && params.mode == ApiConstants.MODE_NIGHT) {
            extender.setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, 0)
            extender.setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, 0)
            extender.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
        } else {
            extender.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
        }

        extender.setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, if (params.isOisEnabled) 1 else 0)
        extender.setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, if (params.isEisEnabled) 1 else 0)
        extender.setCaptureRequestOption(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        extender.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)

        videoCapture = builder.build()
        camera = localCameraProvider.bindToLifecycle(this, cameraSelector, videoCapture!!)

        // Восстанавливаем настройки
        camera?.cameraControl?.enableTorch(state.value.flashOn)

        Log.d(TAG, "Video capture reinitialized successfully")
    }

    private fun performFullCameraRecovery() {
        Log.w(TAG, "Performing full camera recovery")

        try {
            // Временно приостанавливаем запись (но не останавливаем!)
            // Для этого нам нужно будет остановить текущую запись и начать новую
            val wasRecording = state.value is State.Recording

            if (wasRecording) {
                // Останавливаем запись
                recordingManager?.recordButtonClicked()
                updateRecordingStateHandler.removeCallbacks(updateRecordingStateRunnable)
            }

            // Полная переинициализация камеры
            cleanupCameraResources()

            // Переинициализация камеры
            reinitializeCamera { success ->
                if (success) {
                    Log.d(TAG, "Full camera recovery completed successfully")

                    // Если была активна запись, перезапускаем ее
                    if (wasRecording) {
                        Handler(Looper.getMainLooper()).postDelayed({
                            startRecording()
                        }, 1000)
                    }
                } else {
                    Log.e(TAG, "Full camera recovery failed")
                }
            }

        } catch (e: Exception) {
            Log.e(TAG, "Error during full camera recovery", e)
        }
    }

    private fun reinitializeCamera(onComplete: (Boolean) -> Unit) {
        try {
            ProcessCameraProvider.getInstance(this).addListener({
                try {
                    cameraProvider = ProcessCameraProvider.getInstance(this).get()
                    initUseCases()
                    Log.d(TAG, "Camera reinitialized successfully")
                    onComplete(true)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to reinitialize camera", e)
                    onComplete(false)
                }
            }, ContextCompat.getMainExecutor(this))
        } catch (e: Exception) {
            Log.e(TAG, "Error initiating camera reinitialization", e)
            onComplete(false)
        }
    }

    private fun cleanupCameraResources() {
        Log.d(TAG, "Cleaning up camera resources")

        // Освобождаем use cases
        videoCapture?.let { vc ->
            cameraProvider?.unbind(vc)
        }
        videoCapture = null
        camera = null
    }

    // Временная заглушка для replaceVideoCapture - поскольку мы не можем изменить RecordingManager,
// мы просто пересоздадим его с новым videoCapture
    private fun replaceVideoCapture(newVideoCapture: VideoStreamCapture) {
        Log.d(TAG, "Replacing video capture - recreating RecordingManager")

        // Останавливаем текущую запись если активна
        val wasRecording = state.value is State.Recording
        if (wasRecording) {
            recordingManager?.recordButtonClicked()
            updateRecordingStateHandler.removeCallbacks(updateRecordingStateRunnable)
        }

        // Пересоздаем RecordingManager с новым videoCapture
        videoCapture = newVideoCapture
        initRecording()

        // Если была активна запись, перезапускаем ее
        if (wasRecording) {
            Handler(Looper.getMainLooper()).postDelayed({
                startRecording()
            }, 500)
        }
    }


    private fun isHevcSupported(): Boolean {
        try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            for (info in list.codecInfos) {
                if (!info.isEncoder) continue
                try {
                    val types = info.supportedTypes
                    for (type in types) {
                        if (type.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)) {
                            return true
                        }
                    }
                } catch (e: Exception) { continue }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error checking HEVC support", e)
        }
        return false
    }

    private fun handleStopCommand() {
        foreground()

        if (state.value !is State.Recording) {
            Log.d(TAG, "Stop command received, but recording is not active. Stopping service.")
            stopSelf()
            return
        }

        if (isStopping) return
        isStopping = true; stopServiceAfterRecording = true; stopRecording()
    }

    fun startRecording() {
        if (state.value is State.ReadyToRecord) {
            recordingManager?.recordButtonClicked()
            updateRecordingStateHandler.post(updateRecordingStateRunnable)
            lastCameraCheckTime = System.currentTimeMillis()
            val currentState = state.value as State.ReadyToRecord
            _state.value = State.Recording(currentState.resolution, currentState.surfaceRotation, Duration.ZERO, currentState.selectedCamera, currentState.flashOn)
        }
    }

    fun stopRecording() {
        if (state.value is State.Recording) {
            recordingManager?.recordButtonClicked()
            updateRecordingStateHandler.removeCallbacks(updateRecordingStateRunnable)
            stopCameraHealthMonitoring()
            vibrationCounter = 0
            val currentState = state.value as State.Recording
            _state.value = State.ReadyToRecord(currentState.resolution, currentState.surfaceRotation, currentState.selectedCamera, currentState.flashOn)
        }
    }

    fun toggleFlash() {
        val newFlashState = !state.value.flashOn
        camera?.cameraControl?.enableTorch(newFlashState)
        _state.value = when (val currentState = _state.value) {
            is State.ReadyToRecord -> currentState.copy(flashOn = newFlashState)
            is State.Recording -> currentState.copy(flashOn = newFlashState)
            is State.NotReadyToRecord -> currentState.copy(flashOn = newFlashState)
        }
    }

    fun toggleCamera() {
        if (state.value is State.Recording) return
        val newSelectedCamera = state.value.selectedCamera.other()
        _state.value = State.NotReadyToRecord(false, newSelectedCamera, state.value.flashOn)
        if (cameraProvider == null) initCamera() else initUseCases()
    }

    fun bindUseCase(useCase: UseCase) {
        cameraProvider?.bindToLifecycle(this, cameraSelector, useCase)
    }

    fun unbindUseCase(useCase: UseCase) {
        cameraProvider?.unbind(useCase)
    }

    fun scaleZoomRatio(scaleFactor: Float) {
        val currentZoomRatio = camera?.cameraInfo?.zoomState?.value?.zoomRatio ?: return
        camera?.cameraControl?.setZoomRatio(currentZoomRatio * scaleFactor)
    }

    fun startFocusAndMetering(action: FocusMeteringAction) {
        camera?.cameraControl?.startFocusAndMetering(action)
    }

    private fun foreground() {
        if (isInForeground) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.FOREGROUND_SERVICE) != PackageManager.PERMISSION_GRANTED) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(notificationId, notificationBuilder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(notificationId, notificationBuilder.build())
        }
        isInForeground = true
    }

    private fun initCamera() {
        ProcessCameraProvider.getInstance(this).addListener({
            try {
                cameraProvider = ProcessCameraProvider.getInstance(this).get()
                initUseCases()
            } catch (e: Exception) { Log.e(TAG, "Failed to get CameraProvider", e) }
        }, ContextCompat.getMainExecutor(this))
    }

    @SuppressLint("RestrictedApi")
    fun initUseCases() {
        val localCameraProvider = cameraProvider ?: return
        localCameraProvider.unbindAll()
        val params = currentParams ?: return

        // Выбор камеры
        val customCameraId = sharedPreferences.getString(when (params.mode) {
            ApiConstants.MODE_DAY -> SettingsFragment.PREF_CAMERA_ID_DAY
            ApiConstants.MODE_NIGHT -> SettingsFragment.PREF_CAMERA_ID_NIGHT
            ApiConstants.MODE_FRONT -> SettingsFragment.PREF_CAMERA_ID_FRONT
            else -> null
        }, null)?.trim()

        val cameraSelectorBuilder = CameraSelector.Builder()
        if (!customCameraId.isNullOrBlank()) {
            cameraSelectorBuilder.addCameraFilter { it.filter { Camera2CameraInfo.from(it).cameraId == customCameraId } }
        } else if (params.useUltraWide) {
            cameraSelectorBuilder.addCameraFilter { it.sortedBy { c -> try { Camera2CameraInfo.extractCameraCharacteristics(c)[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.minOrNull() ?: Float.MAX_VALUE } catch (e: Exception) { Float.MAX_VALUE } } }
        } else {
            cameraSelectorBuilder.requireLensFacing(if (params.mode == ApiConstants.MODE_FRONT) CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK)
        }
        cameraSelector = cameraSelectorBuilder.build()

        // Освобождаем камеру от других приложений (если root доступен)
        killCameraProcesses()

        // Определяем кодек
        val hevcExists = isHevcSupported()
        val userWantsHevc = params.codec.equals(ApiConstants.CODEC_HEVC, true)

        var targetCodec = if (userWantsHevc && hevcExists) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC

        val initialBitRate = calculateBitrate(params.resolution, targetCodec)

        Log.d(TAG, "Attempting init with codec: $targetCodec (UserWants=$userWantsHevc, Hardware=$hevcExists)")

        // Попытка запуска с Fallback
        try {
            setupVideoCapture(localCameraProvider, targetCodec, initialBitRate)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to setup video capture with codec $targetCodec", e)

            val isCameraBusy = e.message?.contains("camera", ignoreCase = true) == true ||
                    e.message?.contains("busy", ignoreCase = true) == true ||
                    e.cause?.message?.contains("camera", ignoreCase = true) == true

            if (isCameraBusy && !isDeviceRooted()) {
                Log.w(TAG, "Camera appears to be busy by another app. Showing user message.")
                Toast.makeText(this, "Camera is in use by another app. Please close other camera apps and try again.", Toast.LENGTH_LONG).show()
                Handler(Looper.getMainLooper()).postDelayed({
                    if (currentParams != null) {
                        Log.d(TAG, "Retrying camera initialization after camera busy error")
                        initUseCases()
                    }
                }, 3000)
                return
            }

            if (targetCodec == MediaFormat.MIMETYPE_VIDEO_HEVC) {
                Log.w(TAG, "Fallback: Trying AVC because HEVC failed.")
                try {
                    setupVideoCapture(localCameraProvider, MediaFormat.MIMETYPE_VIDEO_AVC, calculateBitrate(params.resolution, MediaFormat.MIMETYPE_VIDEO_AVC))
                } catch (retryE: Exception) {
                    Log.e(TAG, "Fatal: Failed to setup video capture even with AVC", retryE)
                    if (!isDeviceRooted()) {
                        Toast.makeText(this, "Failed to access camera. Please ensure no other app is using it.", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    @SuppressLint("RestrictedApi")
    private fun setupVideoCapture(provider: ProcessCameraProvider, codec: String, rawBitRate: Int) {
        val params = currentParams ?: return

        val portraitResolution = if (params.resolution.width > params.resolution.height) {
            Size(params.resolution.height, params.resolution.width)
        } else {
            params.resolution
        }

        val adjustedBitRate = if (codec == MediaFormat.MIMETYPE_VIDEO_HEVC) (rawBitRate * (1.0 - HEVC_BITRATE_REDUCTION_PERCENT / 100.0)).toInt() else rawBitRate

        Log.d(TAG, "Setup VideoCapture. Codec=$codec, RawBitrate=$rawBitRate, AdjustedBitrate=$adjustedBitRate")

        val builder = VideoStreamCapture.Builder()
            .setVideoFrameRate(params.fps)
            .setCameraSelector(cameraSelector)
            .setTargetResolution(portraitResolution)
            .setBitRate(adjustedBitRate)
            .setTargetRotation(Surface.ROTATION_0)
            .setIFrameInterval(1)
            .setVideoCodec(codec)
            .setAudioBitRate(256000)
            .setAudioSampleRate(48000)
            .setAudioChannelCount(2)

        val extender = Camera2Interop.Extender(builder)

        val fpsRange = when {
            params.mode == ApiConstants.MODE_DAY -> Range(50, 60)
            params.mode == ApiConstants.MODE_NIGHT -> Range(24, 30)
            else -> Range(24, 30)
        }

        if (params.resolution.width >= 2560 && params.mode == ApiConstants.MODE_NIGHT) {
            extender.setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, 0)
            extender.setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, 0)
            extender.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
        } else {
            extender.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
        }

        extender.setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, if (params.isOisEnabled) 1 else 0)
        extender.setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, if (params.isEisEnabled) 1 else 0)
        extender.setCaptureRequestOption(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        extender.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)

        videoCapture = builder.build()
        camera = provider.bindToLifecycle(this, cameraSelector, videoCapture!!)

        val actualRes = videoCapture?.attachedSurfaceResolution
        Log.d(TAG, "SUCCESS bind: Codec=$codec, ReqRes=${params.resolution}, ActualRes=$actualRes")

        // ПРОВЕРКА СООТНОШЕНИЯ СТОРОН
        val w = actualRes?.width?.toFloat() ?: 0f
        val h = actualRes?.height?.toFloat() ?: 1f
        val ratio = if (w > h) w / h else h / w

        val isBadAspectRatio = ratio < 1.5

        // ПРОВЕРКА РАЗРЕШЕНИЯ
        val requestedMaxDim = Math.max(params.resolution.width, params.resolution.height)
        val actualMaxDim = Math.max(actualRes?.width ?: 0, actualRes?.height ?: 0)
        val isLowResolution = (requestedMaxDim >= 2560 && actualMaxDim < requestedMaxDim)

        var finalResolution = params.resolution
        var newRawBitRate = rawBitRate

        if (isBadAspectRatio || isLowResolution) {
            if (isBadAspectRatio) {
                Log.w(TAG, "Aspect Ratio mismatch! Got 4:3 ($actualRes). Forcing Vertical orientation of REQUESTED resolution.")
            }
            if (isLowResolution) {
                Log.w(TAG, "Low resolution fallback! Requested ${params.resolution} but got $actualRes. Falling back to FHD.")
                finalResolution = Size(1920, 1080)
            }

            val minDim = Math.min(finalResolution.width, finalResolution.height)
            val maxDim = Math.max(finalResolution.width, finalResolution.height)
            finalResolution = Size(minDim, maxDim)

            newRawBitRate = calculateBitrate(finalResolution, codec)
        } else {
            newRawBitRate = calculateBitrate(Size(actualRes?.width ?: 1920, actualRes?.height ?: 1080), codec)
        }

        val finalAdjustedBitRate = if (codec == MediaFormat.MIMETYPE_VIDEO_HEVC) (newRawBitRate * (1.0 - HEVC_BITRATE_REDUCTION_PERCENT / 100.0)).toInt() else newRawBitRate

        if ((finalAdjustedBitRate != adjustedBitRate || isBadAspectRatio || isLowResolution) && actualRes != null) {
            Log.d(TAG, "Rebinding needed. NewBitrate=$finalAdjustedBitRate (Raw=$newRawBitRate), NewRes=$finalResolution, SurfaceRotation=$surfaceRotation")
            provider.unbind(videoCapture!!)

            val correctedBuilder = VideoStreamCapture.Builder()
                .setVideoFrameRate(params.fps)
                .setCameraSelector(cameraSelector)
                .setTargetResolution(finalResolution)
                .setBitRate(finalAdjustedBitRate)
                .setTargetRotation(Surface.ROTATION_0)
                .setIFrameInterval(1)
                .setVideoCodec(codec)
                .setAudioBitRate(256000)
                .setAudioSampleRate(48000)
                .setAudioChannelCount(2)

            val correctedExtender = Camera2Interop.Extender(correctedBuilder)

            if (params.resolution.width >= 2560 && params.mode == ApiConstants.MODE_NIGHT) {
                correctedExtender.setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, 0)
                correctedExtender.setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, 0)
                correctedExtender.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
            } else {
                correctedExtender.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
            }

            correctedExtender.setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, if (params.isOisEnabled) 1 else 0)
            correctedExtender.setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, if (params.isEisEnabled) 1 else 0)
            correctedExtender.setCaptureRequestOption(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            correctedExtender.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)

            videoCapture = correctedBuilder.build()
            camera = provider.bindToLifecycle(this, cameraSelector, videoCapture!!)

            val newRes = videoCapture?.attachedSurfaceResolution
            Log.d(TAG, "Rebound finish. ActualRes=$newRes, SurfaceRotation=$surfaceRotation")
        }

        camera?.cameraControl?.enableTorch(state.value.flashOn)
        _state.value = State.NotReadyToRecord(true, state.value.selectedCamera, state.value.flashOn)

        initRecording()
    }

    @SuppressLint("RestrictedApi")
    private fun initRecording() {
        if (videoCapture == null) {
            Log.w(TAG, "initRecording called but videoCapture is null")
            return
        }

        val outputLocationStr = sharedPreferences.getString(SettingsFragment.PREF_OUTPUT_DIRECTORY, null)
        val keyManager: KeyManager = (application as App).globalServices.get()
        val recipients = runBlocking { keyManager.selectedRecipients.first() }

        var isOutputDirectoryOk = false
        if (!outputLocationStr.isNullOrEmpty() && recipients.isNotEmpty()) {
            try {
                val dirUri = outputLocationStr.toUri()
                val hasPersistedPermission = contentResolver.persistedUriPermissions.any {
                    it.uri == dirUri && it.isWritePermission
                }
                if (hasPersistedPermission) {
                    val docFile = DocumentFile.fromTreeUri(this, dirUri)
                    if (docFile != null && docFile.exists()) {
                        isOutputDirectoryOk = true
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error while checking output directory permissions", e)
            }
        }

        if (!isOutputDirectoryOk || videoCapture == null) {
            Log.e(TAG, "Pre-recording check failed. isOutputDirectoryOk=$isOutputDirectoryOk, videoCapture==null is ${videoCapture == null}")

            if (!isOutputDirectoryOk) {
                Toast.makeText(this, "Output directory permission issue. Please select it again.", Toast.LENGTH_LONG).show()
                val intent = Intent(this, MainActivity::class.java).apply {
                    action = ApiConstants.ACTION_FORCE_OUTPUT_PICKER
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
            }

            if (recipients.isEmpty()) {
                Toast.makeText(this, "No encryption key selected.", Toast.LENGTH_LONG).show()
            }

            stopSelf()
            return
        }

        val outputDirPath = outputLocationStr?.toUri()?.path ?: return
        if (!checkStorageSpaceBeforeRecording(outputDirPath)) {
            Log.e(TAG, "Insufficient storage space for recording")
            showLowMemoryNotification(R.string.notification_low_memory_recording_not_started)
            stopSelf()
            return
        }

        val actualRes = videoCapture!!.attachedSurfaceResolution ?: return
        val codecName = currentParams?.codec ?: ApiConstants.CODEC_AVC

        val rotationValue = 0

        Log.d(TAG, "Final video rotation set to: $rotationValue for camera: ${state.value.selectedCamera}, surfaceRotation: $surfaceRotation")

        val videoInfo = VideoInfo(
            actualRes.width,
            actualRes.height,
            rotationValue,
            10_000_000,
            codecName
        )

        val audioInfo = AudioInfo(videoCapture!!.audioChannelCount, videoCapture!!.audioBitRate, videoCapture!!.audioSampleRate)

        val outputFileManager = outputLocationStr?.let { OutputFileManager(it.toUri(), recipients, contentResolver, sharedPreferences, this) }

        recordingManager = outputFileManager?.let {
            RecordingManager(
                videoCapture!!, videoInfo, audioInfo, ContextCompat.getMainExecutor(this), lifecycleScope,
                it,
                recordingStoppedCallback = {
                    isStopping = false
                    if (stopServiceAfterRecording) {
                        stopServiceAfterRecording = false
                        if (pendingStartIntent == null) {
                            @Suppress("DEPRECATION")
                            stopForeground(true)
                            isInForeground = false
                            stopSelf()
                        }
                    }
                    pendingStartIntent?.let { intent ->
                        pendingStartIntent = null
                        handleStartCommand(intent)
                    }
                },
                onRecordingStarted = { vibrateOnStart() },
                onRecordingStopped = { vibrateOnStop() },
                onLowMemoryStop = {
                    vibrateOnStop()
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                    isInForeground = false
                    stopServiceAfterRecording = true
                }
            )
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                recordingManager?.setUp()
                if (state.value is State.NotReadyToRecord) {
                    val currentState = state.value as State.NotReadyToRecord
                    _state.value = State.ReadyToRecord(resolution, surfaceRotation, currentState.selectedCamera, currentState.flashOn)
                    setupSimpleCameraMonitoring()
                    if (startRecordingAction) {
                        startRecordingAction = false
                        delay(400)
                        startRecording()
                    }
                }
            }
        }
    }

    private val updateRecordingStateHandler = Handler(Looper.getMainLooper())
    private var vibrationCounter = 0
    private val updateRecordingStateRunnable: Runnable = object : Runnable {
        override fun run() {
            val recManager = recordingManager ?: return
            if (state.value is State.Recording) {
                _state.value = (state.value as State.Recording).copy(recordingTime = recManager.recordingTime)
                lastCameraCheckTime = System.currentTimeMillis() // Обновляем время последней проверки
                vibrationCounter++
                if (vibrationCounter >= 25) {
                    vibrateWhileRecording()
                    vibrationCounter = 0
                }

                val outputLocationStr = sharedPreferences.getString(SettingsFragment.PREF_OUTPUT_DIRECTORY, null)
                val outputDirPath = outputLocationStr?.toUri()?.path
                if (outputDirPath != null && !checkStorageSpaceDuringRecording(outputDirPath)) {
                    Log.w(TAG, "Storage space critically low during recording. Stopping.")
                    showLowMemoryNotification(R.string.notification_low_memory_recording_stopped)
                    stopRecording()
                    vibrateOnStop()
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                    isInForeground = false
                    stopServiceAfterRecording = true
                    return
                }
            }
            updateRecordingStateHandler.postDelayed(this, 200)
        }
    }

    private fun getVideoResolutionFromPrefs(): Size {
        val s = (sharedPreferences.getString(SettingsFragment.PREF_VIDEO_RESOLUTION, SettingsFragment.DEFAULT_RESOLUTION) ?: SettingsFragment.DEFAULT_RESOLUTION).split("x")
        return Size(s[0].toInt(), s[1].toInt())
    }

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override fun onBind(intent: Intent?): IBinder { isBound = true; stopServiceAfterRecording = false; return binder }
    override fun onUnbind(intent: Intent?): Boolean {
        isBound = false
        if (state.value !is State.Recording) stopSelf()
        return super.onUnbind(intent)
    }

    private fun debugToast(msg: String) { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }

    // Root functions for camera priority
    private fun isDeviceRooted(): Boolean {
        return try {
            Runtime.getRuntime().exec("su -c 'echo test'").waitFor() == 0
        } catch (e: Exception) {
            false
        }
    }

    private fun killCameraProcesses() {
        if (!isDeviceRooted()) {
            Log.d(TAG, "Device not rooted, cannot kill camera processes")
            return
        }
        try {
            Log.d(TAG, "Killing camera processes with root")
            Runtime.getRuntime().exec("su -c 'killall -9 mediaserver camera_server camerahalserver'").waitFor()
            Thread.sleep(1000)
            Log.d(TAG, "Camera processes killed")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to kill camera processes", e)
        }
    }

    // Storage space management
    private fun getAvailableStorageBytes(path: String): Long {
        return try {
            val storagePath = if (path.startsWith("/tree/")) {
                android.os.Environment.getExternalStorageDirectory().absolutePath
            } else {
                path
            }

            val stat = StatFs(storagePath)
            val bytesAvailable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR2) {
                stat.availableBytes
            } else {
                stat.availableBlocks.toLong() * stat.blockSize.toLong()
            }
            bytesAvailable
        } catch (e: Exception) {
            Log.e(TAG, "Error checking storage space", e)
            Long.MAX_VALUE
        }
    }

    private fun checkStorageSpaceBeforeRecording(outputPath: String): Boolean {
        val availableBytes = getAvailableStorageBytes(outputPath)
        val minRequiredBytes = 100L * 1024 * 1024
        return availableBytes > minRequiredBytes
    }

    private fun checkStorageSpaceDuringRecording(outputPath: String): Boolean {
        val availableBytes = getAvailableStorageBytes(outputPath)
        val criticalThreshold = 100L * 1024 * 1024
        return availableBytes > criticalThreshold
    }

    private fun showLowMemoryNotification(messageResId: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return
        }

        val notification = androidx.core.app.NotificationCompat.Builder(this, App.CHANNEL_ID)
            .setContentText(getString(messageResId))
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setAutoCancel(true)
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
            .build()

        notificationManager.notify(lowMemoryNotificationId, notification)
    }

    companion object {
        const val ACTION_TOGGLE_RECORDING = "CryptocamToggleRecording"
        private const val MIN_STORAGE_BYTES = 100L * 1024 * 1024
        private const val CRITICAL_STORAGE_BYTES = 100L * 1024 * 1024
    }
    inner class RecordingServiceBinder : Binder() { val service: RecordingService get() = this@RecordingService }
    sealed class State(open val selectedCamera: SelectedCamera, open val flashOn: Boolean) {
        data class Recording(val resolution: Size, val surfaceRotation: Int, val recordingTime: Duration, override val selectedCamera: SelectedCamera, override val flashOn: Boolean) : State(selectedCamera, flashOn)
        data class ReadyToRecord(val resolution: Size, val surfaceRotation: Int, override val selectedCamera: SelectedCamera, override val flashOn: Boolean) : State(selectedCamera, flashOn)
        data class NotReadyToRecord(val useCasesInitialized: Boolean, override val selectedCamera: SelectedCamera, override val flashOn: Boolean) : State(selectedCamera, flashOn)
    }
}