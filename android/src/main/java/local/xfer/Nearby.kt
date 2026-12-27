package local.xfer

import android.content.Context
import android.net.*
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.ssl.SSLSockets
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.net.Inet4Address
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.*
import kotlinx.coroutines.flow.MutableStateFlow

internal const val PHONE_TYPE = "_xfer-phone._tcp"
internal data class NearbyPhone(val name: String, val endpoint: Pairing, val network: Network)

internal class Confirmation(val name: String, val code: String) {
    private val answer = ArrayBlockingQueue<Boolean>(1)
    fun decide(matches: Boolean) { answer.offer(matches) }
    fun await() = answer.poll(60, TimeUnit.SECONDS) == true
}

internal fun SSLSocket.confirmPhone(prompt: MutableStateFlow<Confirmation?>): Wire {
    soTimeout = 12000
    enabledProtocols = arrayOf("TLSv1.3")
    startHandshake()
    val code = comparisonCode(checkNotNull(SSLSockets.exportKeyingMaterial(this, PHONE_EXPORTER, null, 4)))
    val wire = Wire(this)
    soTimeout = 65000
    verifyPhone(wire, Build.MODEL) { name, peer ->
        val question = Confirmation(name, code)
        prompt.value = question
        peer.thenAccept { if (!it) question.decide(false) }
        try { question.await() } finally { prompt.value = null }
    }
    soTimeout = 45000
    return wire
}

internal fun phoneIdentity(): Pair<SSLContext, String> {
    val alias = "phone-receiver"
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    if (!store.containsAlias(alias)) {
        val generator = KeyPairGenerator.getInstance("EC", "AndroidKeyStore")
        generator.initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_NONE).build())
        generator.generateKeyPair()
    }
    // Expose only this identity to TLS, never the signing keys for paired Macs.
    val identity = object : X509ExtendedKeyManager() {
        override fun chooseServerAlias(type: String, issuers: Array<java.security.Principal>?, socket: java.net.Socket?) =
            alias.takeIf { type == "EC" }
        override fun chooseEngineServerAlias(type: String, issuers: Array<java.security.Principal>?, engine: SSLEngine?) =
            chooseServerAlias(type, issuers, null)
        override fun getServerAliases(type: String, issuers: Array<java.security.Principal>?) =
            arrayOf(alias).takeIf { type == "EC" }
        override fun getPrivateKey(key: String) = store.getKey(alias, null) as java.security.PrivateKey
        override fun getCertificateChain(key: String) =
            arrayOf(store.getCertificate(alias) as java.security.cert.X509Certificate)
        override fun chooseClientAlias(types: Array<String>?, issuers: Array<java.security.Principal>?, socket: java.net.Socket?) = null
        override fun getClientAliases(type: String?, issuers: Array<java.security.Principal>?) = null
    }
    val context = SSLContext.getInstance("TLS")
    context.init(arrayOf(identity), null, null)
    return context to sha().digest(store.getCertificate(alias).encoded).toHexString()
}

internal fun ConnectivityManager.wifiNetwork() = allNetworks.firstOrNull {
    getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
        getLinkProperties(it)?.linkAddresses?.any { a -> a.address is Inet4Address } == true
} ?: throw PhoneFailure("Join Wi-Fi and try again.")

internal fun ConnectivityManager.directPeer(network: Network, ip: Inet4Address): Boolean {
    val links = getLinkProperties(network) ?: return false
    return !ip.isLoopbackAddress && !ip.isAnyLocalAddress && !ip.isMulticastAddress &&
        links.linkAddresses.none { it.address == ip } &&
        links.routes.any { !it.hasGateway() && it.destination.address is Inet4Address && it.matches(ip) }
}

internal class PhoneDiscovery(
    private val context: Context,
    private val update: (List<NearbyPhone>, String) -> Unit
) : NsdManager.DiscoveryListener {
    private val manager = context.getSystemService(NsdManager::class.java)!!
    private val networks = context.getSystemService(ConnectivityManager::class.java)!!
    private lateinit var wifi: Network
    private val callbacks = mutableMapOf<String, NsdManager.ServiceInfoCallback>()
    private val found = mutableMapOf<String, NearbyPhone>()
    private var closed = false

    fun start() {
        try {
            wifi = networks.wifiNetwork()
            manager.discoverServices(PHONE_TYPE, NsdManager.PROTOCOL_DNS_SD, wifi, context.mainExecutor, this)
        } catch (e: Exception) {
            update(emptyList(), (e as? PhoneFailure)?.message ?: "Check local network access.")
        }
    }

    fun stop() {
        closed = true
        runCatching { manager.stopServiceDiscovery(this) }
        callbacks.keys.toList().forEach(::remove)
    }

    private fun remove(name: String) {
        callbacks.remove(name)?.let { runCatching { manager.unregisterServiceInfoCallback(it) } }
        found.remove(name)
        if (!closed) update(found.values.toList(), "")
    }

    override fun onServiceFound(info: NsdServiceInfo) {
        val name = info.serviceName
        if (closed || callbacks.containsKey(name)) return
        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceUpdated(service: NsdServiceInfo) {
                if (closed || callbacks[name] !== this) return
                val phone = runCatching {
                    val ip = service.hostAddresses.filterIsInstance<Inet4Address>().first { networks.directPeer(wifi, it) }
                    val pin = service.attributes.getValue("pin").decodeToString()
                    NearbyPhone(safeName(name), Pairing.endpoint(ip.hostAddress!!, service.port, pin), wifi)
                }.getOrNull()
                if (phone == null) found.remove(name) else found[name] = phone
                update(found.values.toList(), "")
            }
            override fun onServiceLost() { if (callbacks[name] === this) remove(name) }
            override fun onServiceInfoCallbackRegistrationFailed(code: Int) { callbacks.remove(name, this) }
            override fun onServiceInfoCallbackUnregistered() {}
        }
        callbacks[name] = callback
        runCatching { manager.registerServiceInfoCallback(info, context.mainExecutor, callback) }
            .onFailure { remove(name) }
    }

    override fun onServiceLost(info: NsdServiceInfo) = remove(info.serviceName)
    override fun onStartDiscoveryFailed(type: String, code: Int) {
        if (!closed) update(emptyList(), "Nearby search failed. Check Wi-Fi and local network access.")
    }
    override fun onStopDiscoveryFailed(type: String, code: Int) {}
    override fun onDiscoveryStarted(type: String) {}
    override fun onDiscoveryStopped(type: String) {}
}
