package org.nadios.link.tier.root

import java.util.concurrent.TimeUnit
import org.nadios.link.model.RootStatus

object RootEnvironmentDetector {
    fun detect(): RootStatus {
        val suVersion = runSuCommand("--version", timeoutSecs = 3L)
        if (suVersion != null) {
            return RootStatus(available = true, detail = suVersion.ifEmpty { "su available" })
        }
        val uidOut = runSuCommand("-c id", timeoutSecs = 3L)
        if (uidOut != null && uidOut.contains("uid=0")) {
            return RootStatus(available = true, detail = uidOut)
        }
        return RootStatus(available = false, detail = "No root binary (su) detected")
    }

    private fun runSuCommand(args: String, timeoutSecs: Long): String? {
        return try {
            val parts = listOf("su") + args.split(' ').filter { it.isNotBlank() }
            val proc = ProcessBuilder(parts)
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(timeoutSecs, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return null
            }
            if (proc.exitValue() == 0) {
                proc.inputStream.bufferedReader().readText().trim().lineSequence().firstOrNull().orEmpty()
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
    }
}
