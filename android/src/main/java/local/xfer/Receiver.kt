package local.xfer

import android.app.*
import android.content.*
import android.net.*
import android.os.*
import android.provider.MediaStore
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow

val activeMac = MutableStateFlow<Mac?>(null)
val status = MutableStateFlow(Status())
const val STOP = "local.xfer.STOP"
const val folder = "Download/Xfer/"

class Receiver : Service() {
    private var nextConnection: Intent? = null
    private var stats = TransferStats()
    private val running = AtomicBoolean()
    @Volatile private var socket: java.net.Socket? = null
    @Volatile private var stopped: String? = null
    private val networks by lazy { getSystemService(ConnectivityManager::class.java)!! }
    @Volatile private var wifi: Network? = null
    @Volatile private var available: Network? = null
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, links: LinkProperties) {
            if (links.routes.any { !it.hasGateway() && it.destination.address is java.net.Inet4Address })
                available = network
        }
        override fun onLost(network: Network) {
            if (available == network) available = null
            if (network == wifi) closeSocket()
        }
    }

    override fun onBind(intent: Intent?) = null
    override fun onDestroy() {
        nextConnection = null
        stop("Disconnected")
        super.onDestroy()
    }

    private fun stop(reason: String) {
        stopped = reason
        closeSocket()
    }

    private fun closeSocket() {
        socket?.let { Thread { runCatching { it.close() } }.start() }
    }

    override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {
        if (intent.action == STOP) {
            nextConnection = null
            stop("Disconnected")
            if (!running.get()) stopSelf()
            return START_NOT_STICKY
        }
        if (!running.get()) {
            begin(intent)
        } else if (intent.hasExtra("code") || intent.getBooleanExtra("manual", false)) {
            if (status.value.incoming != null) {
                android.widget.Toast.makeText(this, "Finish the transfer before switching Macs.", android.widget.Toast.LENGTH_LONG).show()
            } else {
                // Wait for the old socket and network callback to be released before switching.
                nextConnection = intent
                stop("Switching Macs")
            }
        }
        return START_NOT_STICKY
    }

    private fun begin(intent: Intent) {
        running.set(true)
        stopped = null
        stats = TransferStats()
        activeMac.value = intent.getStringExtra("pin")?.let { Pairings(this).get(it) }
        val notification = getSystemService(NotificationManager::class.java)!!
        notification.createNotificationChannel(NotificationChannel("xfer", "Receiving files", NotificationManager.IMPORTANCE_LOW))
        val disconnect = PendingIntent.getService(this, 0, Intent(this, Receiver::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        startForeground(1, Notification.Builder(this, "xfer")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Xfer · Receiving enabled")
            .setContentText("Files save automatically to Downloads/Xfer")
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .setOngoing(true).addAction(Notification.Action.Builder(null as android.graphics.drawable.Icon?, "Disconnect", disconnect).build()).build())
        status.value = Status("Connecting…", true)
        Thread {
            var failure = "Mac unavailable. Retry or scan a new code."
            try {
                val code = intent.getStringExtra("code")
                val pair = if (code != null) Pairing.parse(code)
                    else Pairings(this).get(requireNotNull(intent.getStringExtra("pin")))!!.endpoint
                networks.registerNetworkCallback(NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), callback)
                runSession(pair, intent.getBooleanExtra("manual", false))
            } catch (e: Refused) {
                failure = e.message!!
            } catch (e: Exception) {
                Diagnostics.failure("Receiver", e)
                if (e is SecurityException) failure = "Allow local network access in Settings."
                else if (intent.hasExtra("code")) failure = "Pairing failed. Check Wi-Fi and scan a fresh code."
            } finally {
                runCatching { networks.unregisterNetworkCallback(callback) }
                Handler(mainLooper).post {
                    stopped?.let { Diagnostics.add(it) }
                    nextConnection?.let {
                        nextConnection = null
                        begin(it)
                        return@post
                    }
                    running.set(false)
                    activeMac.value = null
                    status.value = Status(stopped ?: failure)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }.start()
    }

    private class Refused(message: String) : Exception(message)

    private fun runSession(initial: Pairing, requested: Boolean) {
        var saved = initial
        var manual = requested
        var failures = 0
        var find = false
        while (stopped == null && failures < 6) {
            var established = false
            try {
                val until = SystemClock.elapsedRealtime() + if (saved.token.isEmpty()) 30000 else 4000
                while (available == null && SystemClock.elapsedRealtime() < until) {
                    if (stopped != null) return
                    Thread.sleep(100)
                }
                val network = available ?: throw Refused("Join Wi-Fi, then retry.")
                wifi = network
                val pair = if (!find) saved else {
                    status.value = Status("Looking for your Mac…", true, stats)
                    Diagnostics.add("Wi-Fi discovery")
                    discover(this, network, saved) { stopped != null } ?: error("No service")
                }
                connect(network, pair, manual) { endpoint, name ->
                    saved = endpoint.copy(token = "")
                    Pairings(this).save(name, saved)
                    manual = false
                    failures = 0
                    activeMac.value = Mac(name, saved)
                    established = true
                }
            } catch (e: Exception) {
                if (stopped != null) return
                if (e is Refused || e is SecurityException || saved.token.isNotEmpty()) throw e
                Diagnostics.failure(when {
                    established -> "Session"
                    find -> "Discovery"
                    else -> "Direct connection"
                }, e)
                if (!established) failures++
                find = !established && !find
                status.value = Status("Reconnecting…", true, stats)
                if (!find) repeat(10) {
                    if (stopped != null) return
                    Thread.sleep(200)
                }
            } finally {
                socket = null
            }
        }
    }

    private fun connect(network: Network, pair: Pairing, manual: Boolean, paired: (Pairing, String) -> Unit) {
        Diagnostics.add("Mac ${pair.ip.hostAddress}:${pair.port} · pin ${pair.pin.take(12)}")
        val direct = checkNotNull(networks.getLinkProperties(network)).routes.filter {
            !it.hasGateway() && it.destination.address is java.net.Inet4Address
        }
        Diagnostics.add("Direct IPv4 routes · " + direct.joinToString { it.destination.toString() })
        require(!pair.ip.isLoopbackAddress && !pair.ip.isAnyLocalAddress && !pair.ip.isMulticastAddress)
        require(direct.any { it.matches(pair.ip) })
        network.socketFactory.createSocket().use { raw ->
            socket = raw
            check(stopped == null)
            Diagnostics.add("TCP connect")
            raw.connect(InetSocketAddress(pair.ip, pair.port), if (pair.token.isEmpty()) 2500 else 10000)
            Diagnostics.add("TCP connected · TLS handshake")
            val tls = pair.socket(raw) { match ->
                Diagnostics.add(if (match) "Certificate pin matched" else "Certificate mismatch")
            }
            tls.startHandshake()
            Diagnostics.add("${tls.session.protocol} · ${tls.session.cipherSuite}")
            val wire = Wire(tls)
            val response = Pairings(this).authenticate(wire, pair, manual)
            when (response.getString("type")) {
                "paired" -> paired(pair, response.getString("mac"))
                "paused" -> throw Refused("Disconnected by Mac. Tap Connect to resume.")
                "forgotten" -> throw Refused("Mac no longer recognizes this phone. Scan a new code.")
                else -> throw Refused("Code expired. Scan a new code.")
            }
            Diagnostics.add("Paired")
            tls.soTimeout = 0
            status.value = Status("Connected · Waiting for a file", true, stats)
            while (stopped == null) {
                val offer = wire.message()
                require(offer.getString("type") == "offer")
                tls.soTimeout = 45000
                receive(wire, safeName(offer.getString("name")), offer.getLong("size"))
                tls.soTimeout = 0
            }
        }
    }

    private fun receive(wire: Wire, name: String, size: Long) {
        require(size >= 0)
        val resolver = contentResolver
        var row: Uri? = null
        var published = false
        val wake = getSystemService(PowerManager::class.java)!!.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Xfer:receive")
        try {
            val output = try {
                require(size <= Environment.getExternalStorageDirectory().usableSpace - 1048576)
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    mimeFromName(name)?.let { put(MediaStore.Downloads.MIME_TYPE, it) }
                    put(MediaStore.Downloads.RELATIVE_PATH, folder)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                row = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)!!
                resolver.openOutputStream(row, "w")!!
            } catch (_: Exception) {
                val reason = "Cannot create download. Check free storage and retry."
                Diagnostics.add("Download creation failed or insufficient space")
                wire.send("reject", "reason" to reason)
                status.value = Status(reason, true, stats)
                return
            }
            val failure = output.use {
                wake.acquire(6 * 60 * 60 * 1000L)
                val started = SystemClock.elapsedRealtime()
                status.value = Status("Receiving", true, stats, Incoming(name, size))
                wire.send("accept")
                var last = 0L
                wire.copy(size, it) { count ->
                    val now = SystemClock.elapsedRealtime()
                    if (now - last > 150 || count == size) {
                        last = now
                        status.value = Status("Receiving", true, stats, Incoming(name, size, count, now - started))
                    }
                }
            }
            if (failure == null && stopped == null) {
                published = resolver.update(row, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null) == 1
            }
            if (published) stats = stats.saved(size)
            val reason = failure ?: if (published) "Saved to Downloads/Xfer" else "Couldn’t save download"
            status.value = Status(reason, true, stats)
            Diagnostics.add(if (published) "File verified and saved" else "Transfer incomplete")
            wire.send("result", "ok" to published, "reason" to reason)
        } finally {
            if (wake.isHeld) wake.release()
            if (!published) row?.let { runCatching { resolver.delete(it, null, null) } }
        }
    }
}
