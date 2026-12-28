package com.adriantache.greatimagedownloader.service

import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.glance.appwidget.updateAll
import com.adriantache.greatimagedownloader.domain.DownloadPhotosUseCase
import com.adriantache.greatimagedownloader.domain.ble.BleUtil
import com.adriantache.greatimagedownloader.domain.ble.ConnectionStage
import com.adriantache.greatimagedownloader.domain.data.Repository
import com.adriantache.greatimagedownloader.domain.data.model.PhotoDownloadInfo
import com.adriantache.greatimagedownloader.domain.data.model.PhotoFile
import com.adriantache.greatimagedownloader.domain.data.model.WifiDetails
import com.adriantache.greatimagedownloader.domain.model.DomainError
import com.adriantache.greatimagedownloader.domain.model.DomainException
import com.adriantache.greatimagedownloader.domain.utils.computeUpdatedLatestDownloadedPhotos
import com.adriantache.greatimagedownloader.domain.utils.model.Event
import com.adriantache.greatimagedownloader.domain.wifi.WifiUtil
import com.adriantache.greatimagedownloader.logging.AppLogger
import com.adriantache.greatimagedownloader.service.DataTransferTool.ServiceState
import com.adriantache.greatimagedownloader.service.DataTransferTool.WidgetState
import com.adriantache.greatimagedownloader.service.model.PhotoFileItem
import com.adriantache.greatimagedownloader.widget.QuickDownloadWidget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import kotlin.time.Duration.Companion.seconds

class PhotoDownloadService : Service(), KoinComponent {
    private val scope = CoroutineScope(Dispatchers.IO)
    private val repository: Repository by inject()
    private val dataTransferTool: DataTransferTool by inject()
    private val wifiUtil: WifiUtil by inject()

    private val serviceLock = Any()

    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile
    private var downloadJob: Job? = null

    @Volatile
    private var hasEnteredActiveState = false

    // Used to interrupt download without corrupting current file.
    @Volatile
    private var continueDownload = false

    internal var clockMs: () -> Long = { SystemClock.elapsedRealtime() }
    internal var bleRecoveryRetryDelayMs: Long = 3_000L

    private class StopRequestedException : Exception("Download stopped by user")

