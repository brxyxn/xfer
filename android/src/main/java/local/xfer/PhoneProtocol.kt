package local.xfer

import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal const val PHONE_EXPORTER = "EXPORTER-Xfer-phone-v1"

internal fun comparisonCode(material: ByteArray): String {
    require(material.size == 4)
    val value = ByteBuffer.wrap(material).int.toLong() and 0xffffffffL
    return (value % 1_000_000).toString().padStart(6, '0')
}

internal class PhoneFailure(message: String) : IOException(message)

// Both peers must authorize the same live TLS connection before any file offer.
internal fun verifyPhone(wire: Wire, device: String, confirm: (String, CompletableFuture<Boolean>) -> Boolean) {
    wire.send("phone", "v" to 1, "device" to device)
    val hello = wire.message()
    require(hello.getString("type") == "phone" && hello.getInt("v") == 1)
    // Listen while the prompt is open so a remote decline dismisses it immediately.
    val peer = CompletableFuture<Boolean>()
    Thread {
        peer.complete(runCatching { wire.message().getString("type") == "confirm" }.getOrDefault(false))
    }.start()
    val approved = confirm(safeName(hello.getString("device")), peer)
    if (!peer.getNow(true)) throw PhoneFailure("The other phone declined or disconnected.")
    if (!approved) {
        wire.send("decline")
        throw PhoneFailure("Connection declined or timed out.")
    }
    wire.send("confirm")
    if (!peer.get(65, TimeUnit.SECONDS)) throw PhoneFailure("The other phone declined or disconnected.")
}
