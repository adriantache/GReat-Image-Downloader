package com.adriantache.greatimagedownloader.data

import android.util.Log

import com.adriantache.greatimagedownloader.data.api.RicohApi
import com.adriantache.greatimagedownloader.data.api.error.CameraException
import com.adriantache.greatimagedownloader.data.mapper.mapDomainError
import com.adriantache.greatimagedownloader.data.mapper.toDomainException
import com.adriantache.greatimagedownloader.data.storage.FilesStorage
import com.adriantache.greatimagedownloader.data.storage.PreferencesStorage
import com.adriantache.greatimagedownloader.data.storage.WifiStorage
import com.adriantache.greatimagedownloader.domain.data.Repository
import com.adriantache.greatimagedownloader.domain.data.model.PhotoDownloadInfo
import com.adriantache.greatimagedownloader.domain.data.model.PhotoFile
import com.adriantache.greatimagedownloader.domain.data.model.WifiDetails
import com.adriantache.greatimagedownloader.domain.model.CameraStatus
import com.adriantache.greatimagedownloader.domain.model.Settings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.SocketTimeoutException

class RepositoryImpl(
    private val wifiStorage: WifiStorage,
    private val filesStorage: FilesStorage,
    private val preferencesStorage: PreferencesStorage,
    private val ricohApi: RicohApi,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : Repository {
    @Volatile
    private var cachedSettings: Settings? = null

    override fun getWifiDetails(): Result<WifiDetails> {
        val ssidResult = wifiStorage.getWifiSsid()
        val passwordResult = wifiStorage.getWifiPassword()
        val bssidResult = wifiStorage.getWifiBssid()

        return if (ssidResult.isSuccess && passwordResult.isSuccess && bssidResult.isSuccess) {
            Result.success(
                WifiDetails(
                    ssid = ssidResult.getOrNull(),
                    password = passwordResult.getOrNull(),
                    bssid = bssidResult.getOrNull(),
                )
            )
        } else {
            // Pick the first failure if any.
            val failure = ssidResult.exceptionOrNull()
                ?: passwordResult.exceptionOrNull()
                ?: bssidResult.exceptionOrNull()
                ?: Exception("Unknown WifiStorage error")

            Result.failure(failure.toDomainException())
        }
    }

    override fun saveWifiDetails(wifiDetails: WifiDetails): Result<Unit> {
        return wifiStorage.saveWifiSsid(requireNotNull(wifiDetails.ssid))
            .onSuccess { wifiStorage.saveWifiPassword(requireNotNull(wifiDetails.password)) }
            .onSuccess { wifiStorage.saveWifiBssid(wifiDetails.bssid) }
            .mapDomainError()
    }

    override fun getSavedPhotos(): Result<List<PhotoDownloadInfo>> =
        filesStorage.getSavedPhotos().mapDomainError()

    override fun getSavedMovies(): Result<List<String>> =
        filesStorage.getSavedMovies().mapDomainError()

    override fun deleteMedia(uri: String): Result<Unit> =
        filesStorage.deleteMedia(uri).mapDomainError()

    override suspend fun deleteAll(): Result<Unit> = withContext(ioDispatcher) {
        filesStorage.deleteAll().mapDomainError()
    }


    override suspend fun pingCamera(): Result<Unit> = withContext(ioDispatcher) {
        try {
            val response = ricohApi.ping()
            if (response.isSuccessful) {
                Result.success(Unit)
            } else {
                val exception = CameraException.Unknown(response.errorBody()?.string())
                Result.failure(exception.toDomainException())
            }
        } catch (e: Exception) {
            val exception = when (e) {
                is SocketTimeoutException -> CameraException.CameraDisconnected
                is IOException -> CameraException.NetworkError(e)
                else -> CameraException.Unknown(e.message)
            }
            Result.failure(exception.toDomainException())
        }
    }

    override suspend fun getCameraStatus(): Result<CameraStatus> = withContext(ioDispatcher) {
        try {
            val response = ricohApi.getConfig()
            if (response.isSuccessful) {
                val body = response.body()
                val activeStorage = body?.storages?.firstOrNull { it.available == true }?.name
                Result.success(
                    CameraStatus(
                        model = body?.model,
                        firmware = body?.firmware,
                        batteryLevel = body?.battery?.toInt(),
                        isHot = body?.hot == true,
                        macAddress = body?.macAddress?.takeIf { it.isNotBlank() && it != "02:00:00:00:00:00" },
                        activeStorage = activeStorage,
                    )
                )
            } else {
                val exception = CameraException.Unknown(response.errorBody()?.string())
                Result.failure(exception.toDomainException())
            }
        } catch (e: Exception) {
            val exception = when (e) {
                is SocketTimeoutException -> CameraException.CameraDisconnected
                is IOException -> CameraException.NetworkError(e)
                else -> CameraException.Unknown(e.message)
            }
            Result.failure(exception.toDomainException())
        }
    }

    override suspend fun getCameraPhotoList(): Result<List<PhotoFile>> {
        return withContext(ioDispatcher) {
            var lastException: Exception? = null
            val maxAttempts = 3

            for (attempt in 1..maxAttempts) {
                try {
                    val response = ricohApi.getPhotos()

                    if (response.isSuccessful) {
                        val photoFile = response.body()?.dirs?.flatMap { it.toPhotoInfoList() }.orEmpty()
                            .sortedWith(compareBy({ it.directory }, { it.name }))
                        // If the camera was just turned on, its HTTP server may respond with an empty dirs list
                        // while the SD card is still being mounted/indexed. Retry briefly before returning empty.
                        if (photoFile.isNotEmpty() || attempt == maxAttempts) {
                            return@withContext Result.success(photoFile)
                        }
                    } else if (attempt == maxAttempts) {
                        val exception = CameraException.Unknown(response.errorBody()?.string())
                        return@withContext Result.failure(exception.toDomainException())
                    }
                } catch (e: Exception) {
                    lastException = e
                    if (e is SocketTimeoutException || e !is IOException || attempt == maxAttempts) {
                        break
                    }
                }

                delay(300L * attempt)
            }

            val exception = when (val e = lastException) {
                is SocketTimeoutException -> CameraException.CameraDisconnected
                is IOException -> CameraException.NetworkError(e)
                else -> CameraException.Unknown(e?.message)
            }
            val causeDetail = lastException?.let { e ->
                val name = e::class.simpleName ?: "Exception"
                val msg = e.message?.takeIf { it.isNotBlank() }
                if (msg != null) "getPhotos: $name: $msg" else "getPhotos: $name"
            }
            Result.failure(exception.toDomainException(details = causeDetail))
        }
    }

    override fun downloadMediaToStorage(photo: PhotoFile): Flow<Result<PhotoDownloadInfo>> {
        return flow {
            try {
                val settings = cachedSettings ?: preferencesStorage.getSettings().getOrNull()?.also {
                    cachedSettings = it
                }
                val useFastPreview = settings?.fastPreviewDownload == true
                val requestedSize = if (useFastPreview && !photo.isVideoFile) "view" else null

                Log.d("RepositoryImpl", "downloadMediaToStorage: Requesting ${photo.directory}/${photo.name} (size: $requestedSize)")
                val imageResponse = ricohApi.getPhoto(
                    directory = photo.directory,
                    file = photo.name,
                    size = requestedSize,
                )
                Log.d("RepositoryImpl", "downloadMediaToStorage: Received response header for ${photo.name}")

                filesStorage.savePhoto(
                    responseBody = imageResponse,
                    file = photo,
                ).collect { result ->
                    emit(result.mapDomainError())
                }
            } catch (e: Exception) {
                Log.e("RepositoryImpl", "downloadMediaToStorage: Exception while downloading ${photo.name}: ${e.message}", e)
                val exception = when (e) {
                    is SocketTimeoutException -> CameraException.CameraDisconnected
                    is IOException -> CameraException.NetworkError(e)
                    else -> CameraException.Unknown(e.message)
                }
                val name = e::class.simpleName ?: "Exception"
                val msg = e.message?.takeIf { it.isNotBlank() }
                val causeDetail = if (msg != null) "getPhoto: $name: $msg" else "getPhoto: $name"
                emit(Result.failure(exception.toDomainException(details = causeDetail)))
            }
        }.flowOn(ioDispatcher)
    }

    override suspend fun shutDownCamera(): Result<Unit> = withContext(ioDispatcher) {
        try {
            ricohApi.finish()
            Result.success(Unit)
        } catch (e: Exception) {
            val exception = when (e) {
                is SocketTimeoutException -> CameraException.CameraDisconnected
                is IOException -> CameraException.NetworkError(e)
                else -> CameraException.Unknown(e.message)
            }
            Result.failure(exception.toDomainException())
        }
    }

    override suspend fun saveLatestDownloadedPhotos(photos: List<PhotoFile>): Result<Unit> = withContext(ioDispatcher) {
        preferencesStorage.saveLatestDownloadedPhotos(photos).mapDomainError()
    }

    override suspend fun getLatestDownloadedPhotos(): Result<List<PhotoFile>> = withContext(ioDispatcher) {
        preferencesStorage.getLatestDownloadedPhotos().mapDomainError()
    }

    override suspend fun saveSettings(settings: Settings): Result<Unit> = withContext(ioDispatcher) {
        preferencesStorage.saveSettings(settings)
            .onSuccess { cachedSettings = settings }
            .mapDomainError()
    }

    override suspend fun getSettings(): Result<Settings> = withContext(ioDispatcher) {
        preferencesStorage.getSettings()
            .onSuccess { cachedSettings = it }
            .mapDomainError()
    }
}
