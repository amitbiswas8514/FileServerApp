package com.fileserver.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.service.quicksettings.TileService
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.NetworkInterface

class FileServerService : LifecycleService() {

    companion object {
        const val ACTION_START = "com.fileserver.START"
        const val ACTION_STOP = "com.fileserver.STOP"
        const val ACTION_COPY_LAN = "com.fileserver.COPY_LAN"
        const val ACTION_COPY_CLOUD = "com.fileserver.COPY_CLOUD"

        const val NOTIFICATION_ID = 1001
        const val CHANNEL_ID = "file_server_channel"
        const val DEFAULT_PORT = 8080
        private const val TAG = "FileServerService"

        @Volatile
        var isServerRunning = false
            private set
    }

    private val binder = LocalBinder()
    private var httpServer: FileHttpServer? = null
    private var cloudflareManager: CloudflareManager? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var cloudflareEnabled = false

    var statusCallback: ((Boolean, String, String) -> Unit)? = null
    var logCallback: ((String) -> Unit)? = null
    private val logHistory = mutableListOf<String>()

    fun log(message: String) {
        val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        val entry = "[$time] $message"
        Log.i(TAG, entry)
        synchronized(logHistory) {
            if (logHistory.size > 200) logHistory.removeAt(0)
            logHistory.add(entry)
        }
        logCallback?.invoke(entry)
    }

    fun getLogs(): List<String> = synchronized(logHistory) { logHistory.toList() }
    fun clearLogs() = synchronized(logHistory) { logHistory.clear() }

