package org.nadios.link.tier.root

import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import org.nadios.link.model.LinkJson
import org.nadios.link.model.RootExecAuditEntry

/**
 * Executes opt-in remote root shell commands via `su -c` with strict timeout and output caps.
 */
object RootShellExecutor {
    private const val MAX_STREAM_BYTES = 64 * 1024

    data class ExecutionResult(
        val json: String,
        val audit: RootExecAuditEntry,
    )

    fun execute(
        command: String,
        timeoutSecs: Long,
        allowed: Boolean,
    ): ExecutionResult {
        val now = System.currentTimeMillis()
        if (!allowed) {
            val audit = RootExecAuditEntry(
                timestampMs = now,
                command = command,
                exitCode = 403,
                durationMs = 0L,
                allowed = false,
            )
            return ExecutionResult(
                json = LinkJson.parseRootExecResponseJson(
                    ok = false,
                    exitCode = 403,
                    stdout = "",
                    stderr = "Remote root shell is disabled in Nadi Link settings",
                    durationMs = 0L,
                ),
                audit = audit,
            )
        }

        val t0 = System.nanoTime()
        val effectiveTimeout = timeoutSecs.coerceIn(1L, 60L)
        return try {
            val proc = ProcessBuilder("su", "-c", command).start()
            var stdoutText = ""
            var stderrText = ""
            val outThread = Thread {
                stdoutText = readCapped(proc.inputStream, MAX_STREAM_BYTES)
            }.apply { isDaemon = true; start() }
            val errThread = Thread {
                stderrText = readCapped(proc.errorStream, MAX_STREAM_BYTES)
            }.apply { isDaemon = true; start() }

            val done = proc.waitFor(effectiveTimeout, TimeUnit.SECONDS)
            if (!done) {
                proc.destroyForcibly()
            }
            outThread.join(500L)
            errThread.join(500L)

            val durationMs = (System.nanoTime() - t0) / 1_000_000L
            val exitCode = if (done) proc.exitValue() else 124
            if (!done && stderrText.isBlank()) {
                stderrText = "Command timed out after ${effectiveTimeout}s"
            }

            val audit = RootExecAuditEntry(
                timestampMs = now,
                command = command,
                exitCode = exitCode,
                durationMs = durationMs,
                allowed = true,
            )
            ExecutionResult(
                json = LinkJson.parseRootExecResponseJson(
                    ok = done && exitCode == 0,
                    exitCode = exitCode,
                    stdout = stdoutText,
                    stderr = stderrText,
                    durationMs = durationMs,
                ),
                audit = audit,
            )
        } catch (t: Throwable) {
            val durationMs = (System.nanoTime() - t0) / 1_000_000L
            val audit = RootExecAuditEntry(
                timestampMs = now,
                command = command,
                exitCode = -1,
                durationMs = durationMs,
                allowed = true,
            )
            ExecutionResult(
                json = LinkJson.parseRootExecResponseJson(
                    ok = false,
                    exitCode = -1,
                    stdout = "",
                    stderr = t.message ?: t.javaClass.simpleName,
                    durationMs = durationMs,
                ),
                audit = audit,
            )
        }
    }

    private fun readCapped(stream: InputStream, maxBytes: Int): String {
        val buf = ByteArray(4096)
        val out = java.io.ByteArrayOutputStream()
        var total = 0
        while (total < maxBytes) {
            val read = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (read <= 0) break
            out.write(buf, 0, read)
            total += read
        }
        return String(out.toByteArray(), StandardCharsets.UTF_8)
    }
}
