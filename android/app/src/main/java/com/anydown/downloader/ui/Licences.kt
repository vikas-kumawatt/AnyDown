package com.anydown.downloader.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/** What the app is made of, and under which terms. The files are in assets/licences. */
@Composable
fun LicencesDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    val paragraphs = remember { licenceText(context) }

    Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Palette.base).systemBarsPadding()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Licences", style = Type.title)
                Spacer(Modifier.weight(1f))
                CloseButton(onClick = onClose, label = "Close")
            }
            LazyColumn(contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 40.dp)) {
                items(paragraphs) { Text(it, Modifier.padding(bottom = 14.dp), style = Type.body) }
            }
        }
    }
}

private val FILES = listOf("NOTICES", "GPL-3.0", "LGPL-2.1", "Apache-2.0", "OFL-1.1")

/** In paragraphs, so that only those on screen are laid out. */
private fun licenceText(context: Context): List<String> = FILES.flatMap { name ->
    context.assets.open("licences/$name.txt").bufferedReader().use { it.readText() }
        .split(Regex("\n\\s*\n")).map(String::trimEnd).filter(String::isNotBlank)
}
