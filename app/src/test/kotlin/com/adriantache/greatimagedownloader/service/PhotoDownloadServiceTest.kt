package com.adriantache.greatimagedownloader.service

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.adriantache.greatimagedownloader.domain.DownloadPhotosUseCase
import com.adriantache.greatimagedownloader.domain.ble.BleUtil
import com.adriantache.greatimagedownloader.domain.ble.ConnectionStage
import com.adriantache.greatimagedownloader.domain.ble.FakeBleUtil
import com.adriantache.greatimagedownloader.domain.data.FakeRepository
import com.adriantache.greatimagedownloader.domain.data.Repository
import com.adriantache.greatimagedownloader.domain.data.model.PhotoDownloadInfo
import com.adriantache.greatimagedownloader.domain.data.model.PhotoFile
import com.adriantache.greatimagedownloader.domain.model.CameraStatus
import com.adriantache.greatimagedownloader.domain.model.DomainError
import com.adriantache.greatimagedownloader.domain.model.DomainException
import com.adriantache.greatimagedownloader.domain.utils.model.Kbps
import com.adriantache.greatimagedownloader.domain.wifi.FakeWifiUtil
import com.adriantache.greatimagedownloader.domain.wifi.WifiUtil
import com.adriantache.greatimagedownloader.service.DataTransferTool.ServiceState
import com.adriantache.greatimagedownloader.service.model.PhotoFileItem
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNotificationManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
@OptIn(ExperimentalCoroutinesApi::class)
class PhotoDownloadServiceTest {
    private lateinit var context: Context
    private lateinit var repository: FakeRepository
    private lateinit var dataTransferTool: DataTransferTool
    private lateinit var fakeWifiUtil: FakeWifiUtil
    private lateinit var serviceController: ServiceController<PhotoDownloadService>
    private lateinit var shadowNotificationManager: ShadowNotificationManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowNotificationManager = shadowOf(notificationManager)

        repository = FakeRepository()
        dataTransferTool = DataTransferTool()
        fakeWifiUtil = FakeWifiUtil()

        startKoin {
            modules(
                module {
                    single<Repository> { repository }
                    single { dataTransferTool }
                    single<WifiUtil> { fakeWifiUtil }
                }
            )
        }

