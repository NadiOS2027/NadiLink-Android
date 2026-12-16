package org.nadios.link.core

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.nadios.link.R
import org.nadios.link.ui.MainActivity

/**
 * Keeps the unified Rust-JNI `nadi_link_jni` engine running cleanly in-process,
 * holds a `WifiManager.MulticastLock` while active, and publishes a low-priority foreground notification.
 */
class LinkForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var multicastLock: WifiManager.MulticastLock? = null

    override fun onCreate() {
        super.onCreate()
        acquireMulticastLock()
        val repo = LinkRepository.getInstance(this)
        val initialNotification = buildNotification(0)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID,
                initialNotification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, initialNotification)
        }
        repo.startEngineAsync()

        serviceScope.launch {
            repo.uiState.collectLatest { state ->
                val onlineCount = state.snapshot.pairedPeers.count { it.connected }
                val nm = getSystemService(android.app.NotificationManager::class.java)
                nm?.notify(NOTIFICATION_ID, buildNotification(onlineCount))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            LinkRepository.getInstance(this).stopEngineSync()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        LinkRepository.getInstance(this).startEngineAsync()
        return START_STICKY
    }

    override fun onDestroy() {
        serviceScope.cancel()
        releaseMulticastLock()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (LinkRepository.isServiceEnabledFlag(applicationContext)) {
            runCatching { ensureStarted(applicationContext) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireMulticastLock() {
        runCatching {
            val wm = applicationContext.getSystemService(WifiManager::class.java) ?: return
            val lock = wm.createMulticastLock("NadiLinkMulticast").apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        }
        multicastLock = null
    }

    private fun buildNotification(onlineCount: Int): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            100,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val statusText = if (onlineCount > 0) {
            "$onlineCount Nadi PC(s) online"
        } else {
            "Listening for paired Nadi OS devices"
        }
        return Notification.Builder(this, LinkRepository.CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_link_status)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(statusText)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val NOTIFICATION_ID = 7001
        private const val ACTION_STOP = "org.nadios.link.ACTION_STOP_SERVICE"

        fun ensureStarted(context: Context) {
            val intent = Intent(context, LinkForegroundService::class.java)
            context.startForegroundService(intent)
        }
    }
}