    inner class LocalBinder : Binder() {
        fun getService(): FileServerService = this@FileServerService
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_START -> startServer()
            ACTION_STOP -> stopServer()
            ACTION_COPY_LAN -> copyLanToClipboard()
            ACTION_COPY_CLOUD -> copyCloudToClipboard()
        }
        return START_STICKY
    }

    private fun startServer() {
        if (httpServer?.isAlive == true) return

        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification("Server starting..."))

        // Acquire wake & wifi locks
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FileServer::WakeLock").apply {
                acquire(24 * 60 * 60 * 1000L) // 24h
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error acquiring wake lock", e)
        }

        try {
            val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "FileServer::WifiLock").apply {
                acquire()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error acquiring wifi lock", e)
        }

        httpServer = FileHttpServer(DEFAULT_PORT, applicationContext).apply {
            addressProvider = { getAllNetworkAddresses() }
        }

        // Load PIN settings
        val prefs = applicationContext.getSharedPreferences("fileserver_prefs", Context.MODE_PRIVATE)
        val pinEnabled = prefs.getBoolean("pin_enabled", false)
        val pinCode = prefs.getString("pin_code", "") ?: ""
        httpServer?.isPinEnabled = pinEnabled
        httpServer?.pinCode = pinCode
        if (pinEnabled && pinCode.isNotEmpty()) {
            log("🔒 PIN protection enabled for web interface")
        }

        httpServer?.start()
        isServerRunning = true
        notifyTile()
        log("HTTP file server started on port $DEFAULT_PORT (IPv4 & IPv6 Dual-Stack)")

        val lanUrl = getLanUrl()
        val allAddrs = getAllNetworkAddresses()
        if (allAddrs.isNotEmpty()) {
            allAddrs.forEach { a ->
                log("🌐 ${a.label}: ${a.url}")
            }
        } else {
            log("Local LAN URL: $lanUrl")
        }

        updateNotification("Running at $lanUrl")
        statusCallback?.invoke(true, lanUrl, cloudflareManager?.getTunnelUrl() ?: "")

        if (cloudflareEnabled) {
            startCloudflareTunnel()
        }
    }

    private fun stopServer() {
        log("Stopping file server...")
        try {
            httpServer?.stop()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping http server", e)
        }
        httpServer = null

        cloudflareManager?.stop()
        cloudflareManager = null

        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (e: Exception) {}
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (e: Exception) {}

        isServerRunning = false
        notifyTile()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        log("Server stopped.")
        statusCallback?.invoke(false, "", "")
    }

    fun updatePinSettings(enabled: Boolean, pin: String) {
        httpServer?.isPinEnabled = enabled
        httpServer?.pinCode = pin
        log(if (enabled && pin.isNotEmpty()) "🔒 PIN protection activated: [••••]" else "🔓 PIN protection disabled")
    }

    fun enableCloudflare(enable: Boolean) {
        cloudflareEnabled = enable
        if (enable && httpServer?.isAlive == true) {
            log("Enabling Cloudflare tunnel...")
            startCloudflareTunnel()
        } else if (!enable) {
            log("Disabling Cloudflare tunnel...")
            cloudflareManager?.stop()
            cloudflareManager = null
            val lanUrl = "http://${getLocalIpAddress()}:$DEFAULT_PORT"
            updateNotification("Running at $lanUrl")
            statusCallback?.invoke(true, lanUrl, "")
        }
    }

    private fun startCloudflareTunnel() {
        serviceScope.launch {
            cloudflareManager?.stop()
            val manager = CloudflareManager(applicationContext, DEFAULT_PORT) { tunnelUrl ->
                val lanUrl = "http://${getLocalIpAddress()}:$DEFAULT_PORT"
                log("Public Tunnel Established: $tunnelUrl")
                statusCallback?.invoke(true, lanUrl, tunnelUrl)
                updateNotification("LAN: $lanUrl | Cloud: $tunnelUrl")
            }.apply {
                onLogLine = { line ->
                    log(line)
                }
                onStatusUpdate = { status ->
                    val lanUrl = "http://${getLocalIpAddress()}:$DEFAULT_PORT"
                    if (getTunnelUrl().isEmpty()) {
                        statusCallback?.invoke(true, lanUrl, status)
                    }
                }
            }
            cloudflareManager = manager
            manager.start()
        }
    }

    fun isRunning(): Boolean = httpServer?.isAlive == true

    fun getLanUrl(): String =
        if (isRunning()) "http://${getLocalIpAddress()}:$DEFAULT_PORT" else ""

    fun getCloudUrl(): String = cloudflareManager?.getTunnelUrl() ?: ""

    private fun copyLanToClipboard() {
        val url = getLanUrl()
        if (url.isNotEmpty()) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("LAN URL", url))
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(applicationContext, "Copied LAN: $url", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun copyCloudToClipboard() {
        val url = getCloudUrl()
        if (url.isNotEmpty()) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Internet URL", url))
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(applicationContext, "Copied Internet Link: $url", Toast.LENGTH_SHORT).show()
            }
        } else {
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(applicationContext, "Internet tunnel not yet connected", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun notifyTile() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                TileService.requestListeningState(
                    applicationContext,
                    ComponentName(applicationContext, FileServerTileService::class.java)
                )
            } catch (e: Exception) {
                Log.w(TAG, "Tile update error: ${e.message}")
            }
        }
    }

    fun getAllNetworkAddresses(): List<NetworkAddress> {
        val list = mutableListOf<NetworkAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return list
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (iface.isLoopback || !iface.isUp) continue
                val name = iface.name.lowercase()

                val ifaceType = when {
                    name.startsWith("wlan") -> "Wi-Fi"
                    name.startsWith("ap") || name.startsWith("softap") || name.startsWith("swlan") -> "Hotspot"
                    name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("pdp") -> "Cellular"
                    name.startsWith("eth") -> "Ethernet"
                    name.startsWith("rndis") || name.startsWith("usb") -> "USB Tethering"
                    else -> iface.displayName ?: iface.name
                }

                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (addr.isLoopbackAddress || addr.isMulticastAddress) continue

                    if (addr is Inet4Address) {
                        val ip = addr.hostAddress ?: continue
                        val url = "http://$ip:$DEFAULT_PORT"
                        val label = "$ifaceType (IPv4)"
                        list.add(NetworkAddress(ip, false, iface.name, label, url))
                    } else if (addr is java.net.Inet6Address) {
                        val isLinkLocal = addr.isLinkLocalAddress
                        val rawIp = addr.hostAddress ?: continue
                        val cleanIp = rawIp.split("%")[0]
                        val url = "http://[$cleanIp]:$DEFAULT_PORT"
                        val label = if (isLinkLocal) "$ifaceType (IPv6 Link-Local)" else "$ifaceType (IPv6)"
                        list.add(NetworkAddress(cleanIp, true, iface.name, label, url))
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error enumerating network interfaces", e)
        }

        return list.sortedWith(compareBy(
            { when {
                !it.isIpv6 && it.label.contains("Wi-Fi") -> 0
                !it.isIpv6 && it.label.contains("Hotspot") -> 1
                it.isIpv6 && !it.label.contains("Link-Local") -> 2
                !it.isIpv6 -> 3
                else -> 4
            }},
            { it.label }
        ))
    }

    fun getLocalIpAddress(): String {
        val addrs = getAllNetworkAddresses()
        return addrs.firstOrNull { !it.isIpv6 && (it.ip.startsWith("192.168.") || it.ip.startsWith("10.") || it.ip.startsWith("172.")) }?.ip
            ?: addrs.firstOrNull { !it.isIpv6 }?.ip
            ?: addrs.firstOrNull()?.ip
            ?: "127.0.0.1"
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "File Server",
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = "File server running in background" }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        // Action: Copy LAN URL
        val copyLanIntent = PendingIntent.getService(
            this, 1,
            Intent(this, FileServerService::class.java).apply { action = ACTION_COPY_LAN },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        // Action: Copy Cloudflare Internet Link
        val copyCloudIntent = PendingIntent.getService(
            this, 2,
            Intent(this, FileServerService::class.java).apply { action = ACTION_COPY_CLOUD },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        // Action: Stop Server
        val stopIntent = PendingIntent.getService(
            this, 3,
            Intent(this, FileServerService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("📁 File Server • by Amit")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_agenda, "📋 Copy LAN", copyLanIntent)

        if (getCloudUrl().isNotEmpty()) {
            builder.addAction(android.R.drawable.ic_menu_send, "☁️ Copy Link", copyCloudIntent)
        }

        builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "⏹ Stop", stopIntent)

        return builder.build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    override fun onDestroy() {
        super.onDestroy()
        stopServer()
    }
}

/**
 * Encapsulates a discovered network IP (IPv4 or IPv6) and its formatted HTTP URL.
 */
data class NetworkAddress(
    val ip: String,
    val isIpv6: Boolean,
    val interfaceName: String,
    val label: String,
    val url: String
)
