package local.xfer

import android.net.Uri
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val ink = Color(0xff202023)
private val panel = Color(0xff29292d)
private val line = Color(0xff3c3c42)
private val muted = Color(0xffb6b6bf)
private val blue = Color(0xff78baff)
private val frost = Color(0xff72d9e6)
val xferColors = darkColorScheme(primary = blue, onPrimary = Color(0xff102336),
    background = ink, surface = panel, outline = line, outlineVariant = line)

enum class Page(val title: String, val label: String, val icon: String) {
    Transfer("File transfer", "Transfer", "M3 7H21L16 2M21 17H3L8 22"),
    Macs("My Macs", "Macs", "M4 16V5H20V16ZM2 19H22"),
    Files("Downloads / Xfer", "Files", "M2 19V5Q2 4 3 4H9L12 7H21Q22 7 22 8V19Q22 20 21 20H3Q2 20 2 19Z"),
    Settings("Settings", "Settings", "M3 7H6M12 7H21M3 17H12M18 17H21M6 7a3 3 0 1 0 6 0a3 3 0 1 0 -6 0M12 17a3 3 0 1 0 6 0a3 3 0 1 0 -6 0")
}

@Composable
private fun Glyph(data: String, tint: Color, modifier: Modifier = Modifier.size(22.dp)) {
    val path = remember(data) { PathParser().parsePathString(data).toPath() }
    Canvas(modifier) {
        scale(size.minDimension / 24f, pivot = Offset.Zero) {
            drawPath(path, tint, style = Stroke(1.7f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

@Composable
fun Header(title: String, back: (() -> Unit)?) {
    Box(Modifier.fillMaxWidth().statusBarsPadding().heightIn(min = 58.dp), contentAlignment = Alignment.Center) {
        if (back != null) {
            TextButton(back, Modifier.align(Alignment.CenterStart)) { Text("Back") }
        }
        Text(title, Modifier.padding(horizontal = 72.dp), fontSize = 18.sp, fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center)
    }
}

@Composable
fun Tabs(current: Page, select: (Page) -> Unit) {
    Column(Modifier.background(panel)) {
        HorizontalDivider()
        Row(Modifier.navigationBarsPadding().fillMaxWidth()) {
            Page.entries.forEach { page ->
                val color = if (page == current) blue else muted
                Column(Modifier.weight(1f).selectable(page == current, role = Role.Tab, onClick = { select(page) })
                    .padding(vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Glyph(page.icon, color)
                    Text(page.label, color = color, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun Tile(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Surface(modifier, shape = RoundedCornerShape(13.dp), color = panel,
        border = BorderStroke(1.dp, line), content = content)
}

@Composable
private fun DeviceBubble(icon: String, center: Boolean = false) {
    Box(Modifier.size(if (center) 60.dp else 54.dp).background(if (center) Color(0xff243549) else panel, CircleShape)
        .border(1.dp, if (center) blue.copy(alpha = .4f) else line, CircleShape), contentAlignment = Alignment.Center) {
        Glyph(icon, if (center) blue else Color.White, Modifier.size(26.dp))
    }
}

@Composable
fun TransferSummary(state: Status, mac: String?) {
    val file = state.incoming
    Box(Modifier.size(244.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize().padding(3.dp)) {
            drawCircle(line, style = Stroke(2.dp.toPx()))
            drawCircle(if (state.active) blue else muted, radius = size.minDimension * .355f,
                style = Stroke(1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 5.dp.toPx()))))
            if (file != null) drawArc(blue, -90f, 360f * file.fraction, false,
                style = Stroke(3.dp.toPx(), cap = StrokeCap.Round))
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            DeviceBubble("M4 16V5H20V16ZM2 19H22")
            DeviceBubble("M12 3V15M7 10L12 15L17 10M3 13V20H21V13", true)
            DeviceBubble("M7 2H17Q19 2 19 4V20Q19 22 17 22H7Q5 22 5 20V4Q5 2 7 2ZM10 19H14")
        }
        Column(Modifier.offset(y = 67.dp).background(ink, RoundedCornerShape(10.dp)).padding(horizontal = 8.dp)
            .widthIn(max = 180.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(if (file != null) "Receiving from" else if (mac != null) "Mac" else "Xfer", color = muted, fontSize = 12.sp)
            Text(mac ?: if (state.active) "Connecting…" else "Mac to Android", fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    Text(if (!state.active && state.text == "Ready to pair") "Join the same Wi-Fi as your Mac. Files save automatically until you disconnect."
        else state.text, color = muted, fontSize = 14.sp, textAlign = TextAlign.Center)
    if (state.active) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val values = listOf("Items" to state.stats.files.toString(),
                "Size" to byteLabel(state.stats.bytes + (file?.received ?: 0)),
                "Speed" to (file?.speed?.takeIf { it > 0 }?.let { byteLabel(it) + "/s" } ?: "—"))
            values.forEach { (label, value) ->
                Tile(Modifier.weight(1f)) {
                    Column(Modifier.padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(label, color = muted, fontSize = 12.sp, letterSpacing = .6.sp)
                        Text(value, fontSize = 16.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
                    }
                }
            }
        }
    }
}

@Composable
fun SavedMac(mac: Mac, current: Boolean, state: Status, connect: () -> Unit, forget: () -> Unit) {
    Tile(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(mac.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(mac.endpoint.pin.take(8), color = muted, fontSize = 12.sp)
            }
            if (current) {
                Text("Selected", color = blue)
            } else {
                TextButton(forget) { Text("Forget", color = muted) }
                OutlinedButton(connect, enabled = state.incoming == null) {
                    Text(if (state.active) "Switch" else "Connect")
                }
            }
        }
    }
}

@Composable
fun EmptyFiles() {
    Text("Received files will appear here.", color = muted, fontSize = 14.sp)
}

@Composable
fun SavedFile(item: Download, open: (Download) -> Unit) {
    FileRow(item.name, byteLabel(item.size), download = item, onClick = { open(item) })
}

@Composable
fun FileSection(file: Incoming?, downloads: List<Download>, showAll: () -> Unit, open: (Download) -> Unit) {
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
        Text("File details", fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
        TextButton(showAll) { Text("View all") }
    }
    if (file == null && downloads.isEmpty()) EmptyFiles()
    if (file != null) FileRow(file.name, byteLabel(file.received) + " / " + byteLabel(file.size), file.fraction)
    downloads.forEach { item -> key(item.uri) { SavedFile(item, open) } }
}

@Composable
private fun FileRow(name: String, detail: String, progress: Float? = null, download: Download? = null,
                    onClick: (() -> Unit)? = null) {
    Tile(Modifier.fillMaxWidth()) {
        Row((if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(13.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(44.dp).clip(CircleShape).background(line), contentAlignment = Alignment.Center) {
                Glyph("M5 2H14L19 7V22H5ZM14 2V8H19M9 13H15M9 17H13", muted)
                if (download != null && download.mime.startsWith("image/")) Thumbnail(download.uri)
            }
            Column(Modifier.weight(1f)) {
                Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium, fontSize = 15.sp)
                Text(detail, color = muted, fontSize = 13.sp)
            }
            if (progress != null) {
                Box(Modifier.size(46.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxSize(),
                        color = frost, strokeWidth = 2.dp, trackColor = line)
                    Text("${(progress * 100).toInt()}%", fontSize = 12.sp)
                }
            } else Glyph("M9 5L16 12L9 19", muted, Modifier.size(16.dp))
        }
    }
}

@Composable
private fun Thumbnail(uri: Uri) {
    val resolver = LocalContext.current.contentResolver
    val image by produceState<ImageBitmap?>(null, uri) {
        value = withContext(Dispatchers.IO) {
            runCatching { resolver.loadThumbnail(uri, android.util.Size(144, 144), null).asImageBitmap() }.getOrNull()
        }
    }
    image?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
}
