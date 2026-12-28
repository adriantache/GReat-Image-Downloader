package com.adriantache.greatimagedownloader.ui

import android.content.Context
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import com.adriantache.greatimagedownloader.R
import com.adriantache.greatimagedownloader.domain.data.model.PhotoFile
import com.adriantache.greatimagedownloader.domain.model.DomainError
import com.adriantache.greatimagedownloader.domain.model.Events
import com.adriantache.greatimagedownloader.domain.model.Events.CannotDownloadPhotos
import com.adriantache.greatimagedownloader.domain.model.Events.ConfirmDeleteAllPhotos
import com.adriantache.greatimagedownloader.domain.model.Events.ConnectWithService
import com.adriantache.greatimagedownloader.domain.model.Events.DownloadPhotosWithService
import com.adriantache.greatimagedownloader.domain.model.Events.InvalidWifiInput
import com.adriantache.greatimagedownloader.domain.model.Events.NoNewPhotosToDownload
import com.adriantache.greatimagedownloader.domain.model.Events.StopDownload
import com.adriantache.greatimagedownloader.domain.model.Events.SuccessfulDownload
import com.adriantache.greatimagedownloader.domain.model.States
import com.adriantache.greatimagedownloader.domain.model.States.ChangeSettings
import com.adriantache.greatimagedownloader.domain.model.States.ConnectWifi
import com.adriantache.greatimagedownloader.domain.model.States.DownloadPhotos
import com.adriantache.greatimagedownloader.domain.model.States.GetPhotos
import com.adriantache.greatimagedownloader.domain.model.States.Init
import com.adriantache.greatimagedownloader.domain.model.States.RequestPermissions
import com.adriantache.greatimagedownloader.domain.model.States.RequestWifiCredentials
import com.adriantache.greatimagedownloader.domain.utils.model.Event
import com.adriantache.greatimagedownloader.service.PhotoDownloadService
import com.adriantache.greatimagedownloader.service.PhotoDownloadService.Actions
import com.adriantache.greatimagedownloader.service.PhotoDownloadService.Companion.PHOTOS_LIST_EXTRA
import com.adriantache.greatimagedownloader.service.PhotoDownloadService.Companion.WIFI_DETAILS_EXTRA
import com.adriantache.greatimagedownloader.service.model.PhotoFileItem
import com.adriantache.greatimagedownloader.service.model.WifiDetailsItem
import com.adriantache.greatimagedownloader.ui.permissions.PermissionsRequester
import com.adriantache.greatimagedownloader.ui.view.ChangeSettingsScreen
import com.adriantache.greatimagedownloader.ui.view.DownloadingView
import com.adriantache.greatimagedownloader.ui.view.PermissionsView
import com.adriantache.greatimagedownloader.ui.view.SelectFoldersView
import com.adriantache.greatimagedownloader.ui.view.StartView
import com.adriantache.greatimagedownloader.ui.view.StoppingView
import com.adriantache.greatimagedownloader.ui.view.SyncView
import com.adriantache.greatimagedownloader.ui.view.WifiInputView
import org.koin.androidx.compose.koinViewModel

private const val MAX_INTENT_PHOTOS_EXTRA = 200

@Composable
fun MainScreenStateMachine(
    viewModel: MainScreenViewModel = koinViewModel(),
) {
    val stateValue by viewModel.downloadPhotosState.collectAsState()
    val event by viewModel.downloadPhotosEvents.collectAsState()

    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(stateValue) {
        when (val state = stateValue) {
            is Init -> state.onInit()
            else -> Unit
        }
    }

    val isBackHandlerEnabled = when (val state = stateValue) {
        is DownloadPhotos,
        is ChangeSettings,
        is RequestWifiCredentials,
        is GetPhotos,
        is States.SelectFolders,
        States.StoppingDownload -> true

        is ConnectWifi -> state.isConnecting
        else -> false
    }

    BackHandler(enabled = isBackHandlerEnabled) {
        when (val state = stateValue) {
            is DownloadPhotos -> state.onStopDownloading()
            is ChangeSettings -> state.onExitSettings()
            is RequestWifiCredentials -> state.onDismiss()
            is ConnectWifi -> state.onCancelConnection()
            is GetPhotos -> viewModel.cancelConnection()
            is States.SelectFolders -> state.onFoldersSelect(emptyList())
            States.StoppingDownload -> Unit
            else -> Unit
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    ) { padding ->
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding),
        ) {
            HandleEvent(event, snackbarHostState)

            when (val state = stateValue) {
                is Init -> Unit

                is RequestPermissions -> PermissionsRequester(
                    onPermissionsGranted = state.onPermissionsGranted
                ) { isLocationPermissionGranted, isPhotosPermissionGranted, isNotificationsPermissionGranted, isLocalNetworkPermissionGranted, isBluetoothPermissionGranted, onRequestPermissions ->
                    PermissionsView(
                        isLocationPermissionGranted = isLocationPermissionGranted,
                        isPhotosPermissionGranted = isPhotosPermissionGranted,
                        isNotificationsPermissionGranted = isNotificationsPermissionGranted,
                        isLocalNetworkPermissionGranted = isLocalNetworkPermissionGranted,
                        isBluetoothPermissionGranted = isBluetoothPermissionGranted,
                        onRequestPermissions = onRequestPermissions,
                    )
                }

                is RequestWifiCredentials -> WifiInputView(
                    onWifiCredentialsInput = state.onWifiCredentialsInput,
                    onSuggestWifiName = state.onSuggestWifiName,
                    onSuggestWifiCredentials = state.onSuggestWifiCredentials,
                    onDismiss = state.onDismiss,
                )

                is ConnectWifi -> StartView(
                    isHardWifiTimeout = state.isHardTimeout,
                    onCheckWifiDisabled = state.onCheckWifiDisabled,
                    onConnect = state.onConnect,
                    onChangeWifiDetails = state.onChangeWifiDetails,
                    onAdjustSettings = state.onAdjustSettings,
                    autoStartConnection = state.autoStartConnection,
                    isConnecting = state.isConnecting,
                    connectionStage = state.connectionStage,
                    connectionAttempt = state.connectionAttempt,
                    onCancelConnection = state.onCancelConnection,
                )

                GetPhotos -> SyncView()

                is States.SelectFolders -> SelectFoldersView(
                    folderInfo = state.folderInfo,
                    cameraStatus = state.cameraStatus,
                    onFoldersSelect = state.onFoldersSelect,
                )

                is DownloadPhotos -> DownloadingView(
                    currentPhoto = state.currentPhotoNum,
                    totalPhotos = state.totalPhotos,
                    photoDownloadInfo = state.downloadedPhotos,
                    downloadSpeed = state.downloadSpeed,
                    cameraStatus = state.cameraStatus,
                    onClose = state.onStopDownloading,
                )

                is ChangeSettings -> ChangeSettingsScreen(state)

                States.StoppingDownload -> StoppingView()
            }
        }
    }
}

