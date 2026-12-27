package local.xfer

import android.app.*
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.*
import java.net.Inet4Address
import java.net.InetSocketAddress
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.flow.MutableStateFlow

private const val CANCEL_PHONE = "local.xfer.CANCEL_PHONE"
internal val phoneStatus = MutableStateFlow(Status("Ready to receive"))
internal val incomingPrompt = MutableStateFlow<Confirmation?>(null)

class PhoneReceiver : Service() {
    private val nsd by lazy { getSystemService(NsdManager::class.java)!! }
    private var worker: Thread? = null
    @Volatile private var stopped = false
    @Volatile private var accepted = false
    @Volatile private var listener: SSLServerSocket? = null
    @Volatile private var client: SSLSocket? = null
    @Volatile private var failure = "Connection interrupted. Try again."
    private lateinit var notification: Notification.Builder
    private var lastProgress = -1

    companion object {
        // The activity and service lifecycle callbacks run on the main thread.
        private var current: PhoneReceiver? = null
        private var visible = false
        fun show() { visible = true }
        fun hide() {
            visible = false
            current?.let { if (!it.accepted) it.cancel() }
        }
        fun stopReceiving() { current?.cancel() }
    }

    override fun onBind(intent: Intent?) = null

    private fun cancel(reason: String = "Cancelled") {
        failure = reason
        stopped = true
        worker?.interrupt()
        Thread {
            runCatching { listener?.close() }
            runCatching { client?.close() }
        }.start()
    }

    override fun onDestroy() {
        if (current === this) current = null
        if (worker != null) cancel()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == CANCEL_PHONE || !visible) {
            if (worker == null) stopSelf() else if (intent?.action == CANCEL_PHONE) cancel()
            return START_NOT_STICKY
        }
        if (worker != null) return START_NOT_STICKY
        stopped = false
        accepted = false
        failure = "Connection interrupted. Try again."
        current = this
        val notifications = getSystemService(NotificationManager::class.java)!!
        notifications.createNotificationChannel(NotificationChannel("phone", "Phone transfers", NotificationManager.IMPORTANCE_LOW))
        notification = Notification.Builder(this, "phone").setSmallIcon(R.drawable.xfer_mark)
            .setContentTitle("Xfer · Receive from phone").setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(this, 3, Intent(this, PhoneActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE))
            .addAction(Notification.Action.Builder(null as android.graphics.drawable.Icon?, "Cancel",
                PendingIntent.getService(this, 3, Intent(this, PhoneReceiver::class.java).setAction(CANCEL_PHONE),
                    PendingIntent.FLAG_IMMUTABLE)).build())
        startForeground(3, notification.build())
        phoneStatus.value = Status("Starting…", true)
        worker = Thread { receive() }.also { it.start() }
        return START_NOT_STICKY
    }

    private fun receive() {
        val batch = IncomingBatch(this, { stopped }) { state ->
            phoneStatus.value = state
            val percent = state.incoming?.let { (it.fraction * 100).toInt() } ?: -1
            if (percent != lastProgress) {
                lastProgress = percent
                notification.setContentText(state.incoming?.name ?: state.text)
                    .setProgress(if (percent < 0) 0 else 100, percent.coerceAtLeast(0), false)
                getSystemService(NotificationManager::class.java)!!.notify(3, notification.build())
            }
        }
        val wake = getSystemService(PowerManager::class.java)!!.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Xfer:phone")
        var result: String
        val networks = getSystemService(ConnectivityManager::class.java)!!
        var callback: ConnectivityManager.NetworkCallback? = null
        try {
            val wifi = networks.wifiNetwork()
            callback = object : ConnectivityManager.NetworkCallback() {
                override fun onLost(network: Network) {
                    if (network == wifi) cancel("Wi-Fi disconnected. Join Wi-Fi and try again.")
                }
            }
            networks.registerNetworkCallback(NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), callback)
            val ip = networks.getLinkProperties(wifi)!!.linkAddresses.map { it.address }.filterIsInstance<Inet4Address>().first()
            val (context, pin) = phoneIdentity()
            val server = context.serverSocketFactory.createServerSocket() as SSLServerSocket
            listener = server
            server.use {
                server.bind(InetSocketAddress(ip, 0), 1)
                val info = NsdServiceInfo().apply {
                    serviceName = Build.MODEL.take(30)
                    serviceType = PHONE_TYPE
                    network = wifi
                    port = server.localPort
                    setAttribute("pin", pin)
                }
                val registration = object : NsdManager.RegistrationListener {
                    override fun onRegistrationFailed(service: NsdServiceInfo, error: Int) {
                        if (!server.isClosed) cancel("Cannot advertise. Check Wi-Fi and local network access.")
                    }
                    override fun onServiceRegistered(service: NsdServiceInfo) {
                        if (!server.isClosed && !stopped)
                            phoneStatus.value = Status("Visible as ${service.serviceName} · Waiting for a sender", true)
                    }
                    override fun onServiceUnregistered(service: NsdServiceInfo) {}
                    override fun onUnregistrationFailed(service: NsdServiceInfo, error: Int) {}
                }
                check(!stopped)
                nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, registration)
                try {
                    check(!stopped)
                    client = server.accept() as SSLSocket
                } finally {
                    runCatching { nsd.unregisterService(registration) }
                }
            }
            checkNotNull(client).use { socket ->
                check(!stopped && networks.directPeer(wifi, socket.inetAddress as Inet4Address))
                phoneStatus.value = Status("Waiting for both phones to confirm…", true)
                val wire = socket.confirmPhone(incomingPrompt)
                accepted = true
                check(!stopped)
                wake.acquire(6 * 60 * 60 * 1000L)
                phoneStatus.value = Status("Connected · Waiting for files", true)
                var offers = 0
                while (!stopped) {
                    val message = wire.message()
                    if (message.getString("type") == "done") break
                    require(message.getString("type") == "offer")
                    offers++
                    batch.receive(wire, safeName(message.getString("name")), message.getLong("size"))
                }
                result = "${batch.stats.files} of $offers files saved to Downloads/Xfer"
            }
        } catch (e: Exception) {
            if (!stopped) Diagnostics.failure("Receive from phone", e)
            result = when (e) {
                is PhoneFailure -> e.message!!
                is SecurityException -> "Allow local network access and try again."
                is java.net.SocketTimeoutException -> "Connection timed out."
                else -> failure
            }
        } finally {
            callback?.let { runCatching { networks.unregisterNetworkCallback(it) } }
            runCatching { client?.close() }
            if (wake.isHeld) wake.release()
        }
        mainExecutor.execute {
            phoneStatus.value = Status(if (stopped) failure else result, stats = batch.stats)
            worker = null
            current = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }
}
