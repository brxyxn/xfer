package local.xfer

import android.Manifest
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class ShareActivity : ComponentActivity() {
    private val pairings by lazy { Pairings(this) }
    private var files by mutableStateOf(listOf<Uri>())
    private var discovery: PhoneDiscovery? = null
    private var phones by mutableStateOf(listOf<NearbyPhone>())
    private var hasNetworkPermission by mutableStateOf(false)
    private var nearbyError by mutableStateOf("")
    private var macs by mutableStateOf(listOf<Mac>())
    private var destination by mutableStateOf<String?>(null)
    private var error by mutableStateOf("")
    private var batch by mutableStateOf<String?>(null)
    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { picked ->
        if (picked.isNotEmpty()) {
            files = picked.filter { it.scheme == "content" }
            batch = null
            error = ""
        }
    }
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        error = if (granted) "" else "Allow local network access to send files."
        if (granted && discovery == null) search()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        files = savedInstanceState?.getParcelableArrayList("files", Uri::class.java) ?: sharedFiles()
        destination = savedInstanceState?.getString("destination") ?: pairings.lastUpload ?: pairings.last
        batch = savedInstanceState?.getString("batch") ?: intent.getStringExtra("uploadId")
        if (files.isEmpty() && intent.action in listOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) {
            error = "Share a file from Photos or Files, or choose files below."
        }
        setContent {
            val upload by uploadState.collectAsState()
            val question by outgoingPrompt.collectAsState()
            val own = upload.takeIf { it.id == batch }
            val names by produceState(emptyList<String>(), files) {
                value = withContext(Dispatchers.IO) {
                    files.map { uri -> runCatching { fileDetails(uri).first }.getOrDefault("Unreadable file") }
                }
            }
            MaterialTheme(colorScheme = xferColors) {
                if (own?.running == true) question?.let { ConfirmPhone(it) }
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Send files", style = MaterialTheme.typography.headlineSmall)
                    if (files.isNotEmpty()) Text("${files.size} selected")
                    names.forEach { Text(it) }
                    OutlinedButton(enabled = !upload.running, onClick = { picker.launch(arrayOf("*/*")) }) {
                        Text("Choose files")
                    }
                    Text("Nearby phones", style = MaterialTheme.typography.titleMedium)
                    if (Build.VERSION.SDK_INT >= 37 && !hasNetworkPermission) {
                        OutlinedButton(onClick = { permission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) }) {
                            Text("Allow nearby search")
                        }
                    } else if (phones.isEmpty() && !upload.running) {
                        Text(nearbyError.ifEmpty { "Open Receive from phone on the other phone using the same Wi-Fi." })
                        TextButton(onClick = ::search) { Text("Search again") }
                    }
                    phones.forEach { phone ->
                        val key = "phone-" + phone.endpoint.pin
                        Row {
                            RadioButton(selected = destination == key, enabled = !upload.running,
                                onClick = { destination = key })
                            Text(phone.name, Modifier.padding(top = 12.dp))
                        }
                    }
                    Text("Computers", style = MaterialTheme.typography.titleMedium)
                    if (macs.isEmpty()) {
                        Text("No saved computers.")
                        Button(onClick = { startActivity(Intent(this@ShareActivity, MainActivity::class.java).putExtra("returnAfterPairing", true)) }) {
                            Text("Open Xfer to pair")
                        }
                    }
                    macs.forEach { mac ->
                        val pin = mac.endpoint.pin
                        Row {
                            RadioButton(selected = destination == pin, enabled = !upload.running,
                                onClick = { destination = pin })
                            Text(mac.name, Modifier.padding(top = 12.dp))
                        }
                    }
                    if (upload.running) {
                        Text(upload.message)
                        upload.progress?.let { fraction -> LinearProgressIndicator(progress = { fraction }) }
                        OutlinedButton(onClick = {
                            startService(Intent(this@ShareActivity, UploadService::class.java).setAction(UPLOAD_CANCEL))
                        }) { Text("Cancel transfer") }
                    } else {
                        Button(enabled = files.isNotEmpty() && (selectedPhone() != null || macs.any { it.endpoint.pin == destination }),
                            onClick = ::send) { Text("Send") }
                    }
                    if (!error.isBlank()) Text(error)
                    if (own != null) {
                        if (!own.running) Text(own.message)
                        own.results.forEach { Text(it) }
                    }
                }
            }
        }
        if (savedInstanceState == null && intent.action == null) picker.launch(arrayOf("*/*"))
    }

    private fun selectedPhone() = phones.firstOrNull { "phone-" + it.endpoint.pin == destination }

    private fun networkAllowed() = Build.VERSION.SDK_INT < 37 ||
        checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

    private fun search() {
        discovery?.stop()
        nearbyError = ""
        hasNetworkPermission = networkAllowed()
        if (hasNetworkPermission) {
            discovery = PhoneDiscovery(this) { results, message ->
                phones = results
                nearbyError = message
            }.also { it.start() }
        }
    }

    override fun onStart() {
        super.onStart()
        search()
    }

    override fun onStop() {
        discovery?.stop()
        discovery = null
        phones = emptyList()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (networkAllowed() != hasNetworkPermission) search()
        macs = pairings.all()
        if (destination?.startsWith("phone-") != true && macs.none { it.endpoint.pin == destination }) {
            destination = pairings.last ?: macs.firstOrNull()?.endpoint?.pin
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putParcelableArrayList("files", ArrayList(files))
        outState.putString("destination", destination)
        outState.putString("batch", batch)
        super.onSaveInstanceState(outState)
    }

    private fun sharedFiles(): List<Uri> = runCatching {
        val streams = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE ->
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> return emptyList()
        }
        streams.ifEmpty {
            val clip = intent.clipData
            List(clip?.itemCount ?: 0) { clip!!.getItemAt(it).uri }.filterNotNull()
        }.filter { it.scheme == "content" }.distinct()
    }.getOrDefault(emptyList())

    private fun send() {
        if (Build.VERSION.SDK_INT >= 37 &&
            checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED) {
            permission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
            return
        }
        val allowed = files.all {
            checkUriPermission(it, android.os.Process.myPid(), android.os.Process.myUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED
        }
        if (!allowed) {
            error = "Xfer can’t read one of these files. Choose it again in Files."
            return
        }
        val pin = destination ?: return
        val phone = selectedPhone()
        if (phone == null && macs.none { it.endpoint.pin == pin }) return
        val clip = ClipData.newUri(contentResolver, "Files to send", files.first())
        files.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
        val id = java.util.UUID.randomUUID().toString()
        try {
            startForegroundService(Intent(this, UploadService::class.java).apply {
                clipData = clip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (phone == null) putExtra("pin", pin) else {
                    putExtra("phonePin", phone.endpoint.pin)
                    putExtra("phoneName", phone.name)
                    putExtra("wifi", phone.network)
                    putExtra("ip", phone.endpoint.ip.hostAddress)
                    putExtra("port", phone.endpoint.port)
                }
                putExtra("id", id)
            })
            batch = id
            error = ""
        } catch (_: RuntimeException) {
            error = "Couldn’t start the transfer. Try again."
        }
    }
}

internal fun android.content.Context.fileDetails(uri: Uri): Pair<String, Long?> {
    val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
    return contentResolver.query(uri, columns, null, null, null)?.use { cursor ->
        if (!cursor.moveToFirst()) return@use null
        val name = cursor.getColumnIndex(columns[0])
        val size = cursor.getColumnIndex(columns[1])
        safeName(if (name >= 0) cursor.getString(name) ?: "shared file" else "shared file") to
            (if (size >= 0 && !cursor.isNull(size)) cursor.getLong(size).takeIf { it >= 0 } else null)
    } ?: ("shared file" to null)
}
