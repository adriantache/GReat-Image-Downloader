package com.adriantache.greatimagedownloader.domain

import android.util.Log
import com.adriantache.greatimagedownloader.domain.ble.BleUtil
import com.adriantache.greatimagedownloader.domain.ble.ConnectionStage
import com.adriantache.greatimagedownloader.domain.data.Repository
import com.adriantache.greatimagedownloader.domain.data.model.PhotoDownloadInfo
import com.adriantache.greatimagedownloader.domain.data.model.PhotoFile
import com.adriantache.greatimagedownloader.domain.model.CameraStatus
import com.adriantache.greatimagedownloader.domain.model.DomainError
import com.adriantache.greatimagedownloader.domain.model.DomainException
import com.adriantache.greatimagedownloader.domain.model.Events
import com.adriantache.greatimagedownloader.domain.model.Events.SuccessfulDownload
import com.adriantache.greatimagedownloader.domain.model.FolderInfo
import com.adriantache.greatimagedownloader.domain.model.States
import com.adriantache.greatimagedownloader.domain.model.States.ChangeSettings
import com.adriantache.greatimagedownloader.domain.model.States.ConnectWifi
import com.adriantache.greatimagedownloader.domain.model.States.DownloadPhotos
import com.adriantache.greatimagedownloader.domain.model.States.GetPhotos
import com.adriantache.greatimagedownloader.domain.model.States.Init
import com.adriantache.greatimagedownloader.domain.model.States.RequestPermissions
import com.adriantache.greatimagedownloader.domain.model.States.RequestWifiCredentials
import com.adriantache.greatimagedownloader.domain.model.WifiDetailsEntity
import com.adriantache.greatimagedownloader.domain.utils.computeUpdatedLatestDownloadedPhotos
import com.adriantache.greatimagedownloader.domain.utils.model.Event
import com.adriantache.greatimagedownloader.domain.wifi.WifiUtil
import com.adriantache.greatimagedownloader.logging.AppLogger
import com.adriantache.greatimagedownloader.service.DataTransferTool
import com.adriantache.greatimagedownloader.service.DataTransferTool.ServiceState
import com.adriantache.greatimagedownloader.service.DataTransferTool.WidgetState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds

