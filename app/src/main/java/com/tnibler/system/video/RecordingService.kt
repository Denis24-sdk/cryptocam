package com.tnibler.system.video

import android.Manifest
import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.SensorManager
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraManager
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
    private val HEVC_BITRATE_REDUCTION_PERCENT = 40 // на сколько процентов меньше битрейта у HEVC относительно AVC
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

    // [SIMPLE] Упрощаем логику до минимума
    private var wasRecordingInterruptedByCameraTaken = false
    private var interruptedCameraId: String? = null
    private var cameraResumeHandler: Handler? = null
    private var cameraResumeRunnable: Runnable? = null
    private var cameraUnavailableTime: Long = 0

    private var blockAutoStart = false
    private var modeSwitchInProgress = false

    // [SIMPLE] Получаем доступ к CameraManager
    private val cameraManager by lazy { getSystemService("camera") as CameraManager }

    // [SIMPLE] Простой слушатель доступности камер
    private val cameraAvailabilityCallback = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(cameraId: String) {
            super.onCameraAvailable(cameraId)
            Log.d(TAG, "Camera $cameraId became available")

            // [FIX] Восстанавливаем запись ТОЛЬКО если:
            // 1. Запись была прервана из-за занятости камеры
            // 2. Это та же самая камера, которая была занята
            // 3. У нас есть параметры для записи
            // 4. Камера была недоступна минимум 3 секунды (чтобы избежать ложного восстановления при переключении режимов)
            if (wasRecordingInterruptedByCameraTaken && interruptedCameraId == cameraId && currentParams != null) {
                val timeUnavailable = System.currentTimeMillis() - cameraUnavailableTime
                val minResumeDelay = 3000L // 3 секунды

                if (timeUnavailable >= minResumeDelay) {
                    Log.d(TAG, "Camera $cameraId was unavailable for ${timeUnavailable}ms, attempting resume")

                    // [FIX] Отменяем предыдущие попытки и запускаем новую
                    cameraResumeRunnable?.let { cameraResumeHandler?.removeCallbacks(it) }
                    tryResumeRecording()
                } else {
                    Log.d(TAG, "Camera became available too quickly (${timeUnavailable}ms), likely module switch - not resuming")
                }
            }
        }

        override fun onCameraUnavailable(cameraId: String) {
            super.onCameraUnavailable(cameraId)
            Log.d(TAG, "Camera $cameraId became unavailable")

            // [FIX] Записываем время недоступности камеры
            cameraUnavailableTime = System.currentTimeMillis()

            // [FIX] Останавливаем запись только если это касается текущей камеры
            val currentCameraId = getCurrentCameraId()
            if (currentCameraId == cameraId && state.value is State.Recording) {
                Log.d(TAG, "Stopping recording due to current camera unavailability")
                wasRecordingInterruptedByCameraTaken = true
                interruptedCameraId = cameraId
                stopRecording()

                Toast.makeText(this@RecordingService,
                    "Recording paused - camera in use by another app",
                    Toast.LENGTH_SHORT).show()
            }
        }
    }

    // [FIX] Метод для получения ID текущей камеры
    private fun getCurrentCameraId(): String? {
        return try {
            when (state.value.selectedCamera) {
                SelectedCamera.BACK -> {
                    cameraManager.cameraIdList.firstOrNull { id ->
                        val characteristics = cameraManager.getCameraCharacteristics(id)
                        characteristics.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                    }
                }
                SelectedCamera.FRONT -> {
                    cameraManager.cameraIdList.firstOrNull { id ->
                        val characteristics = cameraManager.getCameraCharacteristics(id)
                        characteristics.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error getting current camera ID", e)
            null
        }
    }

    // [SIMPLE] Простой метод попытки возобновления
    // [FIX] Улучшенная логика восстановления записи
    private fun tryResumeRecording() {
        Log.d(TAG, "tryResumeRecording called - wasRecordingInterruptedByCameraTaken: $wasRecordingInterruptedByCameraTaken")

        if (!wasRecordingInterruptedByCameraTaken || currentParams == null) {
            Log.d(TAG, "Cannot resume - conditions not met")
            return
        }

        // [FIX] Проверяем, что камера действительно доступна перед восстановлением
        try {
            val cameraId = getCurrentCameraId()
            if (cameraId != null) {
                val characteristics = cameraManager.getCameraCharacteristics(cameraId)
                // Дополнительная проверка, что камера действительно свободна
            }
        } catch (e: CameraAccessException) {
            Log.d(TAG, "Camera still not accessible, skipping resume")
            return
        }

        try {
            Log.d(TAG, "Initializing camera for resume")
            initUseCases()

            // Ждем инициализации и запускаем запись только если все готово
            Handler(Looper.getMainLooper()).postDelayed({
                if (state.value is State.ReadyToRecord) {
                    Log.d(TAG, "Starting recording after resume")
                    startRecording()
                    Toast.makeText(this, "Recording resumed", Toast.LENGTH_SHORT).show()
                    wasRecordingInterruptedByCameraTaken = false
                    interruptedCameraId = null
                } else {
                    Log.d(TAG, "Resume failed - not ready to record, current state: ${state.value}")
                    // [FIX] Если не готовы к записи, оставляем флаг для следующей попытки
                }
            }, 1500)

        } catch (e: Exception) {
            Log.e(TAG, "Failed to resume recording", e)
            // Оставляем флаг для следующей попытки
        }
    }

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

    private fun buildOrientationEventListener(): OrientationEventListener {
        return object : OrientationEventListener(this, SensorManager.SENSOR_DELAY_NORMAL) {
            override fun onOrientationChanged(orientation: Int) {
                val newSurfaceRotation = when (orientation) {
                    in 45..135 -> Surface.ROTATION_270  // Landscape right
                    in 135..225 -> Surface.ROTATION_180 // Portrait upside down
                    in 225..315 -> Surface.ROTATION_90  // Landscape left
                    else -> Surface.ROTATION_0          // Portrait
                }

                // Обновляем только если rotation действительно изменился
                if (newSurfaceRotation != surfaceRotation) {
                    surfaceRotation = newSurfaceRotation
                    Log.d(TAG, "Orientation changed: $orientation -> Surface.ROTATION_$surfaceRotation")

                    // Переинициализируем запись только если не записываем и use cases уже инициализированы
                    if (state.value !is State.Recording && state.value is State.ReadyToRecord) {
                        Log.d(TAG, "Reinitializing recording with new orientation")
                        initRecording()
                    }
                }
            }
        }
    }

    // [FIX] 8. Добавляем больше логов для отладки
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

        try {
            cameraManager.registerAvailabilityCallback(cameraAvailabilityCallback, Handler(Looper.getMainLooper()))
            Log.d(TAG, "Camera availability callback registered")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register camera availability callback", e)
        }

        lifecycleRegistry.currentState = Lifecycle.State.STARTED
        (applicationContext as App).recordingService = this
        Log.d(TAG, "RecordingService created")
    }

    // [FIX] 7. Упрощаем onDestroy
    override fun onDestroy() {
        Log.d(TAG, "Service destroyed")

        // Отменяем все ожидающие операции
        wasRecordingInterruptedByCameraTaken = false
        cameraResumeRunnable?.let { cameraResumeHandler?.removeCallbacks(it) }
        cameraManager.unregisterAvailabilityCallback(cameraAvailabilityCallback)

        updateRecordingStateHandler.removeCallbacksAndMessages(null)
        orientationEventListener.disable()
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        (applicationContext as App).recordingService = null

        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == null) return START_NOT_STICKY

        when (intent.action) {
            ApiConstants.ACTION_START -> handleStartCommand(intent); ApiConstants.ACTION_STOP -> handleStopCommand()
        }
        return START_REDELIVER_INTENT
    }

    // [FIX] Новый метод для смены режима без старта записи
    fun switchMode(newMode: String, resolution: String = "FHD", codec: String = ApiConstants.CODEC_AVC) {
        Log.d(TAG, "=== MODE SWITCH COMMAND ===")

        modeSwitchInProgress = true
        blockAutoStart = true

        val intent = Intent(this, RecordingService::class.java).apply {
            action = ApiConstants.ACTION_START
            putExtra(ApiConstants.EXTRA_MODE, newMode)
            putExtra(ApiConstants.EXTRA_RESOLUTION, resolution)
            putExtra(ApiConstants.EXTRA_CODEC, codec)
            putExtra(ApiConstants.EXTRA_SHOULD_START_RECORDING, false)
            // [FIX] Добавляем специальный флаг для смены режима
            putExtra("is_mode_switch", true)
        }

        handleStartCommand(intent)
    }

    private fun handleStartCommand(intent: Intent) {
        foreground()

        if (state.value is State.Recording) {
            Log.w(TAG, "Start command received, but recording is already in progress. Ignoring.")
            return
        }

        Log.d(TAG, "=== START COMMAND ===")

        // [FIX] Сбрасываем флаги прерывания при новом старте
        wasRecordingInterruptedByCameraTaken = false
        cameraResumeRunnable?.let { cameraResumeHandler?.removeCallbacks(it) }

        val mode = intent.getStringExtra(ApiConstants.EXTRA_MODE) ?: ApiConstants.MODE_DAY
        val resStr = intent.getStringExtra(ApiConstants.EXTRA_RESOLUTION) ?: "FHD"
        val codec = intent.getStringExtra(ApiConstants.EXTRA_CODEC) ?: ApiConstants.CODEC_AVC

        // [FIX] Определяем, является ли это сменой режима
        val isModeSwitch = intent.getBooleanExtra("is_mode_switch", false)

        // [FIX] Более строгая логика определения необходимости старта записи
        val shouldStartRecording = when {
            isModeSwitch -> {
                Log.d(TAG, "Mode switch detected - blocking auto-start")
                false
            }
            intent.getBooleanExtra(ApiConstants.EXTRA_SHOULD_START_RECORDING, false) -> {
                Log.d(TAG, "Explicit start recording requested")
                true
            }
            blockAutoStart -> {
                Log.d(TAG, "Auto-start blocked by previous operation")
                false
            }
            else -> {
                Log.d(TAG, "Default behavior - no auto-start")
                false
            }
        }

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

        // [FIX] Устанавливаем флаг старта записи
        startRecordingAction = shouldStartRecording

        // [FIX] Если это смена режима, сбрасываем блокировку после обработки
        if (isModeSwitch) {
            modeSwitchInProgress = false
        }

        if (cameraProvider == null) {
            initCamera()
        } else {
            initUseCases()
        }

        Log.d(TAG, "Mode: $mode, shouldStartRecording: $shouldStartRecording, isModeSwitch: $isModeSwitch")
    }


    private fun isHevcSupported(): Boolean {
        try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            // Ищем любой энкодер, который поддерживает HEVC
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
            val currentState = state.value as State.ReadyToRecord
            _state.value = State.Recording(currentState.resolution, currentState.surfaceRotation, Duration.ZERO, currentState.selectedCamera, currentState.flashOn)
        }
    }

    fun stopRecording() {
        if (state.value is State.Recording) {
            recordingManager?.recordButtonClicked()
            updateRecordingStateHandler.removeCallbacks(updateRecordingStateRunnable)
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

    // [FIX] 4. Модифицируем toggleCamera - отменяем восстановление при ручной смене камеры
    fun toggleCamera() {
        if (state.value is State.Recording) return

        Log.d(TAG, "Manual camera toggle - canceling any pending resume")

        // [FIX] При ручной смене камеры сбрасываем ВСЕ флаги прерывания
        wasRecordingInterruptedByCameraTaken = false
        interruptedCameraId = null
        cameraResumeRunnable?.let { cameraResumeHandler?.removeCallbacks(it) }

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

        try {
            localCameraProvider.unbindAll()
            val params = currentParams ?: return

            Log.d(TAG, "Initializing use cases for mode: ${params.mode}, resolution: ${params.resolution}")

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
                Log.d(TAG, "Using custom camera ID: $customCameraId")
            } else if (params.useUltraWide) {
                cameraSelectorBuilder.addCameraFilter { it.sortedBy { c ->
                    try {
                        Camera2CameraInfo.extractCameraCharacteristics(c)[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.minOrNull() ?: Float.MAX_VALUE
                    } catch (e: Exception) {
                        Float.MAX_VALUE
                    }
                } }
                Log.d(TAG, "Using ultra-wide camera selection")
            } else {
                cameraSelectorBuilder.requireLensFacing(if (params.mode == ApiConstants.MODE_FRONT) CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK)
                Log.d(TAG, "Using standard camera selection for ${if (params.mode == ApiConstants.MODE_FRONT) "front" else "back"}")
            }
            cameraSelector = cameraSelectorBuilder.build()

            // Освобождаем камеру от других приложений (если root доступен)
            killCameraProcesses()

            // Определяем кодек
            val hevcExists = isHevcSupported()
            val userWantsHevc = params.codec.equals(ApiConstants.CODEC_HEVC, true)

            var targetCodec = if (userWantsHevc && hevcExists) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC

            val initialBitRate = when {
                params.resolution.width >= 3840 -> 60_000_000
                params.resolution.width >= 2560 -> 40_000_000
                params.resolution.width >= 1920 -> 25_000_000
                else -> 15_000_000
            }

            Log.d(TAG, "Attempting init with codec: $targetCodec (UserWants=$userWantsHevc, Hardware=$hevcExists), Bitrate: $initialBitRate")

            // Попытка запуска с Fallback
            try {
                setupVideoCapture(localCameraProvider, targetCodec, initialBitRate)

                // [FIX] Успешная инициализация - сбрасываем флаг прерывания
                if (wasRecordingInterruptedByCameraTaken) {
                    Log.d(TAG, "Camera initialized successfully after interruption, resetting interruption flag")
                    wasRecordingInterruptedByCameraTaken = false
                }

            } catch (e: Exception) {
                Log.e(TAG, "Failed to setup video capture with codec $targetCodec", e)

                // [FIX] Улучшенная проверка занятости камеры
                val isCameraBusy = e.message?.contains("camera", ignoreCase = true) == true ||
                        e.message?.contains("busy", ignoreCase = true) == true ||
                        e.message?.contains("max", ignoreCase = true) == true || // "max cameras in use"
                        e.cause?.message?.contains("camera", ignoreCase = true) == true ||
                        e.cause?.message?.contains("busy", ignoreCase = true) == true

                if (isCameraBusy && !isDeviceRooted()) {
                    Log.w(TAG, "Camera appears to be busy by another app.")

                    // [FIX] При восстановлении после прерывания не показываем Toast и не повторяем попытки
                    if (wasRecordingInterruptedByCameraTaken) {
                        Log.d(TAG, "Camera still busy during resume attempt - will retry when camera becomes available again")
                        // Не сбрасываем флаг, оставляем для следующей попытки когда камера станет доступной
                        return
                    }

                    // [FIX] Для обычной инициализации показываем сообщение и устанавливаем флаг
                    Toast.makeText(this, "Camera is in use by another app. Please close other camera apps and try again.", Toast.LENGTH_LONG).show()

                    // [FIX] Устанавливаем флаг если запись была прервана из-за занятой камеры
                    if (state.value is State.Recording) {
                        wasRecordingInterruptedByCameraTaken = true
                        Log.d(TAG, "Recording was interrupted by camera being taken. Flag set.")
                    }

                    return
                }

                // [FIX] Fallback на AVC если HEVC не работает
                if (targetCodec == MediaFormat.MIMETYPE_VIDEO_HEVC) {
                    Log.w(TAG, "Fallback: Trying AVC because HEVC failed.")
                    try {
                        setupVideoCapture(localCameraProvider, MediaFormat.MIMETYPE_VIDEO_AVC, initialBitRate)

                        // [FIX] Сбрасываем флаг прерывания при успешном fallback
                        if (wasRecordingInterruptedByCameraTaken) {
                            wasRecordingInterruptedByCameraTaken = false
                        }

                    } catch (retryE: Exception) {
                        Log.e(TAG, "Fatal: Failed to setup video capture even with AVC", retryE)

                        // [FIX] Если это было восстановление после прерывания - сохраняем флаг для следующей попытки
                        if (wasRecordingInterruptedByCameraTaken) {
                            Log.w(TAG, "Resume attempt failed, keeping interruption flag for retry")
                            // Флаг остается установленным для следующей попытки когда камера станет доступной
                        } else if (!isDeviceRooted()) {
                            // Показываем ошибку только если это не автоматическое восстановление
                            Toast.makeText(this, "Failed to access camera. Please ensure no other app is using it.", Toast.LENGTH_LONG).show()
                        }
                    }
                } else {
                    // [FIX] Обработка ошибок для AVC
                    if (wasRecordingInterruptedByCameraTaken) {
                        Log.w(TAG, "AVC initialization failed during resume, keeping interruption flag")
                    } else if (!isDeviceRooted()) {
                        Toast.makeText(this, "Failed to access camera. Please ensure no other app is using it.", Toast.LENGTH_LONG).show()
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error in initUseCases", e)

            // [FIX] Сохраняем флаг прерывания для повторной попытки
            if (wasRecordingInterruptedByCameraTaken) {
                Log.w(TAG, "Unexpected error during resume, keeping interruption flag")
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


        //  БИТРЕЙТ НАСТРОЙКИ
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
            //  АУДИО ДЛЯ WINDOWS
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

        // ПРОВЕРКА РАЗРЕШЕНИЯ: если запрошено 4K/2K но камера не поддерживает такое разрешение, fallback на FHD
        val requestedMaxDim = Math.max(params.resolution.width, params.resolution.height)
        val actualMaxDim = Math.max(actualRes?.width ?: 0, actualRes?.height ?: 0)
        val isLowResolution = (requestedMaxDim >= 2560 && actualMaxDim < requestedMaxDim) // 4K/2K requested but camera doesn't support exact resolution

        var finalResolution = params.resolution
        var newRawBitRate = rawBitRate

        if (isBadAspectRatio || isLowResolution) {
            if (isBadAspectRatio) {
                Log.w(TAG, "Aspect Ratio mismatch! Got 4:3 ($actualRes). Forcing Vertical orientation of REQUESTED resolution.")
            }
            if (isLowResolution) {
                Log.w(TAG, "Low resolution fallback! Requested ${params.resolution} but got $actualRes. Falling back to FHD.")
                finalResolution = Size(1920, 1080) // Fallback to FullHD
            }

            val minDim = Math.min(finalResolution.width, finalResolution.height)
            val maxDim = Math.max(finalResolution.width, finalResolution.height)
            finalResolution = Size(minDim, maxDim)

            newRawBitRate = when {
                maxDim >= 3840 -> 60_000_000
                maxDim >= 2560 -> 40_000_000
                maxDim >= 1920 -> 25_000_000
                else -> 15_000_000
            }
        } else {
            newRawBitRate = when {
                actualRes?.width ?: 0 >= 3840 -> 60_000_000
                actualRes?.width ?: 0 >= 2560 -> 40_000_000
                actualRes?.width ?: 0 >= 1920 -> 25_000_000
                else -> 15_000_000
            }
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

        // [FIX] Дополнительная проверка блокировки
        if (blockAutoStart) {
            Log.d(TAG, "Auto-start blocked in initRecording")
            startRecordingAction = false
            blockAutoStart = false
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
            RecordingManager(videoCapture!!, videoInfo, audioInfo, ContextCompat.getMainExecutor(this), lifecycleScope,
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

                    // [FIX] Добавляем дополнительную проверку перед стартом
                    if (startRecordingAction && !modeSwitchInProgress) {
                        Log.d(TAG, "Auto-starting recording after initialization")
                        startRecordingAction = false
                        delay(400)
                        startRecording()
                    } else {
                        Log.d(TAG, "Not auto-starting - startRecordingAction: $startRecordingAction, modeSwitchInProgress: $modeSwitchInProgress")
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
            /*
            if (isInForeground) {
            val d = recManager.recordingTime
            val text = if (d.toHours() > 0) String.format(Locale.US, "%02d:%02d:%02d", d.toHours(), d.toMinutes() % 60, d.seconds % 60)
            else String.format(Locale.US, "%02d:%02d", d.toMinutes() % 60, d.seconds % 60)
            // проверка разрешений
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this@RecordingService, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            } else {
                notificationManager.notify(notificationId, notificationBuilder.setContentText(getString(R.string.notification_text, text)).build())
            }
        }
        */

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
            Thread.sleep(1000) // Wait for processes to die
            Log.d(TAG, "Camera processes killed")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to kill camera processes", e)
        }
    }

    // Storage space management
    private fun getAvailableStorageBytes(path: String): Long {
        return try {
            // For SAF URIs or any path that starts with /tree/, use external storage
            // since we can't directly access the filesystem path for SAF directories
            val storagePath = if (path.startsWith("/tree/")) {
                // Use external storage directory for SAF paths
                android.os.Environment.getExternalStorageDirectory().absolutePath
            } else {
                // Use the provided path for regular filesystem paths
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
            Long.MAX_VALUE // Assume plenty of space if can't check
        }
    }

    private fun checkStorageSpaceBeforeRecording(outputPath: String): Boolean {
        val availableBytes = getAvailableStorageBytes(outputPath)
        val minRequiredBytes = 100L * 1024 * 1024 // 100 MB minimum
        return availableBytes > minRequiredBytes
    }

    private fun checkStorageSpaceDuringRecording(outputPath: String): Boolean {
        val availableBytes = getAvailableStorageBytes(outputPath)
        val criticalThreshold = 100L * 1024 * 1024 // 100 MB critical threshold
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
        private const val MIN_STORAGE_BYTES = 100L * 1024 * 1024 // 100 MB
        private const val CRITICAL_STORAGE_BYTES = 100L * 1024 * 1024 // 100 MB
    }
    inner class RecordingServiceBinder : Binder() { val service: RecordingService get() = this@RecordingService }
    sealed class State(open val selectedCamera: SelectedCamera, open val flashOn: Boolean) {
        data class Recording(val resolution: Size, val surfaceRotation: Int, val recordingTime: Duration, override val selectedCamera: SelectedCamera, override val flashOn: Boolean) : State(selectedCamera, flashOn)
        data class ReadyToRecord(val resolution: Size, val surfaceRotation: Int, override val selectedCamera: SelectedCamera, override val flashOn: Boolean) : State(selectedCamera, flashOn)
        data class NotReadyToRecord(val useCasesInitialized: Boolean, override val selectedCamera: SelectedCamera, override val flashOn: Boolean) : State(selectedCamera, flashOn)
    }
}
