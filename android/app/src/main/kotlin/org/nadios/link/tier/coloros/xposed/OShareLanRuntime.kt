package org.nadios.link.tier.coloros.xposed

import android.app.Application
import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import android.os.SystemClock
import android.provider.OpenableColumns
import android.content.SharedPreferences
import android.util.Log
import android.util.SparseArray
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.nadios.link.model.AndroidLinkSnapshot
import org.nadios.link.model.LinkContract
import org.nadios.link.model.LinkJson
import org.nadios.link.model.PairedPeerStatus
import org.nadios.link.tier.coloros.OShareLoopbackBridge

/**
 * Injects paired online Nadi OS PCs into ColorOS `v9.a` DeviceManager (`v9.d` entries) +
 * `DirectShareServer`, and relays sent files cleanly to `OShareBridgeProvider` via Binder FDs.
 */
object OShareLanRuntime {
    private val sendExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nadi-oshare-lan-send").apply { isDaemon = true }
    }
    private val fetchExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nadi-oshare-status-fetch").apply { isDaemon = true }
    }
    private val fetchInFlight = AtomicBoolean(false)
    private val activeCancelled = ConcurrentHashMap<String, AtomicBoolean>()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var appClassLoader: ClassLoader? = null

    @Volatile
    private var snapshot: AndroidLinkSnapshot = AndroidLinkSnapshot()

    @Volatile
    private var lastFetchMs: Long = 0L

    @Volatile
    private var pcBitmapCache: Bitmap? = null

    @Volatile
    private var remotePrefs: SharedPreferences? = null

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == OShareLoopbackBridge.KEY_PORT || key == OShareLoopbackBridge.KEY_TOKEN) {
            Log.i("NadiLinkOShare", "Received updated OShare loopback endpoint from RemotePreferences")
            triggerBackgroundRefresh()
        }
    }

    fun attachRemotePrefs(prefs: SharedPreferences?) {
        val prev = remotePrefs
        if (prev === prefs) return
        runCatching { prev?.unregisterOnSharedPreferenceChangeListener(prefsListener) }
        remotePrefs = prefs
        runCatching { prefs?.registerOnSharedPreferenceChangeListener(prefsListener) }
        if (appContext != null) {
            triggerBackgroundRefresh()
        }
    }

    private fun readLoopbackEndpoint(): Pair<Int, String>? {
        val prefs = remotePrefs ?: return null
        val port = runCatching { prefs.getInt(OShareLoopbackBridge.KEY_PORT, 0) }.getOrDefault(0)
        val token = runCatching { prefs.getString(OShareLoopbackBridge.KEY_TOKEN, null) }.getOrNull().orEmpty()
        if (port <= 0 || token.isBlank()) return null
        return port to token
    }

    fun initialize(context: Context, classLoader: ClassLoader) {
        appClassLoader = classLoader
        if (appContext == null) {
            appContext = context.applicationContext ?: context
            Log.i("NadiLinkOShare", "Initialized ColorOS OShare LAN integration runtime")
        }
        triggerBackgroundRefresh()
        syncVirtualDevicesToManager()
    }

    fun shutdownForHotReload(): Application? {
        val prevApp = appContext as? Application
        appContext = null
        appClassLoader = null
        return prevApp
    }

    private fun onlinePeers(): List<PairedPeerStatus> = snapshot.pairedPeers.filter { it.connected }

    private fun fetchSnapshotSyncInternal(): AndroidLinkSnapshot? {
        appContext ?: return null
        val (port, token) = readLoopbackEndpoint() ?: run {
            Log.i("NadiLinkOShare", "OShare loopback endpoint not published yet in RemotePreferences")
            return null
        }
        return runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 3_000)
                socket.soTimeout = 10_000
                val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
                output.writeUTF(token)
                output.writeUTF(OShareLoopbackBridge.METHOD_GET_SNAPSHOT)
                output.flush()

                val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
                val ok = input.readBoolean()
                if (!ok) {
                    val err = input.readUTF()
                    throw IllegalStateException("OShare bridge GET_SNAPSHOT failed: $err")
                }
                val len = input.readInt().coerceIn(0, 2 * 1024 * 1024)
                val bytes = ByteArray(len)
                input.readFully(bytes)
                val json = String(bytes, StandardCharsets.UTF_8)
                LinkJson.parseSnapshot(json)?.also { snap ->
                    snapshot = snap
                    lastFetchMs = SystemClock.elapsedRealtime()
                }
            }
        }.onFailure { err ->
            Log.w("NadiLinkOShare", "OShare loopback snapshot fetch failed (port=$port)", err)
        }.getOrNull()
    }

    private fun triggerBackgroundRefresh() {
        if (!fetchInFlight.compareAndSet(false, true)) return
        fetchExecutor.execute {
            try {
                if (fetchSnapshotSyncInternal() != null) {
                    syncVirtualDevicesToManager()
                }
            } finally {
                fetchInFlight.set(false)
            }
        }
    }

    fun hasOnlinePeer(): Boolean {
        if (SystemClock.elapsedRealtime() - lastFetchMs > 3000L) {
            triggerBackgroundRefresh()
        }
        return onlinePeers().isNotEmpty()
    }

    fun isPeerOnline(bleMac: String?): Boolean {
        val id = LinkContract.parseDeviceIdFromOshareMac(bleMac) ?: return false
        return onlinePeers().any { it.deviceId == id }
    }

    fun currentOnlineDeviceList(deviceList: List<*>?): Boolean {
        if (deviceList == null) return false
        return deviceList.any { item ->
            val mac = invokeNoArg(item, "a") as? String
            mac?.startsWith(LinkContract.OSHARE_MAC_PREFIX) == true
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun resolveDeviceMap(dmClass: Class<*>, dm: Any): MutableMap<String, Any>? {
        val field = runCatching { dmClass.getDeclaredField("a") }
            .getOrElse { dmClass.getDeclaredField("f24124a") }
        field.isAccessible = true
        return field.get(dm) as? MutableMap<String, Any>
    }

    private fun upsertOnlineDevices(cl: ClassLoader, dmClass: Class<*>, dm: Any): Boolean {
        val map = resolveDeviceMap(dmClass, dm) ?: return false
        val online = onlinePeers()
        val wantedKeys = online.map { LinkContract.oshareVirtualMac(it.deviceId) }.toSet()
        var changed = false

        val toRemove = map.keys.filter {
            it.startsWith(LinkContract.OSHARE_MAC_PREFIX) && !wantedKeys.contains(it)
        }
        for (k in toRemove) {
            if (map.remove(k) != null) {
                changed = true
            }
        }

        val nowMs = System.currentTimeMillis()
        for (peer in online) {
            val key = LinkContract.oshareVirtualMac(peer.deviceId)
            val wantSub = subtitleForPeer(peer)
            val existing = map[key]
            if (existing != null) {
                val curName = invokeNoArg(existing, "j") as? String
                val curSub = invokeNoArg(existing, "d0") as? String
                if (curName != peer.deviceName) {
                    invokeOneArg(existing, "F", peer.deviceName)
                    changed = true
                }
                if (curSub != wantSub) {
                    invokeOneArg(existing, "G0", wantSub)
                    changed = true
                }
                invokeOneArg(existing, "O", 8)
                invokeOneArg(existing, "E", nowMs.toString())
            } else {
                createVirtualPcDevice(cl, peer)?.let { dev ->
                    map[key] = dev
                    changed = true
                }
            }
        }
        return changed
    }

    fun syncVirtualDevicesToManager() {
        val cl = appClassLoader ?: return
        runCatching {
            val dmClass = cl.loadClass("v9.a")
            val dm = dmClass.getMethod("h").invoke(null) ?: return
            upsertOnlineDevices(cl, dmClass, dm)
            Handler(Looper.getMainLooper()).post {
                runCatching { dmClass.getMethod("r").invoke(dm) }
            }
        }.onFailure { err ->
            Log.w("NadiLinkOShare", "Failed syncing virtual PC devices to v9.a", err)
        }
    }

    fun refreshVirtualDevicesTtl() {
        if (SystemClock.elapsedRealtime() - lastFetchMs > 3000L) {
            triggerBackgroundRefresh()
        }
        val cl = appClassLoader ?: return
        runCatching {
            val dmClass = cl.loadClass("v9.a")
            val dm = dmClass.getMethod("h").invoke(null) ?: return
            val changed = upsertOnlineDevices(cl, dmClass, dm)
            if (changed) {
                Handler(Looper.getMainLooper()).post {
                    runCatching { dmClass.getMethod("r").invoke(dm) }
                }
            }
        }
    }

    fun ensureSyncedForDeviceQuery() {
        val cl = appClassLoader ?: return
        val stale = SystemClock.elapsedRealtime() - lastFetchMs > 2000L || snapshot.pairedPeers.isEmpty()
        if (stale) {
            if (Looper.myLooper() != Looper.getMainLooper()) {
                fetchSnapshotSyncInternal()
            } else {
                triggerBackgroundRefresh()
            }
        }
        runCatching {
            val dmClass = cl.loadClass("v9.a")
            val dm = dmClass.getMethod("h").invoke(null) ?: return
            upsertOnlineDevices(cl, dmClass, dm)
        }.onFailure { err ->
            Log.w("NadiLinkOShare", "Failed ensuring virtual PC sync on query", err)
        }
    }

    private fun subtitleForPeer(peer: PairedPeerStatus): String =
        peer.ip?.let { "连接到 Nadi OS · $it" } ?: "连接到 Nadi OS · 局域网"

    private fun createVirtualPcDevice(cl: ClassLoader, peer: PairedPeerStatus): Any? {
        val devClass = runCatching { cl.loadClass("v9.d") }
            .getOrElse { cl.loadClass("l9.b") }
        val dev = devClass.getConstructor().newInstance()
        val mac = LinkContract.oshareVirtualMac(peer.deviceId)
        val icon = getOrCreatePcBitmap()
        val nowMs = System.currentTimeMillis()

        invokeOneArg(dev, "w", mac)
        invokeOneArg(dev, "P", "02:00:00:00:00:01")
        invokeOneArg(dev, "F", peer.deviceName)
        invokeOneArg(dev, "w0", 5)
        invokeOneArg(dev, "M", 802)
        invokeOneArg(dev, "O", 8)
        invokeOneArg(dev, "G0", subtitleForPeer(peer))
        invokeOneArg(dev, "D0", true)
        invokeOneArg(dev, "A", icon)
        invokeOneArg(dev, "t0", icon)
        invokeOneArg(dev, "D", nowMs)
        invokeOneArg(dev, "E", nowMs.toString())
        invokeOneArg(dev, "H", 0)
        invokeOneArg(dev, "J", 0)
        invokeOneArg(dev, "K", 1)

        val idleState = enumConstant(cl, "com.oplus.oshare.OplusOshareState", "IDLE")
        if (idleState != null) {
            invokeOneArg(dev, "I", idleState)
        }
        return dev
    }

    private fun getOrCreatePcBitmap(): Bitmap {
        pcBitmapCache?.let { return it }
        val size = 128
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF0E5A58.toInt()
            style = Paint.Style.FILL
        }
        canvas.drawCircle(size / 2f, size / 2f, size * 0.46f, bgPaint)

        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 6f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        canvas.drawRoundRect(RectF(32f, 38f, 96f, 78f), 6f, 6f, strokePaint)
        canvas.drawLine(24f, 88f, 104f, 88f, strokePaint)

        pcBitmapCache = bmp
        return bmp
    }

    fun dispatchWhenBtOffIfNeeded(
        directShareServer: Any,
        sparseArray: SparseArray<*>,
        deviceList: List<*>,
    ) {
        val cl = appClassLoader ?: return
        runCatching {
            val btMgrClass = cl.loadClass("com.oplus.oshare.utils.j")
            val inst = runCatching { btMgrClass.getMethod("c").invoke(null) }
                .getOrElse {
                    val companion = runCatching { btMgrClass.getField("a") }
                        .getOrElse { btMgrClass.getField("f12100a") }
                        .get(null)
                    companion.javaClass.getMethod("a").invoke(companion)
                }
            val btOn = inst.javaClass.getMethod("h").invoke(inst) as? Boolean ?: true
            if (btOn) return

            if (!currentOnlineDeviceList(deviceList)) return

            val directCls = directShareServer.javaClass
            val iMap = directCls.getMethod("I").invoke(directShareServer) as? Map<*, *>
            val snapshotPairs = synchronized(sparseArray) {
                (0 until sparseArray.size()).map { idx ->
                    sparseArray.keyAt(idx) to sparseArray.valueAt(idx)
                }
            }

            for ((key, listener) in snapshotPairs) {
                if (listener == null || iMap?.containsKey(key) == true) continue
                runCatching {
                    listener.javaClass.getMethod("c", List::class.java).invoke(listener, deviceList)
                }
            }
        }
    }

    private class PreparedPayload(
        val name: String,
        val size: Long,
        val openStream: () -> InputStream,
    )

    fun startLanSend(intent: Intent, targetDevice: Any) {
        val ctx = appContext ?: return
        val cl = appClassLoader ?: return
        val bleMac = invokeNoArg(targetDevice, "a") as? String ?: return
        val peerId = LinkContract.parseDeviceIdFromOshareMac(bleMac) ?: return

        val cancelFlag = AtomicBoolean(false)
        activeCancelled[bleMac] = cancelFlag

        val items = extractSendItems(ctx, intent, cl)
        if (items.isEmpty()) {
            updateDeviceProgress(cl, bleMac, "TRANSIT_FAILED", 0, 0, 1)
            scheduleResetIdle(cl, bleMac)
            return
        }

        sendExecutor.execute {
            val totalFiles = items.size
            val tempFiles = ArrayList<File>()
            updateDeviceProgress(cl, bleMac, "TRANSITING", 10, 0, totalFiles)

            try {
                if (cancelFlag.get()) {
                    updateDeviceProgress(cl, bleMac, "CANCEL", 0, 0, totalFiles)
                    scheduleResetIdle(cl, bleMac)
                    return@execute
                }

                val (port, token) = readLoopbackEndpoint()
                    ?: throw IllegalStateException("OShare loopback bridge not ready yet; open Link to Nadi OS")

                val payloads = ArrayList<PreparedPayload>(items.size)
                for (item in items) {
                    when (item) {
                        is UriSendItem -> {
                            if (item.uri.scheme == ContentResolver.SCHEME_FILE && item.uri.path != null) {
                                val file = File(item.uri.path!!)
                                if (file.isFile) {
                                    payloads.add(PreparedPayload(item.fileName, file.length()) { FileInputStream(file) })
                                }
                            } else {
                                val tmp = File(ctx.cacheDir, "oshare_tx_${System.nanoTime()}.tmp")
                                val copied = runCatching {
                                    ctx.contentResolver.openInputStream(item.uri)?.use { input ->
                                        FileOutputStream(tmp).use { out ->
                                            input.copyTo(out, bufferSize = 64 * 1024)
                                        }
                                    } != null
                                }.getOrDefault(false)
                                if (copied && tmp.isFile) {
                                    tempFiles.add(tmp)
                                    payloads.add(PreparedPayload(item.fileName, tmp.length()) { FileInputStream(tmp) })
                                } else {
                                    tmp.delete()
                                }
                            }
                        }
                        is TextSendItem -> {
                            payloads.add(
                                PreparedPayload(item.fileName, item.bytes.size.toLong()) {
                                    ByteArrayInputStream(item.bytes)
                                },
                            )
                        }
                    }
                }

                if (payloads.isEmpty()) {
                    throw IllegalStateException("Unable to read any shared items from OShare intent")
                }

                val (ok, err) = Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", port), 3_000)
                    socket.soTimeout = 300_000
                    val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
                    output.writeUTF(token)
                    output.writeUTF(OShareLoopbackBridge.METHOD_SEND_FILES)
                    output.writeUTF(peerId)
                    output.writeInt(payloads.size)

                    val buffer = ByteArray(64 * 1024)
                    for (payload in payloads) {
                        output.writeUTF(payload.name)
                        output.writeLong(payload.size)
                        payload.openStream().use { fileIn ->
                            var remaining = payload.size
                            while (remaining > 0L) {
                                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                                val n = fileIn.read(buffer, 0, toRead)
                                if (n < 0) break
                                output.write(buffer, 0, n)
                                remaining -= n
                            }
                        }
                    }
                    output.flush()

                    val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
                    val success = input.readBoolean()
                    val errorMsg = input.readUTF()
                    success to errorMsg
                }

                if (!ok) {
                    throw IllegalStateException(err.ifBlank { "OShare relay send failed" })
                }

                updateDeviceProgress(cl, bleMac, "TRANSIT_SUCCESS", 100, totalFiles, totalFiles)
                scheduleResetIdle(cl, bleMac)
            } catch (err: Throwable) {
                Log.e("NadiLinkOShare", "LAN OShare transfer failed", err)
                updateDeviceProgress(cl, bleMac, "TRANSIT_FAILED", 0, 0, totalFiles)
                scheduleResetIdle(cl, bleMac)
            } finally {
                tempFiles.forEach { runCatching { it.delete() } }
                activeCancelled.remove(bleMac)
            }
        }
    }

    fun cancelLanSend(targetDevice: Any) {
        val cl = appClassLoader ?: return
        val bleMac = invokeNoArg(targetDevice, "a") as? String ?: return
        val peerId = LinkContract.parseDeviceIdFromOshareMac(bleMac) ?: return
        activeCancelled[bleMac]?.set(true)
        val activeBatch = snapshot.transfers.firstOrNull {
            it.peerId == peerId && it.state.wire == "transferring"
        }?.id ?: peerId
        sendExecutor.execute {
            val (port, token) = readLoopbackEndpoint() ?: return@execute
            runCatching {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", port), 3_000)
                    socket.soTimeout = 5_000
                    val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
                    output.writeUTF(token)
                    output.writeUTF(OShareLoopbackBridge.METHOD_CANCEL_TRANSFER)
                    output.writeUTF(activeBatch)
                    output.flush()
                    DataInputStream(BufferedInputStream(socket.getInputStream())).readBoolean()
                }
            }
        }
        updateDeviceProgress(cl, bleMac, "CANCEL", 0, 0, 1)
        scheduleResetIdle(cl, bleMac)
    }

    private fun updateDeviceProgress(
        cl: ClassLoader,
        bleMac: String,
        stateName: String,
        progress: Int,
        succeedNum: Int,
        totalNum: Int,
    ) {
        Handler(Looper.getMainLooper()).post {
            runCatching {
                val dmClass = cl.loadClass("v9.a")
                val dm = dmClass.getMethod("h").invoke(null) ?: return@post
                val dev = dmClass.getMethod("m", String::class.java).invoke(dm, bleMac) ?: return@post
                invokeOneArg(dev, "H", progress)
                invokeOneArg(dev, "J", succeedNum)
                invokeOneArg(dev, "K", totalNum)
                enumConstant(cl, "com.oplus.oshare.OplusOshareState", stateName)?.let { st ->
                    invokeOneArg(dev, "I", st)
                }
                dmClass.getMethod("r").invoke(dm)
            }
        }
    }

    private fun scheduleResetIdle(cl: ClassLoader, bleMac: String) {
        Handler(Looper.getMainLooper()).postDelayed({
            updateDeviceProgress(cl, bleMac, "IDLE", 0, 0, 1)
        }, 2500L)
    }

    private sealed interface SendPayloadItem {
        val fileName: String
    }

    private data class UriSendItem(
        val uri: Uri,
        override val fileName: String,
    ) : SendPayloadItem

    private data class TextSendItem(
        val bytes: ByteArray,
        override val fileName: String,
    ) : SendPayloadItem

    private fun extractSendItems(ctx: Context, intent: Intent, cl: ClassLoader): List<SendPayloadItem> {
        val uris = LinkedHashSet<Uri>()
        var recordTextFallback: String? = null

        // 1. ColorOS Resolver sharedRecords
        runCatching {
            val recCls = runCatching { cl.loadClass("com.oplus.oshare.utils.ShareRecordInfo") }
                .getOrElse { cl.loadClass("com.oplus.resolver.OplusResolverInfo") }
            intent.extras?.let { extras ->
                runCatching {
                    @Suppress("DEPRECATION")
                    extras.classLoader = recCls.classLoader
                }
                @Suppress("DEPRECATION")
                val list = extras.get("sharedRecords") as? List<*>
                list?.forEach { rec ->
                    val uri = extractUriFromRecord(rec)
                    if (uri != null) {
                        uris.add(uri)
                    } else if (recordTextFallback.isNullOrEmpty()) {
                        recordTextFallback = extractTextFromRecord(rec)
                    }
                }
            }
        }

        // 2. OShare DEVICE_LIST Data records
        runCatching {
            val dataCls = runCatching { cl.loadClass("com.oplus.oshare.task.Data") }.getOrNull()
            if (dataCls != null) {
                intent.extras?.classLoader = dataCls.classLoader
            }
            @Suppress("DEPRECATION")
            val dataList = intent.getSerializableExtra("data_list") as? List<*>
            dataList?.forEach { item ->
                val uri = invokeNoArg(item, "s") as? Uri
                    ?: (invokeNoArg(item, "m") as? String)?.takeIf { it.isNotBlank() }?.let { Uri.fromFile(File(it)) }
                if (uri != null) uris.add(uri)
            }
        }

        // 3. Standard ACTION_SEND / ACTION_SEND_MULTIPLE
        if (Intent.ACTION_SEND_MULTIPLE == intent.action) {
            @Suppress("DEPRECATION")
            val list = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            }
            list?.let { uris.addAll(it) }
        } else {
            @Suppress("DEPRECATION")
            val single: Uri? = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableExtra<Parcelable>(Intent.EXTRA_STREAM) as? Uri
            }
            single?.let { uris.add(it) }
        }
        intent.data?.let { uris.add(it) }

        // 4. ClipData fallback
        val clip: ClipData? = intent.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i).uri?.let { uris.add(it) }
            }
        }

        if (uris.isNotEmpty()) {
            val cr = ctx.contentResolver
            return uris.map { uri -> UriSendItem(uri, resolveUriDisplayName(cr, uri)) }
        }

        // 5. Plain shared text fallback
        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
            ?: recordTextFallback
            ?: clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
        if (!sharedText.isNullOrEmpty()) {
            return listOf(
                TextSendItem(
                    bytes = sharedText.toByteArray(StandardCharsets.UTF_8),
                    fileName = "shared_text_${System.currentTimeMillis()}.txt",
                ),
            )
        }
        return emptyList()
    }

    private fun extractUriFromRecord(record: Any?): Uri? {
        if (record == null) return null
        if (record is Uri) return record
        if (record is String) return parseNonEmptyUriString(record)
        for (methodName in listOf("getUri", "c", "b", "a")) {
            val v = runCatching { record.javaClass.getMethod(methodName).invoke(record) }.getOrNull()
            if (v is Uri) return v
            if (v is String) {
                parseNonEmptyUriString(v)?.let { return it }
            }
        }
        for (field in record.javaClass.declaredFields) {
            if (Uri::class.java.isAssignableFrom(field.type)) {
                field.isAccessible = true
                (field.get(record) as? Uri)?.let { return it }
            } else if (field.type == String::class.java && field.name.contains("uri", ignoreCase = true)) {
                field.isAccessible = true
                parseNonEmptyUriString(field.get(record) as? String)?.let { return it }
            }
        }
        return null
    }

    private fun parseNonEmptyUriString(raw: String?): Uri? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching { Uri.parse(trimmed) }.getOrNull()
    }

    private fun extractTextFromRecord(record: Any?): String? {
        if (record == null) return null
        for (methodName in listOf("getContent", "getText")) {
            val v = runCatching { record.javaClass.getMethod(methodName).invoke(record) as? String }.getOrNull()
            if (!v.isNullOrEmpty()) return v
        }
        return null
    }

    private fun resolveUriDisplayName(cr: ContentResolver, uri: Uri): String {
        if (uri.scheme == ContentResolver.SCHEME_FILE && uri.path != null) {
            return File(uri.path!!).name.ifEmpty { "file" }
        }
        runCatching {
            cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = c.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "shared_${System.currentTimeMillis()}"
    }

    private fun enumConstant(cl: ClassLoader, clsName: String, constName: String): Any? =
        runCatching {
            val cls = cl.loadClass(clsName)
            cls.enumConstants?.firstOrNull { (it as Enum<*>).name == constName }
        }.getOrNull()

    private fun invokeNoArg(target: Any?, methodName: String): Any? {
        if (target == null) return null
        return runCatching { target.javaClass.getMethod(methodName).invoke(target) }.getOrNull()
    }

    private fun invokeOneArg(target: Any, methodName: String, arg: Any?) {
        runCatching {
            val m = target.javaClass.methods.firstOrNull { cand ->
                cand.name == methodName && cand.parameterCount == 1 && isArgCompatible(cand.parameterTypes[0], arg)
            } ?: target.javaClass.declaredMethods.firstOrNull { cand ->
                cand.name == methodName && cand.parameterCount == 1 && isArgCompatible(cand.parameterTypes[0], arg)
            } ?: return
            m.isAccessible = true
            m.invoke(target, arg)
        }
    }

    private fun isArgCompatible(param: Class<*>, arg: Any?): Boolean {
        if (arg == null) return !param.isPrimitive
        if (param.isAssignableFrom(arg.javaClass)) return true
        return when (param) {
            Int::class.javaPrimitiveType -> arg is Int
            Boolean::class.javaPrimitiveType -> arg is Boolean
            Long::class.javaPrimitiveType -> arg is Long
            else -> false
        }
    }
}
