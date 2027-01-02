package com.anydown.downloader.ui

import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.SubcomposeAsyncImage
import com.anydown.downloader.data.YtDlpSource
import com.anydown.downloader.domain.Filenames
import com.anydown.downloader.domain.FormatPlanner
import com.anydown.downloader.domain.GoogleDrive
import com.anydown.downloader.domain.Links
import com.anydown.downloader.domain.Platforms
import com.anydown.downloader.domain.Playlists
import com.anydown.downloader.domain.QualityPref
import com.anydown.downloader.domain.Subtitles
import com.anydown.downloader.service.DownloadBus

/* ------------------------------------------------------------------------ */
/* Acknowledgement                                                          */
/* ------------------------------------------------------------------------ */

@Composable
fun AcknowledgementScreen(onAccept: () -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .background(Palette.base)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Gutter),
    ) {
        Spacer(Modifier.height(64.dp))
        AnyDownLogo(Modifier.size(56.dp))

        Spacer(Modifier.height(36.dp))
        Text("Before you\nbegin", style = Type.display)

        Spacer(Modifier.height(18.dp))
        Text(
            "Downloading may breach a platform's terms of service, and most " +
                "content is protected by copyright.",
            style = Type.body,
        )

        Spacer(Modifier.height(32.dp))
        listOf(
            "No DRM" to "Paid and protected content is out of scope.",
            "Private viewing" to "Never redistribution.",
        ).forEachIndexed { index, (heading, detail) ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(CardRadius))
                    .background(Palette.surface)
                    .padding(16.dp)
            ) {
                Text(
                    "0${index + 1}",
                    style = Type.figureSmall.copy(color = Palette.textTertiary),
                    modifier = Modifier.padding(end = 16.dp, top = 2.dp),
                )
                Column {
                    Text(heading, style = Type.bodyBright)
                    Spacer(Modifier.height(2.dp))
                    Text(detail, style = Type.small.copy(color = Palette.textTertiary))
                }
            }
            Spacer(Modifier.height(10.dp))
        }

        Spacer(Modifier.height(26.dp))
        PrimaryButton("I have the right to download", onAccept)

        Spacer(Modifier.height(14.dp))
        Text(
            "Shown once.",
            style = Type.small.copy(color = Palette.textTertiary),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(48.dp))
    }
}

/* ------------------------------------------------------------------------ */
/* Home                                                                     */
/* ------------------------------------------------------------------------ */

