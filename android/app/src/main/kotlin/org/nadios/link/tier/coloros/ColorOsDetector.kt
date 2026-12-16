package org.nadios.link.tier.coloros

import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.atomic.AtomicReference
import org.nadios.link.model.ColorOsStatus
import org.nadios.link.model.LinkContract

/**
 * Detects ColorOS / OPlus ROM traits, `com.coloros.oshare`, optional LSPosed OShare scope,
 * and Android 16+ Fluid Cloud promoted live notification capability without crashing on AOSP.
 */
object ColorOsDetector {
    private val serviceRef = AtomicReference<XposedService?>(null)
    @Volatile
    private var registered = false

    fun currentXposedService(): XposedService? = serviceRef.get()

    fun ensureXposedListener(onChanged: () -> Unit) {
        if (registered) return
        registered = true
        runCatching {
            XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
                override fun onServiceBind(service: XposedService) {
                    serviceRef.set(service)
                    onChanged()
                }

                override fun onServiceDied(service: XposedService) {
                    if (serviceRef.compareAndSet(service, null)) {
                        onChanged()
                    }
                }
            })
        }
    }

    fun detect(context: Context): ColorOsStatus {
        val oplusVer = readSystemProp("ro.build.version.oplusrom")
            .ifEmpty { readSystemProp("ro.build.version.opporom") }
        val manufacturer = Build.MANUFACTURER.lowercase()
        val isColorOs = oplusVer.isNotEmpty() ||
            manufacturer.contains("oppo") ||
            manufacturer.contains("oneplus") ||
            manufacturer.contains("realme")

        val hasOShare = isPackageInstalled(context, LinkContract.OSHARE_PACKAGE)
        val service = serviceRef.get()
        val xposedConnected = service != null
        val oshareScoped = runCatching {
            service?.scope?.contains(LinkContract.OSHARE_PACKAGE) == true
        }.getOrDefault(false)

        val fluidSupported = Build.VERSION.SDK_INT >= 36 && runCatching {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm != null && nm.canPostPromotedNotifications()
        }.getOrDefault(false)

        return ColorOsStatus(
            isColorOs = isColorOs,
            romVersion = oplusVer.ifEmpty { if (isColorOs) Build.DISPLAY else "" },
            hasOShareApp = hasOShare,
            xposedServiceConnected = xposedConnected,
            oshareHookEnabled = hasOShare && xposedConnected && oshareScoped,
            fluidCloudSupported = fluidSupported,
        )
    }

    private fun isPackageInstalled(context: Context, pkg: String): Boolean {
        return try {
            context.packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun readSystemProp(key: String): String {
        return try {
            val sp = Class.forName("android.os.SystemProperties")
            val m = sp.getMethod("get", String::class.java, String::class.java)
            (m.invoke(null, key, "") as? String).orEmpty().trim()
        } catch (_: Throwable) {
            ""
        }
    }
}