@Composable
private fun HandleEvent(
    events: Event<Events>?,
    snackbarHostState: SnackbarHostState,
) {
    val context = LocalContext.current

    val event = events?.value
    LaunchedEffect(event) {
        if (event == null) return@LaunchedEffect

        when (event) {
            is SuccessfulDownload -> snackbarHostState.showSnackbar("Downloaded ${event.numDownloadedPhotos} photos.")
            NoNewPhotosToDownload -> snackbarHostState.showSnackbar("No new photos to download.")
            CannotDownloadPhotos -> Unit
            InvalidWifiInput -> Unit
            is ConfirmDeleteAllPhotos -> Unit
            is DownloadPhotosWithService -> downloadPhotos(context, event.photosToDownload)
            is ConnectWithService -> connectToWifiWithService(context, event.ssid, event.password, event.bssid)
            StopDownload -> stopDownload(context)
            is Events.ErrorDialog -> Unit
        }
    }

    when (event) {
        InvalidWifiInput -> Text(stringResource(R.string.error_invalid_wifi_input))
        CannotDownloadPhotos -> Text(stringResource(R.string.error_cannot_get_photos))
        is ConfirmDeleteAllPhotos -> AlertDialog(
            onDismissRequest = event.onDismiss,
            title = { Text("Are you sure you want to delete this?") },
            text = { Text("This action cannot be undone") },
            confirmButton = {
                TextButton(onClick = event.onConfirm) {
                    Text(
                        text = "Delete it".uppercase(),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = event.onDismiss) {
                    Text("Cancel".uppercase())
                }
            },
        )

        is Events.ErrorDialog -> AlertDialog(
            onDismissRequest = event.onDismiss,
            title = { Text("Error") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(getErrorMessage(event.error))
                    if (!event.details.isNullOrBlank()) {
                        Text(
                            text = event.details,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = event.onRetry) {
                    Text("Retry".uppercase())
                }
            },
            dismissButton = {
                TextButton(onClick = event.onDismiss) {
                    Text("Cancel".uppercase())
                }
            },
        )

        is SuccessfulDownload -> Unit
        NoNewPhotosToDownload -> Unit
        is DownloadPhotosWithService -> Unit
        is ConnectWithService -> Unit
        is StopDownload -> Unit
        null -> Unit
    }
}

@Composable
private fun getErrorMessage(error: DomainError): String {
    return when (error) {
        DomainError.CameraDisconnected -> "Camera connection lost. Please reconnect."
        DomainError.StorageFull -> "Storage full! Please free up space on your device."
        DomainError.NetworkError -> "Network error. Please check your connection."
        is DomainError.Unknown -> "An unexpected error occurred: ${error.message}"
    }
}

fun downloadPhotos(
    context: Context,
    photosToDownload: List<PhotoFile>,
) {
    val serviceIntent = Intent(context, PhotoDownloadService::class.java)
    // Avoid Binder TransactionTooLargeException when downloading hundreds or thousands of files;
    // the full list is already held in memory in DataTransferTool.pendingPhotosToDownload.
    if (photosToDownload.size <= MAX_INTENT_PHOTOS_EXTRA) {
        val photos = photosToDownload.map {
            PhotoFileItem(
                directory = it.directory,
                name = it.name,
            )
        }
        serviceIntent.putParcelableArrayListExtra(PHOTOS_LIST_EXTRA, ArrayList(photos))
    }
    serviceIntent.action = Actions.START.name

    ContextCompat.startForegroundService(context, serviceIntent)
}

fun connectToWifiWithService(
    context: Context,
    ssid: String,
    password: String,
    bssid: String?,
) {
    val serviceIntent = Intent(context, PhotoDownloadService::class.java)
    serviceIntent.putExtra(WIFI_DETAILS_EXTRA, WifiDetailsItem(ssid, password, bssid))
    serviceIntent.action = Actions.CONNECT.name

    ContextCompat.startForegroundService(context, serviceIntent)
}

fun stopDownload(context: Context) {
    val serviceIntent = Intent(context, PhotoDownloadService::class.java).apply {
        action = Actions.STOP.name
    }
    runCatching {
        ContextCompat.startForegroundService(context, serviceIntent)
    }
}
