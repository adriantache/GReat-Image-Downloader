package com.adriantache.greatimagedownloader.data.mapper

import com.adriantache.greatimagedownloader.data.api.error.CameraException
import com.adriantache.greatimagedownloader.data.storage.error.FilesStorageException
import com.adriantache.greatimagedownloader.data.storage.error.PreferencesStorageException
import com.adriantache.greatimagedownloader.data.storage.error.WifiStorageException
import com.adriantache.greatimagedownloader.domain.model.DomainError
import com.adriantache.greatimagedownloader.domain.model.DomainException

fun Throwable.toDomainException(details: String? = null): DomainException {
    if (this is DomainException) return this

    val domainError = when (this) {
        is CameraException.CameraDisconnected -> DomainError.CameraDisconnected
        is CameraException.NetworkError -> DomainError.NetworkError
        is CameraException.Unknown -> DomainError.Unknown(message)
        is FilesStorageException.StorageFull -> DomainError.StorageFull
        is FilesStorageException.FileCreationError -> DomainError.NetworkError
        is FilesStorageException.NetworkError -> DomainError.NetworkError
        is FilesStorageException.Unknown -> DomainError.Unknown(cause.message)
        is WifiStorageException.Unknown -> DomainError.Unknown(cause.message)
        is PreferencesStorageException.SerializationError -> DomainError.Unknown("Serialization error: ${cause.message}")
        is PreferencesStorageException.Unknown -> DomainError.Unknown(cause.message)
        else -> DomainError.Unknown(message)
    }

    val resolvedDetails = details ?: when (this) {
        is CameraException.NetworkError -> formatThrowable(cause)
        is FilesStorageException.NetworkError -> "Stream IO: ${formatThrowable(cause)}"
        is FilesStorageException.FileCreationError -> "MediaStore file creation failed"
        is FilesStorageException.StorageFull -> "No space left on device"
        is FilesStorageException.Unknown -> formatThrowable(cause)
        is WifiStorageException.Unknown -> formatThrowable(cause)
        is PreferencesStorageException.SerializationError -> formatThrowable(cause)
        is PreferencesStorageException.Unknown -> formatThrowable(cause)
        is CameraException.Unknown -> message
        is CameraException.CameraDisconnected -> "SocketTimeoutException"
        else -> formatThrowable(this)
    }

    return DomainException(domainError, resolvedDetails)
}

private fun formatThrowable(t: Throwable): String {
    val name = t::class.simpleName ?: "Exception"
    val msg = t.message?.takeIf { it.isNotBlank() }
    return if (msg != null) "$name: $msg" else name
}

/**
 * Maps the failure exception from a [Result] to a [DomainException].
 */
fun <T> Result<T>.mapDomainError(): Result<T> = fold(
    onSuccess = { Result.success(it) },
    onFailure = { Result.failure(it.toDomainException()) }
)
