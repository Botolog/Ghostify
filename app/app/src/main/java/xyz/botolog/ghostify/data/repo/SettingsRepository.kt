package xyz.botolog.ghostify.data.repo

import xyz.botolog.ghostify.data.db.dao.SettingDao
import xyz.botolog.ghostify.data.db.entity.SettingEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import timber.log.Timber

/**
 * Typed access to the `settings` key/value store.
 *
 * Unknown keys fall back to defaults, and stored values that fail to parse
 * (e.g. a corrupted value) also fall back — the repository never throws on read.
 *
 * @property settingDao The underlying DAO for the `settings` table.
 */
class SettingsRepository(private val settingDao: SettingDao) {

    companion object {

        // ── Keys ──────────────────────────────────────────────────────

        /** Preference key for the music storage directory. */
        const val KEY_STORAGE_DIR = "storage_dir"

        /** Preference key for the default download bitrate. */
        const val KEY_BITRATE = "default_bitrate"

        /** Preference key for the maximum concurrent downloads. */
        const val KEY_CONCURRENCY = "concurrent_downloads"

        /** Preference key for auto-downloading tracks on playlist add. */
        const val KEY_AUTO_DOWNLOAD = "auto_download_on_add"

        /** Preference key for which side the controls appear on in landscape mode. */
        const val KEY_LANDSCAPE_CONTROLS_SIDE = "landscape_controls_side"

        /** Preference key for showing album covers in the queue editor. */
        const val KEY_SHOW_QUEUE_COVERS = "show_queue_covers"

        /** Preference key for visually hiding failed/errored songs in track lists. */
        const val KEY_HIDE_FAILED_SONGS = "hide_failed_songs"

        const val KEY_LOOP_PLAYLISTS = "loop_playlists"

        /** Preference key for the full-player layout mode. */
        const val KEY_FULL_PLAYER_LAYOUT = "full_player_compact"

        /** Preference key for offering pre-release GitHub versions in update checks. */
        const val KEY_INCLUDE_PRE_RELEASE_UPDATES = "include_pre_release_updates"

        /** Preference key for the global UI scale (browser-zoom style, e.g. "1.0"). */
        const val KEY_APP_SCALE = "app_scale"

        /** Preference key for the mStream server base URL. */
        const val KEY_MSTREAM_URL = "mstream_server_url"

        /** Preference key for the mStream account username. */
        const val KEY_MSTREAM_USERNAME = "mstream_username"

        /** Preference key for enabling automatic mStream sync. */
        const val KEY_MSTREAM_ENABLED = "mstream_sync_enabled"

        /** Preference key for the selected mStream library (vpath). */
        const val KEY_MSTREAM_LIBRARY = "mstream_library"

        /**
         * Preference key for the durable queue of playlist ids whose mStream sync
         * has been requested but not completed yet. Persisted so an app restart
         * resumes interrupted syncs instead of dropping them.
         */
        const val KEY_MSTREAM_PENDING_SYNC = "mstream_pending_sync_playlists"

        // ── Defaults ──────────────────────────────────────────────────

        /** Default storage directory name. */
        const val DEFAULT_STORAGE_DIR = "ghostify"

        /** Default bitrate as a string (e.g. "128", "320"). */
        const val DEFAULT_BITRATE = "320"

        /** Default number of concurrent downloads. */
        const val DEFAULT_CONCURRENCY = 8

        /**
         * Minimum number of concurrent downloads.
         *
         * The repository clamps every read and write into
         * [MIN_CONCURRENCY]..[MAX_CONCURRENCY], so no caller — including the
         * pre-existing `concurrent_downloads` value stored by an older build —
         * can ever drive more native downloader sessions than the cap allows.
         */
        const val MIN_CONCURRENCY = 1

        /**
         * Maximum number of concurrent downloads.
         *
         * Each concurrent download holds a native Python downloader session
         * (`libpython3.11.so`) plus its network/ffmpeg buffers, so an unbounded
         * value multiplies native-heap pressure. Matches [DEFAULT_CONCURRENCY].
         */
        const val MAX_CONCURRENCY = 8

        /** Default auto-download flag. */
        const val DEFAULT_AUTO_DOWNLOAD = false

        /** Default landscape controls side ("left" keeps current layout). */
        const val DEFAULT_LANDSCAPE_CONTROLS_SIDE = "left"

        /** Default show-queue-covers flag. */
        const val DEFAULT_SHOW_QUEUE_COVERS = true

        /** Default hide-failed-songs flag (off: errored songs remain visible). */
        const val DEFAULT_HIDE_FAILED_SONGS = false

        const val DEFAULT_LOOP_PLAYLISTS = true

        /** Default include-pre-releases flag (stable releases only). */
        const val DEFAULT_INCLUDE_PRE_RELEASE_UPDATES = false

        /**
         * Default full-player layout. Older builds stored a boolean here, where
         * `false` (or a missing value) means the normal layout.
         */
        const val DEFAULT_FULL_PLAYER_LAYOUT = "normal"

        /** Default global UI scale (100% — no zoom). */
        const val DEFAULT_APP_SCALE = 1.0f

        /** Minimum global UI scale (75%). */
        const val MIN_APP_SCALE = 0.75f

        /** Maximum global UI scale (150%). */
        const val MAX_APP_SCALE = 1.5f

        /** Step used by the +/- steppers in Settings (5%). */
        const val APP_SCALE_STEP = 0.05f

        /** Strings recognised as truthy when parsing boolean settings. */
        private val TRUTHY_VALUES = setOf("true", "1", "yes")

        /** Strings recognised as falsy when parsing boolean settings. */
        private val FALSY_VALUES = setOf("false", "0", "no")
    }

