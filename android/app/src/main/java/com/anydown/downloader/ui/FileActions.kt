package com.anydown.downloader.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.core.content.FileProvider
import com.anydown.downloader.domain.GoogleDrive
import java.io.File

/**
 * Hands a finished file to another app.
 *
 * Other apps can't be given a raw path, so files go out as content URIs from the
 * FileProvider in the manifest, readable only by the app the user picks.
 */
object FileActions {

    fun open(context: Context, path: String) = launch(context, path) { uri, mime ->
        Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    fun share(context: Context, path: String) = launch(context, path) { uri, mime ->
        val send = Intent(Intent.ACTION_SEND)
            .setType(mime)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // The chooser only passes the read grant on for a URI in clipData.
        send.clipData = ClipData.newRawUri(null, uri)
        Intent.createChooser(send, null)
    }

    /** What someone would need to see to say what went wrong. Copied, not sent anywhere. */
    fun copyDetails(context: Context, message: String, detail: String) {
        val app = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
        val text = "AnyDown $app · Android ${Build.VERSION.RELEASE} · ${Build.MANUFACTURER} ${Build.MODEL}\n$message\n\n$detail"
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("AnyDown error", text))
        // Android 13 and newer show this by themselves.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) toast(context, "Copied")
    }

    fun openPage(context: Context, address: String) = try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address)))
    } catch (e: ActivityNotFoundException) {
        toast(context, "No browser on this phone. The address is $address")
    }

    private fun launch(context: Context, path: String, intentFor: (Uri, String) -> Intent) {
        val file = File(path)
        if (!file.isFile) {
            toast(context, "That file is no longer on this phone.")
            return
        }
        try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
            context.startActivity(intentFor(uri, GoogleDrive.mimeTypeFor(file.name)))
        } catch (e: ActivityNotFoundException) {
            toast(context, "No app on this phone can open this file.")
        } catch (e: IllegalArgumentException) {
            // Outside the folder the provider is allowed to serve.
            toast(context, "This file can't be shared from here.")
        }
    }

    private fun toast(context: Context, message: String) =
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
}
