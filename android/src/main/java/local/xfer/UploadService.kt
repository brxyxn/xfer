package local.xfer

import android.app.*
import android.content.Intent
import android.net.*
import android.os.IBinder
import android.os.PowerManager
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.flow.MutableStateFlow

internal const val UPLOAD_CANCEL = "local.xfer.UPLOAD_CANCEL"
internal data class UploadState(
    val id: String = "", val running: Boolean = false, val message: String = "",
    val progress: Float? = null, val results: List<String> = emptyList()
)
internal val outgoingPrompt = MutableStateFlow<Confirmation?>(null)
internal val uploadState = MutableStateFlow(UploadState())

class UploadService : Service() {
    @Volatile private var cancelled = false
    @Volatile private var socket: Socket? = null
    private var running = false
    private lateinit var notification: Notification.Builder
    override fun onBind(intent: Intent?): IBinder? = null

    private fun cancel() {
        cancelled = true
        outgoingPrompt.value?.decide(false)
        val connection = socket
        Thread { runCatching { connection?.close() } }.start()
    }

    override fun onDestroy() {
        cancel()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == UPLOAD_CANCEL) {
            if (running) cancel() else stopSelf()
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY
        val id = intent?.getStringExtra("id")
        val mac = intent?.getStringExtra("pin")?.let { Pairings(this).get(it) }
        val phone = intent?.getStringExtra("phonePin")?.let { pin ->
            val wifi = intent.getParcelableExtra("wifi", Network::class.java) ?: return@let null
            val endpoint = Pairing.endpoint(intent.getStringExtra("ip")!!, intent.getIntExtra("port", 0), pin)
            NearbyPhone(intent.getStringExtra("phoneName")!!, endpoint, wifi)
        }
        val name = phone?.name ?: mac?.name
        val clip = intent?.clipData
        if (id == null || name == null || clip == null || clip.itemCount == 0) {
            stopSelf()
            return START_NOT_STICKY
        }
        val files = List(clip.itemCount) { clip.getItemAt(it).uri }
        if (files.any { it?.scheme != "content" }) {
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        cancelled = false
        uploadState.value = UploadState(id, true, "Connecting to $name…")
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel("upload", "Sending files", NotificationManager.IMPORTANCE_LOW))
        val cancel = PendingIntent.getService(this, 0, Intent(this, UploadService::class.java).setAction(UPLOAD_CANCEL),
            PendingIntent.FLAG_IMMUTABLE)
        val reopen = PendingIntent.getActivity(this, 1, Intent(this, ShareActivity::class.java).setAction("local.xfer.SHOW_UPLOAD").putExtra("uploadId", id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        notification = Notification.Builder(this, "upload").setOnlyAlertOnce(true).setSmallIcon(R.drawable.xfer_mark)
            .setContentTitle("Sending files to $name").setOngoing(true).setContentIntent(reopen)
            .addAction(Notification.Action.Builder(null as android.graphics.drawable.Icon?, "Cancel", cancel).build())
        startForeground(2, notification.build())
        Thread {
            val wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Xfer:upload")
            var result = "Transfer finished"
            try {
                wake.acquire(6 * 60 * 60 * 1000L)
                val wire = if (phone != null) connectPhone(phone) else connectMac(checkNotNull(mac))
                files.filterNotNull().forEach { uri ->
                    checkActive()
                    sendFile(wire, uri)
                }
                wire.send("done")
            } catch (e: Exception) {
                Diagnostics.failure("Upload", e)
                result = if (cancelled) "Transfer cancelled" else when (e) {
                    is PhoneFailure -> e.message!!
                    is UploadFailure -> e.message ?: "Transfer failed"
                    is SecurityException -> "Check local network and file access."
                    else -> "Connection interrupted. Check the receiving device before sending again."
                }
            } finally {
                runCatching { socket?.close() }
                socket = null
                if (wake.isHeld) wake.release()
                mainExecutor.execute {
                    uploadState.value = uploadState.value.copy(running = false, message = result, progress = null)
                    running = false
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }.start()
        return START_NOT_STICKY
    }

    private class UploadFailure(reason: String) : IOException(reason)

    private fun connectPhone(phone: NearbyPhone): Wire {
        val manager = getSystemService(ConnectivityManager::class.java)
        val endpoint = phone.endpoint
        if (!manager.directPeer(phone.network, endpoint.ip))
            throw PhoneFailure("Phone unavailable. Check that both devices are on the same Wi-Fi.")
        val raw = phone.network.socketFactory.createSocket()
        socket = raw
        checkActive()
        raw.connect(InetSocketAddress(endpoint.ip, endpoint.port), 5000)
        uploadState.value = uploadState.value.copy(message = "Waiting for both phones to confirm…")
        return endpoint.socket(raw) {}.confirmPhone(outgoingPrompt)
    }

    private fun connectMac(mac: Mac): Wire {
        val manager = getSystemService(ConnectivityManager::class.java)
        val network = manager.wifiNetwork()
        val wire = try {
            connect(manager, network, mac.endpoint)
        } catch (e: IOException) {
            if (cancelled || e is UploadFailure) throw e
            val endpoint = discover(this, network, mac.endpoint) { cancelled } ?: throw e
            connect(manager, network, endpoint)
        }
        Pairings(this).rememberUpload(mac.endpoint.pin)
        return wire
    }

    private fun connect(manager: ConnectivityManager, network: Network, endpoint: Pairing): Wire {
        checkActive()
        val direct = manager.getLinkProperties(network)?.routes.orEmpty().any {
            !it.hasGateway() && it.destination.address is Inet4Address && it.matches(endpoint.ip)
        }
        if (!direct || endpoint.ip.isLoopbackAddress || endpoint.ip.isAnyLocalAddress || endpoint.ip.isMulticastAddress)
            throw IOException("Computer is outside the direct Wi-Fi route")
        val raw = network.socketFactory.createSocket()
        socket = raw
        try {
            checkActive()
            raw.connect(InetSocketAddress(endpoint.ip, endpoint.port), 2500)
            val tls = endpoint.socket(raw) {}
            tls.startHandshake()
            val wire = Wire(tls)
            val reply = Pairings(this).authenticate(wire, endpoint, false, upload = true)
            when (reply.getString("type")) {
                "uploadReady" -> Unit
                "unsupported" -> throw UploadFailure("Update Xfer on the computer to receive files.")
                "forgotten" -> throw UploadFailure("The computer forgot this phone. Pair again.")
                "paused" -> throw UploadFailure("The computer disconnected this phone. Reconnect from Computers in Xfer.")
                "busy" -> throw UploadFailure("The computer already has an upload from this phone.")
                else -> throw UploadFailure(reply.optString("reason", "The computer could not accept the transfer."))
            }
            tls.soTimeout = 45000
            return wire
        } catch (e: Exception) {
            runCatching { raw.close() }
            throw e
        }
    }

    private fun checkActive() {
        if (cancelled) throw UploadFailure("Transfer cancelled")
    }

    private fun record(name: String, result: String) {
        val current = uploadState.value
        uploadState.value = current.copy(results = current.results + "$name · $result", progress = null)
    }

    private fun sendFile(wire: Wire, uri: Uri) {
        var name = "Shared file"
        var temp: File? = null
        var offered = false
        var awaitingResult = false
        try {
            val (displayName, reportedSize) = fileDetails(uri)
            name = displayName
            uploadState.value = uploadState.value.copy(message = "Preparing $name", progress = null)
            val bytes = ByteArray(262144)
            if (reportedSize == null) {
                temp = File.createTempFile("upload-", ".partial", cacheDir)
                (contentResolver.openInputStream(uri) ?: throw IOException()).use { input ->
                    temp.outputStream().use { output ->
                        while (true) {
                            checkActive()
                            val count = input.read(bytes)
                            if (count < 0) break
                            output.write(bytes, 0, count)
                        }
                    }
                }
            }
            val size = reportedSize ?: checkNotNull(temp).length()
            (temp?.inputStream() ?: contentResolver.openInputStream(uri) ?: throw IOException()).use { input ->
                checkActive()
                offered = true
                wire.send("offer", "name" to name, "size" to size)
                val response = wire.message()
                when (response.getString("type")) {
                    "reject" -> { record(name, response.optString("reason", "Device declined file")); return }
                    "accept" -> Unit
                    else -> throw IOException("Unexpected reply")
                }
                val digest = sha()
                var total = 0L
                var failed = false
                var lastUpdate = 0L
                var lastPercent = -1
                while (total < size) {
                    checkActive()
                    val count = try { input.read(bytes, 0, minOf(bytes.size.toLong(), size - total).toInt()) }
                        catch (_: IOException) { -1 }
                    if (count < 0) { failed = true; break }
                    if (count == 0) continue
                    wire.writeChunk(bytes, count)
                    digest.update(bytes, 0, count)
                    total += count
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastUpdate >= 150) {
                        lastUpdate = now
                        val fraction = (total.toDouble() / size).toFloat()
                        uploadState.value = uploadState.value.copy(message = "Sending $name", progress = fraction)
                        val percent = (fraction * 100).toInt()
                        if (percent != lastPercent) {
                            lastPercent = percent
                            notification.setContentText(name).setProgress(100, percent, false)
                            getSystemService(NotificationManager::class.java).notify(2, notification.build())
                        }
                    }
                }
                if (!failed) failed = try { input.read() != -1 } catch (_: IOException) { true }
                checkActive()
                wire.writeChunk(bytes, 0)
                if (failed) wire.send("cancel", "reason" to "Couldn’t read the expected file contents.")
                else {
                    awaitingResult = true
                    wire.send("end", "sha256" to digest.digest().toHexString())
                }
                val result = wire.message()
                if (result.getString("type") != "result") throw IOException("Unexpected receipt")
                awaitingResult = false
                offered = false
                record(name, if (result.getBoolean("ok")) "Sent" else result.optString("reason", "Transfer failed"))
            }
        } catch (e: Exception) {
            if (awaitingResult) record(name, "Delivery unconfirmed. Check the receiving device.")
            else if (!cancelled) record(name, if (offered) "Interrupted" else "Couldn’t read file")
            if (offered || cancelled) throw e
        } finally {
            temp?.delete()
        }
    }
}