    // ── Generic accessors ─────────────────────────────────────────────

    /**
     * Observes all settings as a key-value map.
     *
     * @return A [Flow] emitting the full settings map on every DB change.
     */
    fun observeAll(): Flow<Map<String, String>> {
        Timber.i("SettingsRepository.observeAll: START")
        val result = settingDao.observeAll().map { rows -> rows.associate { it.key to it.value } }
        Timber.i("SettingsRepository.observeAll: returning $result")
        return result
    }

    /**
     * Observes a single setting value, falling back to [default] when absent.
     *
     * @param key The preference key.
     * @param default The fallback value.
     * @return A [Flow] emitting the resolved string.
     */
    fun observe(key: String, default: String): Flow<String> {
        Timber.i("SettingsRepository.observe: START")
        val result = settingDao.observeValue(key).map { it ?: default }
        Timber.i("SettingsRepository.observe: returning $result")
        return result
    }

    /**
     * One-shot fetch of a single setting value, falling back to [default].
     *
     * @param key The preference key.
     * @param default The fallback value.
     * @return The resolved string.
     */
    suspend fun get(key: String, default: String): String {
        Timber.i("SettingsRepository.get: START")
        val result = settingDao.getValue(key) ?: default
        Timber.i("SettingsRepository.get: returning $result")
        return result
    }

    /**
     * Persists a setting value (upsert).
     *
     * @param key The preference key.
     * @param value The value to store.
     */
    suspend fun set(key: String, value: String) {
        Timber.i("SettingsRepository.set: START")
        settingDao.upsert(SettingEntity(key, value))
    }

    /**
     * Persists several settings in one transaction.
     *
     * Callers that write a group of related keys (e.g. player state) should use this
     * instead of N [set] calls: each individual write invalidates the whole `settings`
     * table, so N writes would make every observed settings Flow re-emit N times. One
     * batched transaction produces a single invalidation.
     *
     * @param values The key/value pairs to store.
     */
    suspend fun setAll(values: Map<String, String>) {
        if (values.isEmpty()) return
        Timber.i("SettingsRepository.setAll: START (${values.size} keys)")
        settingDao.upsertAll(values.map { (key, value) -> SettingEntity(key, value) })
        Timber.i("SettingsRepository.setAll: DONE")
    }

    // ── storage_dir ───────────────────────────────────────────────────

