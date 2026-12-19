@file:Suppress("DEPRECATION")
package local.xfer

import android.Manifest.permission.*
import android.content.*
import android.content.pm.PackageManager
import android.hardware.Camera
import android.net.Uri
import android.os.*
import android.provider.MediaStore.Downloads
import android.view.*
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.google.zxing.*
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlinx.coroutines.*

class MainActivity : ComponentActivity() {
    private val pairings by lazy { Pairings(this) }
    private fun connect(pin: String, manual: Boolean) {
        Diagnostics.begin()
        try {
            startForegroundService(Intent(this, Receiver::class.java)
                .putExtra("pin", pin).putExtra("manual", manual))
        } catch (e: RuntimeException) {
            Diagnostics.failure("Start receiver", e)
            status.value = Status("Couldn’t start receiver. Retry.")
        }
    }

    private var scanning by mutableStateOf(false)
    private val required = if (Build.VERSION.SDK_INT >= 37) arrayOf(CAMERA, ACCESS_LOCAL_NETWORK) else arrayOf(CAMERA)
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        scanning = required.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        required.forEach {
            val allowed = checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
            Diagnostics.add("${it.substringAfterLast('.')} ${if (allowed) "granted" else "denied"}")
        }
        if (!scanning) status.value = Status("Allow camera and local network access in Settings, then retry.")
    }
    override fun onStop() {
        scanning = false
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Diagnostics.restore(this)
        if (savedInstanceState == null && !status.value.active) {
            pairings.last?.let { connect(it, false) }
        }
        setContent {
            var settings by rememberSaveable { mutableStateOf(false) }
            val enabled by Diagnostics.enabled.collectAsState()
            BackHandler(enabled = settings) { settings = false }
            val state by status.collectAsState()
            val macName by activeMac.collectAsState()
            var macs by remember(state.text, state.active) { mutableStateOf(pairings.all()) }
            var files by remember { mutableStateOf(emptyList<Pair<String, Uri>>()) }
            LaunchedEffect(state.text, state.name) {
                if (state.name == null) files = withContext(Dispatchers.IO) { history() }
            }
            MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xff006960))) {
                Surface(Modifier.fillMaxSize(), color = Color(0xfff4f8f7)) {
                    if (settings) {
                        SettingsPage(enabled, onToggle = { Diagnostics.setEnabled(this, it) },
                            onBack = { settings = false })
                        return@Surface
                    }
                    Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Xfer", style = MaterialTheme.typography.displayMedium)
                            if (!scanning) TextButton(onClick = { settings = true }) { Text("Settings") }
                        }
                        Text(if (scanning) "Center the Mac code in the camera" else state.text, style = MaterialTheme.typography.titleLarge)
                        if (scanning) {
                            AndroidView(factory = { preview() }, modifier = Modifier.fillMaxWidth().aspectRatio(0.75f))
                            TextButton(onClick = { scanning = false }) { Text("Cancel") }
                        } else if (state.active) {
                            macName?.let {
                                Text(it, style = MaterialTheme.typography.titleMedium)
                            }
                            state.name?.let {
                                Text(it)
                                LinearProgressIndicator(progress = { state.fraction }, modifier = Modifier.fillMaxWidth())
                                Text("${(state.fraction * 100).toInt()}%")
                            }
                            OutlinedButton(onClick = { startService(Intent(this@MainActivity, Receiver::class.java).setAction(STOP)) }) {
                                Text(if (state.name == null) "Disconnect" else "Cancel and disconnect")
                            }
                        } else {
                            macs.forEach { mac ->
                                val pin = mac.endpoint.pin
                                Card(Modifier.fillMaxWidth()) {
                                    Column(Modifier.padding(16.dp)) {
                                        Text(mac.name, style = MaterialTheme.typography.titleMedium)
                                        Text("Offline · ${pin.take(8)}")
                                        Row {
                                            Button(onClick = { connect(pin, true) }) { Text("Connect") }
                                            TextButton(onClick = {
                                                pairings.forget(pin)
                                                macs = pairings.all()
                                            }) { Text("Forget") }
                                        }
                                    }
                                }
                            }
                            Text("Join the same Wi-Fi as your Mac. Files save automatically until you disconnect.")
                            Button(onClick = { Diagnostics.begin(); permissions.launch(required + POST_NOTIFICATIONS) }) {
                                Text(if (macs.isEmpty()) "Scan Mac code" else "Pair or reconnect by QR")
                            }
                        }
                        val trace by Diagnostics.lines.collectAsState()
                        if (enabled && !scanning && trace.isNotEmpty()) {
                            HorizontalDivider()
                            Text("Connection diagnostics", style = MaterialTheme.typography.titleMedium)
                            Text(trace.joinToString("\n"), style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = {
                                val clipboard = getSystemService(ClipboardManager::class.java)!!
                                clipboard.setPrimaryClip(ClipData.newPlainText("Xfer diagnostics", trace.joinToString("\n")))
                            }) { Text("Copy diagnostics") }
                        }
                        HorizontalDivider()
                        Text("Downloads / Xfer", style = MaterialTheme.typography.titleMedium)
                        if (files.isEmpty()) Text("Received files will appear here.")
                        files.forEach { (name, uri) ->
                            TextButton(onClick = {
                                runCatching {
                                    startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                                }.onFailure { Toast.makeText(this@MainActivity, "No app could open this file", Toast.LENGTH_SHORT).show() }
                            }) { Text("Open · $name") }
                        }
                    }
                }
            }
        }
    }

    private fun history() = buildList {
        val collection = Downloads.EXTERNAL_CONTENT_URI
        contentResolver.query(collection, arrayOf(Downloads.DISPLAY_NAME, Downloads._ID),
            "relative_path=? AND is_pending=0", arrayOf(folder), "date_added DESC")?.use {
            while (size < 50 && it.moveToNext()) add(it.getString(0) to ContentUris.withAppendedId(collection, it.getLong(1)))
        }
    }

    private fun preview() = SurfaceView(this).apply {
        holder.addCallback(object : SurfaceHolder.Callback {
            var camera: Camera? = null
            var last = 0L
            override fun surfaceCreated(surface: SurfaceHolder) {
                try {
                    val cam = Camera.open()
                    camera = cam
                    val settings = cam.parameters
                    val size = settings.supportedPreviewSizes.minBy { kotlin.math.abs(it.width - 1280) + kotlin.math.abs(it.height - 960) }
                    settings.setPreviewSize(size.width, size.height)
                    if ("continuous-picture" in settings.supportedFocusModes) settings.focusMode = "continuous-picture"
                    cam.parameters = settings
                    val info = Camera.CameraInfo()
                    Camera.getCameraInfo(0, info)
                    cam.setDisplayOrientation((info.orientation - display.rotation * 90 + 360) % 360)
                    cam.setPreviewDisplay(surface)
                    cam.setPreviewCallback { data, _ ->
                        val now = SystemClock.elapsedRealtime()
                        if (!scanning || now - last < 200) return@setPreviewCallback
                        last = now
                        val source = PlanarYUVLuminanceSource(data, size.width, size.height, 0, 0, size.width, size.height, false)
                        val text = runCatching {
                            QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text
                        }.getOrNull() ?: return@setPreviewCallback
                        scanning = false
                        if (runCatching { Pairing.parse(text) }.isFailure) {
                            Diagnostics.add("Invalid QR format")
                            status.value = Status("Scan the current Xfer code on your Mac.")
                            return@setPreviewCallback
                        }
                        Diagnostics.add("QR decoded · starting receiver")
                        try {
                            startForegroundService(Intent(this@MainActivity, Receiver::class.java).putExtra("code", text))
                        } catch (e: RuntimeException) {
                            Diagnostics.failure("Start receiver", e)
                            status.value = Status("Couldn’t start receiver. Reopen Xfer and scan again.")
                        }
                    }
                    cam.startPreview()
                } catch (e: Exception) {
                    Diagnostics.failure("Camera", e)
                    scanning = false
                    status.value = Status("Camera unavailable. Close other camera apps and retry.")
                }
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                camera?.setPreviewCallback(null)
                camera?.release()
                camera = null
            }
        })
    }
}

@Composable
private fun SettingsPage(enabled: Boolean, onToggle: (Boolean) -> Unit, onBack: () -> Unit) {
    Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        TextButton(onClick = onBack) { Text("← Back to Xfer") }
        Text("Settings", style = MaterialTheme.typography.displaySmall)
        HorizontalDivider()
        Row(Modifier.fillMaxWidth().toggleable(value = enabled, role = Role.Switch,
            onValueChange = onToggle).padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("Connection diagnostics", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Switch(checked = enabled, onCheckedChange = null)
        }
        Text("Show recent connection events on the main screen to help troubleshoot pairing and transfers.")
        Text("Reports may include local IP addresses and ports. Turning this off clears the report on this device.",
            style = MaterialTheme.typography.bodyMedium)
    }
}
