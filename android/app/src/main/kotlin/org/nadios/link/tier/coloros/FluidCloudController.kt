package org.nadios.link.tier.coloros

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import org.nadios.link.R
import org.nadios.link.ui.MainActivity

enum class FluidSlot(val notificationId: Int) {
    CLIPBOARD(7101),
    FILE_SEND(7102),
    FILE_RECEIVE(7103),
    ;

    companion object {
        fun fromName(raw: String?): FluidSlot = entries.firstOrNull { it.name == raw } ?: CLIPBOARD
    }
}

enum class FluidAction {
    CLIP_PUSH,
    CLIP_PULL,
    FILE_SEND,
    FILE_RECEIVE,
    ;

    companion object {
        fun fromName(raw: String?): FluidAction = entries.firstOrNull { it.name == raw } ?: CLIP_PUSH
    }
}

enum class FluidPhase {
    PROGRESS,
    DONE,
    ERROR,
    CANCELLED,
    ;

    companion object {
        fun fromName(raw: String?): FluidPhase = entries.firstOrNull { it.name == raw } ?: PROGRESS
    }
}

data class FluidCloudPayload(
    val slot: FluidSlot,
    val action: FluidAction,
    val phase: FluidPhase,
    val capsuleText: String,
    val title: String,
    val detail: String,
    val progress: Int,
    val milestone: Boolean,
    val autoDismissMs: Long,
    val token: Long = 0L,
) {
    fun toBundle(): Bundle = Bundle().apply {
        putString(KEY_SLOT, slot.name)
        putString(KEY_ACTION, action.name)
        putString(KEY_PHASE, phase.name)
        putString(KEY_CAPSULE_TEXT, capsuleText)
        putString(KEY_TITLE, title)
        putString(KEY_DETAIL, detail)
        putInt(KEY_PROGRESS, progress)
        putBoolean(KEY_MILESTONE, milestone)
        putLong(KEY_AUTO_DISMISS_MS, autoDismissMs)
        putLong(KEY_TOKEN, token)
    }

    companion object {
        const val KEY_SLOT = "slot"
        const val KEY_ACTION = "action"
        const val KEY_PHASE = "phase"
        const val KEY_CAPSULE_TEXT = "capsule_text"
        const val KEY_TITLE = "title"
        const val KEY_DETAIL = "detail"
        const val KEY_PROGRESS = "progress"
        const val KEY_MILESTONE = "milestone"
        const val KEY_AUTO_DISMISS_MS = "auto_dismiss_ms"
        const val KEY_TOKEN = "token"

        fun fromBundle(bundle: Bundle?): FluidCloudPayload? {
            bundle ?: return null
            return FluidCloudPayload(
                slot = FluidSlot.fromName(bundle.getString(KEY_SLOT)),
                action = FluidAction.fromName(bundle.getString(KEY_ACTION)),
                phase = FluidPhase.fromName(bundle.getString(KEY_PHASE)),
                capsuleText = bundle.getString(KEY_CAPSULE_TEXT, ""),
                title = bundle.getString(KEY_TITLE, ""),
                detail = bundle.getString(KEY_DETAIL, ""),
                progress = bundle.getInt(KEY_PROGRESS, -1),
                milestone = bundle.getBoolean(KEY_MILESTONE, false),
                autoDismissMs = bundle.getLong(KEY_AUTO_DISMISS_MS, 0L),
                token = bundle.getLong(KEY_TOKEN, 0L),
            )
        }
    }
}

/**
 * Posts Android 16+ Promoted Live Updates notifications (`Fluid Cloud` / 流体云 on ColorOS 16+)
 * and degrades gracefully to standard low-noise notifications on other Android 12–15 devices.
 */
object FluidCloudController {
    const val CHANNEL_ID = "nadi_link_fluid_cloud"
    const val CLIP_DONE_DISMISS_MS = 4500L
    const val TRANSFER_DONE_DISMISS_MS = 5000L