@Composable
fun HomeScreen(
    state: DownloaderViewModel.UiState,
    jobs: List<DownloadBus.Job>,
    onUrlChange: (String) -> Unit,
    onFetch: () -> Unit,
    onCancelFetch: () -> Unit,
    onFetchPlaylist: () -> Unit,
    onDownloadEntries: (List<Playlists.Entry>, QualityPref) -> Unit,
    onToggleSettings: () -> Unit,
    onQualityChange: (QualityPref) -> Unit,
    onSubtitlesChange: (Boolean) -> Unit,
    onSubtitleLanguagesChange: (String) -> Unit,
    onStopAll: () -> Unit,
    onDownload: (FormatPlanner.Option) -> Unit,
    onUpdateEngine: () -> Unit,
    onDismissMessages: () -> Unit,
    onCancelJob: (String) -> Unit,
    onRetryJob: (String) -> Unit,
    onRemoveJob: (String) -> Unit,
    onOpenFile: (String) -> Unit,
    onShareFile: (String) -> Unit,
    onUploadJobToDrive: (DownloadBus.Job) -> Unit,
    onClearFinished: () -> Unit,
    onToggleAdvanced: () -> Unit,
    onProxyChange: (String) -> Unit,
    onFindProxy: () -> Unit,
    onToggleDrivePanel: () -> Unit,
    onConnectDrive: () -> Unit,
    onDisconnectDrive: () -> Unit,
    onDriveEnabledChange: (Boolean) -> Unit,
    onDriveDeleteLocalChange: (Boolean) -> Unit,
    onDriveFolderChange: (String) -> Unit,
) {
    val busy = state.stage is DownloaderViewModel.Stage.Resolving

    Column(Modifier.fillMaxSize().background(Palette.base)) {
        TopBar(state.engineReady, state.canMerge, onUpdateEngine)

        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Gutter),
        ) {
            Spacer(Modifier.height(26.dp))
            UrlField(
                url = state.url,
                onUrlChange = onUrlChange,
                onSubmit = onFetch,
                enabled = !busy,
            )

            Spacer(Modifier.height(18.dp))
            PrimaryButton(
                label = "Fetch",
                onClick = onFetch,
                enabled = state.url.isNotBlank(),
                loading = busy,
                loadingLabel = "Reading link",
            )
            if (busy) {
                Spacer(Modifier.height(10.dp))
                GhostButton("Cancel", onCancelFetch, Modifier.align(Alignment.End), color = Palette.danger)
            }

            Spacer(Modifier.height(14.dp))
            DownloadSettingsPanel(
                open = state.settingsOpen,
                quality = state.quality,
                subtitles = state.subtitles,
                languages = state.subtitleLanguages,
                onToggle = onToggleSettings,
                onQualityChange = onQualityChange,
                onSubtitlesChange = onSubtitlesChange,
                onLanguagesChange = onSubtitleLanguagesChange,
            )

            Spacer(Modifier.height(4.dp))
            GoogleDrivePanel(
                open = state.driveOpen,
                connected = state.driveConnected,
                email = state.driveEmail,
                enabled = state.driveEnabled,
                deleteLocal = state.driveDeleteLocal,
                folderName = state.driveFolderName,
                busy = state.driveBusy,
                status = state.driveStatus,
                error = state.driveError,
                accessLeft = state.driveAccessLeft,
                onToggle = onToggleDrivePanel,
                onConnect = onConnectDrive,
                onDisconnect = onDisconnectDrive,
                onEnabledChange = onDriveEnabledChange,
                onDeleteLocalChange = onDriveDeleteLocalChange,
                onFolderChange = onDriveFolderChange,
            )

            Spacer(Modifier.height(4.dp))
            AdvancedPanel(
                open = state.advancedOpen,
                proxy = state.proxy,
                findingProxy = state.findingProxy,
                proxyStatus = state.proxyStatus,
                onToggle = onToggleAdvanced,
                onProxyChange = onProxyChange,
                onFindProxy = onFindProxy,
            )

            if (!state.engineReady) {
                Spacer(Modifier.height(16.dp))
                Notice("Unpacking the download engine. First launch only.")
            } else if (!state.canMerge) {
                Spacer(Modifier.height(16.dp))
                Notice(
                    "ffmpeg didn't load, so video and audio can't be combined. " +
                        "Quality is capped and some sites won't work at all.",
                    tone = NoticeTone.WARNING,
                )
            }

            state.error?.let { error ->
                Spacer(Modifier.height(16.dp))
                Notice(
                    message = error.message,
                    tone = NoticeTone.ERROR,
                    detail = error.detail,
                    onDismiss = onDismissMessages,
                )
            }

            state.notice?.let { notice ->
                Spacer(Modifier.height(16.dp))
                Notice(notice, NoticeTone.SUCCESS, onDismiss = onDismissMessages)
            }

            (state.stage as? DownloaderViewModel.Stage.Ready)?.let { ready ->
                Spacer(Modifier.height(34.dp))
                if (ready.media.playlist.isNotEmpty()) {
                    PlaylistBlock(
                        media = ready.media,
                        initialQuality = state.quality,
                        onDownload = onDownloadEntries,
                    )
                } else ResultBlock(
                    media = ready.media,
                    onShowPlaylist = onFetchPlaylist.takeIf { Links.isVideoInPlaylist(ready.url) },
                    driveAutoUpload = state.driveConnected && state.driveEnabled,
                    driveFolderName = state.driveFolderName,
                    onDownload = onDownload,
                )
            }

            if (jobs.isNotEmpty()) {
                Spacer(Modifier.height(36.dp))
                ActivityBlock(
                    jobs = jobs,
                    driveConnected = state.driveConnected,
                    onCancelJob = onCancelJob,
                    onRetryJob = onRetryJob,
                    onRemoveJob = onRemoveJob,
                    onOpenFile = onOpenFile,
                    onShareFile = onShareFile,
                    onUploadJobToDrive = onUploadJobToDrive,
                    onClearFinished = onClearFinished,
                    onStopAll = onStopAll,
                )
            }

            Spacer(Modifier.height(36.dp))
            var showLicences by remember { mutableStateOf(false) }
            TextAction("Licences", { showLicences = true })
            if (showLicences) LicencesDialog { showLicences = false }

            Spacer(Modifier.height(40.dp))
        }
    }
}

