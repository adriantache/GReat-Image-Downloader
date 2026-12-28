@file:SuppressLint("MissingPermission")
// All permissions required by this class (ACCESS_FINE_LOCATION, NEARBY_WIFI_DEVICES, CHANGE_WIFI_STATE)
// are handled at the UI layer (in the use case) before any of these functions are called.

package com.adriantache.greatimagedownloader.platform.wifi

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.ConnectivityManager.NetworkCallback
import android.net.MacAddress
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.adriantache.greatimagedownloader.domain.wifi.WifiUtil
import com.adriantache.greatimagedownloader.logging.AppLogger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.seconds

class WifiUtilImpl(
    private val context: Context,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : WifiUtil {
    private val wifiManager by lazy { context.getSystemService(Context.WIFI_SERVICE) as WifiManager }
    private val connectivityManager by lazy { context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager }

    private val connectMutex = Mutex()
    private val callbackLock = Any()

    @Volatile
    private var networkCallback: NetworkCallback? = null

    @Volatile
    private var connectedCameraNetwork: android.net.Network? = null

    @Volatile
    private var targetCameraSsid: String? = null

    @Volatile
    private var latestBssid: String? = null

    override val isWifiDisabled: Boolean
        get() = !wifiManager.isWifiEnabled

    override suspend fun connectToWifi(
        ssid: String,
        password: String,
        bssid: String?, // The new, optional BSSID for the "fast path"
        forceReconnect: Boolean,
    ): Pair<Boolean, String?> = connectMutex.withLock { // Returns success status and the new BSSID if found
        val cleanSsid = ssid.removeSurrounding("\"")
        targetCameraSsid = cleanSsid

        if (!forceReconnect && isAlreadyConnected(cleanSsid)) {
            val resolvedBssid = findBssidFromScanResults(cleanSsid)
                ?: latestBssid
                ?: bssid?.takeIf { isValidBssid(it) }
            AppLogger.d("WifiUtilImpl", "Already connected to $cleanSsid (hasBssid=${resolvedBssid != null})")
            return@withLock Pair(true, resolvedBssid)
        }

        cleanup(clearTargetSsid = false)

        // Trigger an active scan immediately so Android's WifiNetworkFactory has fresh scan results
        // even when the device screen is off (when OS periodic scans are paused).
        @Suppress("DEPRECATION")
        runCatching { wifiManager.startScan() }

        val effectiveBssid = bssid?.takeIf { isValidBssid(it) }
            ?: findBssidFromScanResults(cleanSsid)
            ?: latestBssid?.takeIf { isValidBssid(it) }

        if (effectiveBssid != null) {
            latestBssid = effectiveBssid
        }

        withTimeoutOrNull(15.seconds) { // Overall 15 second timeout
            val scanScope = CoroutineScope(dispatcher)
            val periodicScanJob = scanScope.launch {
                // Keep feeding scan results to WifiNetworkFactory while waiting for the camera AP to boot when screen is off
                delay(4.seconds)
                if (isActive) {
                    @Suppress("DEPRECATION")
                    runCatching { wifiManager.startScan() }
                }
                delay(5.seconds)
                if (isActive) {
                    @Suppress("DEPRECATION")
                    runCatching { wifiManager.startScan() }
                }
            }

            try {
                suspendCancellableCoroutine { continuation ->
                    val specifierBuilder = WifiNetworkSpecifier.Builder()
                        .setSsid(cleanSsid)
                        .setWpa2Passphrase(password)

                    // If we have a BSSID, add it to the specifier for a faster connection
                    // and to bypass the interactive system dialog when the screen is off.
                    if (isValidBssid(effectiveBssid)) {
                        runCatching { specifierBuilder.setBssid(MacAddress.fromString(effectiveBssid!!)) }
                    }

                    val request = NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                        .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .setNetworkSpecifier(specifierBuilder.build())
                        .build()

                    val callback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        object : NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                            override fun onAvailable(network: android.net.Network) {
                                if (networkCallback !== this) return
                                handleOnAvailable(network, null, cleanSsid, effectiveBssid, continuation)
                            }

                            override fun onCapabilitiesChanged(
                                network: android.net.Network,
                                networkCapabilities: NetworkCapabilities,
                            ) {
                                if (networkCallback !== this) return
                                handleOnAvailable(network, networkCapabilities, cleanSsid, effectiveBssid, continuation)
                            }

                            override fun onLost(network: android.net.Network) {
                                if (networkCallback !== this) return
                                handleOnLost(network)
                            }

                            override fun onUnavailable() {
                                if (networkCallback !== this) return
                                handleOnUnavailable(continuation)
                            }
                        }
                    } else {
                        object : NetworkCallback() {
                            override fun onAvailable(network: android.net.Network) {
                                if (networkCallback !== this) return
                                handleOnAvailable(network, null, cleanSsid, effectiveBssid, continuation)
                            }

                            override fun onCapabilitiesChanged(
                                network: android.net.Network,
                                networkCapabilities: NetworkCapabilities,
                            ) {
                                if (networkCallback !== this) return
                                handleOnAvailable(network, networkCapabilities, cleanSsid, effectiveBssid, continuation)
                            }

                            override fun onLost(network: android.net.Network) {
                                if (networkCallback !== this) return
                                handleOnLost(network)
                            }

                            override fun onUnavailable() {
                                if (networkCallback !== this) return
                                handleOnUnavailable(continuation)
                            }
                        }
                    }

                    synchronized(callbackLock) {
                        networkCallback = callback
                    }

                    continuation.invokeOnCancellation {
                        cleanupCallbackIfCurrent(callback)
                    }

                    connectivityManager.requestNetwork(request, callback, 15_000)
                }
            } finally {
                periodicScanJob.cancel()
            }
        } ?: run {
            AppLogger.w("WifiUtilImpl", "connectToWifi timed out after 15s (hasBssid=${effectiveBssid != null})")
            Pair(false, null) // Timeout case
        }
    }

    private fun handleOnAvailable(
        network: android.net.Network,
        callbackCapabilities: NetworkCapabilities?,
        ssid: String,
        fallbackBssid: String?,
        continuation: kotlinx.coroutines.CancellableContinuation<Pair<Boolean, String?>>,
    ) {
        connectedCameraNetwork = network
        connectivityManager.bindProcessToNetwork(network)

        // Prefer capabilities delivered directly to onCapabilitiesChanged (which carry unredacted location info)
        val capabilities = callbackCapabilities ?: connectivityManager.getNetworkCapabilities(network)
        val wifiInfo = capabilities?.transportInfo as? WifiInfo
        val newBssid = wifiInfo?.bssid?.takeIf { isValidBssid(it) }
            ?: findBssidFromScanResults(ssid)
            ?: latestBssid?.takeIf { isValidBssid(it) }
            ?: fallbackBssid?.takeIf { isValidBssid(it) }

        if (newBssid != null) {
            latestBssid = newBssid
        }

        AppLogger.d("WifiUtilImpl", "handleOnAvailable: network=$network, hasBssid=${newBssid != null}")
        if (continuation.isActive) {
            continuation.resume(Pair(true, newBssid))
        }
    }

    private fun handleOnLost(network: android.net.Network) {
        AppLogger.w("WifiUtilImpl", "Wi-Fi network lost: $network (wasCameraNet=${connectedCameraNetwork == network})")
        if (connectedCameraNetwork == network) {
            connectedCameraNetwork = null
        }
        if (connectivityManager.boundNetworkForProcess == network) {
            connectivityManager.bindProcessToNetwork(null)
        }
    }

    private fun handleOnUnavailable(
        continuation: kotlinx.coroutines.CancellableContinuation<Pair<Boolean, String?>>,
    ) {
        AppLogger.w("WifiUtilImpl", "Wi-Fi network unavailable")
        if (continuation.isActive) {
            continuation.resume(Pair(false, null))
        }
    }

    @Suppress("DEPRECATION")
    private fun isAlreadyConnected(targetSsid: String): Boolean {
        val cleanTargetSsid = targetSsid.removeSurrounding("\"")
        val cameraNet = connectedCameraNetwork
        if (cameraNet != null && cameraNet in connectivityManager.allNetworks) {
            val caps = connectivityManager.getNetworkCapabilities(cameraNet)
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                connectivityManager.bindProcessToNetwork(cameraNet)
                return true
            }
        }

        val candidateNetworks = buildList {
            connectivityManager.boundNetworkForProcess?.let { add(it) }
            connectivityManager.activeNetwork?.let { add(it) }
            addAll(connectivityManager.allNetworks)
        }.distinct()

        for (network in candidateNetworks) {
            val capabilities = connectivityManager.getNetworkCapabilities(network) ?: continue
            if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue

            val wifiInfo = capabilities.transportInfo as? WifiInfo
            val currentSsid = wifiInfo?.ssid?.removeSurrounding("\"")
            if (currentSsid == cleanTargetSsid) {
                connectedCameraNetwork = network
                connectivityManager.bindProcessToNetwork(network)
                return true
            }
        }
        return false
    }

    private fun findBssidFromScanResults(targetSsid: String): String? {
        val cleanTarget = targetSsid.removeSurrounding("\"")
        val results = runCatching { wifiManager.scanResults.orEmpty() }.getOrDefault(emptyList())
        return results
            .filter { extractSsid(it).equals(cleanTarget, ignoreCase = true) && isValidBssid(it.BSSID) }
            .maxByOrNull { it.level }
            ?.BSSID
    }

    private fun isValidBssid(bssid: String?): Boolean {
        return !bssid.isNullOrBlank() && bssid != "02:00:00:00:00:00"
    }

    override fun ensureBound(): Boolean {
        val cameraNet = connectedCameraNetwork
        if (cameraNet != null) {
            val caps = connectivityManager.getNetworkCapabilities(cameraNet)
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                if (connectivityManager.boundNetworkForProcess != cameraNet) {
                    connectivityManager.bindProcessToNetwork(cameraNet)
                }
                return true
            } else {
                connectedCameraNetwork = null
            }
        }

        val currentBound = connectivityManager.boundNetworkForProcess
        if (currentBound != null) {
            val caps = connectivityManager.getNetworkCapabilities(currentBound)
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                // If we had a target camera SSID, make sure the bound network is not a home internet Wi-Fi
                if (targetCameraSsid == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    return true
                }
            }
        }

        // If we are actively targeting a camera SSID and connectedCameraNetwork was lost,
        // only bind to a Wi-Fi network that matches the camera SSID or is a local-only (unvalidated) Wi-Fi network.
        val expectedSsid = targetCameraSsid
        val wifiNetwork = connectivityManager.allNetworks.firstOrNull { network ->
            val caps = connectivityManager.getNetworkCapabilities(network) ?: return@firstOrNull false
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return@firstOrNull false
            if (expectedSsid == null) return@firstOrNull true

            val wifiInfo = caps.transportInfo as? WifiInfo
            val ssid = wifiInfo?.ssid?.removeSurrounding("\"")
            val isKnownSsid = !ssid.isNullOrBlank() && ssid != "<unknown ssid>"
            if (isKnownSsid) {
                ssid == expectedSsid
            } else {
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }
        }

        if (wifiNetwork != null) {
            connectivityManager.bindProcessToNetwork(wifiNetwork)
            return true
        }
        return false
    }

    override fun cleanup() {
        cleanup(clearTargetSsid = true)
    }

    private fun cleanupCallbackIfCurrent(callback: NetworkCallback) {
        val shouldUnregister = synchronized(callbackLock) {
            if (networkCallback === callback) {
                networkCallback = null
                connectedCameraNetwork = null
                true
            } else {
                false
            }
        }
        if (shouldUnregister) {
            runCatching { connectivityManager.unregisterNetworkCallback(callback) }
            connectivityManager.bindProcessToNetwork(null)
        }
    }

    private fun cleanup(clearTargetSsid: Boolean) {
        val previousCallback = synchronized(callbackLock) {
            val cb = networkCallback
            networkCallback = null
            connectedCameraNetwork = null
            if (clearTargetSsid) {
                targetCameraSsid = null
            }
            cb
        }
        previousCallback?.let {
            runCatching { connectivityManager.unregisterNetworkCallback(it) }
        }

        connectivityManager.bindProcessToNetwork(null)
    }

    override suspend fun suggestNetwork(): String = withContext(dispatcher) {
        try {
            scanNetworks()
                .firstOrNull { isLikelyRicohCamera(it) }
                ?.let { extractSsid(it) }
                ?: "ERROR"
        } catch (e: Exception) {
            e.printStackTrace()
            "ERROR"
        }
    }

    private fun isLikelyRicohCamera(scanResult: ScanResult): Boolean {
        val ssid = extractSsid(scanResult) ?: return false
        return when {
            ssid.startsWith("RICOH", ignoreCase = true) -> true
            ssid.startsWith("GR", ignoreCase = true) -> true
            ssid.startsWith("PENTAX", ignoreCase = true) -> true
            ssid.contains("ricoh", ignoreCase = true) -> true
            ssid.contains("pentax", ignoreCase = true) -> true
            else -> false
        }
    }

    private fun scanNetworks(): Flow<ScanResult> = callbackFlow {
        val wifiManager = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: Context, intent: android.content.Intent) {
                if (intent.action == WifiManager.SCAN_RESULTS_AVAILABLE_ACTION) {
                    wifiManager.scanResults
                        .sortedByDescending { it.level }
                        .forEach { trySend(it) }
                    channel.close()
                }
            }
        }

        ContextCompat.registerReceiver(
            context,
            receiver,
            android.content.IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION),
            ContextCompat.RECEIVER_EXPORTED,
        )

        @Suppress("DEPRECATION")
        if (!wifiManager.startScan()) {
            // If Android throttles active scans, fall back to cached scan results
            val cachedResults = wifiManager.scanResults.orEmpty().sortedByDescending { it.level }
            if (cachedResults.isNotEmpty()) {
                cachedResults.forEach { trySend(it) }
                channel.close()
            } else {
                channel.close(RuntimeException("WiFi scan failed"))
            }
        }

        awaitClose {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: IllegalArgumentException) {
                /* Ignore */
            }
        }
    }

    private fun extractSsid(scanResult: ScanResult): String? {
        val rawSsid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            scanResult.wifiSsid?.toString()
        } else {
            @Suppress("DEPRECATION")
            scanResult.SSID
        }
        return rawSsid?.removeSurrounding("\"")
    }
}