    private const val COLOR_PROGRESS = 0xFF0E5A58.toInt()
    private const val COLOR_DONE = 0xFF1B8A5A.toInt()
    private const val COLOR_ERROR = 0xFFBA1A1A.toInt()
    private const val COLOR_CANCELLED = 0xFF795548.toInt()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val generations = ConcurrentHashMap<FluidSlot, AtomicLong>()
    private val lastTokens = ConcurrentHashMap<FluidSlot, Long>()
    private val pendingDismiss = ConcurrentHashMap<FluidSlot, Runnable>()

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val existing = nm.getNotificationChannel(CHANNEL_ID)
        if (existing != null && existing.importance >= NotificationManager.IMPORTANCE_DEFAULT) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notification_fluid_channel),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    fun areNotificationsEnabled(context: Context): Boolean {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!nm.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= 33) {
            return context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    @SuppressLint("NewApi")
    fun postOrUpdate(context: Context, payload: FluidCloudPayload) {
        val appCtx = context.applicationContext ?: context
        if (!areNotificationsEnabled(appCtx)) return
        ensureChannel(appCtx)
        val nm = appCtx.getSystemService(NotificationManager::class.java) ?: return

        val gen = generations.computeIfAbsent(payload.slot) { AtomicLong(0L) }.incrementAndGet()
        if (payload.token != 0L) {
            lastTokens[payload.slot] = payload.token
        } else {
            lastTokens.remove(payload.slot)
        }
        pendingDismiss.remove(payload.slot)?.let { mainHandler.removeCallbacks(it) }

        val launchIntent = Intent(appCtx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pi = PendingIntent.getActivity(
            appCtx,
            payload.slot.notificationId,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val iconRes = when (payload.phase) {
            FluidPhase.DONE -> R.drawable.ic_fluid_done
            FluidPhase.ERROR -> R.drawable.ic_fluid_error
            FluidPhase.CANCELLED -> R.drawable.ic_link_status
            FluidPhase.PROGRESS -> when (payload.action) {
                FluidAction.FILE_SEND -> R.drawable.ic_fluid_file_send
                FluidAction.FILE_RECEIVE -> R.drawable.ic_fluid_file_receive
                FluidAction.CLIP_PUSH -> R.drawable.ic_tile_push_clip
                FluidAction.CLIP_PULL -> R.drawable.ic_tile_pull_clip
            }
        }

        val color = when (payload.phase) {
            FluidPhase.PROGRESS -> COLOR_PROGRESS
            FluidPhase.DONE -> COLOR_DONE
            FluidPhase.ERROR -> COLOR_ERROR
            FluidPhase.CANCELLED -> COLOR_CANCELLED
        }

        val builder = Notification.Builder(appCtx, CHANNEL_ID)
            .setSmallIcon(iconRes)
            .setContentTitle(payload.title)
            .setContentText(payload.detail)
            .setColor(color)
            .setContentIntent(pi)
            .setOnlyAlertOnce(!payload.milestone)
            .setOngoing(payload.phase == FluidPhase.PROGRESS)
            .setAutoCancel(payload.phase != FluidPhase.PROGRESS)

        if (payload.phase == FluidPhase.PROGRESS) {
            if (payload.progress in 0..100) {
                builder.setProgress(100, payload.progress, false)
            } else {
                builder.setProgress(0, 0, true)
            }
        }

        if (Build.VERSION.SDK_INT >= 36) {
            runCatching {
                val extraMethod = Notification.Builder::class.java.getMethod("setShortCriticalText", CharSequence::class.java)
                if (payload.capsuleText.isNotBlank()) {
                    extraMethod.invoke(builder, payload.capsuleText)
                }
                val promotedMethod = Notification.Builder::class.java.getMethod("setRequestPromotedOngoing", Boolean::class.javaPrimitiveType)
                promotedMethod.invoke(builder, payload.phase == FluidPhase.PROGRESS)
            }
        }

        nm.notify(payload.slot.notificationId, builder.build())

        if (payload.autoDismissMs > 0L) {
            val task = Runnable {
                val curGen = generations[payload.slot]?.get() ?: 0L
                if (curGen == gen) {
                    nm.cancel(payload.slot.notificationId)
                }
            }
            pendingDismiss[payload.slot] = task
            mainHandler.postDelayed(task, payload.autoDismissMs)
        }
    }

    fun dismiss(context: Context, slot: FluidSlot, expectedToken: Long = 0L) {
        val currentToken = lastTokens[slot] ?: 0L
        if (expectedToken != 0L && currentToken != expectedToken) return
        pendingDismiss.remove(slot)?.let { mainHandler.removeCallbacks(it) }
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.cancel(slot.notificationId)
    }
}
