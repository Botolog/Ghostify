package xyz.botolog.ghostify

import android.app.Application
import android.util.Log
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.SvgDecoder
import coil.disk.DiskCache
import coil.memory.MemoryCache
import coil.request.ImageRequest
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import xyz.botolog.ghostify.crash.CrashMarker
import xyz.botolog.ghostify.crash.FileLogCrashReporter
import xyz.botolog.ghostify.crash.GhostifyCrashHandler
import xyz.botolog.ghostify.crash.PrefsCrashMarker
import xyz.botolog.ghostify.data.db.AppDatabase
import xyz.botolog.ghostify.data.repo.PlaylistRepository
import xyz.botolog.ghostify.data.repo.SettingsRepository
import xyz.botolog.ghostify.data.repo.SongRepository
import xyz.botolog.ghostify.debug.MainThreadWatchdog
import xyz.botolog.ghostify.debug.StrictModeSetup
import xyz.botolog.ghostify.download.DownloadManager
import xyz.botolog.ghostify.file.MusicStore
import xyz.botolog.ghostify.logging.FileLoggingTree
import xyz.botolog.ghostify.player.PlayerController
import xyz.botolog.ghostify.player.PlayerStatePersistence
import xyz.botolog.ghostify.python.FfmpegLocator
import xyz.botolog.ghostify.python.JsRuntimeLocator
import xyz.botolog.ghostify.python.PlaylistMetadataBridge
import xyz.botolog.ghostify.python.PythonDiagnosticsBridge
import xyz.botolog.ghostify.recovery.KilledProcessRecovery
import xyz.botolog.ghostify.recovery.RecoveryGate
import xyz.botolog.ghostify.recovery.RoomRecoveryDao
import xyz.botolog.ghostify.recovery.StartupBootstrap
import xyz.botolog.ghostify.sync.SyncUseCase
import xyz.botolog.ghostify.ui.viewmodel.GhostifyViewModels
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Application entry point, owned by this (release) component.
 *
 * It is the single process-wide init point for:
 *  1. The Chaquopy interpreter, started eagerly because PROJECT.md guarantees
 *     Python is always used (metadata fetch, downloads). Starting it here means
 *     the whole app — Library browsing included — never blocks on a lazy first
 *     interpreter boot later.
 *  2. The bundled static ffmpeg binary: extracted to `filesDir/ffmpeg` and put
 *     on `PATH` so spotdl can exec it.
 *  3. The crash handler + killed-process recovery, installed before any network
 *     work so nothing can be left stuck mid-download (T-159).
 *
 * Python startup is wrapped in a fail-closed-but-degraded handler: if the
 * interpreter cannot boot (e.g. an old device, a tampered APK, a Chaquopy
 * packaging defect), the app still opens in a "library only" degraded mode
 * instead of crashing on every launch. Python-backed features then surface
 * their own error UI.
 *
 * Dependency injection is manual (PROJECT.md §7.1): this class owns the
 * process-wide singletons and exposes them through [container].
 */
class GhostifyApplication : Application(), ImageLoaderFactory {

