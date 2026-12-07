package com.hotdrop.android

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.hotdrop.android.core.HostTransferCoordinator
import com.hotdrop.android.core.HotDropSessionEngine
import com.hotdrop.android.core.HttpProtocolUtils
import com.hotdrop.android.net.ConnectivityMonitor
import com.hotdrop.android.service.HotDropService
import com.hotdrop.android.ui.QrBitmapRenderer
import com.hotdrop.android.ui.TransferPulseView
import java.util.Locale
import java.util.concurrent.Executors

/**
 * HotDrop Android UI:
 * - Initial Connection Home Screen (NO Send/Receive buttons): QR code, URL, Copy/Share/Reconnect,
 *   connectivity switcher (Wi-Fi LAN / Hotspot / Wi-Fi Direct / Internet Relay), connected devices.
 * - Dynamic Receiving Screen (Scenario 1): auto-triggered when a peer enters `send` or sends `transfer_offer`,
 *   requiring explicit host Accept/Reject, showing animated pulse, speed/ETA, Pause/Resume/Cancel, Open/Share.
 * - Dynamic Sending Screen (Scenario 2): auto-triggered when a peer enters `receive`, with SAF multi-file
 *   and folder picker, thumbnails/icons, recipient chips, streaming HTTP/Relay send, speed/ETA, Pause/Resume/Cancel.
 */
class MainActivity : Activity(), HotDropService.StateObserver {

    companion object {
        private const val REQ_NOTIF_PERM = 1001
        private const val REQ_WIFI_PERM_HOTSPOT = 1002
        private const val REQ_WIFI_PERM_DIRECT = 1003
        private const val REQ_PICK_FILES = 2001
        private const val REQ_PICK_FOLDER = 2002
    }

    private enum class ScreenMode {
        HOME,
        RECEIVE,
        SEND
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private var hotDropService: HotDropService? = null
    private var isBound = false
    private var showWifiQr = false
    private var showRelayDrawer = false
    private var lastQrPayload: String? = null
    private var lastQrBitmap: Bitmap? = null

    private var currentScreen = ScreenMode.HOME
    private var manualScreenOverride: ScreenMode? = null
    private var lastKnownOfferCount = 0
    private var lastKnownPeerRoles = ""

    private val pickedFiles = ArrayList<HotDropService.PickedFile>()
    private val thumbCache = HashMap<String, Bitmap>()
    private var selectedSendTargetPeerId: String? = null

    // Shared header & status views
    private lateinit var btnBackQr: TextView
    private lateinit var badgeSessionStatus: TextView
    private lateinit var badgeTransportMethod: TextView
    private lateinit var txtInternetState: TextView

    // Screen containers
    private lateinit var screenHome: View
    private lateinit var screenReceive: View
    private lateinit var screenSend: View

    // Home views
    private lateinit var imgQrCode: ImageView
    private lateinit var btnToggleWifiQr: TextView
    private lateinit var txtSessionCode: TextView
    private lateinit var txtShareUrl: TextView
    private lateinit var btnCopyLink: Button
    private lateinit var btnShareLink: Button
    private lateinit var btnReconnect: Button
    private lateinit var btnModeLan: Button
    private lateinit var btnModeHotspot: Button
    private lateinit var btnModeDirect: Button
    private lateinit var btnModeRelay: Button
    private lateinit var panelRelayConfig: View
    private lateinit var inputRelayUrl: EditText
    private lateinit var btnRelayConnect: Button
    private lateinit var txtRelayStatus: TextView
    private lateinit var txtHotspotCreds: TextView
    private lateinit var txtConnectivityNote: TextView
    private lateinit var cardBatteryOpt: View
    private lateinit var btnBatteryOpt: Button
    private lateinit var txtDevicesCount: TextView
    private lateinit var txtDevicesEmpty: TextView
    private lateinit var containerDevicesList: LinearLayout

    // Receive views
    private lateinit var recvPulseView: TransferPulseView
    private lateinit var txtRecvWaiting: TextView
    private lateinit var containerIncomingTransfers: LinearLayout

    // Send views
    private lateinit var txtSendSub: TextView
    private lateinit var containerSendTargets: LinearLayout
    private lateinit var btnPickFiles: Button
    private lateinit var btnPickFolder: Button
    private lateinit var txtSendSummary: TextView
    private lateinit var containerPickedFiles: LinearLayout
    private lateinit var rowSendActions: View
    private lateinit var btnClearFiles: Button
    private lateinit var btnSendNow: Button
    private lateinit var containerOutgoingTransfers: LinearLayout

    private var latestSnapshot: HotDropService.UiSnapshot? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? HotDropService.LocalBinder ?: return
            val svc = binder.getService()
            hotDropService = svc
            isBound = true
            svc.addObserver(this@MainActivity)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            hotDropService = null
            isBound = false
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(HotDropApplication.wrapLocaleContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val lang = HotDropApplication.getSavedLanguage(this)
        window.decorView.layoutDirection =
            if (lang == "ar") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR

        setContentView(R.layout.activity_main)
        bindViews()
        setupListeners()
        requestNotificationPermissionIfNeeded()
        startAndBindHotDropService()
    }

