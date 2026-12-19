package local.xfer

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.system.ErrnoException
import android.system.OsConstants
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

// Never append raw QR data, exception messages, or peer-provided strings.
object Diagnostics {
    val lines = MutableStateFlow(emptyList<String>())
    private var start = 0L
    private val collecting = MutableStateFlow(false)
    val enabled = collecting.asStateFlow()

    private fun preferences(context: Context) =
        context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    @Synchronized fun restore(context: Context) {
        applyPreference(preferences(context).getBoolean("diagnostics", false))
    }

    @Synchronized fun setEnabled(context: Context, value: Boolean) {
        preferences(context).edit().putBoolean("diagnostics", value).apply()
        applyPreference(value)
    }

    private fun applyPreference(value: Boolean) {
        if (collecting.value == value) return
        collecting.value = value
        if (value) begin() else lines.value = emptyList()
    }

    @Synchronized fun begin() {
        if (!collecting.value) return
        start = SystemClock.elapsedRealtime()
        lines.value = listOf("Xfer · Android API ${Build.VERSION.SDK_INT}")
    }

    @Synchronized fun add(event: String) {
        if (!collecting.value) return
        val ms = SystemClock.elapsedRealtime() - start
        lines.value = (lines.value + "$ms ms  $event").takeLast(40)
    }

    fun failure(stage: String, cause: Exception) {
        if (!collecting.value) return
        val types = generateSequence<Throwable>(cause) { it.cause }.take(5).joinToString(" → ") {
            if (it is ErrnoException) OsConstants.errnoName(it.errno) ?: "errno ${it.errno}"
            else it.javaClass.simpleName
        }
        add("$stage failed · $types")
    }
}