    /** Process-wide composition root, built lazily on first access. */
    val container: GhostifyContainer by lazy { GhostifyContainer(this) }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .components {
                add(SvgDecoder.Factory())
            }
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.25)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizePercent(0.02)
                    .build()
            }
            .crossfade(true)
            .respectCacheHeaders(false)
            .build()
    }

    lateinit var fileLoggingTree: FileLoggingTree
        private set

    override fun onCreate() {
        super.onCreate()

        // Timber file logging — must be planted before anything else logs.
        fileLoggingTree = FileLoggingTree(this)
        Timber.plant(fileLoggingTree)
        if (BuildConfig.DEBUG) Timber.plant(Timber.DebugTree())

        // Debug-only diagnostics for the silent ANR ("Ghostify isn't responding")
        // reports: StrictMode surfaces policy violations and the watchdog captures a
        // main-thread stack when the UI thread stalls. Both are no-ops in release.
        if (BuildConfig.DEBUG) {
            StrictModeSetup.installIfDebug()
            MainThreadWatchdog.install()
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val crashMarker = PrefsCrashMarker(this)
        startPythonRuntime()
        val recoveryGate = RecoveryGate()
        StartupBootstrap(
            crashHandler = GhostifyCrashHandler(FileLogCrashReporter(this, crashMarker)),
            recovery = KilledProcessRecovery(AppDatabase.get(this).recoveryDao()),
            recoveryGate = recoveryGate,
            scope = scope,
        ).onColdStart()
        // Finish any mStream sync that was queued before the app process died.
        scope.launch {
            try {
                recoveryGate.await()
                container.mstreamSyncManager.resumePendingSync()
            } catch (t: Throwable) {
                Timber.w(t, "GhostifyApplication: resume pending mStream sync FAILED")
            }
        }
        crashMarker.markCleanStartup()
        Timber.i("Application started")
    }

    private fun startPythonRuntime() {
        try {
            if (!Python.isStarted()) {
                Python.start(AndroidPlatform(this))
            }
            val ffmpeg = FfmpegLocator.ensureExecutable(this)
            val ffmpegDir = ffmpeg.parentFile?.absolutePath ?: ffmpeg.absolutePath
            Python.getInstance()
                .getModule(MODULE_GHOSTIFY_DL)
                .callAttr(FN_PREPEND_PATH, ffmpegDir)
            configureJsRuntime()
            Log.i(TAG, "Python + ffmpeg + QuickJS ready")
        } catch (t: Throwable) {
            Log.e(TAG, "Python runtime failed to start; running in degraded mode.", t)
        }
    }

    /**
     * Hands yt-dlp the bundled QuickJS runtime. Kept separate from the core
     * Python/ffmpeg boot so a missing/unsupported ABI only degrades YouTube
     * downloads instead of disabling Python entirely.
     */
    private fun configureJsRuntime() {
        try {
            val qjs = JsRuntimeLocator.ensureExecutable(this)
            Python.getInstance()
                .getModule(MODULE_GHOSTIFY_DL)
                .callAttr(FN_CONFIGURE_JS_RUNTIME, qjs.absolutePath)
        } catch (t: Throwable) {
            Log.w(TAG, "Bundled QuickJS runtime unavailable; some YouTube downloads may fail", t)
        }
    }

    private companion object {
        const val TAG = "GhostifyApp"
        private const val MODULE_GHOSTIFY_DL = "ghostify_dl"
        private const val FN_PREPEND_PATH = "prepend_path"
        private const val FN_CONFIGURE_JS_RUNTIME = "configure_js_runtime"
    }
}

/** App-level composition root: builds every process-wide dependency (manual DI). */
class GhostifyContainer(private val context: Application) {

    val database: AppDatabase by lazy { AppDatabase.get(context) }
    val crashMarker: CrashMarker by lazy { PrefsCrashMarker(context) }
    val recoveryDao: RoomRecoveryDao by lazy { database.recoveryDao() }

    // --- file layer --------------------------------------------------------

    val musicStore: MusicStore by lazy { xyz.botolog.ghostify.file.musicStore(context) }

    // --- repositories -------------------------------------------------------

    val settingsRepository: SettingsRepository by lazy {
        SettingsRepository(database.settingDao())
    }

    val playlistRepository: PlaylistRepository by lazy {
        PlaylistRepository(
            playlistDao = database.playlistDao(),
            songDao = database.songDao(),
            transactions = database.transactionRunner(),
        )
    }

    val songRepository: SongRepository by lazy {
        SongRepository(database.songDao(), database.transactionRunner())
    }

    val deletePlaylist: xyz.botolog.ghostify.data.repo.DeletePlaylistUseCase by lazy {
        xyz.botolog.ghostify.data.repo.DeletePlaylistUseCase(
            playlistDao = database.playlistDao(),
            songDao = database.songDao(),
            transactions = database.transactionRunner(),
            files = xyz.botolog.ghostify.di.MusicStorePlaylistMediaFiles(
                store = musicStore,
                artwork = artworkPersistence,
            ),
            playback = xyz.botolog.ghostify.di.PlayerControllerPlaybackReset(playerController),
        )
    }

    /** Extracted cover art cache; also cleaned up when a playlist is deleted. */
    private val artworkPersistence: xyz.botolog.ghostify.player.ArtworkPersistence by lazy {
        xyz.botolog.ghostify.player.ArtworkPersistence(context)
    }

    val playerStatePersistence: PlayerStatePersistence by lazy {
        PlayerStatePersistence(
            settings = settingsRepository,
            songDao = database.songDao(),
        )
    }

    // --- python bridges -----------------------------------------------------

    val metadataBridge: PlaylistMetadataBridge by lazy { PlaylistMetadataBridge() }

    val pythonDiagnosticsBridge: PythonDiagnosticsBridge by lazy { PythonDiagnosticsBridge() }

    // --- downloads ----------------------------------------------------------

