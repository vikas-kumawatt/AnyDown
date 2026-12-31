package com.anydown.downloader.data

import android.content.Context
import com.anydown.downloader.domain.GoogleDrive

/** Where a download's upload goes. Decided when it's asked for, so later changes to the settings don't move it. */
data class DriveTarget(
    val accountEmail: String?,
    val folderName: String,
    val deleteLocal: Boolean,
)

/** An unfinished upload. Drive takes the rest of the file at [address]. */
data class DriveSession(
    val address: String,
    val bytes: Long,
    val accountEmail: String?,
    val folderName: String,
) {
    fun fits(bytes: Long, accountEmail: String?, folderName: String) =
        bytes == this.bytes && accountEmail == this.accountEmail && folderName == this.folderName
}

/**
 * Persists Google Drive upload settings in the app's existing SharedPreferences.
 *
 * No OAuth tokens or secrets are stored here — Play Services manages the grant
 * and issues short-lived access tokens on demand.
 */
object DrivePrefs {

    /** Where uploads go as things are set now. */
    fun target(context: Context): DriveTarget = load(context).let {
        DriveTarget(it.accountEmail, it.folderName, it.deleteLocalAfterUpload)
    }

    private const val PREFS = "anydown"
    private const val KEY_CONNECTED = "drive_connected"
    private const val KEY_ACCOUNT_EMAIL = "drive_account_email"
    private const val KEY_ENABLED = "drive_auto_upload"
    /** Whether uploads were on when Drive was disconnected, so that connecting doesn't change it. */
    private const val KEY_WANTED = "drive_auto_upload_wanted"
    private const val KEY_DELETE_LOCAL = "drive_delete_local"
    private const val KEY_FOLDER_NAME = "drive_folder_name"
    private const val KEY_CACHED_FOLDER_ID = "drive_cached_folder_id"
    private const val KEY_CACHED_FOLDER_NAME = "drive_cached_folder_name"

    data class Settings(
        val connected: Boolean,
        val accountEmail: String?,
        val enabled: Boolean,
        val deleteLocalAfterUpload: Boolean,
        val folderName: String,
    )

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(context: Context): Settings {
        val p = prefs(context)
        return Settings(
            connected = p.getBoolean(KEY_CONNECTED, false),
            accountEmail = p.getString(KEY_ACCOUNT_EMAIL, null)?.takeIf { it.isNotBlank() },
            enabled = p.getBoolean(KEY_ENABLED, false),
            deleteLocalAfterUpload = p.getBoolean(KEY_DELETE_LOCAL, false),
            folderName = GoogleDrive.sanitizeFolderName(p.getString(KEY_FOLDER_NAME, null)),
        )
    }

    fun isConnected(context: Context): Boolean = prefs(context).getBoolean(KEY_CONNECTED, false)

    fun isEnabled(context: Context): Boolean {
        val p = prefs(context)
        return p.getBoolean(KEY_CONNECTED, false) && p.getBoolean(KEY_ENABLED, false)
    }

    /** Turns uploading on, unless it was off when Drive was last disconnected. */
    fun setConnected(context: Context, email: String?) {
        val p = prefs(context)
        val previousEmail = p.getString(KEY_ACCOUNT_EMAIL, null)
        val editor = p.edit()
            .putBoolean(KEY_CONNECTED, true)
            .putString(KEY_ACCOUNT_EMAIL, email?.takeIf { it.isNotBlank() })
            .putBoolean(KEY_ENABLED, p.getBoolean(KEY_WANTED, true))
        // Switching accounts invalidates any cached Drive folder ID.
        if (previousEmail != email) {
            editor.remove(KEY_CACHED_FOLDER_ID).remove(KEY_CACHED_FOLDER_NAME)
        }
        editor.apply()
    }

    fun clearConnection(context: Context) {
        prefs(context).edit()
            .putBoolean(KEY_CONNECTED, false)
            .remove(KEY_ACCOUNT_EMAIL)
            .putBoolean(KEY_ENABLED, false)
            .putBoolean(KEY_WANTED, prefs(context).getBoolean(KEY_ENABLED, true))
            // Connecting can turn uploads on again. Losing the phone's copy has to be
            // chosen again.
            .putBoolean(KEY_DELETE_LOCAL, false)
            .remove(KEY_CACHED_FOLDER_ID)
            .remove(KEY_CACHED_FOLDER_NAME)
            .apply()
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun setDeleteLocal(context: Context, deleteLocal: Boolean) {
        prefs(context).edit().putBoolean(KEY_DELETE_LOCAL, deleteLocal).apply()
    }

    fun setFolderName(context: Context, folderName: String) {
        val current = prefs(context).getString(KEY_FOLDER_NAME, null)
        val editor = prefs(context).edit().putString(KEY_FOLDER_NAME, folderName.trim())
        if (GoogleDrive.sanitizeFolderName(current) != GoogleDrive.sanitizeFolderName(folderName)) {
            editor.remove(KEY_CACHED_FOLDER_ID).remove(KEY_CACHED_FOLDER_NAME)
        }
        editor.apply()
    }

    fun getCachedFolderId(context: Context, sanitizedFolderName: String): String? {
        val p = prefs(context)
        val cachedName = p.getString(KEY_CACHED_FOLDER_NAME, null)
        return if (cachedName == sanitizedFolderName) {
            p.getString(KEY_CACHED_FOLDER_ID, null)?.takeIf { it.isNotBlank() }
        } else {
            null
        }
    }

    fun setCachedFolderId(context: Context, sanitizedFolderName: String, folderId: String) {
        prefs(context).edit()
            .putString(KEY_CACHED_FOLDER_NAME, sanitizedFolderName)
            .putString(KEY_CACHED_FOLDER_ID, folderId)
            .apply()
    }

    fun clearCachedFolderId(context: Context) {
        prefs(context).edit()
            .remove(KEY_CACHED_FOLDER_ID)
            .remove(KEY_CACHED_FOLDER_NAME)
            .apply()
    }
}