    /**
     * Observes the storage directory path.
     *
     * @return A [Flow] emitting the current storage directory name.
     */
    fun observeStorageDir(): Flow<String> {
        Timber.i("SettingsRepository.observeStorageDir: START")
        val result = observe(KEY_STORAGE_DIR, DEFAULT_STORAGE_DIR)
        Timber.i("SettingsRepository.observeStorageDir: returning $result")
        return result
    }

    /**
     * One-shot fetch of the storage directory path.
     *
     * @return The storage directory name.
     */
    suspend fun getStorageDir(): String {
        Timber.i("SettingsRepository.getStorageDir: START")
        val result = get(KEY_STORAGE_DIR, DEFAULT_STORAGE_DIR)
        Timber.i("SettingsRepository.getStorageDir: returning $result")
        return result
    }

    /**
     * Persists the storage directory path.
     *
     * @param value The new storage directory name.
     */
    suspend fun setStorageDir(value: String) {
        Timber.i("SettingsRepository.setStorageDir: START")
        set(KEY_STORAGE_DIR, value)
    }

    // ── default_bitrate ───────────────────────────────────────────────

    /**
     * Observes the default download bitrate.
     *
     * @return A [Flow] emitting the bitrate string (e.g. "320").
     */
    fun observeBitrate(): Flow<String> {
        Timber.i("SettingsRepository.observeBitrate: START")
        val result = observe(KEY_BITRATE, DEFAULT_BITRATE)
        Timber.i("SettingsRepository.observeBitrate: returning $result")
        return result
    }

    /**
     * One-shot fetch of the default download bitrate.
     *
     * @return The bitrate string.
     */
    suspend fun getBitrate(): String {
        Timber.i("SettingsRepository.getBitrate: START")
        val result = get(KEY_BITRATE, DEFAULT_BITRATE)
        Timber.i("SettingsRepository.getBitrate: returning $result")
        return result
    }

    /**
     * Persists the default download bitrate.
     *
     * @param value The new bitrate string (e.g. "128", "320").
     */
    suspend fun setBitrate(value: String) {
        Timber.i("SettingsRepository.setBitrate: START")
        set(KEY_BITRATE, value)
    }

    // ── concurrent_downloads ──────────────────────────────────────────

    /**
     * Observes the maximum number of concurrent downloads.
     *
     * Always clamped into [MIN_CONCURRENCY]..[MAX_CONCURRENCY] so a legacy or
     * corrupt stored value above the cap can never spawn more simultaneous
     * native downloader sessions than the engine allows.
     *
     * @return A [Flow] emitting the clamped concurrency limit.
     */
    fun observeConcurrency(): Flow<Int> {
        Timber.i("SettingsRepository.observeConcurrency: START")
        val result = observe(KEY_CONCURRENCY, DEFAULT_CONCURRENCY.toString())
            .map { clampConcurrency(it.toIntOrNull() ?: DEFAULT_CONCURRENCY) }
        Timber.i("SettingsRepository.observeConcurrency: returning $result")
        return result
    }

    /**
     * One-shot fetch of the concurrency limit.
     *
     * Always clamped into [MIN_CONCURRENCY]..[MAX_CONCURRENCY] for the same
     * reason as [observeConcurrency]: this is the value [DownloadProvider] feeds
     * to the download engine, so an out-of-range stored value must be capped at
     * the source.
     *
     * @return The clamped concurrency limit.
     */
    suspend fun getConcurrency(): Int {
        Timber.i("SettingsRepository.getConcurrency: START")
        val result = clampConcurrency(
            get(KEY_CONCURRENCY, DEFAULT_CONCURRENCY.toString())
                .toIntOrNull() ?: DEFAULT_CONCURRENCY,
        )
        Timber.i("SettingsRepository.getConcurrency: returning $result")
        return result
    }

    /**
     * Persists the concurrency limit, clamped into [MIN_CONCURRENCY]..[MAX_CONCURRENCY].
     *
     * @param value The new concurrency limit.
     */
    suspend fun setConcurrency(value: Int) {
        Timber.i("SettingsRepository.setConcurrency: START")
        set(KEY_CONCURRENCY, clampConcurrency(value).toString())
    }