    /** The single shared [DownloadManager]; also used by [DownloadWorker]. */
    val downloadManager: DownloadManager by lazy {
        xyz.botolog.ghostify.download.DownloadProvider.get(context).also {
            it.setMusicStore(musicStore)
        }.manager().also { manager ->
            manager.addOnRunFinishedListener { playlistId, outcome ->
                val finished = outcome == xyz.botolog.ghostify.download.RunOutcome.COMPLETED ||
                    outcome == xyz.botolog.ghostify.download.RunOutcome.IDLE
                if (finished) {
                    mstreamSyncScope.launch {
                        try {
                            // Only syncs when the user's sync/download action queued it.
                            val result = mstreamSyncManager.syncPendingPlaylist(playlistId)
                            if (result is xyz.botolog.ghostify.mstream.MStreamSyncOutcome.Failed) {
                                Timber.w(
                                    "GhostifyApplication: post-download mStream sync failed: %s",
                                    result.message,
                                )
                            }
                        } catch (e: Exception) {
                            Timber.w(e, "GhostifyApplication: post-download mStream sync FAILED")
                        }
                    }
                }
            }
        }
    }

    /** Background scope for best-effort post-download mStream sync. */
    private val mstreamSyncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // --- mStream server sync -------------------------------------------------

    /** Encrypted storage for the mStream account secret (Android Keystore). */
    val mstreamCredentialStore: xyz.botolog.ghostify.mstream.MStreamCredentialStore by lazy {
        xyz.botolog.ghostify.mstream.AndroidMStreamCredentialStore(context)
    }

    /** Coordinates playlist upload/sync and server restore with mStream. */
    val mstreamSyncManager: xyz.botolog.ghostify.mstream.MStreamSyncManager by lazy {
        xyz.botolog.ghostify.mstream.MStreamSyncManager(
            settings = settingsRepository,
            credentialStore = mstreamCredentialStore,
            playlistDao = database.playlistDao(),
            songDao = database.songDao(),
            transactions = database.transactionRunner(),
            musicStore = musicStore,
        )
    }

    // --- sync ---------------------------------------------------------------

    val syncUseCase: SyncUseCase by lazy {
        SyncUseCase(
            playlists = database.playlistDao(),
            songs = database.songDao(),
            transactions = database.transactionRunner(),
            fetcher = xyz.botolog.ghostify.di.SpotifyPlaylistFetcherAdapter(metadataBridge),
            files = xyz.botolog.ghostify.di.MusicStoreLocalFileStore(musicStore),
            enqueuer = xyz.botolog.ghostify.sync.DownloadEnqueuer { playlistId ->
                downloadManager.downloadAll(playlistId)
            },
            locks = xyz.botolog.ghostify.sync.SyncLocks(),
            // Same fetcher/downloader + file as DownloadQueueRunner:
            // ArtworkPersistence.persistPlaylistCoverFromUrl overwrites
            // covers/playlist_<id>.jpg with 10s timeouts and never throws.
            playlistCoverDownloader = { playlistId, coverUrl ->
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching {
                        artworkPersistence.persistPlaylistCoverFromUrl(playlistId, coverUrl)
                    }.getOrNull()
                }
            },
        )
    }

    // --- playback ------------------------------------------------------------

    val playerController: xyz.botolog.ghostify.player.PlayerController by lazy {
        xyz.botolog.ghostify.player.PlayerController.create(
            context = context,
            sessionActivityClass = MainActivity::class.java,
            persistence = playerStatePersistence,
            loopPlaylists = settingsRepository.observeLoopPlaylists(),
        )
    }

    // --- view models ----------------------------------------------------------

    // Rebuilt per activity lifetime: clear() cancels every VM scope, so the bundle
    // must be discarded afterwards or the next activity inherits dead coroutines.
    private var viewModelsBundle: xyz.botolog.ghostify.ui.viewmodel.GhostifyViewModels? = null

    val viewModels: xyz.botolog.ghostify.ui.viewmodel.GhostifyViewModels
        get() = viewModelsBundle ?: buildViewModels().also { viewModelsBundle = it }

    val updateDownloadManager: xyz.botolog.ghostify.update.UpdateDownloadManager by lazy {
        xyz.botolog.ghostify.update.UpdateDownloadManager().also {
            try {
                it.bindWorkManager(androidx.work.WorkManager.getInstance(context))
            } catch (_: Exception) {
            }
        }
    }

    private fun buildViewModels(): xyz.botolog.ghostify.ui.viewmodel.GhostifyViewModels =
        xyz.botolog.ghostify.ui.viewmodel.GhostifyViewModels(
            context = context,
            repo = playlistRepository,
            songRepo = songRepository,
            settings = settingsRepository,
            bridge = metadataBridge,
            downloads = downloadManager,
            syncer = syncUseCase,
            player = playerController,
            musicStore = musicStore,
            deletePlaylist = deletePlaylist,
            diagnostics = pythonDiagnosticsBridge,
            updateDownloads = updateDownloadManager,
            mstreamCredentials = mstreamCredentialStore,
            mstreamSync = mstreamSyncManager,
        )

    /** Tears down activity-scoped ViewModels when the activity is destroyed. */
    fun onDestroy() {
        viewModelsBundle?.clear()
        viewModelsBundle = null
    }
}
