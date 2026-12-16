package org.nadios.link.tier.coloros.xposed

import android.app.Application
import android.util.Log
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import org.nadios.link.model.LinkContract

/**
 * Optional Tier 2 ColorOS LSPosed entry targeting ONLY `com.coloros.oshare`
 * (SystemUI two-finger swipe gestures were intentionally removed).
 */
class LinkXposedEntry : XposedModule() {

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        log(Log.INFO, "NadiLink", "Link to Nadi OS Xposed module loaded in ${param.processName} API $apiVersion")
        if (param.processName == "com.coloros.oshare") {
            OShareLanRuntime.attachRemotePrefs(
                runCatching {
                    getRemotePreferences(org.nadios.link.tier.coloros.OShareLoopbackBridge.PREF_GROUP)
                }.getOrNull(),
            )
        }
    }

    override fun onPackageLoaded(param: PackageLoadedParam) {
        if (!param.isFirstPackage) return
        if (param.packageName == LinkContract.OSHARE_PACKAGE) {
            log(Log.INFO, "NadiLink", "Installing isolated ColorOS OShare LAN hooks")
            OShareHookInstaller.install(this, param.defaultClassLoader)
        }
    }

    override fun onHotReloading(param: HotReloadingParam): Boolean {
        val savedApp = OShareLanRuntime.shutdownForHotReload() ?: currentApplicationFallback()
        param.setSavedInstanceState(savedApp)
        return true
    }

    override fun onHotReloaded(param: HotReloadedParam) {
        param.oldHookHandles.forEach { it.unhook() }
        val app = (param.savedInstanceState as? Application) ?: currentApplicationFallback()
        val cl = app?.classLoader ?: Thread.currentThread().contextClassLoader ?: return
        if (param.processName == LinkContract.OSHARE_PACKAGE) {
            OShareLanRuntime.attachRemotePrefs(
                runCatching {
                    getRemotePreferences(org.nadios.link.tier.coloros.OShareLoopbackBridge.PREF_GROUP)
                }.getOrNull(),
            )
            OShareHookInstaller.install(this, cl)
            if (app != null) {
                OShareLanRuntime.initialize(app, cl)
            }
        }
    }

    private fun currentApplicationFallback(): Application? =
        runCatching {
            val at = Class.forName("android.app.ActivityThread")
            at.getMethod("currentApplication").invoke(null) as? Application
        }.getOrNull()
}
