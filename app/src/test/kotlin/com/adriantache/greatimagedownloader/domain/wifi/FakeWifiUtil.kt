package com.adriantache.greatimagedownloader.domain.wifi

class FakeWifiUtil : WifiUtil {
    var connectResult: Pair<Boolean, String?> = Pair(true, "BSSID")
    var isWifiDisabledValue = false
    var suggestNetworkResult = "SSID"
    var ensureBoundResult = true

    var connectCalledCount = 0
    var forceReconnectCalledCount = 0
    var cleanupCalledCount = 0
    var ensureBoundCalledCount = 0
    val connectedBssids = mutableListOf<String?>()
    var connectResultsQueue: ArrayDeque<Pair<Boolean, String?>> = ArrayDeque()

    override suspend fun connectToWifi(
        ssid: String,
        password: String,
        bssid: String?,
        forceReconnect: Boolean,
    ): Pair<Boolean, String?> {
        connectCalledCount++
        if (forceReconnect) forceReconnectCalledCount++
        connectedBssids.add(bssid)
        return connectResultsQueue.removeFirstOrNull() ?: connectResult
    }

    override val isWifiDisabled: Boolean
        get() = isWifiDisabledValue

    override suspend fun suggestNetwork(): String = suggestNetworkResult

    override fun ensureBound(): Boolean {
        ensureBoundCalledCount++
        return ensureBoundResult
    }

    override fun cleanup() {
        cleanupCalledCount++
    }
}
