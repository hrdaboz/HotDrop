package com.hotdrop.android.net

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

/**
 * Monitors Wi-Fi LAN, system Hotspot, LocalOnlyHotspot, Wi-Fi Direct Group Owner,
 * and Internet validation state in real time.
 */
class ConnectivityMonitor(private val context: Context) {

    enum class TransportMethod {
        HOTSPOT,
        WIFI_DIRECT,
        WIFI_LAN,
        INTERNET_ONLY,
        OFFLINE
    }

    data class NetworkState(
        val method: TransportMethod,
        val activeIp: String?,
        val wifiLanIp: String?,
        val hotspotIp: String?,
        val wifiDirectIp: String?,
        val hasWifiLan: Boolean,
        val hasHotspot: Boolean,
        val hasWifiDirect: Boolean,
        val hasInternet: Boolean,
        val hotspotSsid: String? = null,
        val hotspotPassphrase: String? = null,
        val isLocalHotspotOwned: Boolean = false,
        val isWifiDirectOwned: Boolean = false,
        val statusNote: String? = null
    ) {
        fun toCapabilityMap(): Map<String, Boolean> = linkedMapOf(
            "wifi" to hasWifiLan,
            "hotspot" to hasHotspot,
            "wifiDirect" to hasWifiDirect,
            "internet" to hasInternet
        )
    }

    interface Listener {
        fun onNetworkStateChanged(state: NetworkState)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val wifiManager =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val p2pManager =
        context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager

    private var p2pChannel: WifiP2pManager.Channel? = null
    private var localHotspotReservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var localHotspotSsid: String? = null
    private var localHotspotPassphrase: String? = null

    private var p2pSsid: String? = null
    private var p2pPassphrase: String? = null
    private var p2pActive: Boolean = false
    private var lastNote: String? = null

    @Volatile
    var currentState: NetworkState = inspectNow()
        private set

    private var listener: Listener? = null
    private var registeredCallback: ConnectivityManager.NetworkCallback? = null

    fun start(listener: Listener) {
        this.listener = listener
        registerNetworkCallback()
        refresh()
    }

    fun stop() {
        listener = null
        unregisterNetworkCallback()
        stopLocalHotspot()
        stopWifiDirectGroup()
    }

    fun refresh(): NetworkState {
        val next = inspectNow()
        currentState = next
        mainHandler.post { listener?.onNetworkStateChanged(next) }
        return next
    }

