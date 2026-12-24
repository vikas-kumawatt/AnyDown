package com.anydown.downloader.service

/** Whether the app is on screen, where a notification would only repeat it. */
object AppVisibility {
    @Volatile
    var isVisible: Boolean = false
}
