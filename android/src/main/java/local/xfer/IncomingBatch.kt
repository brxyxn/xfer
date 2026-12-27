package local.xfer

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.*
import android.provider.MediaStore

internal class IncomingBatch(
    private val context: Context,
    private val cancelled: () -> Boolean,
    private val report: (Status) -> Unit
) {
    var stats = TransferStats()
        private set

    fun receive(wire: Wire, name: String, size: Long) {
        require(size >= 0)
        val resolver = context.contentResolver
        var row: Uri? = null
        var published = false
        val wake = context.getSystemService(PowerManager::class.java)!!.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Xfer:receive")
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
                report(Status(reason, true, stats))
                return
            }
            val failure = output.use {
                wake.acquire(6 * 60 * 60 * 1000L)
                val started = SystemClock.elapsedRealtime()
                report(Status("Receiving", true, stats, Incoming(name, size)))
                wire.send("accept")
                var last = 0L
                wire.copy(size, it) { count ->
                    val now = SystemClock.elapsedRealtime()
                    if (now - last > 150 || count == size) {
                        last = now
                        report(Status("Receiving", true, stats, Incoming(name, size, count, now - started)))
                    }
                }
            }
            if (failure == null && !cancelled()) {
                published = resolver.update(row, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null) == 1
            }
            if (published) stats = stats.saved(size)
            val reason = failure ?: if (published) "Saved to Downloads/Xfer" else "Couldn’t save download"
            report(Status(reason, true, stats))
            Diagnostics.add(if (published) "File verified and saved" else "Transfer incomplete")
            wire.send("result", "ok" to published, "reason" to reason)
        } finally {
            if (wake.isHeld) wake.release()
            if (!published) row?.let { runCatching { resolver.delete(it, null, null) } }
        }
    }
}