    fun hasNearbyWifiPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= 33) {
            context.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    @SuppressLint("MissingPermission")
    fun startLocalHotspot(onError: (String) -> Unit) {
        if (!hasNearbyWifiPermission()) {
            onError("PERMISSION_REQUIRED")
            return
        }
        stopWifiDirectGroup()
        if (localHotspotReservation != null) {
            refresh()
            return
        }
        lastNote = null
        try {
            wifiManager.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                    localHotspotReservation = reservation
                    val (ssid, pass) = extractHotspotCredentials(reservation)
                    localHotspotSsid = ssid
                    localHotspotPassphrase = pass
                    lastNote = null
                    // Interface address appears shortly after callback fires
                    mainHandler.postDelayed({ refresh() }, 350L)
                    mainHandler.postDelayed({ refresh() }, 1000L)
                }

                override fun onStopped() {
                    localHotspotReservation = null
                    localHotspotSsid = null
                    localHotspotPassphrase = null
                    refresh()
                }

                override fun onFailed(reason: Int) {
                    localHotspotReservation = null
                    localHotspotSsid = null
                    localHotspotPassphrase = null
                    lastNote = "HOTSPOT_BUSY_$reason"
                    refresh()
                    onError(lastNote!!)
                }
            }, mainHandler)
        } catch (e: SecurityException) {
            onError("PERMISSION_REQUIRED")
        } catch (e: Exception) {
            onError(e.message ?: "HOTSPOT_FAILED")
        }
    }

    fun stopLocalHotspot() {
        try {
            localHotspotReservation?.close()
        } catch (_: Exception) {
        }
        localHotspotReservation = null
        localHotspotSsid = null
        localHotspotPassphrase = null
        refresh()
    }

    @SuppressLint("MissingPermission")
    fun startWifiDirectGroup(onError: (String) -> Unit) {
        if (!hasNearbyWifiPermission()) {
            onError("PERMISSION_REQUIRED")
            return
        }
        val mgr = p2pManager ?: run {
            onError("WIFI_DIRECT_UNSUPPORTED")
            return
        }
        stopLocalHotspot()
        if (p2pChannel == null) {
            p2pChannel = mgr.initialize(context, Looper.getMainLooper(), null)
        }
        val channel = p2pChannel ?: run {
            onError("WIFI_DIRECT_INIT_FAILED")
            return
        }
        try {
            mgr.createGroup(channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    p2pActive = true
                    mainHandler.postDelayed({ queryP2pGroupInfo(mgr, channel) }, 400L)
                    mainHandler.postDelayed({ queryP2pGroupInfo(mgr, channel) }, 1200L)
                }

                override fun onFailure(reason: Int) {
                    // Group may already exist; try reading current group info
                    mgr.requestGroupInfo(channel) { group ->
                        if (group != null && group.isGroupOwner) {
                            applyP2pGroup(group)
                        } else {
                            p2pActive = false
                            lastNote = "WIFI_DIRECT_ERR_$reason"
                            refresh()
                            onError(lastNote!!)
                        }
                    }
                }
            })
        } catch (_: SecurityException) {
            onError("PERMISSION_REQUIRED")
        }
    }

    @SuppressLint("MissingPermission")
    private fun queryP2pGroupInfo(mgr: WifiP2pManager, channel: WifiP2pManager.Channel) {
        try {
            mgr.requestGroupInfo(channel) { group ->
                if (group != null) {
                    applyP2pGroup(group)
                } else {
                    refresh()
                }
            }
        } catch (_: Exception) {
            refresh()
        }
    }

    private fun applyP2pGroup(group: WifiP2pGroup) {
        p2pActive = true
        p2pSsid = group.networkName
        p2pPassphrase = group.passphrase
        lastNote = null
        refresh()
    }

    fun stopWifiDirectGroup() {
        val mgr = p2pManager
        val channel = p2pChannel
        if (mgr != null && channel != null && p2pActive) {
            try {
                mgr.removeGroup(channel, null)
            } catch (_: Exception) {
            }
        }
        p2pActive = false
        p2pSsid = null
        p2pPassphrase = null
        refresh()
    }

    @Suppress("DEPRECATION")
    private fun extractHotspotCredentials(
        reservation: WifiManager.LocalOnlyHotspotReservation
    ): Pair<String?, String?> {
        return if (Build.VERSION.SDK_INT >= 30) {
            val cfg = reservation.softApConfiguration
            val ssid = cfg.ssid
            val pass = cfg.passphrase
            Pair(ssid, pass)
        } else {
            val cfg = reservation.wifiConfiguration
            Pair(cfg?.SSID, cfg?.preSharedKey)
        }
    }

    fun inspectNow(): NetworkState {
        var wifiLanIp: String? = null
        var hotspotIp: String? = null
        var wifiDirectIp: String? = null

        try {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback) continue
                val name = ni.name.lowercase()
                for (addr in Collections.list(ni.inetAddresses)) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        when {
                            name.startsWith("p2p") -> {
                                if (wifiDirectIp == null) wifiDirectIp = ip
                            }
                            name.startsWith("ap") ||
                                name.startsWith("swlan") ||
                                name.startsWith("softap") ||
                                name == "wlan1" ||
                                name == "wlan2" ||
                                ip.startsWith("192.168.43.") -> {
                                if (hotspotIp == null) hotspotIp = ip
                            }
                            name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("en") -> {
                                if (wifiLanIp == null) wifiLanIp = ip
                            }
                            !name.startsWith("rmnet") && !name.startsWith("ccmni") && !name.startsWith("tun") -> {
                                if (wifiLanIp == null && isPrivateLanIp(ip)) wifiLanIp = ip
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }

        val hasInternet = checkInternetValidated()
        val hasHotspot = hotspotIp != null || localHotspotReservation != null
        val effectiveHotspotIp = hotspotIp ?: if (localHotspotReservation != null) "192.168.43.1" else null
        val hasWifiDirect = wifiDirectIp != null || p2pActive
        val effectiveDirectIp = wifiDirectIp ?: if (p2pActive) "192.168.49.1" else null
        val hasWifiLan = wifiLanIp != null

        val method: TransportMethod
        val activeIp: String?
        val activeSsid: String?
        val activePass: String?
        when {
            localHotspotReservation != null || hotspotIp != null -> {
                method = TransportMethod.HOTSPOT
                activeIp = effectiveHotspotIp
                activeSsid = localHotspotSsid
                activePass = localHotspotPassphrase
            }
            p2pActive || wifiDirectIp != null -> {
                method = TransportMethod.WIFI_DIRECT
                activeIp = effectiveDirectIp
                activeSsid = p2pSsid
                activePass = p2pPassphrase
            }
            wifiLanIp != null -> {
                method = TransportMethod.WIFI_LAN
                activeIp = wifiLanIp
                activeSsid = null
                activePass = null
            }
            hasInternet -> {
                method = TransportMethod.INTERNET_ONLY
                activeIp = "127.0.0.1"
                activeSsid = null
                activePass = null
            }
            else -> {
                method = TransportMethod.OFFLINE
                activeIp = null
                activeSsid = null
                activePass = null
            }
        }

        return NetworkState(
            method = method,
            activeIp = activeIp,
            wifiLanIp = wifiLanIp,
            hotspotIp = effectiveHotspotIp,
            wifiDirectIp = effectiveDirectIp,
            hasWifiLan = hasWifiLan,
            hasHotspot = hasHotspot,
            hasWifiDirect = hasWifiDirect,
            hasInternet = hasInternet,
            hotspotSsid = activeSsid,
            hotspotPassphrase = activePass,
            isLocalHotspotOwned = localHotspotReservation != null,
            isWifiDirectOwned = p2pActive,
            statusNote = lastNote
        )
    }

    private fun checkInternetValidated(): Boolean {
        return try {
            val network = connectivityManager.activeNetwork ?: return false
            val caps = connectivityManager.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Exception) {
            false
        }
    }

    private fun isPrivateLanIp(ip: String): Boolean {
        return ip.startsWith("192.168.") || ip.startsWith("10.") ||
            Regex("^172\\.(1[6-9]|2\\d|3[0-1])\\.").containsMatchIn(ip)
    }

    private fun registerNetworkCallback() {
        unregisterNetworkCallback()
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                refresh()
            }

            override fun onLost(network: Network) {
                refresh()
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                refresh()
            }
        }
        registeredCallback = cb
        try {
            connectivityManager.registerNetworkCallback(req, cb)
        } catch (_: Exception) {
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = registeredCallback ?: return
        registeredCallback = null
        try {
            connectivityManager.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }
}
