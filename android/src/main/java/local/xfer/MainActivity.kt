@file:Suppress("DEPRECATION")
package local.xfer

import android.Manifest.permission.*
import android.content.*
import android.content.pm.PackageManager
import android.hardware.Camera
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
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
            showError("Couldn’t start receiver. Retry.")
        }
    }

    private fun showError(message: String) {
        if (status.value.active) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        else status.value = Status(message)
    }

    private var scanning by mutableStateOf(false)
    private val required = if (Build.VERSION.SDK_INT >= 37) arrayOf(CAMERA, ACCESS_LOCAL_NETWORK) else arrayOf(CAMERA)
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        scanning = required.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        required.forEach {
            val allowed = checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
            Diagnostics.add("${it.substringAfterLast('.')} ${if (allowed) "granted" else "denied"}")
        }
        if (!scanning) showError("Allow camera and local network access in Settings, then retry.")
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
            val pairingForShare = intent.getBooleanExtra("returnAfterPairing", false)
            var page by rememberSaveable { mutableStateOf(if (pairingForShare) Page.Macs else Page.Transfer) }
            val enabled by Diagnostics.enabled.collectAsState()
            val state by status.collectAsState()
            val selected by activeMac.collectAsState()
            LaunchedEffect(selected) {
                val pin = selected?.endpoint?.pin
                if (pairingForShare && pin != null && pairings.get(pin) != null) finish()
            }
            var macs by remember(state.active, selected) { mutableStateOf(pairings.all()) }
            var files by remember { mutableStateOf(emptyList<Download>()) }
            val phone by phoneStatus.collectAsState()
            LaunchedEffect(state.stats.files, state.active, page, phone.stats.files, phone.active) {
                files = withContext(Dispatchers.IO) { history() }
            }
            val scan = {
                Diagnostics.begin()
                permissions.launch(required + POST_NOTIFICATIONS)
            }
            val disconnect = {
                startService(Intent(this@MainActivity, Receiver::class.java).setAction(STOP))
                Unit
            }
            BackHandler(enabled = scanning || page != Page.Transfer) {
                if (scanning) scanning = false else page = Page.Transfer
            }
            MaterialTheme(colorScheme = xferColors) {
                Scaffold(
                    topBar = {
                        Header(if (scanning) "Scan computer code" else page.title,
                            back = when {
                                scanning -> ({ scanning = false })
                                page != Page.Transfer -> ({ page = Page.Transfer })
                                else -> null
                            })
                    },
                    bottomBar = {
                        if (!scanning) Tabs(page) { page = it }
                    }
                ) { padding ->
                    if (page == Page.Files) {
                        LazyColumn(Modifier.padding(padding).fillMaxSize(), contentPadding = PaddingValues(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (files.isEmpty()) item { EmptyFiles() }
                            items(files, key = { it.uri }) { download -> SavedFile(download, ::openFile) }
                        }
                        return@Scaffold
                    }
                    val scroll = key(page, scanning) { rememberScrollState() }
                    Column(Modifier.padding(padding).fillMaxSize().verticalScroll(scroll)
                        .padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        if (scanning) {
                            Text("Center the code from Xfer on your computer")
                            AndroidView(factory = { preview { page = Page.Transfer } }, modifier = Modifier.widthIn(max = 420.dp)
                                .fillMaxWidth().aspectRatio(0.75f))
                        } else when (page) {
                            Page.Settings -> SettingsPage(enabled) { Diagnostics.setEnabled(this@MainActivity, it) }
                            Page.Macs -> {
                                Text(if (state.incoming != null) "Finish the transfer before switching computers."
                                    else "Save multiple computers and receive from one at a time.")
                                Button(onClick = scan, enabled = state.incoming == null) { Text("+  Add computer") }
                                if (state.active) {
                                    Text(state.text)
                                    OutlinedButton(onClick = disconnect) {
                                        Text(if (state.incoming == null) "Disconnect" else "Cancel and disconnect")
                                    }
                                }
                                macs.forEach { mac ->
                                    val pin = mac.endpoint.pin
                                    SavedMac(mac, pin == selected?.endpoint?.pin, state, connect = {
                                        connect(pin, true)
                                        page = Page.Transfer
                                    }, forget = {
                                        pairings.forget(pin)
                                        macs = pairings.all()
                                    })
                                }
                            }
                            Page.Transfer -> {
                                TransferSummary(state, selected?.name)
                                Button(onClick = {
                                    startActivity(Intent(this@MainActivity, ShareActivity::class.java))
                                }) { Text("Send files") }
                                OutlinedButton(onClick = {
                                    startActivity(Intent(this@MainActivity, PhoneActivity::class.java))
                                }) { Text("Receive from phone") }
                                if (state.active) {
                                    OutlinedButton(onClick = disconnect) {
                                        Text(if (state.incoming == null) "Disconnect" else "Cancel and disconnect")
                                    }
                                } else if (macs.isEmpty()) {
                                    Button(onClick = scan) { Text("Scan computer code") }
                                } else {
                                    Button(onClick = { page = Page.Macs }) { Text("Choose or add a computer") }
                                }
                                FileSection(state.incoming, files.take(5), { page = Page.Files }, ::openFile)
                                val trace by Diagnostics.lines.collectAsState()
                                if (enabled && trace.isNotEmpty()) {
                                    HorizontalDivider()
                                    Text("Connection diagnostics", style = MaterialTheme.typography.titleMedium)
                                    Text(trace.joinToString("\n"), style = MaterialTheme.typography.bodySmall)
                                    TextButton(onClick = {
                                        val clipboard = getSystemService(ClipboardManager::class.java)!!
                                        clipboard.setPrimaryClip(ClipData.newPlainText("Xfer diagnostics", trace.joinToString("\n")))
                                    }) { Text("Copy diagnostics") }
                                }
                            }
                            Page.Files -> Unit
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                }
            }
        }
    }

    private fun openFile(file: Download) {
        val view = file.viewIntent()
        try {
            startActivity(view)
        } catch (e: ActivityNotFoundException) {
            Diagnostics.failure("No file viewer", e)
            Toast.makeText(this, "No viewer for this file. Choose an app to share it with.", Toast.LENGTH_LONG).show()
            val share = Intent(Intent.ACTION_SEND).apply {
                type = file.mime
                putExtra(Intent.EXTRA_STREAM, file.uri)
                clipData = view.clipData
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                startActivity(Intent.createChooser(share, "Share file"))
            } catch (failure: RuntimeException) {
                fileError(failure)
            }
        } catch (e: RuntimeException) {
            fileError(e)
        }
    }

    private fun fileError(error: RuntimeException) {
        Diagnostics.failure("Open download", error)
        Toast.makeText(this, "Couldn’t open file. Check Downloads/Xfer in Files.", Toast.LENGTH_LONG).show()
    }

    private fun history() = buildList {
        val collection = Downloads.EXTERNAL_CONTENT_URI
        contentResolver.query(collection, arrayOf(Downloads.DISPLAY_NAME, Downloads._ID, Downloads.SIZE, Downloads.MIME_TYPE, Downloads.VOLUME_NAME),
            "relative_path=? AND is_pending=0", arrayOf(folder), "date_added DESC, _id DESC")?.use {
            while (size < 50 && it.moveToNext()) {
                val name = it.getString(0)
                val uri = Downloads.getContentUri(it.getString(4), it.getLong(1))
                val mime = it.getString(3)?.takeUnless { type -> type.isBlank() || type == "application/octet-stream" }
                    ?: mimeFromName(name) ?: "application/octet-stream"
                add(Download(name, uri, it.getLong(2), mime))
            }
        }
    }

    private fun preview(onPaired: () -> Unit) = SurfaceView(this).apply {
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
                            showError("Scan the current Xfer code on your computer.")
                            return@setPreviewCallback
                        }
                        Diagnostics.add("QR decoded · starting receiver")
                        try {
                            startForegroundService(Intent(this@MainActivity, Receiver::class.java).putExtra("code", text))
                            onPaired()
                        } catch (e: RuntimeException) {
                            Diagnostics.failure("Start receiver", e)
                            showError("Couldn’t start receiver. Reopen Xfer and scan again.")
                        }
                    }
                    cam.startPreview()
                } catch (e: Exception) {
                    Diagnostics.failure("Camera", e)
                    scanning = false
                    showError("Camera unavailable. Close other camera apps and retry.")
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
private fun SettingsPage(enabled: Boolean, onToggle: (Boolean) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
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
