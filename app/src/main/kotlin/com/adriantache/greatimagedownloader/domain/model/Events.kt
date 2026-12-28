package com.adriantache.greatimagedownloader.domain.model

import com.adriantache.greatimagedownloader.domain.data.model.PhotoFile

sealed interface Events {
    data object InvalidWifiInput : Events

    data object CannotDownloadPhotos : Events

    data object NoNewPhotosToDownload : Events

    data class SuccessfulDownload(val numDownloadedPhotos: Int) : Events

    data class ConfirmDeleteAllPhotos(
        val onConfirm: () -> Unit,
        val onDismiss: () -> Unit,
    ) : Events

    data class DownloadPhotosWithService(
        val photosToDownload: List<PhotoFile>,
    ) : Events

    data class ConnectWithService(
        val ssid: String,
        val password: String,
        val bssid: String?,
    ) : Events

    data object StopDownload : Events

    data class ErrorDialog(
        val error: DomainError,
        val details: String? = null,
        val onRetry: () -> Unit,
        val onDismiss: () -> Unit,
    ) : Events
}
