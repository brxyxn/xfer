package local.xfer

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap

data class Download(val name: String, val uri: Uri, val size: Long, val mime: String) {
    fun viewIntent() = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mime)
        clipData = ClipData.newRawUri(name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}

internal fun mimeFromName(name: String): String? =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