@Composable
private fun TopBar(engineReady: Boolean, canMerge: Boolean, onUpdateEngine: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = Gutter, end = Gutter, top = 16.dp, bottom = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The artwork is already a rounded dark tile, so it needs no container.
        AnyDownLogo(Modifier.size(34.dp))
        Spacer(Modifier.width(11.dp))
        // Takes what's left, so on a narrow screen it's the name that gives way, not the button.
        Text(
            "AnyDown",
            modifier = Modifier.weight(1f),
            style = Type.title.copy(fontWeight = FontWeight.ExtraBold),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.width(8.dp))

        StatusChip(
            label = when {
                !engineReady -> "Setup"
                !canMerge -> "Limited"
                else -> "Ready"
            },
            tone = when {
                !engineReady -> NoticeTone.NEUTRAL
                !canMerge -> NoticeTone.WARNING
                else -> NoticeTone.SUCCESS
            },
        )
        Spacer(Modifier.width(8.dp))
        GhostButton("Update", onUpdateEngine)
    }
}

/**
 * The paste field, on its own raised surface with a clear button.
 *
 * A Material OutlinedTextField would put a rounded outline and a floating label
 * around this — the most recognisable stock-Android form tell there is.
 */
@Composable
private fun UrlField(
    url: String,
    onUrlChange: (String) -> Unit,
    onSubmit: () -> Unit,
    enabled: Boolean,
) {
    val context = LocalContext.current
    var focused by remember { mutableStateOf(false) }
    val links = remember(url) { Links.extract(url) }
    val platform = remember(url) {
        (links.firstOrNull() ?: url).takeIf { it.isNotBlank() && links.size < 2 }?.let(Platforms::detectPlatform)
    }

    val selectionColors = TextSelectionColors(
        handleColor = Palette.text,
        backgroundColor = Palette.text.copy(alpha = 0.24f),
    )

    Column {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(CardRadius))
                .background(Palette.surface)
                .border(
                    width = 1.dp,
                    color = if (focused) Palette.borderStrong else Palette.border,
                    shape = RoundedCornerShape(CardRadius),
                )
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CompositionLocalProvider(LocalTextSelectionColors provides selectionColors) {
                BasicTextField(
                    value = url,
                    onValueChange = onUrlChange,
                    enabled = enabled,
                    singleLine = true,
                    textStyle = Type.inputText,
                    cursorBrush = SolidColor(Palette.text),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Go,
                    ),
                    keyboardActions = KeyboardActions(onGo = { onSubmit() }),
                    modifier = Modifier
                        .weight(1f)
                        .semantics { contentDescription = "Link to download" }
                        .onFocusChanged { focused = it.isFocused },
                    decorationBox = { inner ->
                        Box {
                            if (url.isEmpty()) {
                                Text(
                                    "Paste a link",
                                    style = Type.inputText.copy(color = Palette.textTertiary),
                                )
                            }
                            inner()
                        }
                    },
                )
            }

            Spacer(Modifier.width(10.dp))
            if (url.isNotEmpty()) {
                CloseButton(onClick = { onUrlChange("") })
            } else {
                TextAction("Paste", { pasteLinks(context)?.let(onUrlChange) }, color = Palette.text)
            }
        }

        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (platform != null) {
                Box(
                    Modifier
                        .size(5.dp)
                        .clip(CircleShape)
                        .background(Palette.success)
                )
                Spacer(Modifier.width(8.dp))
            }
            Text(
                when {
                    platform != null -> platform.label
                    links.size > 1 -> "${links.size} links"
                    // Empty, not absent, so the button below doesn't jump on typing.
                    url.isBlank() -> ""
                    else -> "Unrecognised site — will still try"
                },
                style = Type.label.copy(
                    color = if (platform != null) Palette.textSecondary else Palette.textTertiary,
                    letterSpacing = 0.6.sp,
                ),
            )
        }
    }
}

/**
 * Optional Google Drive upload settings, collapsed by default to match
 * [AdvancedPanel]. Uses only the non-sensitive `drive.file` scope so AnyDown
 * can only see the folder and files it creates itself.
 */