    override fun onResume() {
        super.onResume()
        updateBatteryBanner()
    }

    override fun onDestroy() {
        ioExecutor.shutdownNow()
        if (isBound) {
            hotDropService?.removeObserver(this)
            unbindService(connection)
            isBound = false
        }
        super.onDestroy()
    }

    private fun bindViews() {
        btnBackQr = findViewById(R.id.btn_back_qr)
        badgeSessionStatus = findViewById(R.id.badge_session_status)
        badgeTransportMethod = findViewById(R.id.badge_transport_method)
        txtInternetState = findViewById(R.id.txt_internet_state)

        screenHome = findViewById(R.id.screen_home)
        screenReceive = findViewById(R.id.screen_receive)
        screenSend = findViewById(R.id.screen_send)

        imgQrCode = findViewById(R.id.img_qr_code)
        btnToggleWifiQr = findViewById(R.id.btn_toggle_wifi_qr)
        txtSessionCode = findViewById(R.id.txt_session_code)
        txtShareUrl = findViewById(R.id.txt_share_url)
        btnCopyLink = findViewById(R.id.btn_copy_link)
        btnShareLink = findViewById(R.id.btn_share_link)
        btnReconnect = findViewById(R.id.btn_reconnect)
        btnModeLan = findViewById(R.id.btn_mode_lan)
        btnModeHotspot = findViewById(R.id.btn_mode_hotspot)
        btnModeDirect = findViewById(R.id.btn_mode_direct)
        btnModeRelay = findViewById(R.id.btn_mode_relay)
        panelRelayConfig = findViewById(R.id.panel_relay_config)
        inputRelayUrl = findViewById(R.id.input_relay_url)
        btnRelayConnect = findViewById(R.id.btn_relay_connect)
        txtRelayStatus = findViewById(R.id.txt_relay_status)
        txtHotspotCreds = findViewById(R.id.txt_hotspot_credentials)
        txtConnectivityNote = findViewById(R.id.txt_connectivity_note)
        cardBatteryOpt = findViewById(R.id.card_battery_opt)
        btnBatteryOpt = findViewById(R.id.btn_battery_opt)
        txtDevicesCount = findViewById(R.id.txt_devices_count)
        txtDevicesEmpty = findViewById(R.id.txt_devices_empty)
        containerDevicesList = findViewById(R.id.container_devices_list)

        recvPulseView = findViewById(R.id.recv_pulse_view)
        txtRecvWaiting = findViewById(R.id.txt_recv_waiting)
        containerIncomingTransfers = findViewById(R.id.container_incoming_transfers)

        txtSendSub = findViewById(R.id.txt_send_sub)
        containerSendTargets = findViewById(R.id.container_send_targets)
        btnPickFiles = findViewById(R.id.btn_pick_files)
        btnPickFolder = findViewById(R.id.btn_pick_folder)
        txtSendSummary = findViewById(R.id.txt_send_summary)
        containerPickedFiles = findViewById(R.id.container_picked_files)
        rowSendActions = findViewById(R.id.row_send_actions)
        btnClearFiles = findViewById(R.id.btn_clear_files)
        btnSendNow = findViewById(R.id.btn_send_now)
        containerOutgoingTransfers = findViewById(R.id.container_outgoing_transfers)
    }

    private fun setupListeners() {
        btnBackQr.setOnClickListener {
            manualScreenOverride = ScreenMode.HOME
            setScreen(ScreenMode.HOME)
        }

        findViewById<TextView>(R.id.btn_lang_switch).setOnClickListener {
            val current = HotDropApplication.getSavedLanguage(this)
            val next = if (current == "ar") "en" else "ar"
            HotDropApplication.saveLanguage(this, next)
            hotDropService?.refreshLocalization()
            recreate()
        }

        findViewById<ImageButton>(R.id.btn_header_refresh).setOnClickListener {
            triggerRefresh()
        }

        btnReconnect.setOnClickListener {
            triggerRefresh()
        }

        btnCopyLink.setOnClickListener {
            val url = latestSnapshot?.joinUrl ?: return@setOnClickListener
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("HotDrop Link", url))
            btnCopyLink.text = getString(R.string.btn_copied)
            mainHandler.postDelayed({
                btnCopyLink.text = getString(R.string.btn_copy_link)
            }, 1600L)
        }