    // ── auto_download_on_add ──────────────────────────────────────────

    /**
     * Observes whether tracks should be auto-downloaded when a playlist is added.
     *
     * @return A [Flow] emitting the boolean flag.
     */
    fun observeAutoDownload(): Flow<Boolean> {
        Timber.i("SettingsRepository.observeAutoDownload: START")
        val result = observe(KEY_AUTO_DOWNLOAD, DEFAULT_AUTO_DOWNLOAD.toString())
            .map { parseBooleanSetting(it, DEFAULT_AUTO_DOWNLOAD) }
        Timber.i("SettingsRepository.observeAutoDownload: returning $result")
        return result
    }

    /**
     * One-shot fetch of the auto-download flag.
     *
     * @return `true` if auto-download is enabled.
     */
    suspend fun getAutoDownload(): Boolean {
        Timber.i("SettingsRepository.getAutoDownload: START")
        val raw = get(KEY_AUTO_DOWNLOAD, DEFAULT_AUTO_DOWNLOAD.toString())
        val result = parseBooleanSetting(raw, DEFAULT_AUTO_DOWNLOAD)
        Timber.i("SettingsRepository.getAutoDownload: returning $result")
        return result
    }

    /**
     * Persists the auto-download flag.
     *
     * @param value `true` to enable auto-download on playlist add.
     */
    suspend fun setAutoDownload(value: Boolean) {
        Timber.i("SettingsRepository.setAutoDownload: START")
        set(KEY_AUTO_DOWNLOAD, value.toString())
    }

    // ── show_queue_covers ────────────────────────────────────────────

    /**
     * Observes whether album covers should be shown in the queue editor.
     *
     * @return A [Flow] emitting the boolean flag.
     */
    fun observeShowQueueCovers(): Flow<Boolean> {
        Timber.i("SettingsRepository.observeShowQueueCovers: START")
        val result = observe(KEY_SHOW_QUEUE_COVERS, DEFAULT_SHOW_QUEUE_COVERS.toString())
            .map { parseBooleanSetting(it, DEFAULT_SHOW_QUEUE_COVERS) }
        Timber.i("SettingsRepository.observeShowQueueCovers: returning $result")
        return result
    }

    /**
     * One-shot fetch of the show-queue-covers flag.
     *
     * @return `true` if covers should be shown in the queue.
     */
    suspend fun getShowQueueCovers(): Boolean {
        Timber.i("SettingsRepository.getShowQueueCovers: START")
        val raw = get(KEY_SHOW_QUEUE_COVERS, DEFAULT_SHOW_QUEUE_COVERS.toString())
        val result = parseBooleanSetting(raw, DEFAULT_SHOW_QUEUE_COVERS)
        Timber.i("SettingsRepository.getShowQueueCovers: returning $result")
        return result
    }

    /**
     * Persists the show-queue-covers flag.
     *
     * @param value `true` to show album covers in the queue editor.
     */
    suspend fun setShowQueueCovers(value: Boolean) {
        Timber.i("SettingsRepository.setShowQueueCovers: START")
        set(KEY_SHOW_QUEUE_COVERS, value.toString())
    }

    // ── hide_failed_songs ─────────────────────────────────────────────

    /**
     * Observes whether failed/errored songs should be visually hidden in track lists.
     *
     * Purely a display preference: rows remain persisted and downloadable/retryable.
     */
    fun observeHideFailedSongs(): Flow<Boolean> {
        Timber.i("SettingsRepository.observeHideFailedSongs: START")
        val result = observe(KEY_HIDE_FAILED_SONGS, DEFAULT_HIDE_FAILED_SONGS.toString())
            .map { parseBooleanSetting(it, DEFAULT_HIDE_FAILED_SONGS) }
        Timber.i("SettingsRepository.observeHideFailedSongs: returning $result")
        return result
    }

