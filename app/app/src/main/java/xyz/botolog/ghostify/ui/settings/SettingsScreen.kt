package xyz.botolog.ghostify.ui.settings

import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import xyz.botolog.ghostify.GhostifyApplication
import xyz.botolog.ghostify.ui.contract.SettingsContract
import xyz.botolog.ghostify.ui.contract.SettingsContract.SettingsUiState
import xyz.botolog.ghostify.ui.model.Bitrate
import xyz.botolog.ghostify.ui.model.FullPlayerLayout
import xyz.botolog.ghostify.ui.viewmodel.SettingsViewModel
import xyz.botolog.ghostify.update.DownloadState
import kotlin.math.roundToInt

/**
 * Test tag constants for the settings screen. Used by Compose UI tests to locate elements.
 */
object SettingsTestTags {
    const val BITRATE = "setting_bitrate"
    const val STORAGE_PATH = "setting_storage_path"
    const val CHANGE_STORAGE = "setting_change_storage"
    const val CONCURRENCY = "setting_concurrency"
    const val CONCURRENCY_VALUE = "setting_concurrency_value"
    const val CONCURRENCY_PLUS = "setting_concurrency_plus"
    const val CONCURRENCY_MINUS = "setting_concurrency_minus"
    const val AUTO_DOWNLOAD = "setting_auto_download"
    const val SHOW_QUEUE_COVERS = "setting_show_queue_covers"
    const val HIDE_FAILED_SONGS = "setting_hide_failed_songs"
    const val LOOP_PLAYLISTS = "setting_loop_playlists"
    const val FULL_PLAYER_LAYOUT = "setting_full_player_layout"
    const val APP_SCALE = "setting_app_scale"
    const val APP_SCALE_VALUE = "setting_app_scale_value"
    const val APP_SCALE_PLUS = "setting_app_scale_plus"
    const val APP_SCALE_MINUS = "setting_app_scale_minus"
    const val APP_SCALE_RESET = "setting_app_scale_reset"
    const val APP_SCALE_SLIDER = "setting_app_scale_slider"
    const val CACHE_COUNT = "setting_cache_count"
    const val CLEAR_CACHE = "setting_clear_cache"
    const val CHECK_UPDATE = "setting_check_update"
    const val INCLUDE_PRE_RELEASE_UPDATES = "setting_include_pre_release_updates"
    const val PYTHON_LIBRARIES = "setting_python_libraries"
    const val PYTHON_LIBRARIES_SHEET = "setting_python_libraries_sheet"
    const val PYTHON_LIBRARIES_CONTENT = "setting_python_libraries_content"
    const val PYTHON_LIBRARIES_LOADING = "setting_python_libraries_loading"
    const val PYTHON_LIBRARIES_ERROR = "setting_python_libraries_error"
    const val PYTHON_LIBRARIES_EMPTY = "setting_python_libraries_empty"
    const val MSTREAM_SERVER_URL = "setting_mstream_server_url"
    const val MSTREAM_USERNAME = "setting_mstream_username"
    const val MSTREAM_CREDENTIAL = "setting_mstream_credential"
    const val MSTREAM_ENABLED = "setting_mstream_enabled"
    const val MSTREAM_TEST = "setting_mstream_test"
    const val MSTREAM_AUTH = "setting_mstream_auth"
    const val MSTREAM_LOGOUT = "setting_mstream_logout"
    const val MSTREAM_AUTH_DIALOG = "setting_mstream_auth_dialog"
    const val MSTREAM_TEST_STATUS = "setting_mstream_test_status"
    const val MSTREAM_SYNC_NOW = "setting_mstream_sync_now"
    const val MSTREAM_SYNC_STATUS = "setting_mstream_sync_status"
    const val MSTREAM_REFRESH_PLAYLISTS = "setting_mstream_refresh_playlists"
    const val MSTREAM_RESTORE_STATUS = "setting_mstream_restore_status"

    /**
     * Returns the test tag for a specific bitrate option.
     *
     * @param kbps the bitrate value in kilobits per second.
     */
    fun bitrateOption(kbps: Int) = "setting_bitrate_$kbps"

    /** Returns the test tag for a single reported Python library row. */
    fun pythonLibraryRow(name: String) = "setting_python_library_$name"

    /** Returns the test tag for an mStream library (vpath) selection chip. */
    fun mstreamLibraryOption(name: String) = "setting_mstream_library_$name"

    /** Returns the test tag for an mStream server playlist's restore button. */
    fun mstreamRestorePlaylist(name: String) = "setting_mstream_restore_$name"

