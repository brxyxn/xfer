package local.xfer

import com.google.zxing.*
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.io.*
import java.net.Socket
import java.security.cert.*

fun main() {
    phoneTests()
    val input = DataInputStream(System.`in`)
    fun frame() = input.readNBytes(input.readInt())
    val pixels = frame()
    val w = kotlin.math.sqrt(pixels.size.toDouble()).toInt()
    val source = PlanarYUVLuminanceSource(pixels, w, w, 0, 0, w, w, false)
    // The fixture is a pixel-aligned QR image with a white border, not a camera frame.
    val bitmap = BinaryBitmap(HybridBinarizer(source))
    val decoded = QRCodeReader().decode(bitmap, mapOf(DecodeHintType.PURE_BARCODE to true))
    val pairing = Pairing.parse(decoded.text)
    val cert = CertificateFactory.getInstance("X.509").generateCertificate(frame().inputStream()) as X509Certificate
    cert.verify(cert.publicKey)
    pairing.verify(arrayOf(cert))
    val wrong = pairing.copy(pin = "0".repeat(64))
    check(runCatching { wrong.verify(arrayOf(cert)) }.exceptionOrNull() is CertificateException)
    check(pairing.port == 12345 && pairing.ip.hostAddress == "192.168.0.12")
    check(runCatching { Pairing.parse("xfer2|invalid") }.isFailure)
    check(safeName("../a\\b") == "_a_b" && safeName("..") == "received")
    val wire = Wire(object : Socket() {
        override fun getInputStream() = input
        override fun getOutputStream() = OutputStream.nullOutputStream()
    })
    val partial = Incoming("sample", 4_000_000_000L, 2_000_000_000L, 20_000)
    check(partial.fraction == 0.5f && partial.speed == 100_000_000L)
    check(Incoming("empty", 0).fraction == 1f && Incoming("empty", 0).speed == 0L)
    check(byteLabel(0) == "0 B" && byteLabel(4_294_967_296L).endsWith(" GB"))
    var stats = TransferStats()
    repeat(5) { index ->
        val offer = wire.message()
        val size = offer.getLong("size")
        check(safeName(offer.getString("name")) == "旅 ✈.txt")
        var count = 0L
        val result = wire.copy(size, OutputStream.nullOutputStream()) { count = it }
        check(count == size)
        when (index) {
            2 -> check(result == "Cancelled")
            3 -> check(result!!.startsWith("Verification failed"))
            else -> check(result == null)
        }
        if (result == null) stats = stats.saved(size)
        println("$size bytes · ${result ?: "verified"}")
    }
    check(stats == TransferStats(3, 262149L + 4294967301L))
    check(runCatching { wire.copy(262145, OutputStream.nullOutputStream()) {} }.exceptionOrNull() is IllegalArgumentException)
    println("Oversized frame rejected")
}

private fun phoneTests() {
    check(comparisonCode(byteArrayOf(0, 0, 0, 7)) == "000007")
    check(comparisonCode(ByteArray(4) { -1 }) == "967295")
    check(runCatching { comparisonCode(byteArrayOf()) }.isFailure)

    // Exercise the actual wire framing with independent client and server streams.
    fun stream(source: InputStream, sink: OutputStream) = Wire(object : Socket() {
        override fun getInputStream() = source
        override fun getOutputStream() = sink
    })
    fun exercise(local: Boolean, remote: String, version: Int = 1) {
        val incoming = ByteArrayOutputStream()
        val peer = stream(InputStream.nullInputStream(), incoming)
        peer.send("phone", "v" to version, "device" to "Test phone")
        peer.send(remote)
        val sent = ByteArrayOutputStream()
        val wire = stream(incoming.toByteArray().inputStream(), sent)
        val result = runCatching {
            verifyPhone(wire, "Sender") { name, response ->
                check(name == "Test phone")
                if (remote != "confirm") check(!response.get(2, java.util.concurrent.TimeUnit.SECONDS))
                local
            }
            wire.send("offer", "name" to "private", "size" to 0)
        }
        val success = local && remote == "confirm" && version == 1
        check(result.isSuccess == success)
        if (!success) check(if (version == 1) result.exceptionOrNull() is PhoneFailure else result.exceptionOrNull() is IllegalArgumentException)
        val bytes = sent.toByteArray().inputStream()
        val reader = stream(bytes, OutputStream.nullOutputStream())
        check(reader.message().getString("type") == "phone")
        if (version == 1 && remote == "confirm")
            check(reader.message().getString("type") == if (local) "confirm" else "decline")
        if (success) check(reader.message().getString("type") == "offer")
        check(runCatching { reader.message() }.exceptionOrNull() is EOFException)
    }
    exercise(true, "confirm")
    exercise(false, "confirm")
    exercise(true, "decline")
    exercise(true, "offer")
    exercise(true, "confirm", 2)
    println("Phone confirmation and pre-transfer rejection verified")
}