    suspend fun getHideFailedSongs(): Boolean =
        parseBooleanSetting(
            get(KEY_HIDE_FAILED_SONGS, DEFAULT_HIDE_FAILED_SONGS.toString()),
            DEFAULT_HIDE_FAILED_SONGS,
        )

    suspend fun setHideFailedSongs(value: Boolean) {
        Timber.i("SettingsRepository.setHideFailedSongs: START")
        set(KEY_HIDE_FAILED_SONGS, value.toString())
    }

    fun observeLoopPlaylists(): Flow<Boolean> =
        observe(KEY_LOOP_PLAYLISTS, DEFAULT_LOOP_PLAYLISTS.toString())
            .map { parseBooleanSetting(it, DEFAULT_LOOP_PLAYLISTS) }

    suspend fun getLoopPlaylists(): Boolean =
        parseBooleanSetting(
            get(KEY_LOOP_PLAYLISTS, DEFAULT_LOOP_PLAYLISTS.toString()),
            DEFAULT_LOOP_PLAYLISTS,
        )

    suspend fun setLoopPlaylists(value: Boolean) {
        set(KEY_LOOP_PLAYLISTS, value.toString())
    }

    // ── include_pre_release_updates ───────────────────────────────────

    /**
     * Observes whether pre-release GitHub versions should be offered in update checks.
     *
     * @return A [Flow] emitting the boolean flag.
     */
    fun observeIncludePreReleaseUpdates(): Flow<Boolean> {
        Timber.i("SettingsRepository.observeIncludePreReleaseUpdates: START")
        val result = observe(KEY_INCLUDE_PRE_RELEASE_UPDATES, DEFAULT_INCLUDE_PRE_RELEASE_UPDATES.toString())
            .map { parseBooleanSetting(it, DEFAULT_INCLUDE_PRE_RELEASE_UPDATES) }
        Timber.i("SettingsRepository.observeIncludePreReleaseUpdates: returning $result")
        return result
    }

    /**
     * One-shot fetch of the include-pre-releases flag.
     *
     * @return `true` if pre-release versions should be offered in update checks.
     */
    suspend fun getIncludePreReleaseUpdates(): Boolean {
        Timber.i("SettingsRepository.getIncludePreReleaseUpdates: START")
        val raw = get(KEY_INCLUDE_PRE_RELEASE_UPDATES, DEFAULT_INCLUDE_PRE_RELEASE_UPDATES.toString())
        val result = parseBooleanSetting(raw, DEFAULT_INCLUDE_PRE_RELEASE_UPDATES)
        Timber.i("SettingsRepository.getIncludePreReleaseUpdates: returning $result")
        return result
    }

    /**
     * Persists the include-pre-releases flag.
     *
     * @param value `true` to offer pre-release versions in update checks.
     */
    suspend fun setIncludePreReleaseUpdates(value: Boolean) {
        Timber.i("SettingsRepository.setIncludePreReleaseUpdates: START")
        set(KEY_INCLUDE_PRE_RELEASE_UPDATES, value.toString())
    }

    // ── full_player_compact (full-player layout) ───────────────────────

    /**
     * Observes the full-player layout mode.
     *
     * @return A [Flow] emitting the stored layout string.
     */
    fun observeFullPlayerLayout(): Flow<String> {
        Timber.i("SettingsRepository.observeFullPlayerLayout: START")
        val result = observe(KEY_FULL_PLAYER_LAYOUT, DEFAULT_FULL_PLAYER_LAYOUT)
        Timber.i("SettingsRepository.observeFullPlayerLayout: returning $result")
        return result
    }

    /**
     * One-shot fetch of the full-player layout mode.
     *
     * @return The stored layout string, or the default when unset.
     */
    suspend fun getFullPlayerLayout(): String {
        Timber.i("SettingsRepository.getFullPlayerLayout: START")
        val result = get(KEY_FULL_PLAYER_LAYOUT, DEFAULT_FULL_PLAYER_LAYOUT)
        Timber.i("SettingsRepository.getFullPlayerLayout: returning $result")
        return result
    }

