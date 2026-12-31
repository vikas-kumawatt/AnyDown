package com.anydown.downloader

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.anydown.downloader.data.GoogleDriveClient
import com.anydown.downloader.domain.GoogleDrive
import com.anydown.downloader.domain.Links
import com.anydown.downloader.service.AppVisibility
import com.anydown.downloader.service.DownloadBus
import com.anydown.downloader.service.DownloadService
import com.anydown.downloader.service.RecreatorBus
import com.anydown.downloader.ui.AcknowledgementScreen
import com.anydown.downloader.ui.AnyDownTheme
import com.anydown.downloader.ui.DownloaderViewModel
import com.anydown.downloader.ui.FileActions
import com.anydown.downloader.ui.HomeScreen
import com.anydown.downloader.ui.Palette
import com.anydown.downloader.ui.RecreatorScreen
import com.anydown.downloader.ui.RecreatorViewModel
import com.anydown.downloader.ui.ShotEdits
import com.anydown.downloader.ui.Type
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    companion object {
        const val EXTRA_TAB = "tab"
        const val EXTRA_OPEN_JOB = "openJob"
        const val TAB_DOWNLOAD = "download"
        const val TAB_RECREATE = "recreate"
    }

    private val viewModel: DownloaderViewModel by viewModels()
    private val recreatorViewModel: RecreatorViewModel by viewModels()

    private val shotEdits by lazy {
        ShotEdits(
            update = recreatorViewModel::updateShot,
            setStart = recreatorViewModel::setShotStart,
            setSource = recreatorViewModel::setShotSource,
            nudge = recreatorViewModel::nudgeShot,
            split = recreatorViewModel::splitShot,
            merge = recreatorViewModel::mergeShot,
            delete = recreatorViewModel::deleteShot,
        )
    }

    /** Set by a notification, for the screen to pick up. */
    private var requestedTab by mutableStateOf<String?>(null)

    private val requestNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            // Declined just means no progress notification. Downloads still run,
            // so there's nothing to recover from here.
        }

    /** What to do once storage access is granted. */
    private var afterStorageGranted: (() -> Unit)? = null

    private val requestStorage =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val action = afterStorageGranted
            afterStorageGranted = null
            if (granted) action?.invoke() else viewModel.onStorageDenied()
        }

    private val driveConsentLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            if (result.resultCode != Activity.RESULT_OK) {
                viewModel.onDriveAuthFailed(
                    GoogleDrive.DriveError(
                        GoogleDrive.ErrorKind.CANCELLED,
                        "Google Drive sign-in cancelled.",
                    )
                )
                return@registerForActivityResult
            }
            try {
                val token = GoogleDriveClient.extractAccessToken(this, result.data)
                viewModel.onDriveAuthorized(token)
            } catch (e: GoogleDriveClient.DriveException) {
                viewModel.onDriveAuthFailed(e.error)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Explicitly dark, not `auto`. The default picks bar icon colour from
        // the system dark-mode setting, so a phone in light mode would get dark
        // icons on this dark page — invisible. The app is dark-only, so the
        // bars are pinned dark regardless of the system setting.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )

        // Only on a real launch. A recreated activity still carries the intent
        // that first opened it, and would act on it again.
        if (savedInstanceState == null) handleIntent(intent)

        setContent {
            AnyDownTheme {
                val state by viewModel.state.collectAsState()
                val jobs by DownloadBus.jobs.collectAsState()
                val recState by recreatorViewModel.state.collectAsState()
                val recJob by RecreatorBus.state.collectAsState()
                val recBatch by RecreatorBus.batch.collectAsState()
                var activeTab by rememberSaveable { mutableStateOf(TAB_DOWNLOAD) }
                LaunchedEffect(requestedTab) {
                    requestedTab?.let { activeTab = it }
                    requestedTab = null
                }

                Surface(
                    modifier = Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(WindowInsets.safeDrawing)
                        .consumeWindowInsets(WindowInsets.safeDrawing)
                ) {
                    if (!state.acknowledged) {
                        AcknowledgementScreen(onAccept = viewModel::acknowledge)
                    } else {
                        Column(Modifier.fillMaxSize().background(Palette.base)) {
                            Box(Modifier.weight(1f)) {
                                if (activeTab == TAB_DOWNLOAD) {
                                    HomeScreen(
                                        state = state,
                                        jobs = jobs,
                                        onUrlChange = viewModel::onUrlChange,
                                        onFetch = viewModel::resolve,
                                        onCancelFetch = viewModel::cancelResolve,
                                        onFetchPlaylist = viewModel::resolvePlaylist,
                                        onDownloadEntries = { entries, quality ->
                                            withStorageAccess { viewModel.downloadEntries(entries, quality) }
                                        },
                                        onToggleSettings = viewModel::toggleSettings,
                                        onQualityChange = viewModel::setQuality,
                                        onSubtitlesChange = viewModel::setSubtitles,
                                        onSubtitleLanguagesChange = viewModel::setSubtitleLanguages,
                                        onStopAll = viewModel::stopAll,
                                        onDownload = { option ->
                                            withStorageAccess { viewModel.download(option) }
                                        },
                                        onUpdateEngine = viewModel::updateEngine,
                                        onDismissMessages = viewModel::dismissMessages,
                                        onCancelJob = { jobId ->
                                            DownloadService.cancel(this@MainActivity, jobId)
                                        },
                                        onRetryJob = { jobId ->
                                            withStorageAccess { viewModel.retryJob(jobId) }
                                        },
                                        onRemoveJob = viewModel::removeJob,
                                        onOpenFile = { FileActions.open(this@MainActivity, it) },
                                        onShareFile = { FileActions.share(this@MainActivity, it) },
                                        onUploadJobToDrive = viewModel::uploadJobToDrive,
                                        onClearFinished = viewModel::clearFinishedJobs,
                                        onToggleAdvanced = viewModel::toggleAdvanced,
                                        onProxyChange = viewModel::onProxyChange,
                                        onFindProxy = viewModel::findProxy,
                                        onToggleDrivePanel = viewModel::toggleDrivePanel,
                                        onConnectDrive = ::startDriveConnect,
                                        onDisconnectDrive = viewModel::onDriveDisconnect,
                                        onDriveEnabledChange = viewModel::onDriveEnabledChange,
                                        onDriveDeleteLocalChange = viewModel::onDriveDeleteLocalChange,
                                        onDriveFolderChange = viewModel::onDriveFolderChange,
                                    )
                                } else {
                                    RecreatorScreen(
                                        state = recState,
                                        job = recJob,
                                        batch = recBatch,
                                        engineReady = state.engineReady,
                                        canMerge = state.canMerge,
                                        onAddRefs = recreatorViewModel::addRefVideos,
                                        onRemoveRef = recreatorViewModel::removeRefVideo,
                                        onAddOgs = recreatorViewModel::addOgVideos,
                                        onRemoveOg = recreatorViewModel::removeOgVideo,
                                        onPresetChange = recreatorViewModel::setPreset,
                                        onAspectChange = recreatorViewModel::setAspect,
                                        onCropModeChange = recreatorViewModel::setCropMode,
                                        onAudioModeChange = recreatorViewModel::setAudioMode,
                                        onAutoTimingChange = recreatorViewModel::setAutoTiming,
                                        onStart = {
                                            withStorageAccess { recreatorViewModel.startRecreate() }
                                        },
                                        onCancel = recreatorViewModel::cancelRecreate,
                                        onRenderBatch = {
                                            withStorageAccess { recreatorViewModel.renderBatch() }
                                        },
                                        onRetryBatch = {
                                            withStorageAccess { recreatorViewModel.retryBatch() }
                                        },
                                        onReviewFirstChange = recreatorViewModel::setReviewFirst,
                                        edit = shotEdits,
                                        onUndo = recreatorViewModel::undoEdit,
                                        onOpenProject = recreatorViewModel::openProject,
                                        onDeleteProject = recreatorViewModel::deleteProject,
                                        onRerender = {
                                            withStorageAccess { recreatorViewModel.rerenderEditedPlan() }
                                        },
                                        onOpenFile = { FileActions.open(this@MainActivity, it) },
                                        onShareFile = { FileActions.share(this@MainActivity, it) },
                                    )
                                }
                            }

                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .selectableGroup()
                                    .background(Palette.surface)
                                    .border(width = 1.dp, color = Palette.border)
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                listOf(TAB_DOWNLOAD to "Download", TAB_RECREATE to "Recreate").forEach { (id, label) ->
                                    val selected = activeTab == id
                                    Box(
                                        Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(if (selected) Palette.accent else Palette.surfaceRaised)
                                            .selectable(selected, role = Role.Tab) { activeTab = id }
                                            .padding(vertical = 11.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            label,
                                            style = Type.label.copy(
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.Bold,
                                                letterSpacing = 0.6.sp,
                                                color = if (selected) Palette.onAccent else Palette.textSecondary,
                                            ),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        AppVisibility.isVisible = true
    }

    override fun onStop() {
        AppVisibility.isVisible = false
        super.onStop()
    }

    private fun handleIntent(intent: Intent?) {
        // Reopened from Recents, which replays the original intent.
        if (intent == null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        intent.getStringExtra(EXTRA_TAB)?.let { requestedTab = it }
        intent.getStringExtra(EXTRA_OPEN_JOB)?.let { jobId ->
            DownloadBus.get(jobId)?.filePath?.let { FileActions.open(this, it) }
        }
        handleShareIntent(intent)
    }

    /**
     * Android 10 and older only let an app write to Download/ once the user has
     * agreed. From 11 on no permission is involved. Asked for when a file is
     * about to be saved, so the reason for the prompt is obvious.
     */
    private fun withStorageAccess(action: () -> Unit) {
        askForNotifications()
        val permission = Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
        ) {
            action()
            return
        }
        afterStorageGranted = action
        requestStorage.launch(permission)
    }

    /**
     * Android 13+ shows no progress without this. Asked for with the first thing
     * that has any, and not over an app nobody has seen yet. The work doesn't wait
     * for the answer. After two refusals Android stops showing the question.
     */
    private fun askForNotifications() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (ContextCompat.checkSelfPermission(this, permission) != PackageManager.PERMISSION_GRANTED) {
            requestNotifications.launch(permission)
        }
    }

    private fun startDriveConnect() {
        viewModel.onDriveAuthBusy(true)
        lifecycleScope.launch {
            try {
                when (val outcome = GoogleDriveClient.authorize(this@MainActivity)) {
                    is GoogleDriveClient.AuthOutcome.Authorized -> {
                        viewModel.onDriveAuthorized(outcome.accessToken)
                    }

                    is GoogleDriveClient.AuthOutcome.NeedsConsent -> {
                        driveConsentLauncher.launch(
                            IntentSenderRequest.Builder(outcome.pendingIntent.intentSender).build()
                        )
                    }
                }
            } catch (e: GoogleDriveClient.DriveException) {
                viewModel.onDriveAuthFailed(e.error)
            } catch (e: CancellationException) {
                // This screen went before Google answered, and the next one would wait forever.
                viewModel.onDriveAuthBusy(false)
                throw e
            }
        }
    }

    /**
     * Handles Share → AnyDown from another app, so you don't have to copy and
     * paste the link. Shared text often has a title and other noise around the
     * URL, so pull the links out rather than taking it wholesale. With a default
     * quality chosen, the download starts without another tap, unless it's a lot
     * of links: those are listed first.
     */
    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        val links = Links.extract(text).ifEmpty { return }
        requestedTab = TAB_DOWNLOAD
        if (viewModel.downloadsSharedLinks && links.size <= Links.MAX_UNASKED) {
            withStorageAccess { viewModel.downloadShared(links) }
        } else {
            viewModel.onUrlChange(links.joinToString(" "))
            viewModel.resolve()
        }
    }
}