        btnShareLink.setOnClickListener {
            val url = latestSnapshot?.joinUrl ?: return@setOnClickListener
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, getString(R.string.app_name))
                putExtra(Intent.EXTRA_TEXT, url)
            }
            startActivity(Intent.createChooser(intent, getString(R.string.btn_share_link)))
        }

        btnToggleWifiQr.setOnClickListener {
            showWifiQr = !showWifiQr
            latestSnapshot?.let { renderSnapshot(it) }
        }

        btnModeLan.setOnClickListener {
            showWifiQr = false
            showRelayDrawer = false
            txtConnectivityNote.visibility = View.GONE
            hotDropService?.disconnectInternetRelay()
            hotDropService?.switchToLanMode()
        }

        btnModeHotspot.setOnClickListener {
            showRelayDrawer = false
            txtConnectivityNote.visibility = View.VISIBLE
            txtConnectivityNote.text = getString(R.string.hotspot_starting)
            val svc = hotDropService ?: return@setOnClickListener
            if (!svc.hasNearbyWifiPermission()) {
                requestNearbyPermission(REQ_WIFI_PERM_HOTSPOT)
                return@setOnClickListener
            }
            svc.startHotspotMode { err ->
                runOnUiThread {
                    if (err == "PERMISSION_REQUIRED") {
                        requestNearbyPermission(REQ_WIFI_PERM_HOTSPOT)
                    } else {
                        txtConnectivityNote.visibility = View.VISIBLE
                        txtConnectivityNote.text = getString(R.string.hotspot_error_busy)
                    }
                }
            }
        }

        btnModeDirect.setOnClickListener {
            showRelayDrawer = false
            txtConnectivityNote.visibility = View.VISIBLE
            txtConnectivityNote.text = getString(R.string.wifi_direct_starting)
            val svc = hotDropService ?: return@setOnClickListener
            if (!svc.hasNearbyWifiPermission()) {
                requestNearbyPermission(REQ_WIFI_PERM_DIRECT)
                return@setOnClickListener
            }
            svc.startWifiDirectMode { err ->
                runOnUiThread {
                    if (err == "PERMISSION_REQUIRED") {
                        requestNearbyPermission(REQ_WIFI_PERM_DIRECT)
                    } else {
                        txtConnectivityNote.visibility = View.VISIBLE
                        txtConnectivityNote.text = err
                    }
                }
            }
        }

        btnModeRelay.setOnClickListener {
            showRelayDrawer = !showRelayDrawer
            panelRelayConfig.visibility = if (showRelayDrawer) View.VISIBLE else View.GONE
        }

        btnRelayConnect.setOnClickListener {
            val svc = hotDropService ?: return@setOnClickListener
            val relay = latestSnapshot?.relay
            if (relay?.connected == true || relay?.connecting == true) {
                svc.disconnectInternetRelay()
            } else {
                val url = inputRelayUrl.text.toString().trim()
                if (url.isNotEmpty()) {
                    svc.connectInternetRelay(url)
                }
            }
        }

        btnBatteryOpt.setOnClickListener {
            try {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } catch (_: Exception) {
                }
            }
        }

        // Send Screen Actions (SAF multi-file + folder)
        btnPickFiles.setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            }
            startActivityForResult(intent, REQ_PICK_FILES)
        }

        btnPickFolder.setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            }
            startActivityForResult(intent, REQ_PICK_FOLDER)
        }

        btnClearFiles.setOnClickListener {
            pickedFiles.clear()
            renderPickedFiles()
        }

        btnSendNow.setOnClickListener {
            if (pickedFiles.isEmpty()) return@setOnClickListener
            hotDropService?.sendFilesToPeers(selectedSendTargetPeerId, ArrayList(pickedFiles))
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return

        when (requestCode) {
            REQ_PICK_FILES -> {
                val uris = ArrayList<Uri>()
                val clip = data.clipData
                if (clip != null) {
                    for (i in 0 until clip.itemCount) {
                        clip.getItemAt(i)?.uri?.let { uris.add(it) }
                    }
                } else {
                    data.data?.let { uris.add(it) }
                }
                ioExecutor.execute {
                    val added = uris.mapNotNull { uri ->
                        try {
                            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        } catch (_: Exception) {}
                        resolveUriMeta(uri)
                    }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        pickedFiles.addAll(added)
                        renderPickedFiles()
                    }
                }
            }

            REQ_PICK_FOLDER -> {
                val treeUri = data.data ?: return
                ioExecutor.execute {
                    try {
                        contentResolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    } catch (_: Exception) {}
                    val collected = ArrayList<HotDropService.PickedFile>()
                    collectTreeFiles(treeUri, DocumentsContract.getTreeDocumentId(treeUri), collected, 0)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        pickedFiles.addAll(collected)
                        renderPickedFiles()
                    }
                }
            }
        }
    }

    private fun resolveUriMeta(uri: Uri): HotDropService.PickedFile? {
        return try {
            var name = "file.bin"
            var size = 0L
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (nIdx >= 0 && !c.isNull(nIdx)) name = c.getString(nIdx)
                    if (sIdx >= 0 && !c.isNull(sIdx)) size = c.getLong(sIdx)
                }
            }
            val mime = contentResolver.getType(uri) ?: HttpProtocolUtils.guessMimeType(name).substringBefore(';')
            if (mime.startsWith("image/") && !thumbCache.containsKey(uri.toString())) {
                decodeThumb(uri)?.let { bmp ->
                    synchronized(thumbCache) { thumbCache[uri.toString()] = bmp }
                }
            }
            HotDropService.PickedFile(uri = uri, name = name, size = size, mimeType = mime)
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeThumb(uri: Uri): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            val maxDim = maxOf(opts.outWidth, opts.outHeight)
            var sample = 1
            while (maxDim / sample > 160) sample *= 2
            val decOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decOpts) }
        } catch (_: Exception) {
            null
        }
    }

    private fun collectTreeFiles(
        treeUri: Uri,
        parentDocId: String,
        out: MutableList<HotDropService.PickedFile>,
        depth: Int
    ) {
        if (depth > 5 || out.size >= 200) return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE
        )
        try {
            contentResolver.query(childrenUri, projection, null, null, null)?.use { c ->
                while (c.moveToNext() && out.size < 200) {
                    val docId = c.getString(0) ?: continue
                    val name = c.getString(1) ?: "file.bin"
                    val mime = c.getString(2) ?: "application/octet-stream"
                    val size = if (!c.isNull(3)) c.getLong(3) else 0L
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        collectTreeFiles(treeUri, docId, out, depth + 1)
                    } else {
                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                        out.add(HotDropService.PickedFile(docUri, name, size, mime))
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun triggerRefresh() {
        badgeSessionStatus.text = getString(R.string.status_reconnecting)
        txtConnectivityNote.visibility = View.GONE
        hotDropService?.refreshSessionAndNetwork(rotateSessionId = false)
    }

    private fun startAndBindHotDropService() {
        val intent = Intent(this, HotDropService::class.java).apply {
            action = HotDropService.ACTION_START
        }
        startForegroundService(intent)
        bindService(Intent(this, HotDropService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF_PERM)
            }
        }
    }

    private fun requestNearbyPermission(reqCode: Int) {
        val perm = if (Build.VERSION.SDK_INT >= 33) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
        requestPermissions(arrayOf(perm), reqCode)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            if (requestCode == REQ_WIFI_PERM_HOTSPOT || requestCode == REQ_WIFI_PERM_DIRECT) {
                txtConnectivityNote.visibility = View.VISIBLE
                txtConnectivityNote.text = getString(R.string.perm_nearby_rationale)
            }
            return
        }
        when (requestCode) {
            REQ_WIFI_PERM_HOTSPOT -> btnModeHotspot.performClick()
            REQ_WIFI_PERM_DIRECT -> btnModeDirect.performClick()
        }
    }

    override fun onUiStateChanged(state: HotDropService.UiSnapshot) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            latestSnapshot = state
            renderSnapshot(state)
        }
    }

    private fun renderSnapshot(state: HotDropService.UiSnapshot) {
        val net = state.network
        val relay = state.relay

        if (relay.connected) {
            badgeSessionStatus.text = getString(R.string.relay_connected)
            badgeSessionStatus.setTextColor(getColor(R.color.status_live_fg))
        } else if (state.serverRunning && net.activeIp != null) {
            badgeSessionStatus.text = getString(R.string.status_live)
            badgeSessionStatus.setTextColor(getColor(R.color.status_live_fg))
        } else if (state.serverRunning) {
            badgeSessionStatus.text = getString(R.string.status_offline)
            badgeSessionStatus.setTextColor(getColor(R.color.status_err_fg))
        } else {
            badgeSessionStatus.text = getString(R.string.status_starting)
            badgeSessionStatus.setTextColor(getColor(R.color.status_warn_fg))
        }

        badgeTransportMethod.text = when {
            relay.connected -> getString(R.string.mode_internet)
            net.method == ConnectivityMonitor.TransportMethod.HOTSPOT -> getString(R.string.mode_hotspot)
            net.method == ConnectivityMonitor.TransportMethod.WIFI_DIRECT -> getString(R.string.mode_wifi_direct)
            net.method == ConnectivityMonitor.TransportMethod.WIFI_LAN -> getString(R.string.mode_wifi_lan)
            net.method == ConnectivityMonitor.TransportMethod.INTERNET_ONLY -> getString(R.string.mode_internet)
            else -> getString(R.string.mode_offline)
        }

        txtInternetState.text = if (net.hasInternet) {
            getString(R.string.internet_available)
        } else {
            getString(R.string.internet_offline)
        }

        txtSessionCode.text = state.sessionId
        txtShareUrl.text = state.joinUrl

        styleModeButton(btnModeLan, !relay.connected && net.method == ConnectivityMonitor.TransportMethod.WIFI_LAN)
        styleModeButton(btnModeHotspot, !relay.connected && net.method == ConnectivityMonitor.TransportMethod.HOTSPOT)
        styleModeButton(btnModeDirect, !relay.connected && net.method == ConnectivityMonitor.TransportMethod.WIFI_DIRECT)
        styleModeButton(btnModeRelay, relay.connected || showRelayDrawer)

        if (relay.connected) {
            btnRelayConnect.text = getString(R.string.btn_relay_disconnect)
            txtRelayStatus.text = getString(R.string.relay_connected)
            txtRelayStatus.setTextColor(getColor(R.color.status_live_fg))
        } else if (relay.connecting) {
            btnRelayConnect.text = getString(R.string.btn_relay_disconnect)
            txtRelayStatus.text = getString(R.string.relay_connecting)
            txtRelayStatus.setTextColor(getColor(R.color.cobalt_primary))
        } else {
            btnRelayConnect.text = getString(R.string.btn_relay_connect)
            txtRelayStatus.text = if (!relay.error.isNullOrBlank()) {
                getString(R.string.relay_error, relay.error)
            } else ""
            txtRelayStatus.setTextColor(getColor(R.color.status_err_fg))
        }

        val ssid = net.hotspotSsid
        val pass = net.hotspotPassphrase
        if (!relay.connected && !ssid.isNullOrBlank() && !pass.isNullOrBlank()) {
            txtHotspotCreds.visibility = View.VISIBLE
            txtHotspotCreds.text = getString(R.string.hotspot_ssid_pass, ssid, pass)
            btnToggleWifiQr.visibility = View.VISIBLE
            btnToggleWifiQr.text = if (showWifiQr) {
                getString(R.string.hotspot_show_session_qr)
            } else {
                getString(R.string.hotspot_show_wifi_qr)
            }
            txtConnectivityNote.visibility = View.GONE
        } else {
            txtHotspotCreds.visibility = View.GONE
            btnToggleWifiQr.visibility = View.GONE
            showWifiQr = false
        }

        val qrPayload = if (showWifiQr && !ssid.isNullOrBlank() && !pass.isNullOrBlank()) {
            "WIFI:T:WPA;S:${escapeWifiField(ssid)};P:${escapeWifiField(pass)};;"
        } else {
            state.joinUrl
        }
        if (qrPayload != lastQrPayload) {
            lastQrPayload = qrPayload
            try {
                lastQrBitmap = QrBitmapRenderer.render(qrPayload, 640)
                imgQrCode.setImageBitmap(lastQrBitmap)
            } catch (_: Exception) {
            }
        }

        val remotePeers = state.peers.filter { !it.isHost && it.peerId != state.relay.myPeerId }
        txtDevicesCount.text = getString(R.string.devices_count, remotePeers.size)
        containerDevicesList.removeAllViews()
        if (remotePeers.isEmpty()) {
            txtDevicesEmpty.visibility = View.VISIBLE
        } else {
            txtDevicesEmpty.visibility = View.GONE
            for (peer in remotePeers) {
                containerDevicesList.addView(buildPeerRow(peer))
            }
        }

        // Auto-route screen based on dynamic peer roles and incoming offers
        evaluateDynamicScreenRouting(remotePeers, state.transfers)
        renderReceiveScreen(remotePeers, state.transfers)
        renderSendScreen(remotePeers, state.transfers)
    }

    private fun evaluateDynamicScreenRouting(
        remotePeers: List<HotDropSessionEngine.PeerInfo>,
        transfers: List<HostTransferCoordinator.TransferState>
    ) {
        val incomingOffers = transfers.count {
            it.direction == HostTransferCoordinator.Direction.INCOMING &&
                (it.status == "offered" || it.status == "transferring" || it.status == "paused")
        }
        val roleSig = remotePeers.joinToString(",") { "${it.peerId}:${it.role}" }

        if (incomingOffers > lastKnownOfferCount) {
            manualScreenOverride = null
        } else if (roleSig != lastKnownPeerRoles) {
            manualScreenOverride = null
        }
        lastKnownOfferCount = incomingOffers
        lastKnownPeerRoles = roleSig

        if (manualScreenOverride != null) {
            setScreen(manualScreenOverride!!)
            return
        }

        val hasActiveIncoming = transfers.any {
            it.direction == HostTransferCoordinator.Direction.INCOMING &&
                it.status in setOf("offered", "transferring", "paused")
        }
        val hasAnyIncoming = transfers.any {
            it.direction == HostTransferCoordinator.Direction.INCOMING
        }
        val senderPeers = remotePeers.filter { it.role == "send" }
        val receiverPeers = remotePeers.filter { it.role == "receive" }

        val targetScreen = when {
            hasActiveIncoming || senderPeers.isNotEmpty() -> ScreenMode.RECEIVE
            currentScreen == ScreenMode.RECEIVE && hasAnyIncoming -> ScreenMode.RECEIVE
            receiverPeers.isNotEmpty() -> ScreenMode.SEND
            else -> ScreenMode.HOME
        }
        setScreen(targetScreen)
    }

    private fun setScreen(mode: ScreenMode) {
        currentScreen = mode
        screenHome.visibility = if (mode == ScreenMode.HOME) View.VISIBLE else View.GONE
        screenReceive.visibility = if (mode == ScreenMode.RECEIVE) View.VISIBLE else View.GONE
        screenSend.visibility = if (mode == ScreenMode.SEND) View.VISIBLE else View.GONE
        btnBackQr.visibility = if (mode == ScreenMode.HOME) View.GONE else View.VISIBLE
    }

    private fun renderReceiveScreen(
        remotePeers: List<HotDropSessionEngine.PeerInfo>,
        transfers: List<HostTransferCoordinator.TransferState>
    ) {
        val incoming = transfers.filter { it.direction == HostTransferCoordinator.Direction.INCOMING }
        val activeOrOffered = incoming.firstOrNull { it.status == "transferring" }
            ?: incoming.firstOrNull { it.status == "offered" }
            ?: incoming.firstOrNull()

        if (activeOrOffered != null) {
            val isTransferring = activeOrOffered.status == "transferring"
            val isDone = activeOrOffered.status == "completed"
            recvPulseView.setTransferState(activeOrOffered.progressPercent, isTransferring, isDone)
            txtRecvWaiting.text = when (activeOrOffered.status) {
                "offered" -> getString(
                    R.string.recv_offer_prompt,
                    activeOrOffered.peerName,
                    activeOrOffered.files.size,
                    formatBytes(activeOrOffered.totalBytes)
                )
                "completed" -> getString(R.string.transfer_status_completed)
                "paused" -> getString(R.string.transfer_status_paused)
                "rejected" -> getString(R.string.transfer_status_rejected)
                "cancelled" -> getString(R.string.transfer_status_cancelled)
                else -> formatMetrics(activeOrOffered)
            }
        } else {
            val senderName = remotePeers.firstOrNull { it.role == "send" }?.deviceName ?: "Peer"
            recvPulseView.setTransferState(0, isTransferring = true, isCompleted = false)
            txtRecvWaiting.text = getString(R.string.recv_waiting_sender, senderName)
        }

        containerIncomingTransfers.removeAllViews()
        for (tr in incoming) {
            containerIncomingTransfers.addView(buildTransferCard(tr))
        }
    }

    private fun renderSendScreen(
        remotePeers: List<HotDropSessionEngine.PeerInfo>,
        transfers: List<HostTransferCoordinator.TransferState>
    ) {
        val receiverNames = remotePeers.filter { it.role == "receive" }.joinToString(", ") { it.deviceName }
        txtSendSub.text = getString(
            R.string.send_screen_sub,
            receiverNames.ifBlank { getString(R.string.send_target_all) }
        )

        if (selectedSendTargetPeerId != null && remotePeers.none { it.peerId == selectedSendTargetPeerId }) {
            selectedSendTargetPeerId = null
        }

        containerSendTargets.removeAllViews()
        containerSendTargets.addView(
            buildTargetChip(getString(R.string.send_target_all), selectedSendTargetPeerId == null) {
                selectedSendTargetPeerId = null
                latestSnapshot?.let { renderSendScreen(remotePeers, it.transfers) }
            }
        )
        for (peer in remotePeers) {
            val label = if (peer.role == "receive") "${peer.deviceName} · ${getString(R.string.role_receive)}" else peer.deviceName
            containerSendTargets.addView(
                buildTargetChip(label, selectedSendTargetPeerId == peer.peerId) {
                    selectedSendTargetPeerId = peer.peerId
                    latestSnapshot?.let { renderSendScreen(remotePeers, it.transfers) }
                }
            )
        }

        renderPickedFiles()

        val outgoing = transfers.filter { it.direction == HostTransferCoordinator.Direction.OUTGOING }
        containerOutgoingTransfers.removeAllViews()
        for (tr in outgoing) {
            containerOutgoingTransfers.addView(buildTransferCard(tr))
        }
    }

    private fun renderPickedFiles() {
        containerPickedFiles.removeAllViews()
        if (pickedFiles.isEmpty()) {
            txtSendSummary.text = getString(R.string.send_empty_files)
            rowSendActions.visibility = View.GONE
            return
        }
        val totalSize = pickedFiles.sumOf { it.size }
        txtSendSummary.text = getString(R.string.send_selected_summary, pickedFiles.size, formatBytes(totalSize))
        rowSendActions.visibility = View.VISIBLE

        val dp = resources.displayMetrics.density
        for (pf in pickedFiles.take(30)) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_chip)
                val p = (10 * dp).toInt()
                setPadding(p, p, p, p)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (6 * dp).toInt() }
            }
            val icon = ImageView(this).apply {
                val sz = (34 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(sz, sz)
                scaleType = ImageView.ScaleType.CENTER_CROP
                val thumb = synchronized(thumbCache) { thumbCache[pf.uri.toString()] }
                if (thumb != null) {
                    setImageBitmap(thumb)
                } else {
                    setImageResource(fileTypeDrawable(pf.name, pf.mimeType))
                }
            }
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = (10 * dp).toInt()
                }
            }
            textCol.addView(TextView(this).apply {
                text = pf.name
                textSize = 13f
                setTextColor(getColor(R.color.text_primary))
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            })
            textCol.addView(TextView(this).apply {
                text = formatBytes(pf.size)
                textSize = 11f
                setTextColor(getColor(R.color.text_muted))
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            })
            row.addView(icon)
            row.addView(textCol)
            containerPickedFiles.addView(row)
        }
    }

    private fun buildTargetChip(label: String, selected: Boolean, onClick: () -> Unit): View {
        val dp = resources.displayMetrics.density
        return TextView(this).apply {
            text = label
            textSize = 12f
            setBackgroundResource(if (selected) R.drawable.bg_cobalt_button else R.drawable.bg_soft_button)
            setTextColor(if (selected) getColor(R.color.white) else getColor(R.color.cobalt_primary))
            val pH = (14 * dp).toInt()
            val pV = (8 * dp).toInt()
            setPadding(pH, pV, pH, pV)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = (8 * dp).toInt() }
            setOnClickListener { onClick() }
        }
    }

    private fun buildTransferCard(tr: HostTransferCoordinator.TransferState): View {
        val dp = resources.displayMetrics.density
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            elevation = 2f
            val p = (16 * dp).toInt()
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (10 * dp).toInt() }
        }

        // Header row: Peer name + status badge
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "${tr.peerName} (${tr.transport.uppercase()})"
            textSize = 14f
            setTextColor(getColor(R.color.text_primary))
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(TextView(this).apply {
            text = statusLabel(tr.status)
            textSize = 11f
            setBackgroundResource(R.drawable.bg_chip)
            setTextColor(
                when (tr.status) {
                    "completed" -> getColor(R.color.status_live_fg)
                    "rejected", "cancelled", "error" -> getColor(R.color.status_err_fg)
                    "paused" -> getColor(R.color.status_warn_fg)
                    else -> getColor(R.color.cobalt_primary)
                }
            )
            val pH = (10 * dp).toInt()
            val pV = (4 * dp).toInt()
            setPadding(pH, pV, pH, pV)
        })
        card.addView(header)

        // File list rows
        for (f in tr.files) {
            val fRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (8 * dp).toInt() }
            }
            fRow.addView(ImageView(this).apply {
                val sz = (22 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(sz, sz)
                setImageResource(fileTypeDrawable(f.name, f.mime))
            })
            fRow.addView(TextView(this).apply {
                text = "${f.name} · ${formatBytes(f.size)}"
                textSize = 12f
                setTextColor(getColor(R.color.text_secondary))
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = (8 * dp).toInt()
                }
            })

            if (tr.direction == HostTransferCoordinator.Direction.INCOMING &&
                tr.status == "completed" && !f.exportUriString.isNullOrBlank()
            ) {
                val uri = Uri.parse(f.exportUriString)
                val openBtn = TextView(this).apply {
                    text = getString(R.string.btn_open)
                    textSize = 11f
                    setTextColor(getColor(R.color.cobalt_primary))
                    setBackgroundResource(R.drawable.bg_soft_button)
                    val pH = (10 * dp).toInt()
                    val pV = (5 * dp).toInt()
                    setPadding(pH, pV, pH, pV)
                    setOnClickListener { openReceivedUri(uri, f.mime) }
                }
                val shareBtn = TextView(this).apply {
                    text = getString(R.string.btn_share_file)
                    textSize = 11f
                    setTextColor(getColor(R.color.cobalt_primary))
                    setBackgroundResource(R.drawable.bg_soft_button)
                    val pH = (10 * dp).toInt()
                    val pV = (5 * dp).toInt()
                    setPadding(pH, pV, pH, pV)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = (6 * dp).toInt() }
                    setOnClickListener { shareReceivedUri(uri, f.mime) }
                }
                fRow.addView(openBtn)
                fRow.addView(shareBtn)
            }
            card.addView(fRow)
        }

        // Progress bar + live metrics
        if (tr.status in setOf("transferring", "paused", "completed")) {
            card.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = tr.progressPercent
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (10 * dp).toInt() }
            })
            card.addView(TextView(this).apply {
                text = formatMetrics(tr)
                textSize = 11f
                setTextColor(getColor(R.color.text_muted))
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (4 * dp).toInt() }
            })
        }

        // Action buttons
        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (12 * dp).toInt() }
        }

        if (tr.direction == HostTransferCoordinator.Direction.INCOMING && tr.status == "offered") {
            actionsRow.addView(Button(this).apply {
                text = getString(R.string.btn_reject)
                isAllCaps = false
                setBackgroundResource(R.drawable.bg_danger_button)
                setTextColor(getColor(R.color.status_err_fg))
                stateListAnimator = null
                layoutParams = LinearLayout.LayoutParams(0, (40 * dp).toInt(), 1f)
                setOnClickListener { hotDropService?.rejectIncomingOffer(tr.peerId, tr.transferId) }
            })
            actionsRow.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams((10 * dp).toInt(), 1)
            })
            actionsRow.addView(Button(this).apply {
                text = getString(R.string.btn_accept)
                isAllCaps = false
                setBackgroundResource(R.drawable.bg_success_button)
                setTextColor(getColor(R.color.white))
                stateListAnimator = null
                layoutParams = LinearLayout.LayoutParams(0, (40 * dp).toInt(), 1.4f)
                setOnClickListener { hotDropService?.acceptIncomingOffer(tr.peerId, tr.transferId) }
            })
            card.addView(actionsRow)
        } else if (tr.status == "transferring" || tr.status == "paused" ||
            (tr.direction == HostTransferCoordinator.Direction.OUTGOING && tr.status == "offered")
        ) {
            if (tr.status == "transferring" || tr.status == "paused") {
                actionsRow.addView(Button(this).apply {
                    text = if (tr.status == "paused") getString(R.string.btn_resume) else getString(R.string.btn_pause)
                    isAllCaps = false
                    setBackgroundResource(R.drawable.bg_soft_button)
                    setTextColor(getColor(R.color.cobalt_primary))
                    stateListAnimator = null
                    layoutParams = LinearLayout.LayoutParams(0, (38 * dp).toInt(), 1f)
                    setOnClickListener {
                        if (tr.status == "paused") hotDropService?.resumeTransfer(tr.peerId, tr.transferId)
                        else hotDropService?.pauseTransfer(tr.peerId, tr.transferId)
                    }
                })
                actionsRow.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams((8 * dp).toInt(), 1)
                })
            }
            actionsRow.addView(Button(this).apply {
                text = getString(R.string.btn_cancel)
                isAllCaps = false
                setBackgroundResource(R.drawable.bg_danger_button)
                setTextColor(getColor(R.color.status_err_fg))
                stateListAnimator = null
                layoutParams = LinearLayout.LayoutParams(0, (38 * dp).toInt(), 1f)
                setOnClickListener { hotDropService?.cancelTransfer(tr.peerId, tr.transferId) }
            })
            card.addView(actionsRow)
        }

        return card
    }

    private fun openReceivedUri(uri: Uri, mimeType: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType.ifBlank { "*/*" })
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, getString(R.string.btn_open)))
        } catch (_: Exception) {
        }
    }

    private fun shareReceivedUri(uri: Uri, mimeType: String) {
        try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType.ifBlank { "*/*" }
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, getString(R.string.btn_share_file)))
        } catch (_: Exception) {
        }
    }

    private fun statusLabel(status: String): String {
        return when (status) {
            "offered" -> getString(R.string.transfer_status_offered)
            "transferring" -> getString(R.string.transfer_status_transferring)
            "paused" -> getString(R.string.transfer_status_paused)
            "completed" -> getString(R.string.transfer_status_completed)
            "rejected" -> getString(R.string.transfer_status_rejected)
            "cancelled" -> getString(R.string.transfer_status_cancelled)
            else -> getString(R.string.transfer_status_error)
        }
    }

    private fun formatMetrics(tr: HostTransferCoordinator.TransferState): String {
        val speedStr = "${formatBytes(tr.bytesPerSec)}/s"
        val etaStr = when {
            tr.status == "completed" -> getString(R.string.eta_done)
            tr.etaSeconds < 0L -> "…"
            tr.etaSeconds < 60L -> getString(R.string.eta_seconds, tr.etaSeconds)
            else -> getString(R.string.eta_minutes, tr.etaSeconds / 60L, tr.etaSeconds % 60L)
        }
        return getString(
            R.string.transfer_metrics,
            formatBytes(tr.transferredBytes),
            formatBytes(tr.totalBytes),
            speedStr,
            etaStr
        )
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    private fun fileTypeDrawable(name: String, mime: String): Int {
        val lower = name.lowercase()
        return when {
            mime.startsWith("image/") || lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".webp") ->
                R.drawable.ic_file_image
            mime.startsWith("video/") || lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".mov") ->
                R.drawable.ic_file_video
            mime.startsWith("audio/") || lower.endsWith(".mp3") || lower.endsWith(".wav") || lower.endsWith(".m4a") ->
                R.drawable.ic_file_audio
            else -> R.drawable.ic_file_doc
        }
    }

    private fun styleModeButton(button: Button, active: Boolean) {
        if (active) {
            button.setBackgroundResource(R.drawable.bg_cobalt_button)
            button.setTextColor(getColor(R.color.white))
        } else {
            button.setBackgroundResource(R.drawable.bg_soft_button)
            button.setTextColor(getColor(R.color.cobalt_primary))
        }
    }

    private fun buildPeerRow(peer: HotDropSessionEngine.PeerInfo): View {
        val dp = resources.displayMetrics.density
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_chip)
            val padH = (12 * dp).toInt()
            val padV = (10 * dp).toInt()
            setPadding(padH, padV, padH, padV)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * dp).toInt()
            }
            setOnClickListener {
                when (peer.role) {
                    "receive" -> {
                        selectedSendTargetPeerId = peer.peerId
                        manualScreenOverride = ScreenMode.SEND
                        setScreen(ScreenMode.SEND)
                    }
                    "send" -> {
                        manualScreenOverride = ScreenMode.RECEIVE
                        setScreen(ScreenMode.RECEIVE)
                    }
                }
            }
        }

        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val nameView = TextView(this).apply {
            text = peer.deviceName
            textSize = 14f
            setTextColor(getColor(R.color.text_primary))
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        }
        val metaSuffix = peer.connectionMethod?.let { " · $it" } ?: ""
        val metaView = TextView(this).apply {
            text = "${peer.platform.uppercase()} · ${peer.peerId}$metaSuffix"
            textSize = 11f
            setTextColor(getColor(R.color.text_muted))
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        }
        infoCol.addView(nameView)
        infoCol.addView(metaView)

        val roleBadge = TextView(this).apply {
            text = when (peer.role) {
                "send" -> getString(R.string.role_send)
                "receive" -> getString(R.string.role_receive)
                else -> getString(R.string.role_idle)
            }
            textSize = 11f
            setTextColor(
                when (peer.role) {
                    "send" -> getColor(R.color.cobalt_primary)
                    "receive" -> getColor(R.color.status_live_fg)
                    else -> getColor(R.color.text_secondary)
                }
            )
            setBackgroundResource(R.drawable.bg_card)
            val pH = (10 * dp).toInt()
            val pV = (4 * dp).toInt()
            setPadding(pH, pV, pH, pV)
        }

        row.addView(infoCol)
        row.addView(roleBadge)
        return row
    }

    private fun updateBatteryBanner() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val ignoring = pm.isIgnoringBatteryOptimizations(packageName)
        cardBatteryOpt.visibility = if (ignoring) View.GONE else View.VISIBLE
    }

    private fun escapeWifiField(value: String): String {
        return value
            .replace("\\", "\\\\")
            .replace(";", "\\;")
            .replace(",", "\\,")
            .replace(":", "\\:")
    }
}