    /**
     * Persists the full-player layout mode.
     *
     * @param value the layout storage value (e.g. "normal", "compact", "super_compact").
     */
    suspend fun setFullPlayerLayout(value: String) {
        Timber.i("SettingsRepository.setFullPlayerLayout: value=$value")
        set(KEY_FULL_PLAYER_LAYOUT, value)
    }

    // ── landscape_controls_side ───────────────────────────────────────

    /**
     * Observes which side the controls appear on in landscape mode.
     *
     * @return A [Flow] emitting "left" or "right".
     */
    fun observeLandscapeControlsSide(): Flow<String> {
        Timber.i("SettingsRepository.observeLandscapeControlsSide: START")
        val result = observe(KEY_LANDSCAPE_CONTROLS_SIDE, DEFAULT_LANDSCAPE_CONTROLS_SIDE)
        Timber.i("SettingsRepository.observeLandscapeControlsSide: returning $result")
        return result
    }

    /**
     * One-shot fetch of the landscape controls side preference.
     *
     * @return "left" or "right".
     */
    suspend fun getLandscapeControlsSide(): String {
        Timber.i("SettingsRepository.getLandscapeControlsSide: START")
        val result = get(KEY_LANDSCAPE_CONTROLS_SIDE, DEFAULT_LANDSCAPE_CONTROLS_SIDE)
        Timber.i("SettingsRepository.getLandscapeControlsSide: returning $result")
        return result
    }

    /**
     * Persists the landscape controls side preference.
     *
     * @param value "left" or "right".
     */
    suspend fun setLandscapeControlsSide(value: String) {
        Timber.i("SettingsRepository.setLandscapeControlsSide: START")
        set(KEY_LANDSCAPE_CONTROLS_SIDE, value)
    }

    // ── app_scale (global UI scale / browser zoom) ──────────────────────

    /**
     * Observes the global UI scale factor.
     *
     * Corrupted or missing values fall back to [DEFAULT_APP_SCALE]; out-of-range
     * values are clamped to [MIN_APP_SCALE]..[MAX_APP_SCALE] so a bad row can
     * never break layout. NaN/infinite values also fall back to the default.
     *
     * No DB migration is needed: the `settings` table is a key/value store and
     * missing keys resolve to the default, so existing installs keep 100%.
     *
     * @return A [Flow] emitting the scale factor (e.g. 1.0f == 100%).
     */
    fun observeAppScale(): Flow<Float> {
        Timber.i("SettingsRepository.observeAppScale: START")
        val result = observe(KEY_APP_SCALE, DEFAULT_APP_SCALE.toString())
            .map { parseAppScale(it) }
        Timber.i("SettingsRepository.observeAppScale: returning $result")
        return result
    }

    /**
     * One-shot fetch of the global UI scale factor.
     *
     * @return The clamped scale factor, or [DEFAULT_APP_SCALE] when unset/corrupt.
     */
    suspend fun getAppScale(): Float {
        Timber.i("SettingsRepository.getAppScale: START")
        val result = parseAppScale(get(KEY_APP_SCALE, DEFAULT_APP_SCALE.toString()))
        Timber.i("SettingsRepository.getAppScale: returning $result")
        return result
    }

    /**
     * Persists the global UI scale factor, clamped to [MIN_APP_SCALE]..[MAX_APP_SCALE].
     *
     * @param value The new scale factor (e.g. 1.0f == 100%).
     */
    suspend fun setAppScale(value: Float) {
        Timber.i("SettingsRepository.setAppScale: value=$value")
        set(KEY_APP_SCALE, clampAppScale(value).toString())
    }

    // ── mStream server sync ───────────────────────────────────────────

    /** Observes the configured mStream server base URL. */
    fun observeMStreamUrl(): Flow<String> =
        observe(KEY_MSTREAM_URL, "")

    /** One-shot fetch of the configured mStream server base URL. */
    suspend fun getMStreamUrl(): String = get(KEY_MSTREAM_URL, "")

    /** Persists the mStream server base URL (trimmed). */
    suspend fun setMStreamUrl(value: String) {
        set(KEY_MSTREAM_URL, value.trim())
    }