@Composable
private fun GoogleDrivePanel(
    open: Boolean,
    connected: Boolean,
    email: String?,
    enabled: Boolean,
    deleteLocal: Boolean,
    folderName: String,
    busy: Boolean,
    status: String?,
    error: GoogleDrive.DriveError?,
    accessLeft: Boolean,
    onToggle: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onEnabledChange: (Boolean) -> Unit,
    onDeleteLocalChange: (Boolean) -> Unit,
    onFolderChange: (String) -> Unit,
) {
    val safeFolder = remember(folderName) { GoogleDrive.sanitizeFolderName(folderName) }

    Column {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .clickable(role = Role.Button, onClick = onToggle)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (open) "HIDE GOOGLE DRIVE" else "GOOGLE DRIVE",
                style = Type.label.copy(color = Palette.textSecondary),
            )
            Spacer(Modifier.weight(1f))
            if (!open) {
                when {
                    connected && enabled -> Text(
                        "ON · $safeFolder",
                        style = Type.label.copy(color = Palette.success),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )

                    connected -> Text(
                        "CONNECTED",
                        style = Type.label.copy(color = Palette.textSecondary),
                    )
                }
            }
        }

        AnimatedVisibility(open) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(CardRadius))
                    .background(Palette.surface)
                    .padding(16.dp)
            ) {
                Text("Google Drive Upload", style = Type.bodyBright)
                Spacer(Modifier.height(4.dp))
                Text(
                    if (connected) {
                        email ?: "Connected with your Google account."
                    } else {
                        "Upload finished downloads straight to your Google Drive folder " +
                            "using the drive.file scope (AnyDown only accesses files it creates)."
                    },
                    style = Type.small.copy(color = Palette.textTertiary),
                )

                if (connected) {
                    Spacer(Modifier.height(14.dp))
                    ToggleRow(
                        title = "Upload automatically",
                        subtitle = "Send every finished download to Drive/$safeFolder",
                        checked = enabled,
                        onCheckedChange = onEnabledChange,
                    )
                    ToggleRow(
                        title = "Delete local copy after upload",
                        subtitle = "Only removes the phone file once Drive confirms the upload",
                        checked = deleteLocal,
                        onCheckedChange = onDeleteLocalChange,
                    )

                    Spacer(Modifier.height(12.dp))
                    Text("DRIVE FOLDER", style = Type.label)
                    Spacer(Modifier.height(8.dp))
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Palette.base)
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BasicTextField(
                            value = folderName,
                            onValueChange = onFolderChange,
                            singleLine = true,
                            textStyle = Type.inputText.copy(fontSize = 14.sp),
                            cursorBrush = SolidColor(Palette.text),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            modifier = Modifier.weight(1f).semantics { contentDescription = "Drive folder" },
                            decorationBox = { inner ->
                                Box {
                                    if (folderName.isEmpty()) {
                                        Text(
                                            GoogleDrive.DEFAULT_FOLDER_NAME,
                                            style = Type.inputText.copy(
                                                fontSize = 14.sp,
                                                color = Palette.textTertiary,
                                            ),
                                        )
                                    }
                                    inner()
                                }
                            },
                        )
                        if (folderName.isNotEmpty() && folderName != GoogleDrive.DEFAULT_FOLDER_NAME) {
                            Spacer(Modifier.width(10.dp))
                            CloseButton(onClick = { onFolderChange(GoogleDrive.DEFAULT_FOLDER_NAME) }, label = "Use the usual folder")
                        }
                    }

                    Spacer(Modifier.height(14.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        GhostButton(
                            label = if (busy) "WORKING…" else "DISCONNECT",
                            onClick = { if (!busy) onDisconnect() },
                            color = Palette.danger,
                        )
                        if (busy) {
                            Spacer(Modifier.width(12.dp))
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = Palette.textSecondary,
                            )
                        }
                    }
                } else {
                    Spacer(Modifier.height(14.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        GhostButton(
                            label = if (busy) "CONNECTING…" else "CONNECT GOOGLE DRIVE",
                            onClick = { if (!busy) onConnect() },
                            color = Palette.text,
                        )
                        if (busy) {
                            Spacer(Modifier.width(12.dp))
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = Palette.textSecondary,
                            )
                        }
                    }
                }

                if (status != null) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        status,
                        style = Type.small.copy(color = Palette.textTertiary),
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                if (accessLeft) {
                    val context = LocalContext.current
                    Spacer(Modifier.height(10.dp))
                    GhostButton(
                        "Open Google's page",
                        { FileActions.openPage(context, "https://myaccount.google.com/permissions") },
                        color = Palette.text,
                    )
                }

                if (error != null) {
                    Spacer(Modifier.height(10.dp))
                    Notice(
                        message = error.message,
                        tone = if (error.kind == GoogleDrive.ErrorKind.CANCELLED) {
                            NoticeTone.WARNING
                        } else {
                            NoticeTone.ERROR
                        },
                        detail = error.detail,
                    )
                }
            }
        }
    }
}

