package local.xfer

import android.content.Context
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.net.Inet4Address
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

// NSD is only an address hint. Keep the original pin and verify it on the new socket.
fun discover(context: Context, network: Network, saved: Pairing, stopped: () -> Boolean): Pairing? {
    val manager = context.getSystemService(NsdManager::class.java)!!
    val results = ArrayBlockingQueue<Pairing>(1)
    val updates = object : NsdManager.ServiceInfoCallback {
        override fun onServiceInfoCallbackRegistrationFailed(code: Int) { Diagnostics.add("Resolve failed · $code") }
        override fun onServiceInfoCallbackUnregistered() {}
        override fun onServiceLost() {}
        override fun onServiceUpdated(info: NsdServiceInfo) {
            val ip = info.hostAddresses.filterIsInstance<Inet4Address>().firstOrNull() ?: return
            if (info.port in 1..65535) results.offer(saved.copy(ip = ip, port = info.port))
        }
    }
    val listener = object : NsdManager.DiscoveryListener {
        var resolving = false
        var closed = false
        override fun onStartDiscoveryFailed(type: String, code: Int) { Diagnostics.add("Discovery failed · $code") }
        override fun onStopDiscoveryFailed(type: String, code: Int) {}
        override fun onDiscoveryStarted(type: String) {}
        override fun onDiscoveryStopped(type: String) {}
        override fun onServiceLost(info: NsdServiceInfo) {}
        override fun onServiceFound(info: NsdServiceInfo) {
            if (closed || resolving || info.serviceName != "Xfer-" + saved.pin.take(24)) return
            resolving = runCatching {
                manager.registerServiceInfoCallback(info, context.mainExecutor, updates)
            }.isSuccess
        }
    }
    manager.discoverServices("_xfer._tcp", NsdManager.PROTOCOL_DNS_SD, network, context.mainExecutor, listener)
    try {
        repeat(20) {
            if (stopped()) return null
            results.poll(200, TimeUnit.MILLISECONDS)?.let { return it }
        }
        return null
    } finally {
        context.mainExecutor.execute {
            listener.closed = true
            runCatching { manager.stopServiceDiscovery(listener) }
            if (listener.resolving) runCatching { manager.unregisterServiceInfoCallback(updates) }
        }
    }
}