    /**
     * Returns the test tag for a specific full-player layout option.
     *
     * @param storageValue the layout storage value (e.g. "normal", "super_compact").
     */
    fun fullPlayerLayoutOption(storageValue: String) = "setting_full_player_layout_$storageValue"
}

private val SECTION_SPACING = 16.dp
private val SECTION_SPACING_LARGE = 24.dp
private val INNER_SPACING = 8.dp
private val CONCURRENCY_TEXT_WIDTH = 40.dp

/**
 * Full settings screen with download, storage, and debug sections.
 *
 * @param contract ViewModel contract driving the settings state and actions.
 * @param onBack callback invoked when the back button is tapped.
 * @param modifier optional modifier applied to the screen root.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    contract: SettingsContract,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by contract.state.collectAsState()
    var showPermissionRationale by remember { mutableStateOf(false) }

    val storagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (contract is SettingsViewModel) {
            contract.handleStoragePickerResult(uri)
        }
    }

    val manageStorageLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        // After returning from settings, check if permission was granted and proceed
        if (hasManageStoragePermission()) {
            storagePickerLauncher.launch(null)
        }
    }

    if (showPermissionRationale) {
        AlertDialog(
            onDismissRequest = { showPermissionRationale = false },
            title = { Text("Storage permission needed") },
            text = {
                Text(
                    "Ghostify needs access to all files to save songs to your chosen folder. " +
                    "You'll be taken to the system settings page to enable this."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showPermissionRationale = false
                    val intent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                    manageStorageLauncher.launch(intent)
                }) {
                    Text("Open Settings")
                }
            },
            dismissButton = {
                TextButton(onClick = { showPermissionRationale = false }) {
                    Text("Cancel")
                }
            },
        )
    }

    LaunchedEffect(Unit) {
        contract.openStoragePicker.collect {
            if (hasManageStoragePermission()) {
                storagePickerLauncher.launch(null)
            } else {
                showPermissionRationale = true
            }
        }
    }

    // Migration dialog — shown after storage path changes if songs exist at old path
    state.pendingMigrationPath?.let { oldPath ->
        AlertDialog(
            onDismissRequest = contract::dismissMigration,
            title = { Text("Migrate songs?") },
            text = {
                if (state.isMigrating) {
                    Text("Moving songs to the new folder...")
                } else {
                    Text(
                        "You have downloaded songs at the old location.\n\n" +
                        "Move them to the new folder? New songs will always go to the new location regardless."
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = contract::migrateSongs,
                    enabled = !state.isMigrating,
                ) {
                    Text("Move songs")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = contract::dismissMigration,
                    enabled = !state.isMigrating,
                ) {
                    Text("Leave them")
                }
            },
        )
    }

    // Migration result snackbar
    state.migrationResult?.let { result ->
        AlertDialog(
            onDismissRequest = contract::dismissMigration,
            title = { Text("Migration complete") },
            text = { Text(result) },
            confirmButton = {
                TextButton(onClick = contract::dismissMigration) {
                    Text("OK")
                }
            },
        )
    }

    if (state.showPythonLibraries) {
        PythonLibrariesSheet(
            pythonVersion = state.pythonVersion,
            implementation = state.pythonImplementation,
            libraries = state.pythonLibraries,
            isLoading = state.isLoadingPythonLibraries,
            error = state.pythonLibrariesError,
            onDismiss = contract::dismissPythonLibraries,
        )
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        // In-flow MiniPlayer handles the nav bar; drop Scaffold bottom inset
        // so settings content ends at the MiniPlayer with no nav-height gap.
        contentWindowInsets = ScaffoldDefaults.contentWindowInsets.only(
            WindowInsetsSides.Top + WindowInsetsSides.Horizontal,
        ),
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(),
            )
        },
    ) { padding ->
        SettingsContent(
            state = state,
            contract = contract,
            padding = padding,
        )
    }
}

/**
 * Scrollable content area of the settings screen, organized into Downloads, Storage,
 * and Debug sections.
 */
