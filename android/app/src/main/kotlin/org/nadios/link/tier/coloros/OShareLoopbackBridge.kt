package org.nadios.link.tier.coloros

import android.content.Context
import android.util.Log
import io.github.libxposed.service.XposedService
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.Executors
import org.nadios.link.core.LinkForegroundService
import org.nadios.link.core.LinkRepository

/**
 * Authenticated IPv4 loopback bridge (`127.0.0.1`) between `org.nadios.link` and the
 * LSPosed-injected runtime inside `com.coloros.oshare`.
 *
 * ColorOS's `com.coloros.oshare` lacks `QUERY_ALL_PACKAGES` and has `forceQueryable=false`,
 * which prevents Android 11+ `AppsFilter` from resolving third-party `ContentProvider`s on
 * `org.nadios.link`. Using an authenticated loopback socket paired with libxposed
 * `RemotePreferences` bypasses package visibility restrictions while keeping access restricted
 * exclusively to the hooked `com.coloros.oshare` process.
 */
object OShareLoopbackBridge {
    private const val TAG = "OShareLoopbackBridge"

    const val PREF_GROUP = "nadi_oshare_bridge"
    const val KEY_PORT = "bridge_port"
    const val KEY_TOKEN = "bridge_token"
    const val DEFAULT_PORT = 45888

    const val METHOD_GET_SNAPSHOT = "GET_SNAPSHOT"
    const val METHOD_SEND_FILES = "SEND_FILES"
    const val METHOD_CANCEL_TRANSFER = "CANCEL_TRANSFER"

    private const val MAX_FILES_PER_BATCH = 500

    private val authToken: String = ByteArray(32).let { raw ->
        SecureRandom().nextBytes(raw)
        raw.joinToString("") { "%02x".format(it) }
    }
    private val authTokenBytes: ByteArray = authToken.toByteArray(Charsets.UTF_8)

    private val startLock = Any()
    private val workerPool = Executors.newCachedThreadPool()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var listeningPort: Int = 0

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var repository: LinkRepository? = null