/**
 * Collapsed by default: a proxy is the answer to one specific failure, not
 * something most links need.
 *
 * When a site returns `Connection reset by peer` before extraction even starts,
 * the connection is being refused by the network rather than the site — TikTok
 * is ISP-blocked in several countries, ok.ru in others. Nothing in the app can
 * fix that; sending the request somewhere else can.
 */
@Composable
private fun AdvancedPanel(
    open: Boolean,
    proxy: String,
    findingProxy: Boolean,
    proxyStatus: String?,
    onToggle: () -> Unit,
    onProxyChange: (String) -> Unit,
    onFindProxy: () -> Unit,
) {
    Column {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .clickable(role = Role.Button, onClick = onToggle)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (open) "HIDE ADVANCED" else "ADVANCED",
                style = Type.label.copy(color = Palette.textSecondary),
            )
            Spacer(Modifier.weight(1f))
            if (proxy.isNotBlank() && !open) {
                Text("PROXY ON", style = Type.label.copy(color = Palette.success))
            }
        }

        AnimatedVisibility(open) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(CardRadius))
                    .background(Palette.surface)
                    .padding(16.dp)
            ) {
                Text("Proxy", style = Type.bodyBright)
                Spacer(Modifier.height(4.dp))
                Text(
                    "For sites your network blocks outright. Accepts " +
                        "socks5://host:port or http://host:port, or find a free " +
                        "public one. Links, previews and downloads go through it; " +
                        "Google Drive and yt-dlp updates don't. Free ones are slower. " +
                        "They see which sites you visit, and everything about links " +
                        "that start with http:// instead of https://.",
                    style = Type.small.copy(color = Palette.textTertiary),
                )
                Spacer(Modifier.height(12.dp))

                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Palette.base)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicTextField(
                        value = proxy,
                        onValueChange = onProxyChange,
                        singleLine = true,
                        textStyle = Type.inputText.copy(fontSize = 14.sp),
                        cursorBrush = SolidColor(Palette.text),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Done,
                        ),
                        modifier = Modifier.weight(1f).semantics { contentDescription = "Proxy address" },
                        decorationBox = { inner ->
                            Box {
                                if (proxy.isEmpty()) {
                                    Text(
                                        "socks5://127.0.0.1:1080",
                                        style = Type.inputText.copy(
                                            fontSize = 14.sp,
                                            color = Palette.textTertiary,
                                        ),
                                    )
                                }
                                inner()
                            }
                        },
                    )
                    if (proxy.isNotEmpty()) {
                        Spacer(Modifier.width(10.dp))
                        CloseButton(onClick = { onProxyChange("") })
                    }
                }

                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    GhostButton(
                        label = if (findingProxy) "SEARCHING…" else "FIND A FREE PROXY",
                        onClick = { if (!findingProxy) onFindProxy() },
                    )
                    if (findingProxy) {
                        Spacer(Modifier.width(12.dp))
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = Palette.textSecondary,
                        )
                    }
                }
                if (proxyStatus != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(proxyStatus, style = Type.small.copy(color = Palette.textTertiary))
                }
            }
        }
    }
}

/** Links from the clipboard, or its text if there are none in it. */
private fun pasteLinks(context: Context): String? {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    val text = clipboard?.primaryClip?.takeIf { it.itemCount > 0 }
        ?.getItemAt(0)?.coerceToText(context)?.toString()?.trim()
    if (text.isNullOrEmpty()) {
        Toast.makeText(context, "There's nothing copied to paste.", Toast.LENGTH_SHORT).show()
        return null
    }
    return Links.extract(text).joinToString(" ").ifEmpty { text.take(2_000) }
}