@Composable
private fun SettingsContent(
    state: SettingsUiState,
    contract: SettingsContract,
    padding: PaddingValues,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
    ) {
        SectionHeader("Downloads")

        BitrateSetting(state = state, contract = contract)
        Spacer(modifier = Modifier.height(SECTION_SPACING))

        StorageSetting(state = state, contract = contract)
        Spacer(modifier = Modifier.height(SECTION_SPACING))

        ConcurrencySetting(state = state, contract = contract)
        Spacer(modifier = Modifier.height(SECTION_SPACING))

        AutoDownloadSetting(state = state, contract = contract)
        Spacer(modifier = Modifier.height(SECTION_SPACING))

        ShowQueueCoversSetting(state = state, contract = contract)
        Spacer(modifier = Modifier.height(SECTION_SPACING_LARGE))

        SectionHeader("Playback")
        LoopPlaylistsSetting(state = state, contract = contract)
        Spacer(modifier = Modifier.height(SECTION_SPACING_LARGE))

        SectionHeader("mStream Server")
        MStreamSetting(state = state, contract = contract)
        Spacer(modifier = Modifier.height(SECTION_SPACING_LARGE))

        SectionHeader("UI")
        LandscapeControlsSideSetting(state = state, contract = contract)
        Spacer(modifier = Modifier.height(SECTION_SPACING))

        FullPlayerLayoutSetting(state = state, contract = contract)
        Spacer(modifier = Modifier.height(SECTION_SPACING))

        HideFailedSongsSetting(state = state, contract = contract)
        Spacer(modifier = Modifier.height(SECTION_SPACING))

        AppScaleSetting(state = state, contract = contract)
        Spacer(modifier = Modifier.height(SECTION_SPACING_LARGE))

        SectionHeader("Storage")
        CacheSetting(state = state, contract = contract)
        Spacer(modifier = Modifier.height(SECTION_SPACING_LARGE))

        SectionHeader("Debug")
        DebugSetting()
        Spacer(modifier = Modifier.height(SECTION_SPACING_LARGE))

        SectionHeader("Diagnostics")
        PythonLibrariesSetting(state = state, contract = contract)
        Spacer(modifier = Modifier.height(SECTION_SPACING_LARGE))

        SectionHeader("About")
        IncludePreReleaseUpdatesSetting(state = state, contract = contract)
        Spacer(modifier = Modifier.height(SECTION_SPACING))
        UpdateSetting(state = state, contract = contract)

        Spacer(modifier = Modifier.weight(1f))

        VersionInfo()
    }
}

/**
 * Section header label with primary color styling.
 */
@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(bottom = INNER_SPACING),
    )
}

/**
 * Bitrate selection chips allowing the user to choose download quality.
 */
@Composable
private fun BitrateSetting(state: SettingsUiState, contract: SettingsContract) {
    Text("Download bitrate", style = MaterialTheme.typography.bodyLarge)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = INNER_SPACING)
            .testTag(SettingsTestTags.BITRATE),
        horizontalArrangement = Arrangement.spacedBy(INNER_SPACING),
    ) {
        Bitrate.entries.forEach { bitrate ->
            FilterChip(
                selected = state.bitrate == bitrate,
                onClick = { contract.setBitrate(bitrate) },
                label = { Text(bitrate.label) },
                modifier = Modifier.testTag(SettingsTestTags.bitrateOption(bitrate.kbps)),
            )
        }
    }
}

/**
 * Storage location display with "Change" and "Reset" buttons.
 */
@Composable
private fun StorageSetting(state: SettingsUiState, contract: SettingsContract) {
    var showResetDialog by remember { mutableStateOf(false) }

    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = { Text("Reset storage location") },
            text = {
                Text(
                    "This will move future downloads back to the app's internal storage folder. " +
                    "Songs already downloaded to the custom folder will NOT be moved."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    contract.resetStoragePath()
                    showResetDialog = false
                }) {
                    Text("Reset")
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetDialog = false }) {
                    Text("Cancel")
                }
            },
        )
    }

    Text("Storage location", style = MaterialTheme.typography.bodyLarge)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = state.storagePath,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .testTag(SettingsTestTags.STORAGE_PATH),
        )
        Spacer(modifier = Modifier.width(INNER_SPACING))
        OutlinedButton(
            onClick = contract::changeStoragePath,
            modifier = Modifier.testTag(SettingsTestTags.CHANGE_STORAGE),
        ) {
            Text("Change")
        }
        Spacer(modifier = Modifier.width(INNER_SPACING))
        OutlinedButton(
            onClick = { showResetDialog = true },
        ) {
            Text("Reset")
        }
    }
}

/**
 * Concurrent downloads control with increment/decrement buttons.
 */
@Composable
private fun ConcurrencySetting(state: SettingsUiState, contract: SettingsContract) {
    Text("Concurrent downloads", style = MaterialTheme.typography.bodyLarge)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp)
            .testTag(SettingsTestTags.CONCURRENCY),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(
            onClick = { contract.setConcurrency((state.concurrentDownloads - 1).coerceAtLeast(1)) },
            enabled = state.concurrentDownloads > 1,
            modifier = Modifier.testTag(SettingsTestTags.CONCURRENCY_MINUS),
        ) {
            Icon(Icons.Filled.Remove, contentDescription = "Decrease")
        }
        Text(
            text = "${state.concurrentDownloads}",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier
                .width(CONCURRENCY_TEXT_WIDTH)
                .testTag(SettingsTestTags.CONCURRENCY_VALUE),
            textAlign = TextAlign.Center,
        )
        IconButton(
            onClick = { contract.setConcurrency(state.concurrentDownloads + 1) },
            enabled = true,
            modifier = Modifier.testTag(SettingsTestTags.CONCURRENCY_PLUS),
        ) {
            Icon(Icons.Filled.Add, contentDescription = "Increase")
        }
    }
}

