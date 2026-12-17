package com.example.sshtunnel.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import com.example.sshtunnel.MainActivity
import com.example.sshtunnel.network.CustomTunnelSocketFactory
import com.example.sshtunnel.network.SshTunnelEngine
import com.example.sshtunnel.network.TunnelConfig
import com.example.sshtunnel.network.TunnelMode
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class TunnelVpnService : VpnService() {

    private var vpnInterface: ParcelFileDescriptor? = null
    private var sshEngine: SshTunnelEngine? = null
    private var tunBridge: TunToSocksBridge? = null
    private val isRunning = AtomicBoolean(false)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopTunnel()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val cfg = TunnelConfig(
                    sshHost = intent.getStringExtra(EXTRA_HOST).orEmpty(),
                    sshPort = intent.getIntExtra(EXTRA_PORT, 22),
                    sshUser = intent.getStringExtra(EXTRA_USER).orEmpty(),
                    sshPassword = intent.getStringExtra(EXTRA_PASS).orEmpty(),
                    tunnelMode = TunnelMode.entries.getOrElse(
                        intent.getIntExtra(EXTRA_MODE, 0)
                    ) { TunnelMode.DIRECT_SSH },
                    remoteProxy = intent.getStringExtra(EXTRA_PROXY).orEmpty(),
                    sniHost = intent.getStringExtra(EXTRA_SNI).orEmpty(),
                    payload = intent.getStringExtra(EXTRA_PAYLOAD)
                        ?: "CONNECT [host_port] [protocol][crlf]Host: [host][crlf][crlf]",
                    primaryDns = intent.getStringExtra(EXTRA_DNS1).orEmpty().ifBlank { "8.8.8.8" },
                    secondaryDns = intent.getStringExtra(EXTRA_DNS2).orEmpty().ifBlank { "1.1.1.1" }
                )
                startForeground(NOTIFICATION_ID, buildNotification("Connecting..."))
                startTunnel(cfg)
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun startTunnel(config: TunnelConfig) {
        if (!isRunning.compareAndSet(false, true)) return

        Thread {
            try {
                appendLog("Preparing TUN interface...")
                val builder = Builder()
                    .setSession("TunnelForgeSSH")
                    .setMtu(1400)
                    .addAddress("10.26.0.2", 24)
                    .addRoute("0.0.0.0", 0)
                    .addDnsServer(config.primaryDns)
                    .addDnsServer(config.secondaryDns)

                val pfd = builder.establish()
                if (pfd == null) {
                    appendLog("Failed to establish VpnService interface (permission missing)")
                    stopTunnel()
                    return@Thread
                }
                vpnInterface = pfd
                appendLog("TUN interface established")

                val socketFactory = CustomTunnelSocketFactory(
                    config = config,
                    protectSocket = { sock: Socket -> protect(sock) },
                    onLog = { msg -> appendLog(msg) }
                )

                val engine = SshTunnelEngine(
                    config = config,
                    customSocketFactory = socketFactory,
                    localSocksPort = 10808,
                    onLog = { msg -> appendLog(msg) }
                )
                sshEngine = engine
                val socksPort = engine.start()

                val bridge = TunToSocksBridge(
                    vpnFdInt = pfd.fd,
                    socksHost = "127.0.0.1",
                    socksPort = socksPort,
                    onLog = { msg -> appendLog(msg) }
                )
                tunBridge = bridge
                bridge.start()

                updateNotification("Connected (${config.tunnelMode.label})")
                appendLog("Tunnel active")
            } catch (e: Exception) {
                appendLog("Tunnel error: ${e.message ?: e.javaClass.simpleName}")
                stopTunnel()
            }
        }.start()
    }

    private fun stopTunnel() {
        isRunning.set(false)
        try {
            tunBridge?.stop()
        } catch (_: Exception) {
        }
        tunBridge = null

        try {
            sshEngine?.stop()
        } catch (_: Exception) {
        }
        sshEngine = null

        try {
            vpnInterface?.close()
        } catch (_: Exception) {
        }
        vpnInterface = null

        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        appendLog("VPN service stopped")
    }

    override fun onDestroy() {
        stopTunnel()
        super.onDestroy()
    }

    private fun buildNotification(statusText: String): Notification {
        createChannelIfNeeded()

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, TunnelVpnService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("TunnelForge SSH")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Disconnect", stopPending)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(statusText: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(statusText))
    }

    private fun createChannelIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "SSH VPN Tunnel",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    companion object {
        const val CHANNEL_ID = "tunnel_forge_ssh_channel"
        const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.example.sshtunnel.action.START"
        const val ACTION_STOP = "com.example.sshtunnel.action.STOP"

        const val EXTRA_HOST = "extra_host"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_USER = "extra_user"
        const val EXTRA_PASS = "extra_pass"
        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_PROXY = "extra_proxy"
        const val EXTRA_SNI = "extra_sni"
        const val EXTRA_PAYLOAD = "extra_payload"
        const val EXTRA_DNS1 = "extra_dns1"
        const val EXTRA_DNS2 = "extra_dns2"

        val logEntries = CopyOnWriteArrayList<String>()
        private val listeners = CopyOnWriteArrayList<(List<String>) -> Unit>()

        fun addLogListener(listener: (List<String>) -> Unit) {
            listeners.add(listener)
            listener(logEntries.toList())
        }

        fun removeLogListener(listener: (List<String>) -> Unit) {
            listeners.remove(listener)
        }

        fun appendLog(message: String) {
            val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            val line = "[$stamp] $message"
            logEntries.add(line)
            val snapshot = logEntries.toList()
            listeners.forEach { it(snapshot) }
        }

        fun clearLogs() {
            logEntries.clear()
            listeners.forEach { it(emptyList()) }
        }
    }
}
