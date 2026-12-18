package xyz.botolog.ghostify.mstream

import java.io.File

/** Why an mStream operation failed, in a form the UI can map to a human message. */
enum class MStreamErrorKind {
    NOT_CONFIGURED,
    INVALID_URL,
    INSECURE_URL,
    UNAUTHORIZED,
    NETWORK,
    SERVER,
    NOT_FOUND,
    UPLOAD_FAILED,
    DOWNLOAD_FAILED,
    MALFORMED_RESPONSE,
}

/**
 * Typed failure for every mStream operation.
 *
 * Messages are safe to show to the user and never contain credentials, JWTs or
 * raw response bodies.
 */
class MStreamException(
    val kind: MStreamErrorKind,
    message: String,
    val statusCode: Int? = null,
) : Exception(message) {

    /** A concise, user-facing description. */
    fun userMessage(): String = message ?: "mStream request failed"
}

/** Connection settings read from the settings repository + credential store. */
data class MStreamConfig(
    val baseUrl: String,
    val username: String,
    val credential: String,
    val library: String,
    val enabled: Boolean,
)

/** Result of a successful login: the libraries the account can see. */
data class MStreamSession(
    val vpaths: List<String>,
    /** False when the server reports uploads disabled for this account/server. */
    val uploadsAllowed: Boolean = true,
)

/** One entry returned by mStream's playlist/load endpoint. */
data class MStreamPlaylistEntry(
    val id: String? = null,
    val filepath: String,
    val title: String,
    val artists: String,
    val album: String? = null,
    val durationMs: Int = 0,
    val bitrate: Int? = null,
)

/** A server playlist row shown on the Settings restore list. */
data class MStreamServerPlaylistInfo(
    val name: String,
    val alreadyInLibrary: Boolean = false,
)

/** Outcome of syncing one local playlist to the server. */
sealed class MStreamSyncOutcome {
    /** Sync is disabled in Settings, so nothing was done. */
    data object Disabled : MStreamSyncOutcome()

    /** Upload + playlist save completed. */
    data class Success(
        val serverPlaylistName: String,
        val uploadedTracks: Int,
        val savedTracks: Int,
    ) : MStreamSyncOutcome()

    /** The server could not be reached or rejected the operation. */
    data class Failed(
        val message: String,
    ) : MStreamSyncOutcome()
}

/** Aggregate outcome of "Sync now". */
data class MStreamBatchSyncResult(
    val playlistsSynced: Int = 0,
    val tracksUploaded: Int = 0,
    val failures: List<String> = emptyList(),
)

/** Outcome of restoring one server playlist (and downloading its missing audio). */
data class MStreamRestoreResult(
    val playlistId: String,
    val playlistName: String,
    val alreadyInLibrary: Boolean,
    val totalTracks: Int,
    val downloadedTracks: Int,
    val failedTracks: Int,
) {
    /** True when a fresh local playlist row was created. */
    val wasCreated: Boolean get() = !alreadyInLibrary
}

/** Outcome of downloading missing audio for a restored playlist. */
data class MStreamAudioDownloadResult(
    val playlistId: String,
    val downloadedTracks: Int,
    val failedTracks: Int,
    val totalTracks: Int,
)

/**
 * Transport seam for [MStreamClient].
 *
 * Implementations perform blocking HTTP; the production implementation uses
 * [java.net.HttpURLConnection], while tests inject a deterministic fake.
 */
interface MStreamHttpTransport {

    /** Executes a JSON/plain request with an optional fully-buffered body. */
    fun execute(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: ByteArray?,
    ): MStreamHttpResponse

    /** Uploads [file] as multipart form field [fieldName] and returns the response. */
    fun upload(
        url: String,
        headers: Map<String, String>,
        file: File,
        fieldName: String = "file",
    ): MStreamHttpResponse

    /** Sends a HEAD request, used to check whether a remote audio file exists. */
    fun probe(
        url: String,
        headers: Map<String, String>,
    ): MStreamHttpResponse = execute("HEAD", url, headers, null)

    /**
     * Streams a GET response into [destination].
     *
     * On a 2xx response the body is written to [destination] and the returned
     * response body is empty. On a non-2xx response [destination] is removed and
     * the error body is returned for error mapping.
     */
    fun download(
        url: String,
        headers: Map<String, String>,
        destination: File,
    ): MStreamHttpResponse

    /** Streaming download with 0f..1f progress; default keeps fakes simple. */
    fun downloadWithProgress(
        url: String,
        headers: Map<String, String>,
        destination: File,
        onProgress: (Float) -> Unit,
    ): MStreamHttpResponse = download(url, headers, destination)
}

/** Response returned by [MStreamHttpTransport]. */
data class MStreamHttpResponse(
    val statusCode: Int,
    val body: ByteArray = ByteArray(0),
    /** Response headers keyed by lowercase name (for cheap HEAD probes). */
    val headers: Map<String, String> = emptyMap(),
) {
    /** Decodes the body as UTF-8 text. */
    fun text(): String = body.toString(Charsets.UTF_8)

    /** Looks up a response header case-insensitively. */
    fun header(name: String): String? = headers[name.lowercase()]
        ?: headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
}

/** Cheap remote-file probe result for an audio path on mStream. */
data class MStreamRemoteFile(
    val exists: Boolean,
    val size: Long? = null,
)

/**
 * Remote mStream operations used by [MStreamSyncManager].
 *
 * Kept as an interface so sync/restore logic can be tested against a pure
 * in-memory fake without sockets or Android classes.
 */
interface MStreamRemote {

    /** Logs in if needed and returns the server's library list. */
    suspend fun authenticate(): MStreamSession

    /**
     * Whether the server reports that this account may upload files.
     *
     * Defaults to true for older servers/endpoints that do not expose the
     * capability flag; a false answer means uploads will be rejected with 403.
     */
    suspend fun uploadsAllowed(): Boolean = true

    /** Returns all server playlist names for the logged-in user. */
    suspend fun listPlaylists(): List<String>

    /** Loads a server playlist's ordered entries. */
    suspend fun loadPlaylist(name: String): List<MStreamPlaylistEntry>

    /** Creates or atomically overwrites a server playlist. */
    suspend fun savePlaylist(title: String, songs: List<String>)

    /** Renames a server playlist. */
    suspend fun renamePlaylist(oldName: String, newName: String)

    /** Deletes a server playlist (not used by local playlist deletion). */
    suspend fun deletePlaylist(name: String)

    /** Uploads one local audio file into [virtualDirectory]. */
    suspend fun uploadAudio(file: File, virtualDirectory: String)

    /**
     * Cheaply checks whether [filepath] exists on the server and, when the
     * server exposes it, its Content-Length. Returns null when the probe is
     * unavailable so callers can fall back to the local manifest.
     */
    suspend fun probeAudio(filepath: String): MStreamRemoteFile? = null

    /** Downloads one server audio file into [destination]. */
    suspend fun downloadAudio(filepath: String, destination: File)

    /** Downloads with 0f..1f progress; fakes default to no progress reporting. */
    suspend fun downloadAudioWithProgress(
        filepath: String,
        destination: File,
        onProgress: (Float) -> Unit,
    ) = downloadAudio(filepath, destination)
}