/**
 * Auto-download toggle that starts downloading new playlists immediately after saving.
 */
@Composable
private fun AutoDownloadSetting(state: SettingsUiState, contract: SettingsContract) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("Auto-download on add", style = MaterialTheme.typography.bodyLarge)
            Text(
                "Start downloading new playlists immediately after saving.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = state.autoDownloadOnAdd,
            onCheckedChange = contract::setAutoDownload,
            modifier = Modifier.testTag(SettingsTestTags.AUTO_DOWNLOAD),
        )
    }
}

/**
 * Toggle for showing album cover art in the queue editor.
 */
@Composable
private fun ShowQueueCoversSetting(state: SettingsUiState, contract: SettingsContract) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("Show covers in queue", style = MaterialTheme.typography.bodyLarge)
            Text(
                "Show album art for each song in the queue editor.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = state.showQueueCovers,
            onCheckedChange = contract::setShowQueueCovers,
            modifier = Modifier.testTag(SettingsTestTags.SHOW_QUEUE_COVERS),
        )
    }
}

/**
 * Visual-only toggle for hiding failed/errored tracks from playlist song lists.
 */
@Composable
private fun HideFailedSongsSetting(state: SettingsUiState, contract: SettingsContract) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("Hide errored songs", style = MaterialTheme.typography.bodyLarge)
            Text(
                "Hide failed downloads from playlist song lists. They stay saved and can still be retried.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = state.hideFailedSongs,
            onCheckedChange = contract::setHideFailedSongs,
            modifier = Modifier.testTag(SettingsTestTags.HIDE_FAILED_SONGS),
        )
    }
}

@Composable
private fun LoopPlaylistsSetting(state: SettingsUiState, contract: SettingsContract) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("Loop playlists", style = MaterialTheme.typography.bodyLarge)
            Text(
                "Restart playback from the first song when the queue ends.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = state.loopPlaylists,
            onCheckedChange = contract::setLoopPlaylists,
            modifier = Modifier.testTag(SettingsTestTags.LOOP_PLAYLISTS),
        )
    }
}

/**
 * Landscape controls side selection chips for choosing left or right placement.
 */
@Composable
private fun LandscapeControlsSideSetting(state: SettingsUiState, contract: SettingsContract) {
    Text("Landscape controls side", style = MaterialTheme.typography.bodyLarge)
    Text(
        "Choose which side the playback controls appear on in landscape mode.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = INNER_SPACING),
        horizontalArrangement = Arrangement.spacedBy(INNER_SPACING),
    ) {
        FilterChip(
            selected = state.landscapeControlsSide == "left",
            onClick = { contract.setLandscapeControlsSide("left") },
            label = { Text("Left") },
        )
        FilterChip(
            selected = state.landscapeControlsSide == "right",
            onClick = { contract.setLandscapeControlsSide("right") },
            label = { Text("Right") },
        )
    }
}

/**
 * Full-player layout selection: Normal, Compact (controls on the cover art) or
 * Super compact (full-bleed cover with a dark scrim and controls on top).
 */
@Composable
private fun FullPlayerLayoutSetting(state: SettingsUiState, contract: SettingsContract) {
    Text("Full player layout", style = MaterialTheme.typography.bodyLarge)
    Text(
        "Compact draws the controls on the cover art. Super compact fills the screen with the cover.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = INNER_SPACING)
            .testTag(SettingsTestTags.FULL_PLAYER_LAYOUT),
        horizontalArrangement = Arrangement.spacedBy(INNER_SPACING),
    ) {
        FullPlayerLayout.entries.forEach { layout ->
            FilterChip(
                selected = state.fullPlayerLayout == layout,
                onClick = { contract.setFullPlayerLayout(layout) },
                label = { Text(layout.label) },
                modifier = Modifier.testTag(SettingsTestTags.fullPlayerLayoutOption(layout.storageValue)),
            )
        }
    }
}

/**
 * Global UI scale (browser-zoom style): scales every dp + sp in the app via a
 * scaled [androidx.compose.ui.platform.LocalDensity] at the root.
 *
 * Stepper mirrors [ConcurrencySetting]; the slider allows jumping straight to a
 * value. Range 75%–150% in 5% steps, default 100% with a Reset button.
 */