/** What to do when nobody is asked, collapsed like the panels below it. */
@Composable
private fun DownloadSettingsPanel(
    open: Boolean,
    quality: QualityPref,
    subtitles: Boolean,
    languages: String,
    onToggle: () -> Unit,
    onQualityChange: (QualityPref) -> Unit,
    onSubtitlesChange: (Boolean) -> Unit,
    onLanguagesChange: (String) -> Unit,
) {
    Column {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .clickable(role = Role.Button, onClick = onToggle)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (open) "HIDE DOWNLOAD SETTINGS" else "DOWNLOAD SETTINGS",
                style = Type.label.copy(color = Palette.textSecondary),
            )
            Spacer(Modifier.weight(1f))
            val active = listOfNotNull(
                quality.label.takeIf { quality != QualityPref.ASK },
                "Subtitles".takeIf { subtitles },
            )
            if (active.isNotEmpty() && !open) {
                Text(active.joinToString(" · ").uppercase(), style = Type.label.copy(color = Palette.success))
            }
        }

        AnimatedVisibility(open) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(CardRadius))
                    .background(Palette.surface)
                    .padding(16.dp)
            ) {
                Text("Default quality", style = Type.bodyBright)
                Spacer(Modifier.height(4.dp))
                Text(
                    "Links shared to AnyDown start downloading in this quality straight away. " +
                        "With Ask me, you choose each time.",
                    style = Type.small.copy(color = Palette.textTertiary),
                )
                Spacer(Modifier.height(12.dp))
                ChipRow(QualityPref.entries, quality, { it.label }, onSelect = onQualityChange)

                Spacer(Modifier.height(14.dp))
                ToggleRow(
                    title = "Subtitles",
                    subtitle = "Added to the video when there are any",
                    checked = subtitles,
                    onCheckedChange = onSubtitlesChange,
                )
                if (subtitles) {
                    Spacer(Modifier.height(8.dp))
                    BasicTextField(
                        value = languages,
                        onValueChange = onLanguagesChange,
                        singleLine = true,
                        textStyle = Type.inputText.copy(fontSize = 14.sp),
                        cursorBrush = SolidColor(Palette.text),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Ascii,
                            imeAction = ImeAction.Done,
                        ),
                        modifier = Modifier
                            .semantics { contentDescription = "Subtitle languages" }
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Palette.base)
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                    )
                    Spacer(Modifier.height(6.dp))
                    val codes = remember(languages) { Subtitles.parse(languages) }
                    Text(
                        if (codes.isEmpty()) "Add at least one language code, such as en or hi."
                        else "Language codes, such as en, hi or es. Looking for: ${codes.joinToString(", ")}",
                        style = Type.small.copy(
                            color = if (codes.isEmpty()) Palette.warning else Palette.textTertiary,
                        ),
                    )
                }
            }
        }
    }
}