    override fun onBind(p0: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AppLogger.d("PhotoDownloadService", "onCreate")

        registerNotificationChannel(this)

        val notification = getNotification(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                1,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            startForeground(1, notification)
        }

        acquireLocks()

        scope.launch {
            dataTransferTool.serviceStateFlow.collect { state ->
                AppLogger.setKey("service_state", state.name)
                AppLogger.d("PhotoDownloadService", "serviceState -> $state")
                when (state) {
                    ServiceState.CONNECTING -> {
                        hasEnteredActiveState = true
                        val stage = dataTransferTool.connectionStageFlow.value
                        val message = when (stage) {
                            ConnectionStage.CONNECTING_BLE -> "Connecting via Bluetooth..."
                            ConnectionStage.CAMERA_CONNECTED -> "Camera connected! Waking..."
                            ConnectionStage.STARTING_WIFI -> "Starting camera Wi-Fi..."
                            ConnectionStage.JOINING_WIFI -> "Joining camera Wi-Fi..."
                            null -> "Establishing Wi-Fi connection"
                        }
                        updateStatusNotification(
                            title = "Connecting to camera...",
                            message = message,
                        )
                    }

                    ServiceState.FETCHING -> {
                        hasEnteredActiveState = true
                        updateStatusNotification(
                            title = "Checking camera...",
                            message = "Looking for new photos",
                        )
                    }

                    ServiceState.DOWNLOADING -> {
                        hasEnteredActiveState = true
                        Log.d("PhotoDownloadService", "serviceStateFlow collector: DOWNLOADING (downloadJobActive=${downloadJob?.isActive})")
                        startDownloadIfNotRunning(disconnectIfEmpty = false)
                    }

                    ServiceState.STOPPING -> {
                        updateStatusNotification(
                            title = "Stopping...",
                            message = "Disconnecting from camera",
                        )
                    }

                    ServiceState.IDLE -> {
                        val shouldStop = synchronized(serviceLock) {
                            if (hasEnteredActiveState && downloadJob?.isActive != true) {
                                hasEnteredActiveState = false
                                true
                            } else {
                                false
                            }
                        }
                        if (shouldStop) {
                            refreshWidget()
                            stopSelf()
                        }
                    }
                }
            }
        }

        scope.launch {
            combine(
                dataTransferTool.connectionStageFlow,
                dataTransferTool.connectionAttemptFlow,
            ) { stage, attempt ->
                stage to attempt
            }.collect { (stage, attempt) ->
                if (dataTransferTool.serviceStateFlow.value == ServiceState.CONNECTING && stage != null) {
                    val message = when (stage) {
                        ConnectionStage.CONNECTING_BLE -> "Connecting via Bluetooth..."
                        ConnectionStage.CAMERA_CONNECTED -> "Camera connected! Waking..."
                        ConnectionStage.STARTING_WIFI -> "Starting camera Wi-Fi..."
                        ConnectionStage.JOINING_WIFI -> {
                            if (attempt > 1) {
                                "Joining camera Wi-Fi (attempt $attempt/5)..."
                            } else {
                                "Joining camera Wi-Fi..."
                            }
                        }
                    }
                    updateStatusNotification(
                        title = "Connecting to camera...",
                        message = message,
                    )
                }
            }
        }

        scope.launch {
            dataTransferTool.widgetStateFlow.collect {
                refreshWidget()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        AppLogger.d("PhotoDownloadService", "onStartCommand: action=${intent?.action}, serviceState=${dataTransferTool.serviceStateFlow.value}")
        if (intent == null) {
            val isIdle = synchronized(serviceLock) {
                downloadJob?.isActive != true && dataTransferTool.serviceStateFlow.value == ServiceState.IDLE
            }
            if (isIdle) {
                stopSelf()
            }
            return START_NOT_STICKY
        }

        when (intent.action) {
            Actions.START.name -> {
                Log.d("PhotoDownloadService", "onStartCommand: START")
                val parcelablePhotos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.extras?.getParcelableArrayList(PHOTOS_LIST_EXTRA, PhotoFileItem::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.extras?.getParcelableArrayList(PHOTOS_LIST_EXTRA)
                }
                val fallbackPhotos = parcelablePhotos?.map { PhotoFile(it.directory, it.name) }
                startDownloadIfNotRunning(
                    fallbackPhotos = fallbackPhotos,
                    disconnectIfEmpty = true,
                )
            }

            Actions.CONNECT.name -> {
                Log.d("PhotoDownloadService", "onStartCommand: CONNECT")
                acquireLocks()
                synchronized(serviceLock) {
                    if (downloadJob?.isActive != true && dataTransferTool.serviceStateFlow.value == ServiceState.IDLE) {
                        hasEnteredActiveState = true
                        dataTransferTool.serviceStateFlow.value = ServiceState.CONNECTING
                    }
                }
            }

            Actions.QUICK_DOWNLOAD.name -> {
                Log.d("PhotoDownloadService", "onStartCommand: QUICK_DOWNLOAD")
                acquireLocks()
                val alreadyActive = synchronized(serviceLock) {
                    downloadJob?.isActive == true || dataTransferTool.serviceStateFlow.value != ServiceState.IDLE
                }
                if (alreadyActive) {
                    Log.d("PhotoDownloadService", "onStartCommand: QUICK_DOWNLOAD ignored, session already active")
                    return START_NOT_STICKY
                }
                val useCase = getKoin().getOrNull<DownloadPhotosUseCase>()
                if (useCase != null) {
                    useCase.startBackgroundSync()
                    if (dataTransferTool.serviceStateFlow.value != ServiceState.IDLE) {
                        hasEnteredActiveState = true
                    } else {
                        stopSelf()
                    }
                } else {
                    dataTransferTool.widgetStateFlow.value = WidgetState.Error
                    stopSelf()
                }
            }

            Actions.STOP.name -> {
                continueDownload = false
                val isDownloading = synchronized(serviceLock) { downloadJob?.isActive == true }
                if (isDownloading) {
                    dataTransferTool.serviceStateFlow.value = ServiceState.STOPPING
                    dataTransferTool.widgetStateFlow.value = WidgetState.Stopping
                } else {
                    val useCase = getKoin().getOrNull<DownloadPhotosUseCase>()
                    if (useCase != null) {
                        useCase.cancelConnection()
                        if (dataTransferTool.serviceStateFlow.value == ServiceState.IDLE) {
                            stopSelf()
                        }
                    } else {
                        scope.launch { disconnect(shutDownCamera = false) }
                    }
                }
            }
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        AppLogger.d("PhotoDownloadService", "onDestroy")
        super.onDestroy()
        releaseLocks()
        scope.cancel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun startDownloadIfNotRunning(
        fallbackPhotos: List<PhotoFile>? = null,
        disconnectIfEmpty: Boolean = false,
    ) {
        synchronized(serviceLock) {
            if (downloadJob?.isActive == true) {
                Log.d("PhotoDownloadService", "startDownloadIfNotRunning: ignored, downloadJob already active")
                return
            }

            val inMemoryPhotos = dataTransferTool.consumePendingPhotos()
            val photosToDownload = when {
                inMemoryPhotos.isNotEmpty() -> inMemoryPhotos
                !fallbackPhotos.isNullOrEmpty() -> fallbackPhotos
                else -> emptyList()
            }

            Log.d("PhotoDownloadService", "startDownloadIfNotRunning: photosToDownload count = ${photosToDownload.size}")
            if (photosToDownload.isEmpty()) {
                if (disconnectIfEmpty) {
                    Log.e(this::class.java.simpleName, "Photos list is null or empty!")
                    scope.launch { disconnect(shutDownCamera = false) }
                }
                return
            }

            continueDownload = true
            hasEnteredActiveState = true
            acquireLocks()
            dataTransferTool.serviceStateFlow.value = ServiceState.DOWNLOADING

            downloadJob = scope.launch {
                val thisJob = coroutineContext[Job]
                try {
                    downloadPhotos(photosToDownload, thisJob)
                } finally {
                    synchronized(serviceLock) {
                        if (downloadJob === thisJob) {
                            downloadJob = null
                        }
                    }
                }
            }
        }
    }

    private fun handleError(
        error: DomainError,
        details: String? = null,
    ) {
        val message = when (error) {
            DomainError.CameraDisconnected -> "Camera connection lost."
            DomainError.StorageFull -> "Storage full!"
            DomainError.NetworkError -> "Connection failed. Please check if the camera is on."
            is DomainError.Unknown -> "An error occurred: ${error.message}"
        }

        AppLogger.e(
            tag = "PhotoDownloadService",
            message = "handleError: $error -> $message (${details.orEmpty()})",
            keys = mapOf(
                "error_type" to (error::class.simpleName ?: "Unknown"),
                "error_details" to (details ?: "none"),
                "service_state" to dataTransferTool.serviceStateFlow.value.name,
                "connection_stage" to (dataTransferTool.connectionStageFlow.value?.name ?: "none"),
                "wifi_bound" to wifiUtil.ensureBound().toString(),
            ),
        )

        val notificationMessage = if (!details.isNullOrBlank()) {
            "$message $details"
        } else {
            message
        }
        val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(2, getErrorNotification(this, notificationMessage))

        dataTransferTool.widgetStateFlow.value = WidgetState.Error
        dataTransferTool.errorDetailsFlow.value = details
        dataTransferTool.errorFlow.value = Event(error)
    }

    private suspend fun downloadPhotos(
        photosToDownload: List<PhotoFile>,
        currentJob: Job?,
    ) {
        val sortedPhotos = photosToDownload.sortedWith(compareBy({ it.directory }, { it.name }))
        val downloadStartedAtMs = clockMs()
        var lastPingTimeMs = -1L
        var pingsSucceeded = 0
        var pingsFailed = 0
        var lastRecoverySummary: String? = null
        Log.d("PhotoDownloadService", "downloadPhotos: Beginning download of ${sortedPhotos.size} photos")
        var isError = false
        var terminalError: DomainError? = null
        var terminalErrorDetails: String? = null
        val completedPhotos = mutableListOf<PhotoFile>()

        for (index in sortedPhotos.indices) {
            if (!continueDownload) break

            val photo = sortedPhotos[index]
            dataTransferTool.imageFlow.value = PhotoDownloadInfo(
                name = photo.name,
                uri = "",
                downloadProgress = 0,
                downloadSpeed = com.adriantache.greatimagedownloader.domain.utils.model.Kbps(0.0),
                isLandscape = true,
            )
            updateNotification(index + 1, sortedPhotos.size)
            dataTransferTool.widgetStateFlow.value = WidgetState.Downloading(index + 1, sortedPhotos.size)

            Log.d("PhotoDownloadService", "downloadPhotos: [${index + 1}/${sortedPhotos.size}] Starting ${photo.directory}/${photo.name}")

            // Ensure we are bound (or reconnected / woken via BLE) to the camera's Wi-Fi network before requesting the file
            val wifiReady = ensureCameraWifiConnected(forceReconnect = false, allowBleWake = true) { summary ->
                lastRecoverySummary = summary
            }

            // Send a sequential /v1/ping heartbeat every ~10s between photos so the Ricoh GR III
            // resets its Auto Power Off / wireless idle timer without concurrent HTTP collisions.
            val nowMs = clockMs()
            if (wifiReady && continueDownload && (lastPingTimeMs < 0L || nowMs - lastPingTimeMs >= PING_INTERVAL_MS)) {
                val pingResult = runCatching { repository.pingCamera() }.getOrNull()
                if (pingResult?.isFailure == true) {
                    pingsFailed++
                    AppLogger.w(
                        "PhotoDownloadService",
                        "Keep-alive ping failed before photo ${index + 1}/${sortedPhotos.size} (elapsed=${(nowMs - downloadStartedAtMs) / 1000}s); attempting recovery",
                    )
                    if (ensureCameraWifiConnected(forceReconnect = true, allowBleWake = true) { summary ->
                            lastRecoverySummary = summary
                        }
                    ) {
                        lastPingTimeMs = clockMs()
                        updateNotification(index + 1, sortedPhotos.size)
                    }
                } else {
                    pingsSucceeded++
                    lastPingTimeMs = nowMs
                }
            }

            // Refresh camera status (battery / thermal) infrequently rather than before every photo
            // to minimize HTTP connection churn on the camera's single-threaded server.
            // Skip index 0 because fetchPhotosFromCamera() just queried camera status.
            if (index > 0 && index % 10 == 0 && continueDownload) {
                val status = runCatching { repository.getCameraStatus().getOrNull() }.getOrNull()
                if (status != null) {
                    dataTransferTool.cameraStatusFlow.value = status
                }
            }

            var photoDownloaded = false
            var lastDomainError: DomainError? = null
            var lastCauseDetails: String? = null
            var lastAttemptProgress = 0
            val maxRetries = 4

            for (attempt in 1..maxRetries) {
                if (!continueDownload) break

                var lastUri: String? = null
                var lastProgress = 0
                var attemptFailed = false

                try {
                    Log.d("PhotoDownloadService", "downloadPhotos: [${photo.name}] attempt $attempt/$maxRetries started")
                    repository.downloadMediaToStorage(photo).collect { result ->
                        if (!continueDownload) {
                            throw StopRequestedException()
                        }

                        result.fold(
                            onSuccess = { info ->
                                lastUri = info.uri
                                lastProgress = info.downloadProgress
                                lastAttemptProgress = info.downloadProgress
                                dataTransferTool.emitImageProgress(info)
                                if (info.downloadProgress == 100) {
                                    completedPhotos.add(photo)
                                    photoDownloaded = true
                                    Log.d("PhotoDownloadService", "downloadPhotos: [${photo.name}] successfully finished (URI: $lastUri)")
                                }
                            },
                            onFailure = { throwable ->
                                attemptFailed = true
                                Log.e("PhotoDownloadService", "downloadPhotos: [${photo.name}] attempt $attempt failed with error: ${throwable.message}")
                                lastUri?.let { uri ->
                                    if (lastProgress < 100) {
                                        repository.deleteMedia(uri)
                                    }
                                }

                                val domainEx = throwable as? DomainException
                                lastDomainError = domainEx?.domainError
                                    ?: DomainError.Unknown(throwable.message)
                                lastCauseDetails = domainEx?.details
                                    ?: throwable.message
                                    ?: throwable::class.simpleName
                            }
                        )
                    }
                } catch (_: StopRequestedException) {
                    Log.d("PhotoDownloadService", "downloadPhotos: [${photo.name}] stopped by user")
                    lastUri?.let { uri ->
                        if (lastProgress < 100) {
                            repository.deleteMedia(uri)
                        }
                    }
                    break
                } catch (e: CancellationException) {
                    Log.d("PhotoDownloadService", "downloadPhotos: [${photo.name}] coroutine cancelled")
                    lastUri?.let { uri ->
                        if (lastProgress < 100) {
                            repository.deleteMedia(uri)
                        }
                    }
                    throw e
                }

                if (photoDownloaded) {
                    break
                }

                // If storage is full or user cancelled, don't retry
                if (lastDomainError == DomainError.StorageFull || !continueDownload) {
                    break
                }

                if (attemptFailed && attempt < maxRetries) {
                    val elapsedSeconds = (clockMs() - downloadStartedAtMs) / 1000
                    AppLogger.w(
                        "PhotoDownloadService",
                        "Download of ${photo.name} failed (attempt $attempt/$maxRetries, error=$lastDomainError, cause=$lastCauseDetails, elapsed=${elapsedSeconds}s, photo=${index + 1}/${sortedPhotos.size}). Retrying...",
                    )
                    val shouldForceReconnect = attempt >= 2 || lastDomainError == DomainError.CameraDisconnected
                    val reconnected = ensureCameraWifiConnected(
                        forceReconnect = shouldForceReconnect,
                        allowBleWake = shouldForceReconnect,
                    ) { summary ->
                        lastRecoverySummary = summary
                    }
                    if (reconnected) {
                        lastPingTimeMs = -1L // Send a fresh ping after recovery
                        updateNotification(index + 1, sortedPhotos.size)
                    }
                    delay(500L * attempt)
                }
            }

            if (!photoDownloaded && continueDownload) {
                isError = true
                terminalError = lastDomainError ?: DomainError.NetworkError
                val elapsedSeconds = ((clockMs() - downloadStartedAtMs) / 1000).coerceAtLeast(0)
                val elapsedText = formatElapsed(elapsedSeconds)
                val wifiBoundNow = wifiUtil.ensureBound()
                terminalErrorDetails = buildString {
                    append("Photo ${index + 1}/${sortedPhotos.size} (${photo.name}, $lastAttemptProgress%) after $elapsedText")
                    if (!lastCauseDetails.isNullOrBlank()) {
                        append("\nCause: $lastCauseDetails")
                    }
                    append("\nWi-Fi bound: $wifiBoundNow | Pings: $pingsSucceeded ok, $pingsFailed fail")
                    if (!lastRecoverySummary.isNullOrBlank()) {
                        append("\nRecovery: $lastRecoverySummary")
                    }
                }
                AppLogger.e(
                    tag = "PhotoDownloadService",
                    message = "All $maxRetries attempts failed for ${photo.name}: $terminalError ($terminalErrorDetails)",
                    keys = mapOf(
                        "photo_name" to photo.name,
                        "photo_index" to "${index + 1}/${sortedPhotos.size}",
                        "elapsed_seconds" to elapsedSeconds.toString(),
                        "pings_ok" to pingsSucceeded.toString(),
                        "pings_fail" to pingsFailed.toString(),
                        "recovery" to (lastRecoverySummary ?: "none"),
                    ),
                )
                break
            }
        }

        if (completedPhotos.isNotEmpty()) {
            Log.d("PhotoDownloadService", "downloadPhotos: Updating latest downloaded photos for ${completedPhotos.size} files")
            updateLatestDownloadedPhotos(sortedPhotos, completedPhotos)
        }

        // Only power off the camera when all photos finished downloading or the user explicitly stopped.
        // Never shut down the camera on a mid-download error so the user can retry immediately.
        if (!isError) {
            Log.d("PhotoDownloadService", "downloadPhotos: Shutting down camera (completed=${completedPhotos.size}, stoppedByUser=${!continueDownload})")
            repository.shutDownCamera()
        } else {
            Log.w("PhotoDownloadService", "downloadPhotos: Skipping camera shutdown after error (completed=${completedPhotos.size}/${sortedPhotos.size})")
        }

        // Clear active downloadJob reference BEFORE notifying use case / UI so a fast Retry
        // never collides with this finishing job.
        synchronized(serviceLock) {
            if (downloadJob === currentJob) {
                downloadJob = null
            }
        }

        if (isError && continueDownload) {
            dataTransferTool.serviceStateFlow.value = ServiceState.IDLE
            handleError(terminalError ?: DomainError.NetworkError, terminalErrorDetails)
            refreshWidget()
        } else {
            dataTransferTool.widgetStateFlow.value = if (!continueDownload) {
                WidgetState.Idle
            } else {
                WidgetState.Done(completedPhotos.size)
            }
            refreshWidget()
            dataTransferTool.downloadFinishedFlow.value = Event(Unit)
            dataTransferTool.serviceStateFlow.value = ServiceState.IDLE
        }

        val shouldStop = synchronized(serviceLock) {
            downloadJob == null && dataTransferTool.serviceStateFlow.value == ServiceState.IDLE
        }
        if (shouldStop) {
            Log.d("PhotoDownloadService", "downloadPhotos: Finished, stopping service")
            stopSelf()
        }
    }

    private suspend fun ensureCameraWifiConnected(
        forceReconnect: Boolean = false,
        allowBleWake: Boolean = false,
        onRecoveryOutcome: ((String) -> Unit)? = null,
    ): Boolean {
        if (!forceReconnect && wifiUtil.ensureBound()) {
            return true
        }

        val wifiDetails = runCatching { repository.getWifiDetails().getOrNull() }.getOrNull()
        var ssid = wifiDetails?.ssid?.takeIf { it.isNotBlank() }
        var password = wifiDetails?.password
        val bssid = wifiDetails?.bssid
        if (ssid == null || password == null) {
            onRecoveryOutcome?.invoke("Missing Wi-Fi credentials")
            return wifiUtil.ensureBound()
        }

        AppLogger.w(
            "PhotoDownloadService",
            "ensureCameraWifiConnected: Reconnecting to camera Wi-Fi (ssid=$ssid, forceReconnect=$forceReconnect, allowBleWake=$allowBleWake)",
        )
        val (connected, newBssid) = wifiUtil.connectToWifi(
            ssid = ssid,
            password = password,
            bssid = bssid,
            forceReconnect = forceReconnect,
        )
        if (connected) {
            val resolvedBssid = newBssid?.takeIf { it.isNotBlank() } ?: bssid
            if (resolvedBssid != bssid) {
                runCatching { repository.saveWifiDetails(WifiDetails(ssid, password, resolvedBssid)) }
            }
            wifiUtil.ensureBound()
            onRecoveryOutcome?.invoke("Wi-Fi reconnected (force=$forceReconnect)")
            return true
        }

        if (!allowBleWake || !continueDownload) {
            onRecoveryOutcome?.invoke("Wi-Fi reconnect failed (BLE skipped)")
            return false
        }

        val bleUtil = getKoin().getOrNull<BleUtil>()
        if (bleUtil == null) {
            onRecoveryOutcome?.invoke("Wi-Fi reconnect failed (BLE unavailable)")
            return false
        }
        AppLogger.w(
            "PhotoDownloadService",
            "ensureCameraWifiConnected: Wi-Fi reconnect failed; attempting BLE camera wake-up and Wi-Fi recovery",
        )
        updateStatusNotification(
            title = "Reconnecting to camera...",
            message = "Waking camera via Bluetooth...",
        )

        val bleWifiDetails = runCatching { bleUtil.wakeAndEnableCameraWifi() }.getOrNull()
        if (!continueDownload) {
            bleUtil.disconnect()
            return false
        }

        ssid = bleWifiDetails?.ssid?.takeIf { it.isNotBlank() } ?: ssid
        password = bleWifiDetails?.password?.takeIf { it.isNotBlank() } ?: password

        val maxRecoveryAttempts = 3
        for (recoveryAttempt in 1..maxRecoveryAttempts) {
            if (!continueDownload) break
            updateStatusNotification(
                title = "Reconnecting to camera...",
                message = "Rejoining camera Wi-Fi ($recoveryAttempt/$maxRecoveryAttempts)...",
            )
            val attemptBssid = if (recoveryAttempt < maxRecoveryAttempts) bssid else null
            val (reconnected, recoveredBssid) = wifiUtil.connectToWifi(
                ssid = ssid,
                password = password,
                bssid = attemptBssid,
                forceReconnect = true,
            )
            if (reconnected) {
                bleUtil.disconnect()
                val resolvedBssid = recoveredBssid?.takeIf { it.isNotBlank() } ?: bssid
                if (resolvedBssid != bssid) {
                    runCatching { repository.saveWifiDetails(WifiDetails(ssid, password, resolvedBssid)) }
                }
                wifiUtil.ensureBound()
                AppLogger.d(
                    "PhotoDownloadService",
                    "ensureCameraWifiConnected: BLE wake + Wi-Fi recovery succeeded on attempt $recoveryAttempt/$maxRecoveryAttempts",
                )
                onRecoveryOutcome?.invoke("BLE wake + Wi-Fi rejoined on attempt $recoveryAttempt")
                return true
            }
            if (recoveryAttempt < maxRecoveryAttempts) {
                delay(bleRecoveryRetryDelayMs)
            }
        }

        bleUtil.disconnect()
        val bleResult = if (bleWifiDetails != null) "BLE wake OK" else "BLE wake no-details"
        onRecoveryOutcome?.invoke("Wi-Fi failed, $bleResult, Wi-Fi rejoin failed ($maxRecoveryAttempts tries)")
        AppLogger.w(
            "PhotoDownloadService",
            "ensureCameraWifiConnected: BLE wake + Wi-Fi recovery failed after $maxRecoveryAttempts attempts",
        )
        return false
    }

    private fun formatElapsed(elapsedSeconds: Long): String {
        val minutes = elapsedSeconds / 60
        val seconds = elapsedSeconds % 60
        return if (minutes > 0) "${minutes}m ${seconds}s" else "${seconds}s"
    }

    private suspend fun updateLatestDownloadedPhotos(
        photosToDownload: List<PhotoFile>,
        downloadedPhotos: List<PhotoFile>,
    ) {
        if (downloadedPhotos.isEmpty()) return

        val existingLatest = runCatching { repository.getLatestDownloadedPhotos().getOrNull() }
            .getOrNull()
            .orEmpty()

        val updated = computeUpdatedLatestDownloadedPhotos(
            existingLatest = existingLatest,
            photosToDownload = photosToDownload,
            completedPhotos = downloadedPhotos.toSet(),
        )

        repository.saveLatestDownloadedPhotos(updated)
    }

    private fun updateNotification(currentImage: Int, totalImages: Int) {
        val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager

        val notification = getNotification(this, currentImage, totalImages)
        notificationManager.notify(1, notification)
    }

    private fun updateStatusNotification(title: String, message: String) {
        val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager

        val notification = getNotification(this, title = title, message = message)
        notificationManager.notify(1, notification)
    }

    private suspend fun refreshWidget() {
        runCatching {
            QuickDownloadWidget().updateAll(applicationContext)
        }
    }

    private suspend fun disconnect(shutDownCamera: Boolean = true) {
        if (shutDownCamera) {
            repository.shutDownCamera()
        }
        dataTransferTool.serviceStateFlow.value = ServiceState.IDLE
        refreshWidget()
        val shouldStop = synchronized(serviceLock) {
            downloadJob == null && dataTransferTool.serviceStateFlow.value == ServiceState.IDLE
        }
        if (shouldStop) {
            stopSelf()
        }
    }

    private fun acquireLocks() {
        val wifiManager = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        val lockType = WifiManager.WIFI_MODE_FULL_HIGH_PERF
        if (wifiLock == null) {
            wifiLock = wifiManager.createWifiLock(lockType, "PhotoDownloadService:WifiLock").apply {
                setReferenceCounted(false)
            }
        }
        if (wifiLock?.isHeld != true) {
            wifiLock?.acquire()
        }

        val powerManager = getSystemService(POWER_SERVICE) as PowerManager
        if (wakeLock == null) {
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhotoDownloadService:WakeLock").apply {
                setReferenceCounted(false)
            }
        }
        if (wakeLock?.isHeld != true) {
            wakeLock?.acquire(60 * 60 * 1000L /* 1 hour safety timeout */)
        }
    }

    private fun releaseLocks() {
        if (wifiLock?.isHeld == true) {
            wifiLock?.release()
        }
        wifiLock = null

        if (wakeLock?.isHeld == true) {
            wakeLock?.release()
        }
        wakeLock = null
    }

    enum class Actions {
        START, CONNECT, QUICK_DOWNLOAD, STOP
    }

    companion object {
        const val PHOTOS_LIST_EXTRA = "photos_list_extra"
        const val WIFI_DETAILS_EXTRA = "wifi_details_extra"
        private const val PING_INTERVAL_MS = 10_000L
    }
}
