package local.xfer

import com.google.zxing.*
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.io.*
import java.net.Socket
import java.security.cert.*

fun main() {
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
        println("$size bytes · ${result ?: "verified"}")
    }
    check(runCatching { wire.copy(262145, OutputStream.nullOutputStream()) {} }.exceptionOrNull() is IllegalArgumentException)
    println("Oversized frame rejected")
}
