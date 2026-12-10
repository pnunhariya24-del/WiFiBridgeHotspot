package com.wifibridge.hotspot

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat

class WiFiBridgeService : Service() {

    companion object {
        private const val TAG = "WiFiBridgeService"
        const val ACTION_START = "com.wifibridge.hotspot.ACTION_START"
        const val ACTION_STOP = "com.wifibridge.hotspot.ACTION_STOP"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_PASSPHRASE = "extra_passphrase"

        private const val CHANNEL_ID = "wifi_bridge_channel"
        private const val NOTIFICATION_ID = 1001
        private const val DEFAULT_PORT = 8282
        private const val DEFAULT_SSID = "DIRECT-WB-WiFiBridge"
        private const val DEFAULT_PASSPHRASE = "bridge1234"
    }

    private var p2pManager: WifiP2pManager? = null
    private var p2pChannel: WifiP2pManager.Channel? = null
    private var proxyServer: LocalProxyServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var receiverRegistered = false
    private var currentPort = DEFAULT_PORT

    private val p2pReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION) {
                fetchGroupDetails(retryCount = 0)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        p2pManager = getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        p2pChannel = p2pManager?.initialize(this, Looper.getMainLooper(), null)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopBridge()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                currentPort = intent?.getIntExtra(EXTRA_PORT, DEFAULT_PORT) ?: DEFAULT_PORT
                val customPass = intent?.getStringExtra(EXTRA_PASSPHRASE)
                    ?.takeIf { it.length >= 8 } ?: DEFAULT_PASSPHRASE
                startBridge(currentPort, customPass)
            }
        }
        return START_STICKY
    }

    private fun startBridge(port: Int, passphrase: String) {
        startForegroundServiceCompat("Starting Wi-Fi Direct bridge...")
        acquireLocks()

        BridgeState.update {
            it.copy(
                status = BridgeStatus.STARTING,
                proxyPort = port,
                statusMessage = "Creating Wi-Fi Direct group..."
            )
        }

        val manager = p2pManager
        val channel = p2pChannel
        if (manager == null || channel == null) {
            failBridge("Wi-Fi Direct is not supported on this device.")
            return
        }

        if (!receiverRegistered) {
            val filter = IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(p2pReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(p2pReceiver, filter)
            }
            receiverRegistered = true
        }

        try {
            proxyServer?.stop()
            proxyServer = LocalProxyServer(port = port) { count ->
                BridgeState.update { it.copy(activeConnections = count) }
            }.also { it.start() }
        } catch (e: Exception) {
            failBridge("Could not start proxy on port $port: ${e.message}")
            return
        }

        manager.removeGroup(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                createP2pGroup(manager, channel, passphrase)
            }

            override fun onFailure(reason: Int) {
                createP2pGroup(manager, channel, passphrase)
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun createP2pGroup(
        manager: WifiP2pManager,
        channel: WifiP2pManager.Channel,
        passphrase: String
    ) {
        val fallbackListener = object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                Log.i(TAG, "System Wi-Fi Direct group created")
                mainHandler.postDelayed({ fetchGroupDetails(retryCount = 0) }, 600)
            }

            override fun onFailure(reason: Int) {
                val reasonText = when (reason) {
                    WifiP2pManager.P2P_UNSUPPORTED -> "Wi-Fi Direct unsupported"
                    WifiP2pManager.BUSY -> "Wi-Fi is busy — toggle Wi-Fi off/on and retry"
                    else -> "Error code $reason (check that Wi-Fi and Location are ON)"
                }
                failBridge("Failed to create Wi-Fi Direct group: $reasonText")
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val config = WifiP2pConfig.Builder()
                .setNetworkName(DEFAULT_SSID)
                .setPassphrase(passphrase)
                .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ)
                .build()

            manager.createGroup(channel, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    Log.i(TAG, "Custom 2.4 GHz Wi-Fi Direct group created")
                    mainHandler.postDelayed({ fetchGroupDetails(retryCount = 0) }, 600)
                }

                override fun onFailure(reason: Int) {
                    // Samsung Android 10-12 (e.g., Galaxy M11) may reject custom WifiP2pConfig;
                    // automatically fall back to system-managed Wi-Fi Direct group.
                    Log.w(TAG, "Custom createGroup failed ($reason), falling back to default group")
                    manager.createGroup(channel, fallbackListener)
                }
            })
        } else {
            manager.createGroup(channel, fallbackListener)
        }
    }

    @SuppressLint("MissingPermission")
    private fun fetchGroupDetails(retryCount: Int) {
        val manager = p2pManager ?: return
        val channel = p2pChannel ?: return

        manager.requestGroupInfo(channel) { group ->
            if (group != null && !group.networkName.isNullOrEmpty()) {
                val ssid = group.networkName
                val pass = group.passphrase ?: DEFAULT_PASSPHRASE

                manager.requestConnectionInfo(channel) { info ->
                    val hostIp = info?.groupOwnerAddress?.hostAddress ?: "192.168.49.1"
                    BridgeState.update {
                        it.copy(
                            status = BridgeStatus.RUNNING,
                            ssid = ssid,
                            passphrase = pass,
                            proxyHost = hostIp,
                            proxyPort = currentPort,
                            statusMessage = "Bridge active — sharing your Wi-Fi connection"
                        )
                    }
                    updateNotification("SSID: $ssid | Proxy: $hostIp:$currentPort")
                }
            } else if (retryCount < 8) {
                mainHandler.postDelayed({ fetchGroupDetails(retryCount + 1) }, 500)
            } else {
                failBridge("Group created, but could not read SSID/password. Ensure Location is ON and retry.")
            }
        }
    }

    private fun failBridge(message: String) {
        Log.e(TAG, message)
        proxyServer?.stop()
        proxyServer = null
        releaseLocks()
        BridgeState.update {
            it.copy(
                status = BridgeStatus.ERROR,
                statusMessage = message
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun stopBridge() {
        mainHandler.removeCallbacksAndMessages(null)
        proxyServer?.stop()
        proxyServer = null

        val manager = p2pManager
        val channel = p2pChannel
        if (manager != null && channel != null) {
            manager.removeGroup(channel, null)
        }

        if (receiverRegistered) {
            try {
                unregisterReceiver(p2pReceiver)
            } catch (_: IllegalArgumentException) {
            }
            receiverRegistered = false
        }

        releaseLocks()
        BridgeState.reset("Bridge stopped")
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        stopBridge()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        if (wakeLock?.isHeld != true) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WiFiBridge::ProxyWakeLock")
                .apply { acquire(12 * 60 * 60 * 1000L) }
        }
        if (wifiLock?.isHeld != true) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm?.createWifiLock(mode, "WiFiBridge::WifiLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        if (wakeLock?.isHeld == true) {
            wakeLock?.release()
        }
        wakeLock = null

        if (wifiLock?.isHeld == true) {
            wifiLock?.release()
        }
        wifiLock = null
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Wi-Fi Bridge Service",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps Wi-Fi Direct sharing and local proxy active"
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, WiFiBridgeService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_wifi_bridge)
            .setContentTitle("WiFiBridge Active")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openPending)
            .addAction(0, "Stop", stopPending)
            .build()
    }

    private fun startForegroundServiceCompat(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }
}