@Composable
private fun AppScaleSetting(state: SettingsUiState, contract: SettingsContract) {
    Text("App size / Interface scale", style = MaterialTheme.typography.bodyLarge)
    Text(
        "Like browser zoom (Ctrl+/Ctrl-): scales all text and layout. 100% is default.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp)
            .testTag(SettingsTestTags.APP_SCALE),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(
            onClick = {
                contract.setAppScale((state.appScale - APP_SCALE_STEP).coerceAtLeast(APP_SCALE_MIN))
            },
            enabled = state.appScale > APP_SCALE_MIN,
            modifier = Modifier.testTag(SettingsTestTags.APP_SCALE_MINUS),
        ) {
            Icon(Icons.Filled.Remove, contentDescription = "Decrease interface scale")
        }
        Text(
            text = "${(state.appScale * 100).roundToInt()}%",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier
                .width(APP_SCALE_TEXT_WIDTH)
                .testTag(SettingsTestTags.APP_SCALE_VALUE),
            textAlign = TextAlign.Center,
        )
        IconButton(
            onClick = {
                contract.setAppScale((state.appScale + APP_SCALE_STEP).coerceAtMost(APP_SCALE_MAX))
            },
            enabled = state.appScale < APP_SCALE_MAX,
            modifier = Modifier.testTag(SettingsTestTags.APP_SCALE_PLUS),
        ) {
            Icon(Icons.Filled.Add, contentDescription = "Increase interface scale")
        }
        Spacer(modifier = Modifier.weight(1f))
        OutlinedButton(
            onClick = contract::resetAppScale,
            enabled = state.appScale != APP_SCALE_DEFAULT,
            modifier = Modifier.testTag(SettingsTestTags.APP_SCALE_RESET),
        ) {
            Text("Reset")
        }
    }
    Slider(
        value = state.appScale,
        onValueChange = { contract.setAppScale(it) },
        valueRange = APP_SCALE_MIN..APP_SCALE_MAX,
        steps = APP_SCALE_SLIDER_STEPS,
        modifier = Modifier
            .fillMaxWidth()
            .testTag(SettingsTestTags.APP_SCALE_SLIDER),
    )
}

private const val APP_SCALE_MIN = 0.75f
private const val APP_SCALE_MAX = 1.5f
private const val APP_SCALE_STEP = 0.05f
private const val APP_SCALE_DEFAULT = 1.0f

/**
 * Slider steps for 0.75..1.5 in 0.05 increments: (1.5-0.75)/0.05 = 15 intervals,
 * so 14 intermediate steps between the endpoints.
 */
private const val APP_SCALE_SLIDER_STEPS = 14
private val APP_SCALE_TEXT_WIDTH = 64.dp

/**
 * Cache statistics display with a "Clear cache" button.
 */
@Composable
private fun CacheSetting(state: SettingsUiState, contract: SettingsContract) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "${state.cacheStats.fileCount} files · ${state.cacheStats.sizeText}",
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.testTag(SettingsTestTags.CACHE_COUNT),
            )
            Text(
                "Clears orphaned/cache files. Your library is kept.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        OutlinedButton(
            onClick = contract::clearCache,
            enabled = !state.isClearingCache && state.cacheStats.fileCount > 0,
            modifier = Modifier.testTag(SettingsTestTags.CLEAR_CACHE),
        ) {
            if (state.isClearingCache) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp))
            } else {
                Icon(Icons.Filled.Delete, contentDescription = null, modifier = Modifier.size(ICON_SIZE))
                Spacer(modifier = Modifier.width(4.dp))
                Text("Clear cache")
            }
        }
    }
}

private val ICON_SIZE = 18.dp

/** Read-only row opening the sheet with the loaded Python library versions. */
@Composable
private fun PythonLibrariesSetting(state: SettingsUiState, contract: SettingsContract) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("Python libraries", style = MaterialTheme.typography.bodyLarge)
            Text(
                "Versions of the Python libraries loaded in this build. Nothing is changed.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.width(INNER_SPACING))
        OutlinedButton(
            onClick = contract::showPythonLibraries,
            enabled = !state.isLoadingPythonLibraries,
            modifier = Modifier.testTag(SettingsTestTags.PYTHON_LIBRARIES),
        ) {
            if (state.isLoadingPythonLibraries) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp))
            } else {
                Icon(
                    Icons.Filled.BugReport,
                    contentDescription = null,
                    modifier = Modifier.size(ICON_SIZE),
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text("View")
            }
        }
    }
}

