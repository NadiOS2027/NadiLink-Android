package org.nadios.link.tier.coloros

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import org.nadios.link.model.LinkContract

/**
 * Binder ContentProvider (`org.nadios.link.fluidcloud`) allowing hooked `com.coloros.oshare`
 * to publish Live Updates progress through the main `org.nadios.link` app cleanly.
 */
class FluidCloudProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        enforceAllowedCaller()
        val ctx = context ?: return Bundle().apply { putBoolean("ok", false) }
        return when (method) {
            METHOD_POST -> {
                val payload = FluidCloudPayload.fromBundle(extras)
                if (payload == null) {
                    Bundle().apply { putBoolean("ok", false) }
                } else {
                    FluidCloudController.postOrUpdate(ctx, payload)
                    Bundle().apply { putBoolean("ok", true) }
                }
            }
            METHOD_DISMISS -> {
                val slot = FluidSlot.fromName(extras?.getString(FluidCloudPayload.KEY_SLOT) ?: arg)
                val token = extras?.getLong(FluidCloudPayload.KEY_TOKEN, 0L) ?: 0L
                FluidCloudController.dismiss(ctx, slot, token)
                Bundle().apply { putBoolean("ok", true) }
            }
            else -> Bundle().apply {
                putBoolean("ok", false)
                putString("error", "Unknown method: $method")
            }
        }
    }

    private fun enforceAllowedCaller() {
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid() || uid == 0 || uid == Process.SYSTEM_UID) return
        val pkg = callingPackage ?: context?.packageManager?.getPackagesForUid(uid)?.firstOrNull()
        if (pkg == LinkContract.APP_PACKAGE || pkg == LinkContract.OSHARE_PACKAGE) return
        throw SecurityException("Unauthorized FluidCloud caller: pkg=$pkg uid=$uid")
    }

    override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?): Int = 0

    companion object {
        const val AUTHORITY = "org.nadios.link.fluidcloud"
        val CONTENT_URI: Uri = Uri.parse("content://$AUTHORITY")
        const val METHOD_POST = "post"
        const val METHOD_DISMISS = "dismiss"
    }
}
