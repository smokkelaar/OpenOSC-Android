package org.openosc.android.ui

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Saves bytes where the user picks (Storage Access Framework): no storage permission and no
 * file provider needed, and the file can go to Downloads, Drive or any other provider.
 */
@Composable
fun rememberSaveFile(mime: String, onDone: (String) -> Unit): (String, ByteArray) -> Unit {
    val context = LocalContext.current
    val pending = remember { arrayOfNulls<ByteArray>(1) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(mime)) { uri: Uri? ->
        val data = pending[0]
        pending[0] = null
        if (uri == null || data == null) return@rememberLauncherForActivityResult
        try {
            context.contentResolver.openOutputStream(uri)?.use { it.write(data) } ?: error("no output stream")
            onDone("Saved ${data.size} bytes")
        } catch (e: Exception) {
            onDone("Save failed: ${e.message}")
        }
    }
    return { name, data ->
        pending[0] = data
        launcher.launch(name)
    }
}

/** Opens a document the user picks and hands over its bytes. */
@Composable
fun rememberOpenFile(onBytes: (ByteArray?, String?) -> Unit): (Array<String>) -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        try {
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            onBytes(bytes, null)
        } catch (e: Exception) {
            onBytes(null, e.message)
        }
    }
    return { types -> launcher.launch(types) }
}

/**
 * Hands bytes to another app through the share sheet (chat, mail, Drive, …) via a cached file
 * and the app's FileProvider. Returns an error message, or null when the sheet opened.
 */
fun shareBytes(context: Context, name: String, mime: String, data: ByteArray): String? = try {
    val dir = File(context.cacheDir, "shared").apply { mkdirs() }
    val old = System.currentTimeMillis() - 86_400_000L
    dir.listFiles()?.filter { it.lastModified() < old }?.forEach { it.delete() }
    val file = File(dir, name)
    file.writeBytes(data)
    val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
    val send = Intent(Intent.ACTION_SEND)
        .setType(mime)
        .putExtra(Intent.EXTRA_STREAM, uri)
        .putExtra(Intent.EXTRA_SUBJECT, name)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    send.clipData = ClipData.newRawUri(name, uri)
    context.startActivity(Intent.createChooser(send, name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    null
} catch (e: Exception) {
    e.message ?: e.javaClass.simpleName
}

/** A file-name stamp such as 20261209-2215. */
fun stamp(): String = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
