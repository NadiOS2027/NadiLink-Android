package org.nadios.link.tier.coloros

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import org.nadios.link.model.LinkContract

/**
 * Dispatcher used both inside `org.nadios.link` and inside hooked `com.coloros.oshare`
 * (over Binder IPC to `FluidCloudProvider`).
 */
object FluidCloudBridge {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val tokenSeq = AtomicLong(0L)
    private val pendingIpcDismiss = ConcurrentHashMap<FluidSlot, Runnable>()
    private val ipcExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nadi-fluid-bridge").apply { isDaemon = true }
    }

    fun showTransferProgress(
        context: Context,
        direction: String,
        peerName: String,
        summary: String,
        percent: Int,
        isMilestone: Boolean,
    ) {
        val isSend = direction.equals("send", ignoreCase = true)
        val slot = if (isSend) FluidSlot.FILE_SEND else FluidSlot.FILE_RECEIVE
        val action = if (isSend) FluidAction.FILE_SEND else FluidAction.FILE_RECEIVE
        val p = percent.coerceIn(0, 100)
        dispatch(
            context,
            FluidCloudPayload(
                slot = slot,
                action = action,
                phase = FluidPhase.PROGRESS,
                capsuleText = if (isSend) "↑$p%" else "↓$p%",
                title = if (isSend) "Sending to $peerName" else "Receiving from $peerName",
                detail = summary,
                progress = p,
                milestone = isMilestone,
                autoDismissMs = 0L,
            ),
        )
    }

    fun showTransferDone(
        context: Context,
        direction: String,
        peerName: String,
        summary: String,
    ) {
        val isSend = direction.equals("send", ignoreCase = true)
        val slot = if (isSend) FluidSlot.FILE_SEND else FluidSlot.FILE_RECEIVE
        val action = if (isSend) FluidAction.FILE_SEND else FluidAction.FILE_RECEIVE
        dispatch(
            context,
            FluidCloudPayload(
                slot = slot,
                action = action,
                phase = FluidPhase.DONE,
                capsuleText = if (isSend) "Sent" else "Saved",
                title = if (isSend) "Sent to $peerName" else "Saved from $peerName",
                detail = summary,
                progress = 100,
                milestone = true,
                autoDismissMs = FluidCloudController.TRANSFER_DONE_DISMISS_MS,
            ),
        )
    }

    fun showTransferError(
        context: Context,
        direction: String,
        peerName: String,
        error: String,
    ) {
        val isSend = direction.equals("send", ignoreCase = true)
        val slot = if (isSend) FluidSlot.FILE_SEND else FluidSlot.FILE_RECEIVE
        val action = if (isSend) FluidAction.FILE_SEND else FluidAction.FILE_RECEIVE
        dispatch(
            context,
            FluidCloudPayload(
                slot = slot,
                action = action,
                phase = FluidPhase.ERROR,
                capsuleText = "Error",
                title = if (isSend) "Send to $peerName failed" else "Receive failed",
                detail = error,
                progress = 0,
                milestone = true,
                autoDismissMs = FluidCloudController.TRANSFER_DONE_DISMISS_MS,
            ),
        )
    }

    fun showClipboardFeedback(
        context: Context,
        isPush: Boolean,
        title: String,
        detail: String,
        isError: Boolean = false,
    ) {
        dispatch(
            context,
            FluidCloudPayload(
                slot = FluidSlot.CLIPBOARD,
                action = if (isPush) FluidAction.CLIP_PUSH else FluidAction.CLIP_PULL,
                phase = if (isError) FluidPhase.ERROR else FluidPhase.DONE,
                capsuleText = if (isError) "Error" else if (isPush) "Pushed" else "Pulled",
                title = title,
                detail = detail,
                progress = if (isError) 0 else 100,
                milestone = true,
                autoDismissMs = FluidCloudController.CLIP_DONE_DISMISS_MS,
            ),
        )
    }

    fun dispatch(context: Context, payload: FluidCloudPayload) {
        val appCtx = context.applicationContext ?: context
        if (appCtx.packageName == LinkContract.APP_PACKAGE) {
            FluidCloudController.postOrUpdate(appCtx, payload)
            return
        }

        val token = tokenSeq.incrementAndGet()
        val tagged = payload.copy(token = token)
        pendingIpcDismiss.remove(payload.slot)?.let { mainHandler.removeCallbacks(it) }

        ipcExecutor.execute {
            runCatching {
                appCtx.contentResolver.call(
                    FluidCloudProvider.CONTENT_URI,
                    FluidCloudProvider.METHOD_POST,
                    null,
                    tagged.toBundle(),
                )
            }
        }

        if (tagged.autoDismissMs > 0L) {
            val task = Runnable {
                ipcExecutor.execute {
                    runCatching {
                        appCtx.contentResolver.call(
                            FluidCloudProvider.CONTENT_URI,
                            FluidCloudProvider.METHOD_DISMISS,
                            tagged.slot.name,
                            Bundle().apply {
                                putString(FluidCloudPayload.KEY_SLOT, tagged.slot.name)
                                putLong(FluidCloudPayload.KEY_TOKEN, token)
                            },
                        )
                    }
                }
            }
            pendingIpcDismiss[payload.slot] = task
            mainHandler.postDelayed(task, tagged.autoDismissMs + 150L)
        }
    }
}
