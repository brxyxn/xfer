package local.xfer

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.*
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import org.json.JSONObject

data class Mac(val name: String, val endpoint: Pairing)

class Pairings(context: Context) {
    private val prefs = context.getSharedPreferences("macs", Context.MODE_PRIVATE)
    val last get() = prefs.getString("last", null)
    val lastUpload get() = prefs.getString("lastUpload", null)
    fun rememberUpload(pin: String) = prefs.edit().putString("lastUpload", pin).apply()
    fun all() = prefs.all.keys.filter { it != "last" && it != "lastUpload" }.mapNotNull { get(it) }.sortedBy { it.name }
    fun get(pin: String): Mac? {
        val saved = prefs.getString(pin, null) ?: return null
        val json = JSONObject(saved)
        val host = json.getString("ip")
        val port = json.getInt("port")
        return Mac(json.getString("name"), Pairing.endpoint(host, port, pin))
    }

    fun save(name: String, endpoint: Pairing) {
        val data = JSONObject().put("name", name).put("ip", endpoint.ip.hostAddress).put("port", endpoint.port)
        prefs.edit().putString(endpoint.pin, data.toString()).putString("last", endpoint.pin).apply()
    }

    fun forget(pin: String) {
        prefs.edit().remove(pin).apply { if (last == pin) remove("last"); if (lastUpload == pin) remove("lastUpload") }.apply()
        store().deleteEntry("xfer-$pin")
    }

    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun authenticate(wire: Wire, pair: Pairing, manual: Boolean, upload: Boolean = false): JSONObject {
        val challenge = wire.message()
        require(challenge.getString("type") == "challenge")
        if (upload && !challenge.optBoolean("upload")) return JSONObject().put("type", "unsupported")
        val alias = "xfer-${pair.pin}"
        val store = store()
        if (!store.containsAlias(alias)) {
            check(pair.token.isNotEmpty())
            val generator = KeyPairGenerator.getInstance("EC", "AndroidKeyStore")
            generator.initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256).build())
            generator.generateKeyPair()
        }
        val key = store.getKey(alias, null) as PrivateKey
        val public = Base64.getEncoder().encodeToString(store.getCertificate(alias).publicKey.encoded)
        val proof = phoneProof(key, pair.pin, challenge.getString("nonce"))
        wire.send(if (upload) "upload" else if (pair.token.isEmpty()) "resume" else "pair", "v" to 2,
            "key" to public, "proof" to proof, "manual" to manual,
            "token" to pair.token, "device" to android.os.Build.MODEL)
        return wire.message()
    }
}