// TODO: add tests
class DownloadPhotosUseCaseImpl(
    private val repository: Repository,
    private val wifiUtil: WifiUtil,
    private val dataTransferTool: DataTransferTool,
    private val bleUtil: BleUtil? = null,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : DownloadPhotosUseCase {
    @Suppress("kotlin:S6305")
    @get:Synchronized
    override val state: MutableStateFlow<States> = MutableStateFlow(Init(onInit = ::onInit))

    @Suppress("kotlin:S6305")
    override val event: MutableStateFlow<Event<Events>?> = MutableStateFlow(null)

    private val scope = CoroutineScope(dispatcher)

    private val sessionLock = Any()

    private var photosToDownload: List<PhotoFile> = emptyList()
    private val downloadedPhotoUris = LinkedHashMap<String, PhotoDownloadInfo>()
    private var connectionJob: Job? = null
    private var fetchJob: Job? = null
    private var keepAliveJob: Job? = null
    private var cleanupJob: Job? = null
    private var currentCameraStatus: CameraStatus? = null
    private var autoConnectRequested = false

    @Volatile
    private var sessionId: Long = 0L

    @Volatile
    private var isSessionActive = false

    @Volatile
    private var isBackgroundSync = false

    @Volatile
    private var isCancelling = false

    private fun isActiveSession(): Boolean {
        return isSessionActive ||
            isCancelling ||
            cleanupJob?.isActive == true ||
            connectionJob?.isActive == true ||
            fetchJob?.isActive == true ||
            dataTransferTool.serviceStateFlow.value != ServiceState.IDLE
    }

    init {
        scope.launch {
            dataTransferTool.imageUpdatesFlow.collect { info ->
                handleImageProgress(info)
            }
        }

        scope.launch {
            dataTransferTool.imageFlow.collect { info ->
                info?.let { handleImageProgress(it) }
            }
        }

        scope.launch {
            dataTransferTool.downloadFinishedFlow.collect { eventValue ->
                if (eventValue?.value != null) {
                    onDownloadFinished()
                }
            }
        }

        scope.launch {
            dataTransferTool.errorFlow.collect { eventValue ->
                val error = eventValue?.value ?: return@collect
                val details = dataTransferTool.errorDetailsFlow.value
                onError(error, details)
            }
        }

        scope.launch {
            dataTransferTool.serviceStateFlow.collect { serviceState ->
                onServiceStateChanged(serviceState)
            }
        }

        scope.launch {
            dataTransferTool.cameraStatusFlow.collect { status ->
                if (status != null) {
                    currentCameraStatus = status
                    val currentState = state.value
                    if (currentState is DownloadPhotos) {
                        state.value = currentState.copy(cameraStatus = status)
                    } else if (currentState is States.SelectFolders) {
                        state.value = currentState.copy(cameraStatus = status)
                    }
                }
            }
        }
    }

    @Synchronized
    private fun handleImageProgress(info: PhotoDownloadInfo) {
        val existing = downloadedPhotoUris[info.name]
        if (existing == info) return
        if (existing?.downloadProgress == 100 && info.downloadProgress < 100) return

        downloadedPhotoUris[info.name] = info
        onDownloadPhotoInfo(info)
    }

    private fun onServiceStateChanged(serviceState: ServiceState) {
        when (serviceState) {
            ServiceState.CONNECTING -> {
                val currentStage = dataTransferTool.connectionStageFlow.value ?: ConnectionStage.CONNECTING_BLE
                val stageText = when (currentStage) {
                    ConnectionStage.CONNECTING_BLE -> "BT…"
                    ConnectionStage.CAMERA_CONNECTED -> "Wake…"
                    ConnectionStage.STARTING_WIFI -> "Wi-Fi…"
                    ConnectionStage.JOINING_WIFI -> "Join…"
                }
                dataTransferTool.widgetStateFlow.value = WidgetState.Connecting(stageText)
                val wifiDetails = repository.getWifiDetails().getOrNull()?.toEntity() ?: WifiDetailsEntity()
                val currentUiState = state.value
                if (currentUiState is Init || currentUiState is RequestPermissions || currentUiState is ChangeSettings) {
                    state.value = buildConnectWifiState(
                        wifiDetails = wifiDetails,
                        isHardTimeout = false,
                        isConnecting = true,
                        connectionStage = currentStage,
                    )
                }
            }

            ServiceState.FETCHING -> {
                if (fetchJob?.isActive == true || state.value is DownloadPhotos || state.value is States.SelectFolders || state.value is States.StoppingDownload) {
                    Log.d("DownloadPhotosUseCase", "onServiceStateChanged: ignoring duplicate FETCHING (uiState=${state.value::class.simpleName})")
                    return
                }
                Log.d("DownloadPhotosUseCase", "onServiceStateChanged: Service is FETCHING, starting fetchPhotosFromCamera")
                dataTransferTool.widgetStateFlow.value = WidgetState.Checking
                state.value = GetPhotos
                fetchPhotosFromCamera()
            }

            ServiceState.DOWNLOADING -> Unit // Handled by imageFlow
            ServiceState.IDLE -> {
                if (state.value is States.StoppingDownload && !isCancelling) {
                    onDownloadFinished()
                }
            }
            ServiceState.STOPPING -> {
                dataTransferTool.widgetStateFlow.value = WidgetState.Stopping
                state.value = States.StoppingDownload
            }
        }
    }

    private fun onError(
        error: DomainError,
        details: String? = null,
    ) {
        AppLogger.e(
            tag = "DownloadPhotosUseCase",
            message = "onError: $error (${details.orEmpty()})",
            keys = mapOf(
                "error_type" to (error::class.simpleName ?: "Unknown"),
                "error_details" to (details ?: "none"),
                "ui_state" to (state.value::class.simpleName ?: "Unknown"),
                "service_state" to dataTransferTool.serviceStateFlow.value.name,
                "connection_stage" to (dataTransferTool.connectionStageFlow.value?.name ?: "none"),
                "is_background_sync" to isBackgroundSync.toString(),
            ),
        )
        synchronized(sessionLock) {
            sessionId++
            connectionJob?.cancel()
            connectionJob = null
            fetchJob?.cancel()
            fetchJob = null
            stopKeepAlive()
            isSessionActive = false
            isBackgroundSync = false
        }
        bleUtil?.disconnect()
        dataTransferTool.widgetStateFlow.value = WidgetState.Error
        dataTransferTool.serviceStateFlow.value = ServiceState.IDLE

        // Delete partially downloaded files on error
        downloadedPhotoUris.values
            .filter { it.downloadProgress < 100 }
            .forEach { info -> repository.deleteMedia(info.uri) }

        event.value = Event(
            Events.ErrorDialog(
                error = error,
                details = details,
                onRetry = {
                    event.value = null

                    // For any error, we try to reconnect to the camera automatically on retry.
                    val wifiDetails = repository.getWifiDetails().getOrNull()?.toEntity() ?: WifiDetailsEntity()
                    if (wifiDetails.isValid) {
                        startWifiConnection(wifiDetails)
                    } else {
                        connectToWifi()
                    }
                },
                onDismiss = {
                    event.value = null
                    photosToDownload = emptyList()
                    downloadedPhotoUris.clear()
                    synchronized(sessionLock) {
                        if (isCancelling) return@synchronized
                        isCancelling = true
                        sessionId++
                        state.value = States.StoppingDownload
                        cleanupJob = scope.launch {
                            try {
                                repository.shutDownCamera()
                                bleUtil?.disconnect()
                                wifiUtil.cleanup()
                                dataTransferTool.widgetStateFlow.value = WidgetState.Idle
                                dataTransferTool.reset()
                            } finally {
                                synchronized(sessionLock) {
                                    isSessionActive = false
                                    isBackgroundSync = false
                                    isCancelling = false
                                    cleanupJob = null
                                }
                                connectToWifi()
                            }
                        }
                    }
                }
            )
        )
    }

    override fun triggerAutoConnect() {
        synchronized(sessionLock) {
            if (isActiveSession()) {
                AppLogger.w("DownloadPhotosUseCase", "triggerAutoConnect: ignored, session already active")
                autoConnectRequested = false
                return
            }
            val currentState = state.value
            if (currentState is ConnectWifi) {
                autoConnectRequested = false
                val wifiDetails = repository.getWifiDetails().getOrNull()?.toEntity() ?: WifiDetailsEntity()
                if (wifiDetails.isValid) {
                    startWifiConnectionLocked(wifiDetails, autoStart = true)
                }
            } else if (currentState is Init || currentState is RequestPermissions || currentState is RequestWifiCredentials) {
                autoConnectRequested = true
            }
        }
    }

    override fun startBackgroundSync() {
        synchronized(sessionLock) {
            if (isActiveSession() || isBackgroundSync) {
                AppLogger.w("DownloadPhotosUseCase", "startBackgroundSync: ignored, already active (state=${dataTransferTool.serviceStateFlow.value}, isSessionActive=$isSessionActive, isBackgroundSync=$isBackgroundSync)")
                return
            }

            val wifiDetails = repository.getWifiDetails().getOrNull()?.toEntity() ?: WifiDetailsEntity()
            if (!wifiDetails.isValid || wifiUtil.isWifiDisabled) {
                AppLogger.w("DownloadPhotosUseCase", "startBackgroundSync: invalid wifiDetails=${wifiDetails.isValid}, wifiDisabled=${wifiUtil.isWifiDisabled}")
                dataTransferTool.widgetStateFlow.value = WidgetState.Error
                dataTransferTool.serviceStateFlow.value = ServiceState.IDLE
                return
            }

            AppLogger.d("DownloadPhotosUseCase", "startBackgroundSync: starting")
            isBackgroundSync = true
            startWifiConnectionLocked(wifiDetails)
        }
    }

    override fun cancelConnection() {
        val shouldShutDownCamera: Boolean
        synchronized(sessionLock) {
            if (isCancelling) return
            val hasActiveWork = isSessionActive ||
                connectionJob?.isActive == true ||
                fetchJob?.isActive == true ||
                keepAliveJob?.isActive == true ||
                state.value is GetPhotos ||
                state.value is States.SelectFolders ||
                (state.value as? ConnectWifi)?.isConnecting == true ||
                dataTransferTool.serviceStateFlow.value != ServiceState.IDLE
            if (!hasActiveWork) return

            isCancelling = true
            sessionId++
            shouldShutDownCamera = state.value is GetPhotos || state.value is States.SelectFolders
            connectionJob?.cancel()
            connectionJob = null
            fetchJob?.cancel()
            fetchJob = null
            stopKeepAlive()
            isBackgroundSync = false
            photosToDownload = emptyList()
            downloadedPhotoUris.clear()
            if (shouldShutDownCamera) {
                state.value = States.StoppingDownload
            }

            cleanupJob = scope.launch {
                try {
                    if (shouldShutDownCamera) {
                        repository.shutDownCamera()
                    }
                    bleUtil?.disconnect()
                    wifiUtil.cleanup()
                    dataTransferTool.widgetStateFlow.value = WidgetState.Idle
                    dataTransferTool.reset()
                } finally {
                    synchronized(sessionLock) {
                        isSessionActive = false
                        isBackgroundSync = false
                        isCancelling = false
                        cleanupJob = null
                    }
                    connectToWifi()
                }
            }
        }
    }

    private fun onInit() {
        AppLogger.d(
            "DownloadPhotosUseCase",
            "onInit: currentState=${state.value::class.simpleName}, serviceState=${dataTransferTool.serviceStateFlow.value}, isBackgroundSync=$isBackgroundSync",
        )
        synchronized(sessionLock) {
            if (isActiveSession()) {
                AppLogger.w("DownloadPhotosUseCase", "onInit: preserving active session state (${state.value::class.simpleName})")
                return
            }
            state.value = RequestPermissions(::onPermissionsGranted)
        }
    }

    private fun onPermissionsGranted() {
        synchronized(sessionLock) {
            if (isActiveSession()) {
                AppLogger.w("DownloadPhotosUseCase", "onPermissionsGranted: preserving active session state (${state.value::class.simpleName})")
                return
            }
        }
        connectToWifi()
    }

    // TODO: check if wifi is enabled first and show error message which redirects to wifi settings
    private fun connectToWifi(isHardTimeout: Boolean = false) {
        val wifiDetails = repository.getWifiDetails().getOrNull()?.toEntity() ?: WifiDetailsEntity()

        if (!wifiDetails.isValid) {
            synchronized(sessionLock) {
                connectionJob?.cancel()
                connectionJob = null
                isSessionActive = false
            }
            state.value = RequestWifiCredentials(
                onWifiCredentialsInput = { onWifiCredentialsInput(it.toEntity()) },
                onSuggestWifiName = { wifiUtil.suggestNetwork() },
                onSuggestWifiCredentials = { bleUtil?.wakeAndEnableCameraWifi() },
                onDismiss = {},
            )

            return
        }

        val shouldAutoStart = autoConnectRequested && !isHardTimeout && !wifiUtil.isWifiDisabled
        autoConnectRequested = false

        if (shouldAutoStart) {
            startWifiConnection(wifiDetails, autoStart = true)
        } else {
            state.value = buildConnectWifiState(
                wifiDetails = wifiDetails,
                isHardTimeout = isHardTimeout,
                autoStartConnection = false,
                isConnecting = false,
            )
        }
    }

    private fun buildConnectWifiState(
        wifiDetails: WifiDetailsEntity,
        isHardTimeout: Boolean,
        autoStartConnection: Boolean = false,
        isConnecting: Boolean = false,
        connectionStage: ConnectionStage? = null,
        connectionAttempt: Int = 1,
    ): ConnectWifi {
        return ConnectWifi(
            isHardTimeout = isHardTimeout,
            onCheckWifiDisabled = { wifiUtil.isWifiDisabled },
            onConnect = { startWifiConnection(wifiDetails) },
            onChangeWifiDetails = {
                connectionJob?.cancel()
                connectionJob = null
                state.value = RequestWifiCredentials(
                    onWifiCredentialsInput = { onWifiCredentialsInput(it.toEntity()) },
                    onSuggestWifiName = { wifiUtil.suggestNetwork() },
                    onSuggestWifiCredentials = { bleUtil?.wakeAndEnableCameraWifi() },
                    onDismiss = { connectToWifi() }
                )
            },
            onAdjustSettings = ::openSettings,
            autoStartConnection = autoStartConnection,
            isConnecting = isConnecting,
            connectionStage = connectionStage,
            connectionAttempt = connectionAttempt,
            onCancelConnection = ::cancelConnection,
        )
    }

    private fun startWifiConnection(
        wifiDetails: WifiDetailsEntity,
        autoStart: Boolean = false,
    ) {
        synchronized(sessionLock) {
            if (isActiveSession()) {
                AppLogger.w(
                    "DownloadPhotosUseCase",
                    "startWifiConnection: ignored, session already active (serviceState=${dataTransferTool.serviceStateFlow.value}, isSessionActive=$isSessionActive, isCancelling=$isCancelling)",
                )
                return
            }
            startWifiConnectionLocked(wifiDetails, autoStart)
        }
    }

    private fun startWifiConnectionLocked(
        wifiDetails: WifiDetailsEntity,
        autoStart: Boolean = false,
    ) {
        isSessionActive = true
        val mySessionId = ++sessionId
        val startedAsBackground = isBackgroundSync

        AppLogger.setKey("is_background_sync", startedAsBackground)
        AppLogger.d("DownloadPhotosUseCase", "startWifiConnection: session=$mySessionId, hasBssid=${!wifiDetails.bssid.isNullOrBlank()}, isBackgroundSync=$startedAsBackground")

        state.value = buildConnectWifiState(
            wifiDetails = wifiDetails,
            isHardTimeout = false,
            autoStartConnection = autoStart,
            isConnecting = true,
            connectionStage = ConnectionStage.CONNECTING_BLE,
        )
        dataTransferTool.connectionStageFlow.value = ConnectionStage.CONNECTING_BLE
        dataTransferTool.connectionAttemptFlow.value = 1
        dataTransferTool.widgetStateFlow.value = WidgetState.Connecting("BT…")
        dataTransferTool.serviceStateFlow.value = ServiceState.CONNECTING

        // Start the foreground service once (before BLE wake-up) so WakeLock and WifiLock
        // are held even if the user turns the phone screen off while Bluetooth is waking the camera.
        // Background syncs are already started via PhotoDownloadService (QUICK_DOWNLOAD).
        if (!startedAsBackground && !wifiDetails.ssid.isNullOrBlank() && !wifiDetails.password.isNullOrBlank()) {
            event.value = Event(
                Events.ConnectWithService(
                    ssid = wifiDetails.ssid,
                    password = wifiDetails.password,
                    bssid = wifiDetails.bssid,
                )
            )
        }

        connectionJob?.cancel()
        connectionJob = scope.launch {
            var isConnected = false
            var newBssid: String? = null
            val maxRetries = 5

            // Attempt to wake the camera and enable its Wi-Fi Access Point via BLE if paired
            val bleWifiDetails = bleUtil?.wakeAndEnableCameraWifi { stage ->
                if (sessionId != mySessionId) return@wakeAndEnableCameraWifi
                state.value = buildConnectWifiState(
                    wifiDetails = wifiDetails,
                    isHardTimeout = false,
                    isConnecting = true,
                    connectionStage = stage,
                )
                dataTransferTool.connectionStageFlow.value = stage
                val stageText = when (stage) {
                    ConnectionStage.CONNECTING_BLE -> "BT…"
                    ConnectionStage.CAMERA_CONNECTED -> "Wake…"
                    ConnectionStage.STARTING_WIFI -> "Wi-Fi…"
                    ConnectionStage.JOINING_WIFI -> "Join…"
                }
                dataTransferTool.widgetStateFlow.value = WidgetState.Connecting(stageText)
            }
            if (!isActive || sessionId != mySessionId) return@launch

            val targetSsid = bleWifiDetails?.ssid?.takeIf { it.isNotBlank() } ?: wifiDetails.ssid!!
            val targetPassword = bleWifiDetails?.password?.takeIf { it.isNotBlank() } ?: wifiDetails.password!!
            var currentBssid = wifiDetails.bssid?.takeIf { it.isNotBlank() }

            for (attempt in 1..maxRetries) {
                if (!isActive || sessionId != mySessionId) return@launch

                state.value = buildConnectWifiState(
                    wifiDetails = wifiDetails,
                    isHardTimeout = false,
                    isConnecting = true,
                    connectionStage = ConnectionStage.JOINING_WIFI,
                    connectionAttempt = attempt,
                )
                dataTransferTool.connectionStageFlow.value = ConnectionStage.JOINING_WIFI
                dataTransferTool.connectionAttemptFlow.value = attempt
                AppLogger.setKey("connection_stage", ConnectionStage.JOINING_WIFI.name)
                AppLogger.setKey("wifi_attempt", attempt)
                val stageText = if (attempt > 1) "Join $attempt…" else "Join…"
                dataTransferTool.widgetStateFlow.value = WidgetState.Connecting(stageText)

                // Keep using the known BSSID across retries so Android's WifiNetworkFactory
                // can bypass the interactive approval dialog when the screen is off.
                val attemptBssid = if (attempt < maxRetries) currentBssid else null

                val (attemptIsConnected, attemptNewBssid) = wifiUtil.connectToWifi(
                    ssid = targetSsid,
                    password = targetPassword,
                    bssid = attemptBssid,
                )

                if (!isActive || sessionId != mySessionId) return@launch

                if (!attemptNewBssid.isNullOrBlank()) {
                    currentBssid = attemptNewBssid
                }

                if (attemptIsConnected) {
                    AppLogger.d("DownloadPhotosUseCase", "startWifiConnection: connected on attempt $attempt/$maxRetries (hasNewBssid=${!attemptNewBssid.isNullOrBlank()})")
                    isConnected = true
                    newBssid = attemptNewBssid ?: currentBssid
                    break
                }

                AppLogger.w("DownloadPhotosUseCase", "startWifiConnection: attempt $attempt/$maxRetries failed (hasBssid=${attemptBssid != null})")
                if (attempt < maxRetries) delay(5.seconds)
            }

            if (!isActive || sessionId != mySessionId) return@launch

            if (isConnected) {
                // Wi-Fi handoff succeeded; release the BLE GATT link so the camera's 2.4 GHz radio isn't tied up during transfer
                bleUtil?.disconnect()

                // Save new BSSID (never overwrite an existing valid BSSID with null if SSID is unchanged)
                repository.getWifiDetails().getOrNull()?.let { currentDetails ->
                    val resolvedBssid = newBssid?.takeIf { it.isNotBlank() }
                        ?: currentDetails.bssid?.takeIf { currentDetails.ssid == targetSsid }
                    repository.saveWifiDetails(
                        currentDetails.copy(
                            ssid = targetSsid,
                            password = targetPassword,
                            bssid = resolvedBssid,
                        )
                    )
                }

                dataTransferTool.widgetStateFlow.value = WidgetState.Checking
                dataTransferTool.serviceStateFlow.value = ServiceState.FETCHING
                // fetchPhotosFromCamera() will be called via serviceStateFlow collector
            } else {
                AppLogger.e(
                    tag = "DownloadPhotosUseCase",
                    message = "Wi-Fi connection hard timeout after $maxRetries attempts",
                    keys = mapOf(
                        "is_background_sync" to isBackgroundSync.toString(),
                        "has_bssid" to (currentBssid != null).toString(),
                        "wifi_disabled" to wifiUtil.isWifiDisabled.toString(),
                    ),
                )
                synchronized(sessionLock) {
                    if (sessionId != mySessionId) return@launch
                    isSessionActive = false
                    isBackgroundSync = false
                }
                bleUtil?.disconnect()
                wifiUtil.cleanup()
                dataTransferTool.widgetStateFlow.value = WidgetState.Error
                dataTransferTool.serviceStateFlow.value = ServiceState.IDLE

                state.value = buildConnectWifiState(
                    wifiDetails = wifiDetails,
                    isHardTimeout = true,
                    isConnecting = false,
                )
            }
        }
    }

    // TODO: move this to settings use case
    private fun openSettings() {
        // TODO: add functionalities and data to this use case
        // TODO: add change Wi-Fi
        // TODO: add remember last download
        // TODO: add delete all photos
        // TODO: add option to skip videos
        // TODO: add option to download all folders with warning for timelapses
        scope.launch {
            val settings = repository.getSettings().getOrNull() ?: return@launch

            state.value = ChangeSettings(
                settings = settings,
                onRememberLastDownloadedPhotos = {
                    scope.launch {
                        val currentSettings = repository.getSettings().getOrNull() ?: return@launch
                        val newSettings = currentSettings.copy(
                            rememberLastDownloadedPhotos = currentSettings.rememberLastDownloadedPhotos?.not() ?: true
                        )

                        repository.saveSettings(newSettings)
                        openSettings()
                    }
                },
                onToggleDownloadRawFiles = {
                    scope.launch {
                        val currentSettings = repository.getSettings().getOrNull() ?: return@launch
                        repository.saveSettings(currentSettings.copy(downloadRawFiles = !currentSettings.downloadRawFiles))
                        openSettings()
                    }
                },
                onToggleDownloadVideos = {
                    scope.launch {
                        val currentSettings = repository.getSettings().getOrNull() ?: return@launch
                        repository.saveSettings(currentSettings.copy(downloadVideos = !currentSettings.downloadVideos))
                        openSettings()
                    }
                },
                onToggleFastPreviewDownload = {
                    scope.launch {
                        val currentSettings = repository.getSettings().getOrNull() ?: return@launch
                        repository.saveSettings(currentSettings.copy(fastPreviewDownload = !currentSettings.fastPreviewDownload))
                        openSettings()
                    }
                },
                onDeleteAllPhotos = ::deleteAllPhotos,
                onExitSettings = ::connectToWifi,
            )
        }
    }

    // TODO: ensure latest photo is saved by checking setting is enabled and there is data, otherwise return different event
    private fun deleteAllPhotos() {
        val confirmDeletionEvent = Events.ConfirmDeleteAllPhotos(
            onConfirm = {
                scope.launch {
                    repository.deleteAll()

                    connectToWifi()
                }
            },
            onDismiss = { event.value = null },
        )
        event.value = Event(confirmDeletionEvent)
    }

    private fun onWifiCredentialsInput(details: WifiDetailsEntity) {
        if (!details.isValid) {
            event.value = Event(Events.InvalidWifiInput)
            return
        }

        // When the user manually inputs new credentials, the old BSSID is cleared.
        repository.saveWifiDetails(details.toData())

        startWifiConnection(details)
    }

    private fun fetchPhotosFromCamera() {
        val mySessionId = sessionId
        fetchJob?.cancel()
        fetchJob = scope.launch {
            currentCameraStatus = repository.getCameraStatus().getOrNull()
            if (!isActive || sessionId != mySessionId) return@launch
            dataTransferTool.cameraStatusFlow.value = currentCameraStatus

            // If Android redacted the Wi-Fi BSSID, fall back to the MAC address reported by the camera API
            val cameraMac = currentCameraStatus?.macAddress
            if (!cameraMac.isNullOrBlank()) {
                repository.getWifiDetails().getOrNull()?.let { currentDetails ->
                    if (currentDetails.bssid.isNullOrBlank()) {
                        repository.saveWifiDetails(currentDetails.copy(bssid = cameraMac))
                    }
                }
            }

            Log.d("DownloadPhotosUseCase", "fetchPhotosFromCamera: Calling repository.getCameraPhotoList()")
            val result = repository.getCameraPhotoList()
            if (!isActive || sessionId != mySessionId) return@launch
            Log.d("DownloadPhotosUseCase", "fetchPhotosFromCamera: Result isSuccess: ${result.isSuccess}")
            result.fold(
                onSuccess = { photos ->
                    if (photos.isEmpty()) {
                        onNoNewPhotosToDownload()
                        return@launch
                    }

                    val savedPhotos = repository.getSavedPhotos().getOrNull().orEmpty()
                    val savedMovies = repository.getSavedMovies().getOrNull().orEmpty()
                    val savedMedia = (savedPhotos.map { it.name } + savedMovies).distinct()
                    val savedFullNames = savedMedia.filter { it.contains(".") }.map { it.lowercase() }.toSet()
                    val savedBaseNames = savedMedia.filter { !it.contains(".") }.map { it.lowercase() }.toSet()

                    val newPhotos = photos.filter {
                        val lowerName = it.name.lowercase()
                        val baseName = lowerName.substringBefore(".")
                        lowerName !in savedFullNames && baseName !in savedBaseNames
                    }

                    val settings = repository.getSettings().getOrNull()
                    val includeRaw = settings?.downloadRawFiles == true
                    val includeVideos = settings?.downloadVideos != false

                    val filteredByType = newPhotos.filter { photo ->
                        (!photo.isRawFile || includeRaw) && (!photo.isVideoFile || includeVideos)
                    }

                    val shouldOnlyDownloadRecent = settings?.rememberLastDownloadedPhotos == true

                    val photosToProcess = if (shouldOnlyDownloadRecent) {
                        filterRecentPhotos(filteredByType)
                    } else {
                        filteredByType
                    }

                    if (!isActive || sessionId != mySessionId) return@launch

                    if (photosToProcess.isEmpty()) {
                        onNoNewPhotosToDownload()
                        return@launch
                    }

                    if (!isBackgroundSync && photosToProcess.groupBy { it.directory }.size > 1) {
                        state.value = States.SelectFolders(
                            folderInfo = FolderInfo(photosToProcess),
                            cameraStatus = currentCameraStatus,
                            onFoldersSelect = { selectedFolders ->
                                stopKeepAlive()
                                if (selectedFolders.isEmpty()) {
                                    synchronized(sessionLock) {
                                        if (isCancelling) return@synchronized
                                        isCancelling = true
                                        sessionId++
                                        state.value = States.StoppingDownload
                                        cleanupJob = scope.launch {
                                            try {
                                                repository.shutDownCamera()
                                                bleUtil?.disconnect()
                                                wifiUtil.cleanup()
                                                dataTransferTool.widgetStateFlow.value = WidgetState.Idle
                                                dataTransferTool.reset()
                                            } finally {
                                                synchronized(sessionLock) {
                                                    isSessionActive = false
                                                    isBackgroundSync = false
                                                    isCancelling = false
                                                    cleanupJob = null
                                                }
                                                connectToWifi()
                                            }
                                        }
                                    }
                                } else {
                                    downloadPhotos(photosToProcess.filter { it.directory in selectedFolders })
                                }
                            }
                        )
                        startKeepAlive()
                    } else {
                        downloadPhotos(photosToProcess)
                    }
                },
                onFailure = { throwable ->
                    AppLogger.e(
                        tag = "DownloadPhotosUseCase",
                        message = "getCameraPhotoList failed: ${throwable.message}",
                        throwable = throwable,
                    )
                    val domainEx = throwable as? DomainException
                    val error = domainEx?.domainError ?: DomainError.Unknown(throwable.message)
                    val details = buildString {
                        append("Stage: Fetching photo list")
                        val cause = domainEx?.details ?: throwable.message ?: throwable::class.simpleName
                        if (!cause.isNullOrBlank()) {
                            append("\nCause: $cause")
                        }
                        append("\nWi-Fi bound: ${wifiUtil.ensureBound()}")
                    }
                    onError(error, details)
                }
            )
        }
    }

    private suspend fun onNoNewPhotosToDownload() {
        stopKeepAlive()
        photosToDownload = emptyList()
        downloadedPhotoUris.clear()

        // Shut down the camera while Wi-Fi is still bound to the camera network
        repository.shutDownCamera()
        bleUtil?.disconnect()
        wifiUtil.cleanup()

        dataTransferTool.widgetStateFlow.value = WidgetState.Done(0)
        dataTransferTool.reset()

        synchronized(sessionLock) {
            isSessionActive = false
            isBackgroundSync = false
        }

        connectToWifi()
        event.value = Event(Events.NoNewPhotosToDownload)
    }

    private suspend fun filterRecentPhotos(availableMediaToDownload: List<PhotoFile>): List<PhotoFile> {
        val latestDownloadedPhotos = repository.getLatestDownloadedPhotos().getOrNull().orEmpty()

        if (latestDownloadedPhotos.isEmpty()) {
            return availableMediaToDownload
        }

        return availableMediaToDownload.filter { currentFile ->
            val latestInDir = latestDownloadedPhotos.find { it.directory == currentFile.directory }
            if (latestInDir == null) {
                true
            } else {
                currentFile.name > latestInDir.name
            }
        }
    }

    private fun downloadPhotos(photos: List<PhotoFile>) {
        val sortedPhotos = photos.sortedWith(compareBy({ it.directory }, { it.name }))
        photosToDownload = sortedPhotos
        downloadedPhotoUris.clear()
        dataTransferTool.pendingPhotosToDownload = sortedPhotos
        dataTransferTool.widgetStateFlow.value = WidgetState.Downloading(0, sortedPhotos.size)
        dataTransferTool.serviceStateFlow.value = ServiceState.DOWNLOADING

        // During headless background syncs (widget/watch), PhotoDownloadService is already running
        // and starts the download via serviceStateFlow. Emitting an Activity event would sit unconsumed
        // and could fire a stale START intent later when the user opens MainActivity.
        if (!isBackgroundSync) {
            event.value = Event(Events.DownloadPhotosWithService(sortedPhotos))
        }
    }

    private fun onDownloadPhotoInfo(info: PhotoDownloadInfo) {
        if (photosToDownload.isNotEmpty()) {
            val currentPhotoIndex = downloadedPhotoUris.size.coerceIn(1, photosToDownload.size)
            dataTransferTool.widgetStateFlow.value = WidgetState.Downloading(
                current = currentPhotoIndex,
                total = photosToDownload.size,
            )
        }

        val currentState = state.value
        if ((currentState is DownloadPhotos) || (currentState is GetPhotos) || (currentState is States.SelectFolders)) {
            state.value = DownloadPhotos(
                currentPhotoNum = downloadedPhotoUris.size,
                totalPhotos = photosToDownload.size,
                downloadedPhotos = downloadedPhotoUris.values.toList(),
                downloadSpeed = info.downloadSpeed,
                cameraStatus = currentCameraStatus,
                onStopDownloading = ::onStopDownloading,
            )
        }
    }

    private fun onDownloadFinished() {
        val wasStopping: Boolean
        val numDownloaded: Int
        val photosSnapshot: List<PhotoFile>
        val urisSnapshot: Map<String, PhotoDownloadInfo>

        synchronized(sessionLock) {
            // Avoid handling duplicate finish triggers (e.g., downloadFinishedFlow + serviceState IDLE)
            if (!isSessionActive && state.value is ConnectWifi && photosToDownload.isEmpty() && downloadedPhotoUris.isEmpty()) {
                return
            }
            stopKeepAlive()
            isSessionActive = false
            isBackgroundSync = false
            wasStopping = state.value is States.StoppingDownload
            numDownloaded = downloadedPhotoUris.values.count { it.downloadProgress == 100 }
            photosSnapshot = photosToDownload
            urisSnapshot = downloadedPhotoUris.toMap()

            photosToDownload = emptyList()
            downloadedPhotoUris.clear()
        }

        dataTransferTool.widgetStateFlow.value = if (wasStopping) {
            WidgetState.Idle
        } else {
            WidgetState.Done(numDownloaded)
        }
        dataTransferTool.reset()
        bleUtil?.disconnect()
        wifiUtil.cleanup()

        updateLatestDownloadedPhotos(photosSnapshot, urisSnapshot)

        connectToWifi()

        if (!wasStopping) {
            event.value = Event(
                SuccessfulDownload(numDownloadedPhotos = numDownloaded)
            )
        }
    }

    private fun updateLatestDownloadedPhotos(
        photosToDownload: List<PhotoFile>,
        downloadedPhotoUris: Map<String, PhotoDownloadInfo>,
    ) {
        // Make sure we don't count files that for whatever reason weren't downloaded.
        val completedFiles = photosToDownload.filter {
            downloadedPhotoUris[it.name]?.downloadProgress == 100
        }.toSet()

        if (completedFiles.isEmpty()) return

        scope.launch {
            val existingLatest = repository.getLatestDownloadedPhotos().getOrNull().orEmpty()
            val updated = computeUpdatedLatestDownloadedPhotos(
                existingLatest = existingLatest,
                photosToDownload = photosToDownload,
                completedPhotos = completedFiles,
            )

            repository.saveLatestDownloadedPhotos(updated)
        }
    }

    private fun onStopDownloading() {
        stopKeepAlive()
        isBackgroundSync = false
        dataTransferTool.widgetStateFlow.value = WidgetState.Stopping
        state.value = States.StoppingDownload
        event.value = Event(Events.StopDownload)
    }

    private fun startKeepAlive() {
        stopKeepAlive()
        keepAliveJob = scope.launch {
            repeat(20) {
                delay(15.seconds)
                if (!isActive || state.value !is States.SelectFolders) return@launch
                repository.pingCamera()
            }
        }
    }

    private fun stopKeepAlive() {
        keepAliveJob?.cancel()
        keepAliveJob = null
    }
}