    /** Observes the configured mStream username. */
    fun observeMStreamUsername(): Flow<String> =
        observe(KEY_MSTREAM_USERNAME, "")

    /** One-shot fetch of the configured mStream username. */
    suspend fun getMStreamUsername(): String = get(KEY_MSTREAM_USERNAME, "")

    /** Persists the mStream username (trimmed). */
    suspend fun setMStreamUsername(value: String) {
        set(KEY_MSTREAM_USERNAME, value.trim())
    }

    /** Observes whether mStream sync is enabled. */
    fun observeMStreamEnabled(): Flow<Boolean> =
        observe(KEY_MSTREAM_ENABLED, "false")
            .map { parseBooleanSetting(it, false) }

    /** One-shot fetch of the mStream sync-enabled flag. */
    suspend fun getMStreamEnabled(): Boolean =
        parseBooleanSetting(get(KEY_MSTREAM_ENABLED, "false"), false)

    /** Persists the mStream sync-enabled flag. */
    suspend fun setMStreamEnabled(value: Boolean) {
        set(KEY_MSTREAM_ENABLED, value.toString())
    }

    /** Observes the selected mStream library (vpath) name. */
    fun observeMStreamLibrary(): Flow<String> =
        observe(KEY_MSTREAM_LIBRARY, "")

    /** One-shot fetch of the selected mStream library (vpath) name. */
    suspend fun getMStreamLibrary(): String = get(KEY_MSTREAM_LIBRARY, "")

    /** Persists the selected mStream library (vpath) name. */
    suspend fun setMStreamLibrary(value: String) {
        set(KEY_MSTREAM_LIBRARY, value.trim())
    }

    /** Reads the persisted ids of playlists still waiting for an mStream sync. */
    suspend fun getMStreamPendingSyncPlaylistIds(): List<String> =
        get(KEY_MSTREAM_PENDING_SYNC, "")
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    /** Persists the ids of playlists still waiting for an mStream sync. */
    suspend fun setMStreamPendingSyncPlaylistIds(ids: Collection<String>) {
        val encoded = ids
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString("\n")
        set(KEY_MSTREAM_PENDING_SYNC, encoded)
    }

    // ── Private helpers ───────────────────────────────────────────────

    /**
     * Parses a string setting as a boolean, accepting common truthy/falsy
     * representations and falling back to [fallback] for unrecognised values.
     *
     * @param raw The raw string value from the database.
     * @param fallback The default to use when [raw] is not a recognised boolean.
     * @return The parsed boolean.
     */
    private fun parseBooleanSetting(raw: String, fallback: Boolean): Boolean =
        when (raw.lowercase()) {
            in TRUTHY_VALUES -> true
            in FALSY_VALUES -> false
            else -> fallback
        }

    /**
     * Clamps a concurrency value into [MIN_CONCURRENCY]..[MAX_CONCURRENCY].
     *
     * Applied on read and write so a legacy stored value above the cap can never
     * be served to [xyz.botolog.ghostify.download.DownloadProvider].
     */
    private fun clampConcurrency(value: Int): Int =
        value.coerceIn(MIN_CONCURRENCY, MAX_CONCURRENCY)

    /**
     * Parses a stored app-scale string, falling back to [DEFAULT_APP_SCALE] for
     * missing/corrupt/NaN/infinite values and clamping the rest into range.
     */
    private fun parseAppScale(raw: String): Float {
        val parsed = raw.toFloatOrNull() ?: return DEFAULT_APP_SCALE
        if (!parsed.isFinite()) return DEFAULT_APP_SCALE
        return clampAppScale(parsed)
    }

    /**
     * Clamps [value] into [MIN_APP_SCALE]..[MAX_APP_SCALE].
     * Non-finite inputs map to [DEFAULT_APP_SCALE].
     */
    private fun clampAppScale(value: Float): Float =
        if (!value.isFinite()) DEFAULT_APP_SCALE else value.coerceIn(MIN_APP_SCALE, MAX_APP_SCALE)
}