/** Choosing from a playlist, or from several pasted links. */
@Composable
private fun PlaylistBlock(
    media: YtDlpSource.Resolved,
    initialQuality: QualityPref,
    onDownload: (List<Playlists.Entry>, QualityPref) -> Unit,
) {
    val entries = media.playlist
    var picked by remember(media) { mutableStateOf(entries.indices.toSet()) }
    var showAll by remember(media) { mutableStateOf(false) }
    var quality by remember(media) {
        mutableStateOf(initialQuality.takeIf { it != QualityPref.ASK } ?: QualityPref.BEST)
    }

    Column {
        Text(media.title, style = Type.title, maxLines = 3, overflow = TextOverflow.Ellipsis)
        media.uploader?.let { Text(it, style = Type.small) }
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${picked.size} OF ${entries.size} CHOSEN", style = Type.labelBright, modifier = Modifier.weight(1f))
            TextAction("All", { picked = entries.indices.toSet() })
            TextAction("None", { picked = emptySet() })
        }
        if (entries.size >= Playlists.MAX_ENTRIES) {
            Text("Only the first ${Playlists.MAX_ENTRIES} are listed.", style = Type.small)
        }
        Spacer(Modifier.height(8.dp))

        entries.take(if (showAll) entries.size else LIST_PREVIEW).forEachIndexed { index, entry ->
            val on = index in picked
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .toggleable(on, role = Role.Checkbox) { picked = if (on) picked - index else picked + index }
                    .padding(vertical = 9.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(18.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(if (on) Palette.accent else Palette.surface)
                        .border(1.dp, if (on) Palette.accent else Palette.borderStrong, RoundedCornerShape(5.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (on) Text("✓", style = Type.label.copy(color = Palette.onAccent))
                }
                Spacer(Modifier.width(12.dp))
                Text(
                    entry.title,
                    style = Type.small.copy(color = if (on) Palette.text else Palette.textTertiary),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Filenames.formatDuration(entry.durationSeconds)?.let {
                    Spacer(Modifier.width(10.dp))
                    Text(it, style = Type.mono)
                }
            }
        }
        if (entries.size > LIST_PREVIEW) {
            TextAction(if (showAll) "Show fewer" else "Show all ${entries.size}", { showAll = !showAll })
        }

        Spacer(Modifier.height(16.dp))
        Text("QUALITY", style = Type.label)
        Spacer(Modifier.height(8.dp))
        ChipRow(QualityPref.entries - QualityPref.ASK, quality, { it.label }, onSelect = { quality = it })
        Spacer(Modifier.height(16.dp))
        PrimaryButton(
            label = if (picked.size == 1) "Download 1" else "Download ${picked.size}",
            onClick = { onDownload(entries.filterIndexed { i, _ -> i in picked }, quality) },
            enabled = picked.isNotEmpty(),
        )
    }
}

/** Rows shown before "Show all", here and in the activity list. */
private const val LIST_PREVIEW = 12

@Composable
private fun ResultBlock(
    media: YtDlpSource.Resolved,
    onShowPlaylist: (() -> Unit)?,
    driveAutoUpload: Boolean,
    driveFolderName: String,
    onDownload: (FormatPlanner.Option) -> Unit,
) {
    val safeFolder = remember(driveFolderName) { GoogleDrive.sanitizeFolderName(driveFolderName) }

    Column {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(CardRadius))
        ) {
            if (media.thumbnail != null) {
                SubcomposeAsyncImage(
                    model = media.thumbnail,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    loading = { ThumbnailPlaceholder(Modifier.fillMaxSize()) },
                    error = { ThumbnailPlaceholder(Modifier.fillMaxSize()) },
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                ThumbnailPlaceholder(Modifier.fillMaxSize())
            }
        }

        Spacer(Modifier.height(18.dp))
        Text(media.title, style = Type.title, maxLines = 3, overflow = TextOverflow.Ellipsis)

        Spacer(Modifier.height(12.dp))
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(CardRadius))
                .background(Palette.surface)
                .padding(horizontal = 16.dp, vertical = 6.dp)
        ) {
            media.uploader?.let { MetaRow("Source", it) }
            Filenames.formatDuration(media.durationSeconds)?.let { MetaRow("Length", it) }
            MetaRow("Options", media.options.size.toString())
        }

        if (onShowPlaylist != null) {
            Spacer(Modifier.height(12.dp))
            GhostButton("This is part of a playlist. Show all of it", onShowPlaylist, color = Palette.text)
        }

        Spacer(Modifier.height(28.dp))
        Text("CHOOSE QUALITY", style = Type.labelBright)
        Spacer(Modifier.height(12.dp))

        media.options.forEach { option ->
            QualityCard(
                headline = option.label,
                note = if (option.audioFormat != null) "Made on your phone, with title and cover" else when (option.kind) {
                    FormatPlanner.Kind.BEST -> "Recommended — yt-dlp picks"
                    FormatPlanner.Kind.MERGE -> "Video + audio, combined on device"
                    FormatPlanner.Kind.AUDIO -> "Audio only"
                    FormatPlanner.Kind.IMAGE -> "Still image"
                    FormatPlanner.Kind.PROGRESSIVE -> "Single stream"
                },
                trailing = Filenames.formatBytes(option.sizeBytes) ?: "—",
                onClick = { onDownload(option) },
            )
            Spacer(Modifier.height(10.dp))
        }

        Spacer(Modifier.height(6.dp))
        Text(
            if (driveAutoUpload) {
                "Sizes are the platform's estimate. Files upload to Drive/$safeFolder after downloading."
            } else {
                "Sizes are the platform's estimate. Files save to Downloads/AnyDown."
            },
            style = Type.small.copy(color = Palette.textTertiary),
        )
    }
}

