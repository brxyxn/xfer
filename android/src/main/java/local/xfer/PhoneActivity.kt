package local.xfer

import android.Manifest.permission.*
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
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
import androidx.core.content.edit

@Composable
internal fun ConfirmPhone(question: Confirmation) {
    AlertDialog(
        onDismissRequest = { question.decide(false) },
        title = { Text("Compare codes") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Check that this code also appears on ${question.name}.")
                Text(question.code, style = MaterialTheme.typography.displaySmall)
                Text("Only continue if both codes match.")
            }
        },
        confirmButton = { Button(onClick = { question.decide(true) }) { Text("Codes match") } },
        dismissButton = { TextButton(onClick = { question.decide(false) }) { Text("Decline") } }
    )
}

class PhoneActivity : ComponentActivity() {
    private var startWhenVisible = false
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (allowed()) {
            startWhenVisible = true
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) begin()
        } else phoneStatus.value = Status("Allow local network access to receive files.")
    }

    private fun allowed() = Build.VERSION.SDK_INT < 37 ||
        checkSelfPermission(ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

    private fun begin() {
        startWhenVisible = false
        if (!allowed() || checkSelfPermission(POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !getPreferences(MODE_PRIVATE).getBoolean("asked", false)) {
            getPreferences(MODE_PRIVATE).edit { putBoolean("asked", true) }
            permissions.launch(if (Build.VERSION.SDK_INT >= 37) arrayOf(ACCESS_LOCAL_NETWORK, POST_NOTIFICATIONS)
                else arrayOf(POST_NOTIFICATIONS))
            return
        }
        runCatching { startForegroundService(Intent(this, PhoneReceiver::class.java)) }
            .onFailure { phoneStatus.value = Status("Couldn’t start receiver. Try again.") }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startWhenVisible = savedInstanceState == null && !phoneStatus.value.active
        setContent {
            val state by phoneStatus.collectAsState()
            val question by incomingPrompt.collectAsState()
            MaterialTheme(colorScheme = xferColors) {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text("Receive from phone", style = MaterialTheme.typography.headlineSmall)
                        Text(state.text)
                        state.incoming?.let {
                            Text(it.name)
                            LinearProgressIndicator(progress = { it.fraction }, modifier = Modifier.fillMaxWidth())
                            Text("${byteLabel(it.received)} of ${byteLabel(it.size)}")
                        }
                        if (state.active) {
                            Text("Keep this screen open until both phones confirm. Files save to Downloads/Xfer.")
                            OutlinedButton(onClick = { PhoneReceiver.stopReceiving() }) { Text("Cancel") }
                        } else {
                            Button(onClick = ::begin) { Text("Receive again") }
                        }
                        TextButton(onClick = { finish() }) { Text("Back to Xfer") }
                    }
                }
                question?.let { ConfirmPhone(it) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        PhoneReceiver.show()
        if (startWhenVisible) begin()
    }

    override fun onStop() {
        if (!isChangingConfigurations) PhoneReceiver.hide()
        super.onStop()
    }
}