/**
 * Debug section with "Share logs" and "Clear logs" buttons.
 */
@Composable
private fun DebugSetting() {
    val context = LocalContext.current
    val app = context.applicationContext as GhostifyApplication

    OutlinedButton(
        onClick = { shareLogs(context, app) },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(ICON_SIZE))
        Spacer(modifier = Modifier.width(4.dp))
        Text("Share logs")
    }
    Spacer(modifier = Modifier.height(INNER_SPACING))
    OutlinedButton(
        onClick = {
            app.fileLoggingTree.clearLogs()
            Toast.makeText(context, "Logs cleared", Toast.LENGTH_SHORT).show()
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Icon(Icons.Filled.Delete, contentDescription = null, modifier = Modifier.size(ICON_SIZE))
        Spacer(modifier = Modifier.width(4.dp))
        Text("Clear logs")
    }
}

/**
 * Builds and launches a share intent for all available log files.
 */
private fun shareLogs(
    context: android.content.Context,
    app: GhostifyApplication,
) {
    val tree = app.fileLoggingTree
    val files = tree.logFiles()
    if (files.isEmpty()) {
        Toast.makeText(context, "No log files yet", Toast.LENGTH_SHORT).show()
        return
    }
    val uris = files.map { f ->
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
    }
    val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
        type = "text/plain"
        putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, "Share logs"))
}

/**
 * Toggle for offering pre-release GitHub versions (beta/RC builds) in update checks.
 */
@Composable
private fun IncludePreReleaseUpdatesSetting(state: SettingsUiState, contract: SettingsContract) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("Include pre-release versions", style = MaterialTheme.typography.bodyLarge)
            Text(
                "Offer beta and release-candidate builds when checking for updates.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = state.includePreReleaseUpdates,
            onCheckedChange = contract::setIncludePreReleaseUpdates,
            modifier = Modifier.testTag(SettingsTestTags.INCLUDE_PRE_RELEASE_UPDATES),
        )
    }
}

/**
 * "Check for Update" button with download progress and update dialog.
 */
@Composable
private fun UpdateSetting(state: SettingsUiState, contract: SettingsContract) {
    // Update available dialog
    if (state.showUpdateDialog && state.updateInfo != null) {
        AlertDialog(
            onDismissRequest = contract::dismissUpdate,
            title = { Text("Update available") },
            text = {
                Column {
                    Text(
                        text = "v${state.updateInfo.versionName}",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Spacer(modifier = Modifier.height(INNER_SPACING))
                    if (state.updateInfo.releaseNotes.isNotBlank()) {
                        Text(
                            text = state.updateInfo.releaseNotes,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = contract::confirmUpdate) {
                    Text("Download & Install")
                }
            },
            dismissButton = {
                TextButton(onClick = contract::dismissUpdate) {
                    Text("Cancel")
                }
            },
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            when {
                state.downloadState is DownloadState.Downloading -> {
                    Text("Downloading update...", style = MaterialTheme.typography.bodyLarge)
                    Spacer(modifier = Modifier.height(4.dp))
                    LinearProgressIndicator(
                        progress = { state.downloadState.progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("setting_update_progress"),
                    )
                }
                state.downloadState is DownloadState.Paused -> {
                    Text("Download paused", style = MaterialTheme.typography.bodyLarge)
                    Spacer(modifier = Modifier.height(4.dp))
                    LinearProgressIndicator(
                        progress = { state.downloadState.progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("setting_update_progress"),
                    )
                }
                state.downloadState is DownloadState.Downloaded -> {
                    Text("Download complete", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Tap Install to update.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                state.downloadState is DownloadState.Error -> {
                    Text(
                        text = state.downloadState.message,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.error,
                    )
                    if (state.downloadState.resumable && state.downloadState.progress > 0f) {
                        Spacer(modifier = Modifier.height(4.dp))
                        LinearProgressIndicator(
                            progress = { state.downloadState.progress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("setting_update_progress"),
                        )
                    }
                }
                state.updateError != null -> {
                    Text(
                        text = state.updateError!!,
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (state.updateError!!.startsWith("You're")) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                    )
                }
                else -> {
                    Text("Check for new versions", style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
        Spacer(modifier = Modifier.width(INNER_SPACING))
        when {
            state.downloadState is DownloadState.Downloading -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        onClick = contract::pauseUpdate,
                        modifier = Modifier.testTag("setting_pause_update"),
                    ) {
                        Text("Pause")
                    }
                    IconButton(
                        onClick = contract::cancelUpdate,
                        modifier = Modifier.testTag("setting_cancel_update"),
                    ) {
                        Icon(Icons.Filled.Close, contentDescription = "Cancel update download")
                    }
                }
            }
            state.downloadState is DownloadState.Paused -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        onClick = contract::resumeUpdate,
                        modifier = Modifier.testTag("setting_resume_update"),
                    ) {
                        Text("Resume")
                    }
                    IconButton(
                        onClick = contract::cancelUpdate,
                        modifier = Modifier.testTag("setting_cancel_update"),
                    ) {
                        Icon(Icons.Filled.Close, contentDescription = "Cancel update download")
                    }
                }
            }
            state.downloadState is DownloadState.Downloaded -> {
                OutlinedButton(
                    onClick = contract::installUpdate,
                    modifier = Modifier.testTag("setting_install_update"),
                ) {
                    Text("Install")
                }
            }
            state.downloadState is DownloadState.Error && state.downloadState.resumable -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        onClick = contract::resumeUpdate,
                        modifier = Modifier.testTag("setting_resume_update"),
                    ) {
                        Text("Retry")
                    }
                    IconButton(
                        onClick = contract::cancelUpdate,
                        modifier = Modifier.testTag("setting_cancel_update"),
                    ) {
                        Icon(Icons.Filled.Close, contentDescription = "Cancel update download")
                    }
                }
            }
            else -> {
                OutlinedButton(
                    onClick = contract::checkForUpdate,
                    enabled = !state.isCheckingUpdate,
                    modifier = Modifier.testTag(SettingsTestTags.CHECK_UPDATE),
                ) {
                    if (state.isCheckingUpdate) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp))
                    } else {
                        Icon(Icons.Filled.SystemUpdate, contentDescription = null, modifier = Modifier.size(ICON_SIZE))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Check for Update")
                    }
                }
            }
        }
    }
}

