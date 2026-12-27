package local.xfer

import java.io.*
import java.net.*
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.*
import org.json.JSONObject

data class Pairing(val ip: Inet4Address, val port: Int, val pin: String, val token: String) {
    companion object {
        fun parse(text: String): Pairing {
            val parts = text.split('|')
            require(parts.size == 5 && parts[0] == "xfer2")
            val (_, host, port, pin, token) = parts
            require(token.matches(Regex("[a-f0-9]{64}")))
            return endpoint(host, port.toInt(), pin).copy(token = token)
        }

        fun endpoint(host: String, port: Int, pin: String): Pairing {
            require(host.matches(Regex("""(\d{1,3}\.){3}\d{1,3}""")))
            val ip = InetAddress.getByAddress(host.split('.').map {
                it.toInt().also { n -> require(n in 0..255) }.toByte()
            }.toByteArray()) as Inet4Address
            require(!ip.isLoopbackAddress && !ip.isAnyLocalAddress && !ip.isMulticastAddress)
            require(port in 1..65535 && pin.matches(Regex("[a-f0-9]{64}")))
            return Pairing(ip, port, pin, "")
        }
    }

    fun verify(chain: Array<X509Certificate>) {
        if (chain.isEmpty() || sha().digest(chain[0].encoded).toHexString() != pin)
            throw CertificateException("Wrong device certificate")
    }

    fun socket(raw: Socket, onPin: (Boolean) -> Unit): SSLSocket {
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain: Array<X509Certificate>, auth: String) = throw CertificateException()
            override fun checkServerTrusted(chain: Array<X509Certificate>, auth: String) {
                try {
                    verify(chain)
                } catch (e: CertificateException) {
                    onPin(false)
                    throw e
                }
                onPin(true)
            }
        }
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf(trust), null)
        return (context.socketFactory.createSocket(raw, ip.hostAddress, port, true) as SSLSocket).apply {
            enabledProtocols = arrayOf("TLSv1.3")
            soTimeout = 12000
            keepAlive = true
        }
    }
}

fun sha() = MessageDigest.getInstance("SHA-256")

class Wire(socket: Socket) {
    private val input = DataInputStream(socket.getInputStream().buffered(65536))
    private val output = DataOutputStream(socket.getOutputStream())
    private val bytes = ByteArray(262144)

    fun send(type: String, vararg fields: Pair<String, Any>) {
        val json = JSONObject().put("type", type)
        fields.forEach { (key, value) -> json.put(key, value) }
        val data = json.toString().toByteArray()
        require(data.size <= 8192)
        output.writeInt(data.size)
        output.write(data)
        output.flush()
    }

    fun writeChunk(data: ByteArray, count: Int) {
        require(count in 0..bytes.size && count <= data.size)
        output.writeInt(count)
        output.write(data, 0, count)
        output.flush()
    }

    private fun frame(max: Int): Int {
        val n = input.readInt()
        require(n in 0..max)
        input.readFully(bytes, 0, n)
        return n
    }

    fun message(): JSONObject {
        val n = frame(8192)
        return JSONObject(String(bytes, 0, n, Charsets.UTF_8))
    }

    fun copy(size: Long, file: OutputStream, progress: (Long) -> Unit): String? {
        val digest = sha()
        var total = 0L
        var failure: String? = null
        while (true) {
            val n = frame(bytes.size)
            if (n == 0) break
            require(n <= size - total)
            total += n
            if (failure == null) {
                try {
                    file.write(bytes, 0, n)
                    digest.update(bytes, 0, n)
                    progress(total)
                } catch (_: IOException) {
                    failure = "Write failed. Free up space and retry."
                }
            }
        }
        val end = message()
        if (end.getString("type") == "cancel") return end.optString("reason", "Cancelled")
        require(end.getString("type") == "end")
        return failure ?: if (total == size && digest.digest().toHexString() == end.getString("sha256"))
            null else "Verification failed. Retry on the sending device."
    }
}

fun safeName(raw: String): String {
    val clean = raw.replace(Regex("""[\p{Cc}\p{Cf}/\\:*?"<>|]"""), "_").trim().trim('.')
    return clean.take(75).trimEnd { it.isHighSurrogate() }.ifBlank { "received" }
}

fun phoneProof(key: java.security.PrivateKey, pin: String, nonce: String): String {
    require(nonce.matches(Regex("[a-f0-9]{64}")))
    val signer = java.security.Signature.getInstance("SHA256withECDSA")
    signer.initSign(key)
    signer.update("xfer2|$pin|$nonce".toByteArray())
    return java.util.Base64.getEncoder().encodeToString(signer.sign())
}