@Composable
private fun ActivityBlock(
    jobs: List<DownloadBus.Job>,
    driveConnected: Boolean,
    onCancelJob: (String) -> Unit,
    onRetryJob: (String) -> Unit,
    onRemoveJob: (String) -> Unit,
    onOpenFile: (String) -> Unit,
    onShareFile: (String) -> Unit,
    onUploadJobToDrive: (DownloadBus.Job) -> Unit,
    onClearFinished: () -> Unit,
    onStopAll: () -> Unit,
) {
    val context = LocalContext.current
    val active = jobs.filter { it.isActive }
    val finished = jobs.filterNot { it.isActive }.asReversed()
    var showAll by rememberSaveable { mutableStateOf(false) }
    val shown = active.take(if (showAll) active.size else LIST_PREVIEW) +
        finished.take(if (showAll) finished.size else LIST_PREVIEW)

    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("ACTIVITY", style = Type.labelBright, modifier = Modifier.weight(1f))
            if (active.size > 1) TextAction("Stop all", onStopAll, color = Palette.danger)
            // Downloaded files are never touched, and unfinished ones stay in the list.
            if (finished.isNotEmpty()) TextAction("Clear list", onClearFinished, color = Palette.textTertiary)
        }
        Spacer(Modifier.height(12.dp))

        shown.forEach { job ->
            val canUpload = driveConnected &&
                job.status == DownloadBus.Status.DONE &&
                job.filePath != null &&
                job.driveState != DownloadBus.DriveState.UPLOADED &&
                job.driveState != DownloadBus.DriveState.UPLOADING

            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(CardRadius))
                    .background(Palette.surface)
                    .padding(16.dp)
            ) {
                Row(verticalAlignment = Alignment.Top) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            job.title,
                            style = Type.bodyBright,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            job.message ?: job.label,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            style = Type.small.copy(
                                color = when {
                                    job.status == DownloadBus.Status.FAILED -> Palette.danger
                                    job.driveState == DownloadBus.DriveState.FAILED -> Palette.warning
                                    job.status == DownloadBus.Status.DONE -> Palette.success
                                    job.status == DownloadBus.Status.CANCELLED -> Palette.warning
                                    else -> Palette.textTertiary
                                }
                            ),
                        )
                    }

                    if (job.isActive) {
                        Text(
                            if (job.percent > 0f) "${job.percent.toInt()}%" else "···",
                            style = Type.figureSmall.copy(color = Palette.text),
                        )
                        TextAction("Stop", { onCancelJob(job.id) }, color = Palette.danger)
                    } else if (canUpload) {
                        TextAction(
                            if (job.driveState == DownloadBus.DriveState.FAILED) "Retry Drive"
                            else "Upload to Drive",
                            { onUploadJobToDrive(job) },
                            color = Palette.text,
                        )
                    }
                }

                if (job.isActive) {
                    Spacer(Modifier.height(14.dp))
                    ProgressBar(job.percent.takeIf { it > 0f }?.div(100f))
                }

                val finishedFile = job.filePath?.takeIf { job.status == DownloadBus.Status.DONE }
                if (finishedFile != null || job.canRetry) {
                    Spacer(Modifier.height(12.dp))
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (finishedFile != null) {
                            GhostButton("Open", { onOpenFile(finishedFile) }, color = Palette.text)
                            GhostButton("Share", { onShareFile(finishedFile) }, color = Palette.text)
                        }
                        if (job.canRetry) {
                            GhostButton("Retry", { onRetryJob(job.id) }, color = Palette.text)
                            GhostButton("Remove", { onRemoveJob(job.id) })
                        }
                        if (job.detail != null && job.status == DownloadBus.Status.FAILED) {
                            GhostButton("Copy details", { FileActions.copyDetails(context, job.message.orEmpty(), job.detail) })
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }
        if (shown.size < jobs.size || showAll && jobs.size > LIST_PREVIEW) {
            TextAction(if (showAll) "Show fewer" else "Show all ${jobs.size}", { showAll = !showAll })
        }
    }
}
