package org.nadios.link.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Restarts [LinkForegroundService] after device unlock (`BOOT_COMPLETED`) or app upgrade
 * (`MY_PACKAGE_REPLACED`) unless the user explicitly disabled the Link service.
 */
class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        if (LinkRepository.isServiceEnabledFlag(context)) {
            runCatching { LinkForegroundService.ensureStarted(context) }
        }
    }
}
