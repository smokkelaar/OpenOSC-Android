package org.openosc.android.ui

import android.net.Uri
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

/** A file-name stamp such as 20261209-2215. */
fun stamp(): String = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
