package local.xfer

import java.util.Locale

data class TransferStats(val files: Int = 0, val bytes: Long = 0) {
    fun saved(size: Long) = TransferStats(files + 1, bytes + size)
}

data class Incoming(val name: String, val size: Long, val received: Long = 0, val elapsedMs: Long = 0) {
    val fraction get() = if (size == 0L) 1f else (received.toDouble() / size).toFloat().coerceIn(0f, 1f)
    val speed get() = if (elapsedMs > 0) (received * 1000.0 / elapsedMs).toLong() else 0L
}

data class Status(val text: String = "Ready to pair", val active: Boolean = false,
                  val stats: TransferStats = TransferStats(), val incoming: Incoming? = null)

fun byteLabel(bytes: Long): String {
    if (bytes < 1000) return "$bytes B"
    var amount = bytes.toDouble()
    for (unit in listOf("KB", "MB", "GB", "TB", "PB", "EB")) {
        amount /= 1000
        if (amount < 999.5) {
            return String.format(Locale.getDefault(), if (amount < 100) "%.1f %s" else "%.0f %s", amount, unit)
        }
    }
    return "$bytes B"
}