/**
 * mStream account, sync, and restore section.
 *
 * Server credentials live in a dialog. The section itself shows an
 * Authenticate button until a saved credential exists, then shows the account
 * and a confirmed Logout action.
 */
@Composable
private fun MStreamSetting(state: SettingsUiState, contract: SettingsContract) {
    var showAuthDialog by remember { mutableStateOf(false) }
    var showLogoutDialog by remember { mutableStateOf(false) }

    LaunchedEffect(state.mstreamHasCredential) {
        if (state.mstreamHasCredential) showAuthDialog = false
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Text("mStream", style = MaterialTheme.typography.bodyLarge)
        Text(
            "Uploads downloaded audio to Ghostify/<playlist> and pushes playlist entries. The server URL must use HTTPS.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp),
        )

        if (state.mstreamHasCredential) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = INNER_SPACING),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Authenticated as ${state.mstreamUsername}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = state.mstreamServerUrl,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedButton(
                    onClick = { showLogoutDialog = true },
                    modifier = Modifier.testTag(SettingsTestTags.MSTREAM_LOGOUT),
                ) {
                    Text("Logout")
                }
            }
        } else {
            OutlinedButton(
                onClick = { showAuthDialog = true },
                modifier = Modifier
                    .padding(top = INNER_SPACING)
                    .testTag(SettingsTestTags.MSTREAM_AUTH),
            ) {
                Text("Authenticate")
            }
        }

        state.mstreamTestMessage?.let { message ->
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = if (state.mstreamTestSuccess) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier
                    .padding(top = 4.dp)
                    .testTag(SettingsTestTags.MSTREAM_TEST_STATUS),
            )
        }

        if (state.mstreamHasCredential) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = INNER_SPACING),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Enable sync", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Sync playlists to mStream when they are re-synced or when you tap Sync now.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = state.mstreamEnabled,
                    onCheckedChange = contract::setMStreamEnabled,
                    modifier = Modifier.testTag(SettingsTestTags.MSTREAM_ENABLED),
                )
            }
            if (state.mstreamLibraries.isNotEmpty()) {
                Text(
                    "Library",
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(top = INNER_SPACING),
                )
                Column {
                    state.mstreamLibraries.forEach { library ->
                        FilterChip(
                            selected = state.mstreamSelectedLibrary == library,
                            onClick = { contract.setMStreamLibrary(library) },
                            label = { Text(library) },
                            modifier = Modifier
                                .padding(top = 4.dp)
                                .testTag(SettingsTestTags.mstreamLibraryOption(library)),
                        )
                    }
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = INNER_SPACING),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(
                    onClick = contract::syncMStreamNow,
                    enabled = !state.mstreamSyncing,
                    modifier = Modifier.testTag(SettingsTestTags.MSTREAM_SYNC_NOW),
                ) {
                    if (state.mstreamSyncing) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp))
                    } else {
                        Text("Sync now")
                    }
                }
            }
            state.mstreamSyncMessage?.let { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .testTag(SettingsTestTags.MSTREAM_SYNC_STATUS),
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = INNER_SPACING),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Restore from server", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Bring back playlists deleted from this phone and download missing audio.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(modifier = Modifier.width(INNER_SPACING))
                OutlinedButton(
                    onClick = contract::loadMStreamServerPlaylists,
                    enabled = !state.mstreamLoadingPlaylists,
                    modifier = Modifier.testTag(SettingsTestTags.MSTREAM_REFRESH_PLAYLISTS),
                ) {
                    if (state.mstreamLoadingPlaylists) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp))
                    } else {
                        Text("Load")
                    }
                }
            }
            if (state.mstreamServerPlaylists.isNotEmpty()) {
                Column(modifier = Modifier.padding(top = 4.dp)) {
                    state.mstreamServerPlaylists.forEach { playlist ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = playlist.name,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedButton(
                                onClick = { contract.restoreMStreamPlaylist(playlist.name) },
                                enabled = state.mstreamRestoringPlaylist == null,
                                modifier = Modifier.testTag(
                                    SettingsTestTags.mstreamRestorePlaylist(playlist.name),
                                ),
                            ) {
                                if (state.mstreamRestoringPlaylist == playlist.name) {
                                    CircularProgressIndicator(modifier = Modifier.size(14.dp))
                                } else {
                                    Text(if (playlist.alreadyInLibrary) "Download missing" else "Restore")
                                }
                            }
                        }
                    }
                }
            }
            state.mstreamRestoreMessage?.let { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .testTag(SettingsTestTags.MSTREAM_RESTORE_STATUS),
                )
            }
        }
    }

    if (showAuthDialog) {
        MStreamAuthDialog(
            state = state,
            contract = contract,
            onDismiss = { if (!state.mstreamTesting) showAuthDialog = false },
        )
    }
    if (showLogoutDialog) {
        AlertDialog(
            onDismissRequest = { showLogoutDialog = false },
            title = { Text("Log out of mStream?") },
            text = { Text("This removes the saved server password and disables playlist sync.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showLogoutDialog = false
                        contract.logoutMStream()
                    },
                ) {
                    Text("Log out")
                }
            },
            dismissButton = {
                TextButton(onClick = { showLogoutDialog = false }) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun MStreamAuthDialog(
    state: SettingsUiState,
    contract: SettingsContract,
    onDismiss: () -> Unit,
) {
    var serverUrl by remember(state.mstreamServerUrl) { mutableStateOf(state.mstreamServerUrl) }
    var username by remember(state.mstreamUsername) { mutableStateOf(state.mstreamUsername) }
    var credential by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Authenticate mStream") },
        text = {
            Column(modifier = Modifier.testTag(SettingsTestTags.MSTREAM_AUTH_DIALOG)) {
                OutlinedTextField(
                    value = serverUrl,
                    onValueChange = { serverUrl = it },
                    label = { Text("Server URL (HTTPS)") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag(SettingsTestTags.MSTREAM_SERVER_URL),
                )
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text("Username") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = INNER_SPACING)
                        .testTag(SettingsTestTags.MSTREAM_USERNAME),
                )
                OutlinedTextField(
                    value = credential,
                    onValueChange = { credential = it },
                    label = { Text("Password") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = INNER_SPACING)
                        .testTag(SettingsTestTags.MSTREAM_CREDENTIAL),
                )
                if (!state.mstreamTestSuccess) {
                    state.mstreamTestMessage?.let { message ->
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = INNER_SPACING),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { contract.authenticateMStream(serverUrl, username, credential) },
                enabled = !state.mstreamTesting &&
                    serverUrl.isNotBlank() &&
                    username.isNotBlank() &&
                    credential.isNotBlank(),
            ) {
                if (state.mstreamTesting) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp))
                } else {
                    Text("Save")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !state.mstreamTesting) {
                Text("Cancel")
            }
        },
    )
}

/**
 * App version info label displayed at the bottom of the settings screen.
 */
@Composable
private fun VersionInfo() {
    val context = LocalContext.current
    val versionName = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    } catch (_: Exception) {
        null
    }
    val versionCode = try {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
    } catch (_: Exception) {
        0L
    }
    Text(
        text = "Ghostify v${versionName ?: "?"} ($versionCode)",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .padding(top = SECTION_SPACING_LARGE)
            .testTag("setting_version"),
    )
}

/**
 * Checks if the app has MANAGE_EXTERNAL_STORAGE permission.
 * On API < 30 this always returns true (not needed).
 */
private fun hasManageStoragePermission(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        true
    }
}