    fun start(context: Context, repo: LinkRepository): Int {
        appContext = context.applicationContext
        repository = repo
        val existingPort = listeningPort
        val existingSocket = serverSocket
        if (existingPort > 0 && existingSocket != null && !existingSocket.isClosed) {
            publishToXposed(ColorOsDetector.currentXposedService())
            return existingPort
        }

        val boundPort = synchronized(startLock) {
            val currentSocket = serverSocket
            if (listeningPort > 0 && currentSocket != null && !currentSocket.isClosed) {
                return@synchronized listeningPort
            }
            val loopback = InetAddress.getByName("127.0.0.1")
            val socket = ServerSocket().apply { reuseAddress = true }
            try {
                socket.bind(InetSocketAddress(loopback, DEFAULT_PORT), 16)
            } catch (_: Exception) {
                socket.bind(InetSocketAddress(loopback, 0), 16)
            }
            serverSocket = socket
            listeningPort = socket.localPort
            Thread(
                { acceptLoop(socket) },
                "oshare-loopback-accept",
            ).apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "Started OShare loopback bridge on 127.0.0.1:$listeningPort")
            listeningPort
        }
        publishToXposed(ColorOsDetector.currentXposedService())
        return boundPort
    }

    fun publishToXposed(service: XposedService?) {
        val port = listeningPort
        if (service == null || port <= 0) return
        runCatching {
            val prefs = service.getRemotePreferences(PREF_GROUP)
            prefs.edit()
                .putInt(KEY_PORT, port)
                .putString(KEY_TOKEN, authToken)
                .apply()
            Log.i(TAG, "Published OShare loopback endpoint port=$port to Xposed RemotePreferences")
        }.onFailure { err ->
            Log.w(TAG, "Failed to publish OShare bridge config to Xposed RemotePreferences", err)
        }
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (_: Exception) {
                if (socket.isClosed) break
                continue
            }
            workerPool.execute { handleClient(client) }
        }
    }

    private fun handleClient(client: Socket) {
        client.use { socket ->
            runCatching {
                socket.soTimeout = 30_000
                val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
                val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))

                val presentedToken = input.readUTF()
                val authorized = MessageDigest.isEqual(
                    presentedToken.toByteArray(Charsets.UTF_8),
                    authTokenBytes,
                )
                if (!authorized) {
                    output.writeBoolean(false)
                    output.writeUTF("unauthorized")
                    output.flush()
                    return
                }

                val method = input.readUTF()
                val ctx = appContext
                val repo = repository
                if (ctx == null || repo == null) {
                    output.writeBoolean(false)
                    output.writeUTF("bridge not initialized")
                    output.flush()
                    return
                }

                when (method) {
                    METHOD_GET_SNAPSHOT -> handleGetSnapshot(ctx, repo, output)
                    METHOD_SEND_FILES -> {
                        socket.soTimeout = 300_000
                        handleSendFiles(ctx, repo, input, output)
                    }
                    METHOD_CANCEL_TRANSFER -> handleCancelTransfer(repo, input, output)
                    else -> {
                        output.writeBoolean(false)
                        output.writeUTF("unknown method: $method")
                        output.flush()
                    }
                }
            }.onFailure { err ->
                Log.w(TAG, "OShare loopback bridge request failed", err)
            }
        }
    }

    private fun handleGetSnapshot(
        ctx: Context,
        repo: LinkRepository,
        output: DataOutputStream,
    ) {
        runCatching { LinkForegroundService.ensureStarted(ctx) }
        if (!repo.uiState.value.engineStarted) {
            repo.startEngineSync()
        } else {
            repo.refreshSnapshotSync()
        }
        val jsonBytes = repo.currentSnapshotJsonFast().toByteArray(Charsets.UTF_8)
        output.writeBoolean(true)
        output.writeInt(jsonBytes.size)
        output.write(jsonBytes)
        output.flush()
    }

    private fun handleSendFiles(
        ctx: Context,
        repo: LinkRepository,
        input: DataInputStream,
        output: DataOutputStream,
    ) {
        val peerId = input.readUTF()
        val count = input.readInt().coerceIn(0, MAX_FILES_PER_BATCH)
        val stageDir = File(ctx.cacheDir, "oshare_staging").apply { mkdirs() }
        val stagedPaths = mutableListOf<String>()
        val buffer = ByteArray(64 * 1024)

        try {
            for (i in 0 until count) {
                val rawName = input.readUTF()
                val size = input.readLong()
                if (size < 0L) {
                    throw IllegalArgumentException("Negative file length for $rawName")
                }
                val safeName = rawName.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "file_$i" }
                val dest = File(stageDir, "${UUID.randomUUID().toString().take(8)}_$safeName")
                FileOutputStream(dest).use { fileOut ->
                    var remaining = size
                    while (remaining > 0L) {
                        val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                        val n = input.read(buffer, 0, toRead)
                        if (n < 0) {
                            throw EOFException("Unexpected EOF streaming $rawName ($remaining bytes left)")
                        }
                        fileOut.write(buffer, 0, n)
                        remaining -= n
                    }
                }
                stagedPaths.add(dest.absolutePath)
            }

            if (peerId.isBlank() || stagedPaths.isEmpty()) {
                output.writeBoolean(false)
                output.writeUTF("Missing peer_id or files")
                output.flush()
                return
            }

            val (ok, err) = repo.sendFilesSync(peerId, stagedPaths)
            output.writeBoolean(ok)
            output.writeUTF(err.orEmpty())
            output.flush()
        } finally {
            stagedPaths.forEach { File(it).delete() }
        }
    }

    private fun handleCancelTransfer(
        repo: LinkRepository,
        input: DataInputStream,
        output: DataOutputStream,
    ) {
        val batchId = input.readUTF()
        if (batchId.isNotBlank()) {
            repo.cancelTransfer(batchId)
        }
        output.writeBoolean(true)
        output.writeUTF("")
        output.flush()
    }
}