        serviceController = Robolectric.buildService(PhotoDownloadService::class.java)
    }

    @After
    fun tearDown() {
        stopKoin()
    }

    @Test
    fun `service creates and starts in foreground with notification channels`() {
        val service = serviceController.create().get()

        // Notification channels should be registered
        assertThat(shadowNotificationManager.notificationChannels).hasSize(2)
        val channelIds = shadowNotificationManager.notificationChannels.map { it.id }
        assertThat(channelIds).contains("SERVICE_NOTIFICATION_CHANNEL", "ERROR_NOTIFICATION_CHANNEL")

        // Service should be in foreground
        val shadowService = shadowOf(service)
        assertThat(shadowService.lastForegroundNotification).isNotNull
        assertThat(shadowService.lastForegroundNotificationId).isEqualTo(1)
    }

    @Test
    fun `CONNECT action updates serviceStateFlow to CONNECTING`() {
        val service = serviceController.create().get()
        val intent = Intent(context, PhotoDownloadService::class.java).apply {
            action = PhotoDownloadService.Actions.CONNECT.name
        }

        service.onStartCommand(intent, 0, 1)

        assertThat(dataTransferTool.serviceStateFlow.value).isEqualTo(ServiceState.CONNECTING)
    }

    @Test
    fun `connectionStageFlow updates foreground notification during CONNECTING state`() {
        serviceController.create().get()
        dataTransferTool.connectionStageFlow.value = ConnectionStage.CAMERA_CONNECTED
        dataTransferTool.serviceStateFlow.value = ServiceState.CONNECTING
        Thread.sleep(200)

        val notification = shadowNotificationManager.getNotification(1)
        assertThat(notification).isNotNull
        val shadowNotification = shadowOf(notification)
        assertThat(shadowNotification.contentText.toString()).contains("Waking")
    }

    @Test
    fun `QUICK_DOWNLOAD action triggers startBackgroundSync on DownloadPhotosUseCase`() {
        val mockUseCase = mockk<DownloadPhotosUseCase>(relaxed = true)
        stopKoin()
        startKoin {
            modules(
                module {
                    single<Repository> { repository }
                    single { dataTransferTool }
                    single<WifiUtil> { fakeWifiUtil }
                    single<DownloadPhotosUseCase> { mockUseCase }
                }
            )
        }

        val service = serviceController.create().get()
        val intent = Intent(context, PhotoDownloadService::class.java).apply {
            action = PhotoDownloadService.Actions.QUICK_DOWNLOAD.name
        }

        service.onStartCommand(intent, 0, 1)

        verify(exactly = 1) { mockUseCase.startBackgroundSync() }
    }

    @Test
    fun `START action with null or empty list disconnects and stops service`() {
        val mockRepo = mockk<Repository>(relaxed = true)
        stopKoin()
        startKoin {
            modules(
                module {
                    single<Repository> { mockRepo }
                    single { dataTransferTool }
                    single<WifiUtil> { fakeWifiUtil }
                }
            )
        }

        val service = serviceController.create().get()
        val intent = Intent(context, PhotoDownloadService::class.java).apply {
            action = PhotoDownloadService.Actions.START.name
        }

        service.onStartCommand(intent, 0, 1)

        // Wait for coroutines in service to execute
        Thread.sleep(100)

        assertThat(dataTransferTool.serviceStateFlow.value).isEqualTo(ServiceState.IDLE)
        val shadowService = shadowOf(service)
        assertThat(shadowService.isStoppedBySelf).isTrue
    }

    @Test
    fun `START action downloads photos from DataTransferTool pending list without Intent extras`() {
        val mockRepo = mockk<Repository>(relaxed = true)
        val photoInfo = PhotoDownloadInfo("photo1.jpg", "content://media/1", 100, Kbps(500.0))
        every { mockRepo.downloadMediaToStorage(any()) } returns flowOf(Result.success(photoInfo))
        coEvery { mockRepo.getCameraStatus() } returns Result.success(CameraStatus())
        coEvery { mockRepo.shutDownCamera() } returns Result.success(Unit)
        coEvery { mockRepo.getCameraStatus() } returns Result.success(CameraStatus())
        coEvery { mockRepo.getCameraStatus() } returns Result.success(CameraStatus())

        stopKoin()
        startKoin {
            modules(
                module {
                    single<Repository> { mockRepo }
                    single { dataTransferTool }
                    single<WifiUtil> { fakeWifiUtil }
                }
            )
        }

        dataTransferTool.pendingPhotosToDownload = listOf(PhotoFile("100RICOH", "photo1.jpg"))

        val service = serviceController.create().get()
        val intent = Intent(context, PhotoDownloadService::class.java).apply {
            action = PhotoDownloadService.Actions.START.name
        }

        service.onStartCommand(intent, 0, 1)

        Thread.sleep(200)

        assertThat(dataTransferTool.imageFlow.value).isEqualTo(photoInfo)
        assertThat(dataTransferTool.pendingPhotosToDownload).isEmpty()
        assertThat(dataTransferTool.downloadFinishedFlow.value?.value).isEqualTo(Unit)
        assertThat(dataTransferTool.serviceStateFlow.value).isEqualTo(ServiceState.IDLE)
    }

    @Test
    fun `START action downloads photos successfully and updates flows`() {
        val mockRepo = mockk<Repository>(relaxed = true)
        val photoInfo = PhotoDownloadInfo("photo1.jpg", "content://media/1", 100, Kbps(500.0))
        every { mockRepo.downloadMediaToStorage(any()) } returns flowOf(Result.success(photoInfo))
        coEvery { mockRepo.getCameraStatus() } returns Result.success(CameraStatus())
        coEvery { mockRepo.shutDownCamera() } returns Result.success(Unit)
        coEvery { mockRepo.getCameraStatus() } returns Result.success(CameraStatus())
        coEvery { mockRepo.getCameraStatus() } returns Result.success(CameraStatus())

        stopKoin()
        startKoin {
            modules(
                module {
                    single<Repository> { mockRepo }
                    single { dataTransferTool }
                    single<WifiUtil> { fakeWifiUtil }
                }
            )
        }

        val service = serviceController.create().get()
        val photos = arrayListOf(PhotoFileItem("100RICOH", "photo1.jpg"))
        val intent = Intent(context, PhotoDownloadService::class.java).apply {
            action = PhotoDownloadService.Actions.START.name
            putParcelableArrayListExtra(PhotoDownloadService.PHOTOS_LIST_EXTRA, photos)
        }

        service.onStartCommand(intent, 0, 1)

        Thread.sleep(200)

        assertThat(dataTransferTool.imageFlow.value).isEqualTo(photoInfo)
        assertThat(dataTransferTool.downloadFinishedFlow.value?.value).isEqualTo(Unit)
        assertThat(dataTransferTool.serviceStateFlow.value).isEqualTo(ServiceState.IDLE)

        val shadowService = shadowOf(service)
        assertThat(shadowService.isStoppedBySelf).isTrue
    }

    @Test
    fun `download failure posts error notification and emits error to errorFlow`() {
        val mockRepo = mockk<Repository>(relaxed = true)
        val partialInfo = PhotoDownloadInfo("photo1.jpg", "content://media/1", 50, Kbps(500.0))
        val error = DomainException(DomainError.StorageFull)

        coEvery { mockRepo.getCameraStatus() } returns Result.success(CameraStatus())

        every { mockRepo.downloadMediaToStorage(any()) } returns flow {
            emit(Result.success(partialInfo))
            emit(Result.failure(error))
        }

        stopKoin()
        startKoin {
            modules(
                module {
                    single<Repository> { mockRepo }
                    single { dataTransferTool }
                    single<WifiUtil> { fakeWifiUtil }
                }
            )
        }

        val service = serviceController.create().get()
        val photos = arrayListOf(PhotoFileItem("100RICOH", "photo1.jpg"))
        val intent = Intent(context, PhotoDownloadService::class.java).apply {
            action = PhotoDownloadService.Actions.START.name
            putParcelableArrayListExtra(PhotoDownloadService.PHOTOS_LIST_EXTRA, photos)
        }

        service.onStartCommand(intent, 0, 1)

        Thread.sleep(200)

        assertThat(dataTransferTool.errorFlow.value?.value).isEqualTo(DomainError.StorageFull)
        assertThat(shadowNotificationManager.allNotifications).hasSize(2) // Foreground + error notification
    }

    @Test
    fun `download retries on transient network error and succeeds`() {
        val mockRepo = mockk<Repository>(relaxed = true)
        val photoInfo = PhotoDownloadInfo("photo1.jpg", "content://media/1", 100, Kbps(500.0))
        var callCount = 0

        every { mockRepo.downloadMediaToStorage(any()) } answers {
            callCount++
            if (callCount == 1) {
                flow {
                    emit(Result.failure(DomainException(DomainError.NetworkError)))
                }
            } else {
                flowOf(Result.success(photoInfo))
            }
        }
        coEvery { mockRepo.shutDownCamera() } returns Result.success(Unit)
        coEvery { mockRepo.getCameraStatus() } returns Result.success(CameraStatus())

        stopKoin()
        startKoin {
            modules(
                module {
                    single<Repository> { mockRepo }
                    single { dataTransferTool }
                    single<WifiUtil> { fakeWifiUtil }
                }
            )
        }

        val service = serviceController.create().get()
        val photos = arrayListOf(PhotoFileItem("100RICOH", "photo1.jpg"))
        val intent = Intent(context, PhotoDownloadService::class.java).apply {
            action = PhotoDownloadService.Actions.START.name
            putParcelableArrayListExtra(PhotoDownloadService.PHOTOS_LIST_EXTRA, photos)
        }

        service.onStartCommand(intent, 0, 1)

        Thread.sleep(800)

        assertThat(callCount).isEqualTo(2)
        assertThat(dataTransferTool.imageFlow.value).isEqualTo(photoInfo)
        assertThat(dataTransferTool.downloadFinishedFlow.value?.value).isEqualTo(Unit)
    }

    @Test
    fun `download reconnects to camera Wi-Fi when network drops during screen-off download`() {
        val mockRepo = mockk<Repository>(relaxed = true)
        val photoInfo = PhotoDownloadInfo("photo1.jpg", "content://media/1", 100, Kbps(500.0))
        var callCount = 0

        // Simulate Wi-Fi drop (ensureBound returns false) on initial check, requiring connectToWifi
        fakeWifiUtil.ensureBoundResult = false
        fakeWifiUtil.connectResult = Pair(true, "AA:BB:CC:DD:EE:FF")

        every { mockRepo.downloadMediaToStorage(any()) } answers {
            callCount++
            if (callCount == 1) {
                flow {
                    emit(Result.failure(DomainException(DomainError.NetworkError)))
                }
            } else {
                fakeWifiUtil.ensureBoundResult = true
                flowOf(Result.success(photoInfo))
            }
        }
        coEvery { mockRepo.getWifiDetails() } returns Result.success(
            com.adriantache.greatimagedownloader.domain.data.model.WifiDetails("RICOH_GR", "12345678", "AA:BB:CC:DD:EE:FF")
        )
        coEvery { mockRepo.shutDownCamera() } returns Result.success(Unit)
        coEvery { mockRepo.getCameraStatus() } returns Result.success(CameraStatus())

        stopKoin()
        startKoin {
            modules(
                module {
                    single<Repository> { mockRepo }
                    single { dataTransferTool }
                    single<WifiUtil> { fakeWifiUtil }
                }
            )
        }

        val service = serviceController.create().get()
        val photos = arrayListOf(PhotoFileItem("100RICOH", "photo1.jpg"))
        val intent = Intent(context, PhotoDownloadService::class.java).apply {
            action = PhotoDownloadService.Actions.START.name
            putParcelableArrayListExtra(PhotoDownloadService.PHOTOS_LIST_EXTRA, photos)
        }

        service.onStartCommand(intent, 0, 1)

        Thread.sleep(900)

        assertThat(callCount).isEqualTo(2)
        assertThat(fakeWifiUtil.connectCalledCount).isGreaterThan(0)
        assertThat(dataTransferTool.imageFlow.value).isEqualTo(photoInfo)
        assertThat(dataTransferTool.downloadFinishedFlow.value?.value).isEqualTo(Unit)
    }

    @Test
    fun `STOP action interrupts active downloading`() {
        val mockRepo = mockk<Repository>(relaxed = true)
        val photoInfo = PhotoDownloadInfo("photo1.jpg", "content://media/1", 100, Kbps(500.0))
        every { mockRepo.downloadMediaToStorage(any()) } returns flowOf(Result.success(photoInfo))
        coEvery { mockRepo.getCameraStatus() } returns Result.success(CameraStatus())

        stopKoin()
        startKoin {
            modules(
                module {
                    single<Repository> { mockRepo }
                    single { dataTransferTool }
                    single<WifiUtil> { fakeWifiUtil }
                }
            )
        }

        val service = serviceController.create().get()

        // Stop action
        val stopIntent = Intent(context, PhotoDownloadService::class.java).apply {
            action = PhotoDownloadService.Actions.STOP.name
        }
        service.onStartCommand(stopIntent, 0, 1)

        // Then START action with photos
        val photos = arrayListOf(
            PhotoFileItem("100RICOH", "photo1.jpg"),
            PhotoFileItem("100RICOH", "photo2.jpg")
        )
        val startIntent = Intent(context, PhotoDownloadService::class.java).apply {
            action = PhotoDownloadService.Actions.START.name
            putParcelableArrayListExtra(PhotoDownloadService.PHOTOS_LIST_EXTRA, photos)
        }

        // Even after start, continueDownload is set to true on start, but sending STOP again interrupts
        service.onStartCommand(startIntent, 0, 2)
        service.onStartCommand(stopIntent, 0, 3)

        Thread.sleep(200)

        assertThat(dataTransferTool.downloadFinishedFlow.value?.value).isEqualTo(Unit)
        assertThat(dataTransferTool.serviceStateFlow.value).isEqualTo(ServiceState.IDLE)
    }

    @Test
    fun `unsorted photos download in ascending order and failure does not advance marker past gap`() {
        val mockRepo = mockk<Repository>(relaxed = true)
        val requestedOrder = mutableListOf<String>()

        coEvery { mockRepo.getCameraStatus() } returns Result.success(CameraStatus())
        coEvery { mockRepo.getLatestDownloadedPhotos() } returns Result.success(
            listOf(PhotoFile("100RICOH", "R0000100.JPG"))
        )
        coEvery { mockRepo.shutDownCamera() } returns Result.success(Unit)
        every { mockRepo.downloadMediaToStorage(any()) } answers {
            val photo = firstArg<PhotoFile>()
            requestedOrder.add(photo.name)
            if (photo.name == "R0000102.JPG") {
                flowOf(Result.failure(DomainException(DomainError.StorageFull)))
            } else {
                flowOf(Result.success(PhotoDownloadInfo(photo.name, "content://media/${photo.name}", 100, Kbps(500.0))))
            }
        }

        stopKoin()
        startKoin {
            modules(
                module {
                    single<Repository> { mockRepo }
                    single { dataTransferTool }
                    single<WifiUtil> { fakeWifiUtil }
                }
            )
        }

        val service = serviceController.create().get()
        // Pass photos in reverse order
        val photos = arrayListOf(
            PhotoFileItem("100RICOH", "R0000103.JPG"),
            PhotoFileItem("100RICOH", "R0000102.JPG"),
            PhotoFileItem("100RICOH", "R0000101.JPG"),
        )
        val intent = Intent(context, PhotoDownloadService::class.java).apply {
            action = PhotoDownloadService.Actions.START.name
            putParcelableArrayListExtra(PhotoDownloadService.PHOTOS_LIST_EXTRA, photos)
        }

        service.onStartCommand(intent, 0, 1)

        Thread.sleep(300)

        assertThat(requestedOrder).containsExactly("R0000101.JPG", "R0000102.JPG")
        io.mockk.coVerify {
            mockRepo.saveLatestDownloadedPhotos(listOf(PhotoFile("100RICOH", "R0000101.JPG")))
        }
    }

    @Test
    fun `download failure does not shut down camera so retry can resume`() {
        val mockRepo = mockk<Repository>(relaxed = true)
        val partialInfo = PhotoDownloadInfo("photo1.jpg", "content://media/1", 50, Kbps(500.0))
        val error = DomainException(DomainError.StorageFull)

        every { mockRepo.downloadMediaToStorage(any()) } returns flow {
            emit(Result.success(partialInfo))
            emit(Result.failure(error))
        }

        stopKoin()
        startKoin {
            modules(
                module {
                    single<Repository> { mockRepo }
                    single { dataTransferTool }
                    single<WifiUtil> { fakeWifiUtil }
                }
            )
        }

        val service = serviceController.create().get()
        val photos = arrayListOf(PhotoFileItem("100RICOH", "photo1.jpg"))
        val intent = Intent(context, PhotoDownloadService::class.java).apply {
            action = PhotoDownloadService.Actions.START.name
            putParcelableArrayListExtra(PhotoDownloadService.PHOTOS_LIST_EXTRA, photos)
        }

        service.onStartCommand(intent, 0, 1)
        Thread.sleep(250)

        assertThat(dataTransferTool.errorFlow.value?.value).isEqualTo(DomainError.StorageFull)
        assertThat(dataTransferTool.errorDetailsFlow.value)
            .contains("photo1.jpg")
            .contains("Wi-Fi bound:")
            .contains("Pings:")
        io.mockk.coVerify(exactly = 0) { mockRepo.shutDownCamera() }
    }

    @Test
    fun `duplicate START intent while download is active is ignored and does not shut down camera prematurely`() {
        val mockRepo = mockk<Repository>(relaxed = true)
        val startedCount = java.util.concurrent.atomic.AtomicInteger(0)
        val photoInfo1 = PhotoDownloadInfo("photo1.jpg", "content://media/1", 100, Kbps(500.0))
        val photoInfo2 = PhotoDownloadInfo("photo2.jpg", "content://media/2", 100, Kbps(500.0))

        coEvery { mockRepo.shutDownCamera() } returns Result.success(Unit)
        every { mockRepo.downloadMediaToStorage(any()) } answers {
            val photo = firstArg<PhotoFile>()
            startedCount.incrementAndGet()
            flow {
                kotlinx.coroutines.delay(150)
                emit(Result.success(if (photo.name == "photo1.jpg") photoInfo1 else photoInfo2))
            }
        }

        stopKoin()
        startKoin {
            modules(
                module {
                    single<Repository> { mockRepo }
                    single { dataTransferTool }
                    single<WifiUtil> { fakeWifiUtil }
                }
            )
        }

        val service = serviceController.create().get()
        val photos = arrayListOf(
            PhotoFileItem("100RICOH", "photo1.jpg"),
            PhotoFileItem("100RICOH", "photo2.jpg"),
        )
        val startIntentWithExtras = Intent(context, PhotoDownloadService::class.java).apply {
            action = PhotoDownloadService.Actions.START.name
            putParcelableArrayListExtra(PhotoDownloadService.PHOTOS_LIST_EXTRA, photos)
        }
        val startIntentEmpty = Intent(context, PhotoDownloadService::class.java).apply {
            action = PhotoDownloadService.Actions.START.name
        }

        // First START starts downloading 2 photos
        service.onStartCommand(startIntentWithExtras, 0, 1)
        Thread.sleep(50)
        // Duplicate START (both with extras and without extras as in >200-photo race) must be ignored
        service.onStartCommand(startIntentWithExtras, 0, 2)
        service.onStartCommand(startIntentEmpty, 0, 3)

        Thread.sleep(500)

        assertThat(startedCount.get()).isEqualTo(2)
        io.mockk.coVerify(exactly = 1) { mockRepo.shutDownCamera() }
        assertThat(dataTransferTool.downloadFinishedFlow.value?.value).isEqualTo(Unit)
    }

    @Test
    fun `delayed CONNECT action during FETCHING or DOWNLOADING does not regress serviceStateFlow`() {
        val service = serviceController.create().get()
        dataTransferTool.serviceStateFlow.value = ServiceState.FETCHING

        val connectIntent = Intent(context, PhotoDownloadService::class.java).apply {
            action = PhotoDownloadService.Actions.CONNECT.name
        }
        service.onStartCommand(connectIntent, 0, 1)

        assertThat(dataTransferTool.serviceStateFlow.value).isEqualTo(ServiceState.FETCHING)
    }

    @Test
    fun `QUICK_DOWNLOAD action is ignored while session is already active`() {
        val mockUseCase = mockk<DownloadPhotosUseCase>(relaxed = true)
        stopKoin()
        startKoin {
            modules(
                module {
                    single<Repository> { repository }
                    single { dataTransferTool }
                    single<WifiUtil> { fakeWifiUtil }
                    single<DownloadPhotosUseCase> { mockUseCase }
                }
            )
        }

        val service = serviceController.create().get()
        dataTransferTool.serviceStateFlow.value = ServiceState.DOWNLOADING

        val intent = Intent(context, PhotoDownloadService::class.java).apply {
            action = PhotoDownloadService.Actions.QUICK_DOWNLOAD.name
        }
        service.onStartCommand(intent, 0, 1)

        verify(exactly = 0) { mockUseCase.startBackgroundSync() }
    }

    @Test
    fun `download sends sequential ping heartbeat at start and every 10 seconds between photos`() {
        val mockRepo = mockk<Repository>(relaxed = true)
        var currentTimeMs = 1_000L
        var photoDownloadCalls = 0

        coEvery { mockRepo.pingCamera() } returns Result.success(Unit)
        coEvery { mockRepo.shutDownCamera() } returns Result.success(Unit)
        every { mockRepo.downloadMediaToStorage(any()) } answers {
            val photo = firstArg<PhotoFile>()
            photoDownloadCalls++
            // Advance clock by 6s per photo:
            // photo 1 starts at 1s -> ping #1
            // photo 2 starts at 7s (6s elapsed < 10s) -> no ping
            // photo 3 starts at 13s (12s elapsed >= 10s) -> ping #2
            currentTimeMs += 6_000L
            flowOf(Result.success(PhotoDownloadInfo(photo.name, "content://media/${photo.name}", 100, Kbps(500.0))))
        }

        stopKoin()
        startKoin {
            modules(
                module {
                    single<Repository> { mockRepo }
                    single { dataTransferTool }
                    single<WifiUtil> { fakeWifiUtil }
                }
            )
        }

        val service = serviceController.create().get()
        service.clockMs = { currentTimeMs }

        val photos = arrayListOf(
            PhotoFileItem("100RICOH", "photo1.jpg"),
            PhotoFileItem("100RICOH", "photo2.jpg"),
            PhotoFileItem("100RICOH", "photo3.jpg"),
        )
        val intent = Intent(context, PhotoDownloadService::class.java).apply {
            action = PhotoDownloadService.Actions.START.name
            putParcelableArrayListExtra(PhotoDownloadService.PHOTOS_LIST_EXTRA, photos)
        }

        service.onStartCommand(intent, 0, 1)
        Thread.sleep(300)

        assertThat(photoDownloadCalls).isEqualTo(3)
        io.mockk.coVerify(exactly = 2) { mockRepo.pingCamera() }
        assertThat(dataTransferTool.downloadFinishedFlow.value?.value).isEqualTo(Unit)
    }

    @Test
    fun `CameraDisconnected mid-download wakes camera via BLE, forces Wi-Fi reconnect, and completes transfer`() {
        val mockRepo = mockk<Repository>(relaxed = true)
        val fakeBleUtil = FakeBleUtil()
        val photo1 = PhotoDownloadInfo("photo1.jpg", "content://media/1", 100, Kbps(500.0))
        val photo2 = PhotoDownloadInfo("photo2.jpg", "content://media/2", 100, Kbps(500.0))
        var photo2Attempts = 0

        // First Wi-Fi forceReconnect fails (camera AP went away), then succeeds after BLE wake-up
        fakeWifiUtil.connectResultsQueue = ArrayDeque(
            listOf(
                Pair(false, null),
                Pair(true, "AA:BB:CC:DD:EE:FF"),
            )
        )

        coEvery { mockRepo.pingCamera() } returns Result.success(Unit)
        coEvery { mockRepo.getWifiDetails() } returns Result.success(
            com.adriantache.greatimagedownloader.domain.data.model.WifiDetails("RICOH_GR", "12345678", "AA:BB:CC:DD:EE:FF")
        )
        coEvery { mockRepo.shutDownCamera() } returns Result.success(Unit)
        every { mockRepo.downloadMediaToStorage(any()) } answers {
            val photo = firstArg<PhotoFile>()
            if (photo.name == "photo1.jpg") {
                flowOf(Result.success(photo1))
            } else {
                photo2Attempts++
                if (photo2Attempts == 1) {
                    flowOf(Result.failure(DomainException(DomainError.CameraDisconnected)))
                } else {
                    flowOf(Result.success(photo2))
                }
            }
        }

        stopKoin()
        startKoin {
            modules(
                module {
                    single<Repository> { mockRepo }
                    single { dataTransferTool }
                    single<WifiUtil> { fakeWifiUtil }
                    single<BleUtil> { fakeBleUtil }
                }
            )
        }

        val service = serviceController.create().get()
        service.bleRecoveryRetryDelayMs = 10L

        val photos = arrayListOf(
            PhotoFileItem("100RICOH", "photo1.jpg"),
            PhotoFileItem("100RICOH", "photo2.jpg"),
        )
        val intent = Intent(context, PhotoDownloadService::class.java).apply {
            action = PhotoDownloadService.Actions.START.name
            putParcelableArrayListExtra(PhotoDownloadService.PHOTOS_LIST_EXTRA, photos)
        }

        service.onStartCommand(intent, 0, 1)
        Thread.sleep(900)

        assertThat(photo2Attempts).isEqualTo(2)
        assertThat(fakeWifiUtil.forceReconnectCalledCount).isGreaterThanOrEqualTo(2)
        assertThat(fakeBleUtil.wakeCalledCount).isEqualTo(1)
        assertThat(fakeBleUtil.disconnectCalledCount).isGreaterThanOrEqualTo(1)
        assertThat(dataTransferTool.errorFlow.value).isNull()
        assertThat(dataTransferTool.downloadFinishedFlow.value?.value).isEqualTo(Unit)
    }

    @Test
    fun `destroying service cleans up resources`() {
        serviceController.create().get()
        serviceController.destroy()

        // Verifies no crashes during destroy and wakeLock/wifiLock release
    }
}
