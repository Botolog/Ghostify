package xyz.botolog.ghostify.mstream

import android.net.TrafficStats
import xyz.botolog.ghostify.security.HttpPolicy
import xyz.botolog.ghostify.security.HttpsRequiredException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.util.UUID

/** URL normalisation, validation and percent-encoding helpers for mStream. */
object MStreamUrl {

    private const val HTTPS_SCHEME = "https"
    private const val HEX = "0123456789ABCDEF"

    /**
     * Trims and validates a user-supplied mStream server URL.
     *
     * Ghostify's T-171 policy forbids cleartext network traffic, so the URL must
     * be an absolute HTTPS URL with a host. User info embedded in the URL is
     * stripped (credentials belong in the credential store, never a URL). A
     * reverse-proxy path prefix is preserved.
     */
    fun normalizeBaseUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            throw MStreamException(MStreamErrorKind.INVALID_URL, "Enter your mStream server URL.")
        }
        val withoutUserInfo = HttpPolicy.stripUserInfo(trimmed)
        val checked = try {
            HttpPolicy.requireHttps(withoutUserInfo)
        } catch (e: HttpsRequiredException) {
            throw MStreamException(
                MStreamErrorKind.INSECURE_URL,
                "mStream server URL must use HTTPS.",
            )
        }
        val normalized = checked.trimEnd('/')
        val uri = try {
            URI(normalized)
        } catch (e: Exception) {
            throw MStreamException(MStreamErrorKind.INVALID_URL, "That mStream server URL is not valid.")
        }
        if (!uri.scheme.equals(HTTPS_SCHEME, ignoreCase = true) || uri.host.isNullOrBlank()) {
            throw MStreamException(MStreamErrorKind.INVALID_URL, "That mStream server URL is not valid.")
        }
        if (uri.rawQuery != null || uri.rawFragment != null) {
            throw MStreamException(
                MStreamErrorKind.INVALID_URL,
                "Enter the mStream server address without a query string or fragment.",
            )
        }
        return normalized
    }

    /** Percent-encodes one path segment using RFC 3986 unreserved characters. */
    fun encodeSegment(raw: String): String {
        val bytes = raw.toByteArray(Charsets.UTF_8)
        val out = StringBuilder(bytes.size + 8)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            val ch = value.toChar()
            val unreserved = value < 128 && (
                ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                    ch == '-' || ch == '.' || ch == '_' || ch == '~'
                )
            if (unreserved) {
                out.append(ch)
            } else {
                out.append('%')
                out.append(HEX[value ushr 4])
                out.append(HEX[value and 0x0F])
            }
        }
        return out.toString()
    }

    /** Encodes a virtual path segment-by-segment, preserving '/'. */
    fun encodePath(path: String): String =
        path.split('/')
            .filter { it.isNotEmpty() }
            .joinToString("/") { encodeSegment(it) }

    /** Value for mStream's \`data-location\` upload header. */
    fun encodePathForHeader(path: String): String = "/" + encodePath(path)

    /** Encodes a single query parameter value (spaces as %20, never '+'). */
    fun encodeQueryValue(value: String): String = encodeSegment(value)

    /** Kept for callers that need form encoding (not used in URL paths). */
    @Suppress("unused")
    fun formEncode(value: String): String = URLEncoder.encode(value, "UTF-8")
}

/**
 * Blocking, JDK-only [MStreamRemote] client for mStream's v1 API.
 *
 * Auth uses the login JWT in the \`x-access-token\` header. The JWT lives only in
 * memory and is never logged or persisted. All request/response bodies stay
 * internal; errors are [MStreamException]s with user-safe messages.
 */
class MStreamClient(
    baseUrl: String,
    private val username: String,
    private val credential: String,
    private val transport: MStreamHttpTransport = UrlConnectionMStreamTransport(),
) : MStreamRemote {

    private val baseUrl: String = MStreamUrl.normalizeBaseUrl(baseUrl)

    private val authMutex = Mutex()
    @Volatile
    private var jwt: String? = null
    @Volatile
    private var session: MStreamSession? = null

    override suspend fun authenticate(): MStreamSession = withContext(Dispatchers.IO) {
        authMutex.withLock {
            session?.let { return@withLock it }
            val payload = SimpleJson.stringify(
                linkedMapOf(
                    "username" to username,
                    "password" to credential,
                ),
            ).toByteArray(Charsets.UTF_8)
            Timber.i("MStreamClient.authenticate: POST %s", LOGIN_PATH)
            val response = perform {
                transport.execute(
                    method = "POST",
                    url = apiUrl(LOGIN_PATH),
                    headers = mapOf(
                        "Content-Type" to "application/json",
                        "Accept" to "application/json",
                    ),
                    body = payload,
                )
            }
            Timber.i("MStreamClient.authenticate: HTTP %d", response.statusCode)
            if (response.statusCode !in 200..299) throw mapHttpError(response)
            val parsed = parseJson(response)
            val map = parsed as? Map<*, *>
                ?: throw MStreamException(MStreamErrorKind.MALFORMED_RESPONSE, "mStream returned an unexpected login response.")
            val newJwt = (map["token"] as? String)?.takeIf { it.isNotBlank() }
                ?: throw MStreamException(MStreamErrorKind.MALFORMED_RESPONSE, "mStream did not return a login token.")
            val vpaths = (map["vpaths"] as? List<*>)
                .orEmpty()
                .mapNotNull { it as? String }
                .filter { it.isNotBlank() }
            jwt = newJwt
            val info = MStreamSession(vpaths = vpaths)
            session = info
            Timber.i("MStreamClient.authenticate: OK vpaths=%d", vpaths.size)
            info
        }
    }

    override suspend fun uploadsAllowed(): Boolean = withContext(Dispatchers.IO) {
        val response = try {
            authorizedExecute("GET", PING_PATH, null)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Older servers may not expose ping/server-info; don't block login.
            return@withContext true
        }
        if (response.statusCode !in 200..299) return@withContext true
        val parsed = runCatching { SimpleJson.parse(response.text()) }.getOrNull() as? Map<*, *>
            ?: return@withContext true
        val user = parsed["user"] as? Map<*, *>
        val raw = when {
            user != null && user.containsKey("noUpload") -> user["noUpload"]
            else -> parsed["noUpload"]
        }
        when (raw) {
            is Boolean -> !raw
            is Number -> raw.toInt() == 0
            is String -> !raw.equals("true", ignoreCase = true) && raw != "1"
            else -> true
        }
    }

    override suspend fun listPlaylists(): List<String> = withContext(Dispatchers.IO) {
        val response = authorizedExecute("GET", PLAYLIST_GETALL_PATH, null)
        ensureSuccess(response, "Could not load playlists from mStream.")
        val parsed = parseJson(response)
        val list = parsed as? List<*>
            ?: throw MStreamException(MStreamErrorKind.MALFORMED_RESPONSE, "mStream returned an unexpected playlist list.")
        list.mapNotNull { item ->
            when (item) {
                is String -> item.takeIf { it.isNotBlank() }
                is Map<*, *> -> (item["name"] ?: item["title"])?.toString()?.takeIf { it.isNotBlank() }
                else -> null
            }
        }
    }

    override suspend fun loadPlaylist(name: String): List<MStreamPlaylistEntry> = withContext(Dispatchers.IO) {
        val body = SimpleJson.stringify(mapOf("playlistname" to name)).toByteArray(Charsets.UTF_8)
        val response = authorizedExecute("POST", PLAYLIST_LOAD_PATH, body)
        ensureSuccess(response, "Could not load playlist '$name' from mStream.")
        val parsed = parseJson(response)
        val rawEntries = when (parsed) {
            is List<*> -> parsed
            is Map<*, *> -> (parsed["songs"] ?: parsed["playlist"] ?: parsed["tracks"]) as? List<*>
                ?: throw MStreamException(MStreamErrorKind.MALFORMED_RESPONSE, "mStream returned an unexpected playlist payload.")
            else -> throw MStreamException(MStreamErrorKind.MALFORMED_RESPONSE, "mStream returned an unexpected playlist payload.")
        }
        rawEntries.mapNotNull { raw ->
            val map = raw as? Map<*, *> ?: return@mapNotNull null
            parsePlaylistEntry(map)
        }
    }

    override suspend fun savePlaylist(title: String, songs: List<String>) = withContext(Dispatchers.IO) {
        val body = SimpleJson.stringify(
            linkedMapOf(
                "title" to title,
                "songs" to songs,
            ),
        ).toByteArray(Charsets.UTF_8)
        val response = authorizedExecute("POST", PLAYLIST_SAVE_PATH, body)
        ensureSuccess(response, "Could not save playlist to mStream.")
    }

    override suspend fun renamePlaylist(oldName: String, newName: String) = withContext(Dispatchers.IO) {
        val body = SimpleJson.stringify(
            linkedMapOf(
                "oldName" to oldName,
                "newName" to newName,
            ),
        ).toByteArray(Charsets.UTF_8)
        val response = authorizedExecute("POST", PLAYLIST_RENAME_PATH, body)
        ensureSuccess(response, "Could not rename playlist on mStream.")
    }

    override suspend fun deletePlaylist(name: String) = withContext(Dispatchers.IO) {
        val body = SimpleJson.stringify(mapOf("playlistname" to name)).toByteArray(Charsets.UTF_8)
        val response = authorizedExecute("POST", PLAYLIST_DELETE_PATH, body)
        ensureSuccess(response, "Could not delete playlist on mStream.")
    }

    override suspend fun uploadAudio(file: File, virtualDirectory: String) {
        withContext(Dispatchers.IO) { uploadAudioBlocking(file, virtualDirectory) }
    }

    private suspend fun uploadAudioBlocking(file: File, virtualDirectory: String) {
        if (!file.isFile) {
            throw MStreamException(MStreamErrorKind.UPLOAD_FAILED, "Local audio file is missing.")
        }
        var attempt = 0
        while (true) {
            ensureAuthenticated()
            val headers = mapOf(
                "Accept" to "application/json",
                "x-access-token" to (jwt ?: throw notAuthenticated()),
                "data-location" to MStreamUrl.encodePathForHeader(virtualDirectory),
            )
            val response = perform {
                transport.upload(
                    url = apiUrl(FILE_UPLOAD_PATH),
                    headers = headers,
                    file = file,
                    fieldName = "file",
                )
            }
            if (response.statusCode == 401 && attempt == 0) {
                invalidateSession()
                attempt++
                continue
            }
            if (response.statusCode !in 200..299) {
                val errorText = extractErrorText(response)
                if (response.statusCode == 403 &&
                    errorText?.contains("uploading disabled", ignoreCase = true) == true
                ) {
                    throw MStreamException(
                        MStreamErrorKind.UPLOAD_FAILED,
                        "mStream rejected the upload: Uploading Disabled. In the mStream admin, " +
                            "enable \"Allow Upload\" for this account and make sure uploads are " +
                            "enabled on the server (noUpload is false and admin is not locked).",
                        403,
                    )
                }
                throw mapHttpError(response).let { error ->
                    if (error.kind == MStreamErrorKind.UNAUTHORIZED) error
                    else MStreamException(
                        MStreamErrorKind.UPLOAD_FAILED,
                        "mStream rejected the upload: ${error.message}",
                        error.statusCode,
                    )
                }
            }
            return
        }
    }

    override suspend fun probeAudio(filepath: String): MStreamRemoteFile? {
        if (filepath.isBlank()) return null
        return withContext(Dispatchers.IO) {
            var attempt = 0
            while (true) {
                ensureAuthenticated()
                val headers = mapOf(
                    "Accept" to "*/*",
                    "x-access-token" to (jwt ?: throw notAuthenticated()),
                )
                val response = perform {
                    transport.probe(
                        url = apiUrl("/media/${MStreamUrl.encodePath(filepath)}"),
                        headers = headers,
                    )
                }
                if (response.statusCode == 401 && attempt == 0) {
                    invalidateSession()
                    attempt++
                    continue
                }
                return@withContext when (response.statusCode) {
                    in 200..299 -> MStreamRemoteFile(
                        exists = true,
                        size = response.header("content-length")?.trim()?.toLongOrNull(),
                    )
                    404, 410 -> MStreamRemoteFile(exists = false)
                    // HEAD unsupported or an unexpected server response: let the
                    // caller fall back to its local manifest instead of reuploading.
                    else -> null
                }
            }
            @Suppress("UNREACHABLE_CODE")
            null
        }
    }

    override suspend fun downloadAudio(filepath: String, destination: File) {
        withContext(Dispatchers.IO) { downloadAudioBlocking(filepath, destination, null) }
    }

    override suspend fun downloadAudioWithProgress(
        filepath: String,
        destination: File,
        onProgress: (Float) -> Unit,
    ) {
        withContext(Dispatchers.IO) { downloadAudioBlocking(filepath, destination, onProgress) }
    }

    private suspend fun downloadAudioBlocking(
        filepath: String,
        destination: File,
        onProgress: ((Float) -> Unit)?,
    ) {
        if (filepath.isBlank()) {
            throw MStreamException(MStreamErrorKind.DOWNLOAD_FAILED, "Server track has no file path.")
        }
        var attempt = 0
        while (true) {
            ensureAuthenticated()
            val headers = mapOf(
                "Accept" to "*/*",
                "x-access-token" to (jwt ?: throw notAuthenticated()),
            )
            val url = apiUrl("/media/${MStreamUrl.encodePath(filepath)}")
            val response = perform {
                if (onProgress == null) {
                    transport.download(url, headers, destination)
                } else {
                    transport.downloadWithProgress(url, headers, destination, onProgress)
                }
            }
            if (response.statusCode == 401 && attempt == 0) {
                invalidateSession()
                destination.delete()
                attempt++
                continue
            }
            if (response.statusCode !in 200..299) {
                destination.delete()
                throw mapHttpError(response).let { error ->
                    if (error.kind == MStreamErrorKind.UNAUTHORIZED) error
                    else MStreamException(
                        MStreamErrorKind.DOWNLOAD_FAILED,
                        "Could not download track from mStream: ${error.message}",
                        error.statusCode,
                    )
                }
            }
            if (!destination.isFile || destination.length() <= 0L) {
                destination.delete()
                throw MStreamException(
                    MStreamErrorKind.DOWNLOAD_FAILED,
                    "mStream returned an empty audio file.",
                )
            }
            return
        }
    }

    private suspend fun authorizedExecute(
        method: String,
        path: String,
        body: ByteArray?,
    ): MStreamHttpResponse {
        var attempt = 0
        while (true) {
            ensureAuthenticated()
            val headers = LinkedHashMap<String, String>()
            headers["Accept"] = "application/json"
            if (body != null) headers["Content-Type"] = "application/json"
            headers["x-access-token"] = jwt ?: throw notAuthenticated()
            Timber.i("MStreamClient.authorizedExecute: %s %s", method, path)
            val response = perform {
                transport.execute(method, apiUrl(path), headers, body)
            }
            Timber.i("MStreamClient.authorizedExecute: %s %s -> HTTP %d", method, path, response.statusCode)
            if (response.statusCode == 401 && attempt == 0) {
                invalidateSession()
                attempt++
                continue
            }
            return response
        }
    }

    private suspend fun ensureAuthenticated() {
        if (jwt == null || session == null) authenticate()
    }

    private fun invalidateSession() {
        jwt = null
        session = null
    }

    private fun notAuthenticated(): MStreamException =
        MStreamException(MStreamErrorKind.UNAUTHORIZED, "Not logged in to mStream.")

    private fun apiUrl(path: String): String = baseUrl + path

    private fun <T> perform(block: () -> T): T = try {
        block()
    } catch (e: MStreamException) {
        throw e
    } catch (e: IOException) {
        Timber.w(e, "MStreamClient: network request failed")
        throw MStreamException(
            MStreamErrorKind.NETWORK,
            "Could not reach the mStream server. Check the URL and your connection.",
        )
    } catch (e: SecurityException) {
        Timber.w(e, "MStreamClient: network security failure")
        throw MStreamException(MStreamErrorKind.NETWORK, "Could not connect securely to the mStream server.")
    } catch (e: Exception) {
        Timber.w(e, "MStreamClient: request failed")
        throw MStreamException(MStreamErrorKind.NETWORK, "mStream request failed: ${e.message ?: "network error"}")
    }

    private fun parseJson(response: MStreamHttpResponse): Any? = try {
        SimpleJson.parse(response.text())
    } catch (e: Exception) {
        throw MStreamException(MStreamErrorKind.MALFORMED_RESPONSE, "mStream returned an invalid response.")
    }

    private fun ensureSuccess(response: MStreamHttpResponse, fallback: String) {
        if (response.statusCode in 200..299) return
        val mapped = mapHttpError(response)
        throw MStreamException(mapped.kind, "${fallback} ${mapped.message}", mapped.statusCode)
    }

    private fun mapHttpError(response: MStreamHttpResponse): MStreamException {
        val serverText = extractErrorText(response)
        return when (response.statusCode) {
            401 -> MStreamException(
                MStreamErrorKind.UNAUTHORIZED,
                "Login failed. Check your mStream username and password.",
                401,
            )
            403 -> MStreamException(
                MStreamErrorKind.UNAUTHORIZED,
                serverText ?: "mStream denied permission for this account.",
                403,
            )
            404 -> MStreamException(
                MStreamErrorKind.NOT_FOUND,
                serverText ?: "mStream could not find that item.",
                404,
            )
            else -> MStreamException(
                MStreamErrorKind.SERVER,
                serverText ?: "mStream returned HTTP ${response.statusCode}.",
                response.statusCode,
            )
        }
    }

    private fun extractErrorText(response: MStreamHttpResponse): String? {
        val raw = response.text().trim()
        if (raw.isEmpty()) return null
        val parsed = runCatching { SimpleJson.parse(raw) }.getOrNull()
        val message = when (parsed) {
            is Map<*, *> -> (parsed["error"] ?: parsed["message"])?.toString()
            is String -> parsed
            else -> null
        } ?: raw.takeIf { !it.startsWith("<") }
        return message
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.take(200)
    }

    private fun parsePlaylistEntry(raw: Map<*, *>): MStreamPlaylistEntry? {
        val filepath = (raw["filepath"] ?: raw["path"] ?: raw["file"] ?: raw["url"])
            ?.toString()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        val id = raw["id"]?.toString()?.takeIf { it.isNotBlank() && it != "null" }
        val metadata = when (val meta = raw["metadata"]) {
            is Map<*, *> -> meta
            else -> emptyMap<Any?, Any?>()
        }
        val fileStem = filepath.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.', filepath.substringAfterLast('/'))
        val (fallbackArtists, fallbackTitle) = splitLegacyName(fileStem)
        val title = firstMetaString(metadata, "title", "name")
            ?: raw["title"]?.toString()?.takeIf { it.isNotBlank() }
            ?: fallbackTitle
        val artists = firstMetaString(metadata, "artist", "artists", "albumartist", "album_artist")
            ?: raw["artist"]?.toString()?.takeIf { it.isNotBlank() }
            ?: fallbackArtists
        val album = firstMetaString(metadata, "album")
            ?: raw["album"]?.toString()?.takeIf { it.isNotBlank() }
        val durationMs = parseDurationMs(metadata["durationMs"] ?: metadata["duration_ms"])
            ?: parseDurationMs(metadata["duration"])
            ?: 0
        val bitrate = parseBitrate(metadata["bitrate"] ?: metadata["bitRate"])
        return MStreamPlaylistEntry(
            id = id,
            filepath = filepath,
            title = title,
            artists = artists,
            album = album,
            durationMs = durationMs,
            bitrate = bitrate,
        )
    }

    private fun firstMetaString(meta: Map<*, *>, vararg keys: String): String? {
        for (key in keys) {
            val value = meta[key] ?: meta.entries.firstOrNull { it.key.toString().equals(key, ignoreCase = true) }?.value
            val text = when (value) {
                is List<*> -> value.mapNotNull { it?.toString()?.takeIf { part -> part.isNotBlank() } }.joinToString(", ")
                null -> null
                else -> value.toString()
            }?.trim()
            if (!text.isNullOrEmpty()) return text
        }
        return null
    }

    private fun splitLegacyName(stem: String): Pair<String, String> {
        val cleaned = stem.trim().ifEmpty { "Unknown Track" }
        val separator = cleaned.indexOf(" - ")
        return if (separator > 0 && separator + 3 < cleaned.length) {
            cleaned.substring(0, separator).trim() to cleaned.substring(separator + 3).trim()
        } else {
            "Unknown Artist" to cleaned
        }
    }

    private fun parseDurationMs(value: Any?): Int? {
        return when (value) {
            is Number -> {
                val raw = value.toDouble()
                if (raw <= 0.0) 0 else (raw * 1000.0).toInt()
            }
            is String -> {
                val trimmed = value.trim()
                if (trimmed.isEmpty()) return null
                val colonParts = trimmed.split(':')
                if (colonParts.size in 2..3 && colonParts.all { it.trim().toLongOrNull() != null }) {
                    val numbers = colonParts.map { it.trim().toLong() }
                    val seconds = when (numbers.size) {
                        2 -> numbers[0] * 60 + numbers[1]
                        else -> numbers[0] * 3600 + numbers[1] * 60 + numbers[2]
                    }
                    (seconds * 1000L).toInt()
                } else {
                    trimmed.toDoubleOrNull()?.let { (it * 1000.0).toInt() }
                }
            }
            else -> null
        }
    }

    private fun parseBitrate(value: Any?): Int? {
        val text = value?.toString()?.trim()?.lowercase()?.removeSuffix("kbps")?.trim() ?: return null
        return text.toIntOrNull() ?: text.toDoubleOrNull()?.toInt()
    }

    private companion object {
        const val LOGIN_PATH = "/api/v1/auth/login"
        const val PING_PATH = "/api/v1/ping"
        const val PLAYLIST_GETALL_PATH = "/api/v1/playlist/getall"
        const val PLAYLIST_LOAD_PATH = "/api/v1/playlist/load"
        const val PLAYLIST_SAVE_PATH = "/api/v1/playlist/save"
        const val PLAYLIST_RENAME_PATH = "/api/v1/playlist/rename"
        const val PLAYLIST_DELETE_PATH = "/api/v1/playlist/delete"
        const val FILE_UPLOAD_PATH = "/api/v1/file-explorer/upload"
    }
}

/** Production [MStreamHttpTransport] backed by [HttpURLConnection]. */
class UrlConnectionMStreamTransport : MStreamHttpTransport {

    override fun execute(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: ByteArray?,
    ): MStreamHttpResponse = withTrafficTag {
        val connection = (URL(url).openConnection() as HttpURLConnection)
        try {
            Timber.i("MStreamTransport.execute: connecting %s %s", method, url)
            connection.requestMethod = method
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            for ((key, value) in headers) connection.setRequestProperty(key, value)
            if (body != null) {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            Timber.i("MStreamTransport.execute: body sent, reading response")
            return readResponse(connection)
        } finally {
            connection.disconnect()
        }
    }

    override fun upload(
        url: String,
        headers: Map<String, String>,
        file: File,
        fieldName: String,
    ): MStreamHttpResponse = withTrafficTag {
        val boundary = "----GhostifyMStream${UUID.randomUUID().toString().replace("-", "")}"
        val connection = (URL(url).openConnection() as HttpURLConnection)
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = UPLOAD_READ_TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            for ((key, value) in headers) {
                if (!key.equals("Content-Type", ignoreCase = true)) {
                    connection.setRequestProperty(key, value)
                }
            }
            connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            connection.doOutput = true
            connection.setChunkedStreamingMode(UPLOAD_CHUNK_SIZE)

            val safeName = file.name
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
            connection.outputStream.buffered().use { out ->
                val prefix = "--$boundary\r\n" +
                    "Content-Disposition: form-data; name=\"$fieldName\"; filename=\"$safeName\"\r\n" +
                    "Content-Type: ${contentTypeFor(file)}\r\n\r\n"
                out.write(prefix.toByteArray(Charsets.UTF_8))
                file.inputStream().use { input ->
                    val buffer = ByteArray(UPLOAD_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                    }
                }
                out.write("\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8))
                out.flush()
            }
            return readResponse(connection)
        } finally {
            connection.disconnect()
        }
    }

    override fun download(
        url: String,
        headers: Map<String, String>,
        destination: File,
    ): MStreamHttpResponse = downloadWithProgress(url, headers, destination) { }

    override fun downloadWithProgress(
        url: String,
        headers: Map<String, String>,
        destination: File,
        onProgress: (Float) -> Unit,
    ): MStreamHttpResponse = withTrafficTag {
        val connection = (URL(url).openConnection() as HttpURLConnection)
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = DOWNLOAD_READ_TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            for ((key, value) in headers) connection.setRequestProperty(key, value)
            val status = connection.responseCode
            if (status !in 200..299) {
                destination.delete()
                return MStreamHttpResponse(status, readAll(connection.errorStream))
            }
            destination.parentFile?.mkdirs()
            val total = connection.contentLengthLong
            var written = 0L
            try {
                connection.inputStream.use { input ->
                    destination.outputStream().use { output ->
                        val buffer = ByteArray(DOWNLOAD_BUFFER_SIZE)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            written += read
                            if (total > 0L) {
                                onProgress((written.toFloat() / total).coerceIn(0f, 1f))
                            }
                        }
                    }
                }
                if (total > 0L) onProgress(1f)
            } catch (e: IOException) {
                destination.delete()
                throw e
            }
            return MStreamHttpResponse(status)
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Tags sockets created by HttpURLConnection so StrictMode's
     * UntaggedSocketViolation does not flag every mStream request.
     */
    private inline fun <T> withTrafficTag(block: () -> T): T {
        try {
            TrafficStats.setThreadStatsTag(TRAFFIC_TAG)
        } catch (_: Throwable) {
        }
        try {
            return block()
        } finally {
            try {
                TrafficStats.clearThreadStatsTag()
            } catch (_: Throwable) {
            }
        }
    }

    private fun readResponse(connection: HttpURLConnection): MStreamHttpResponse {
        val status = connection.responseCode
        val headers = buildMap {
            connection.headerFields.forEach { (key, values) ->
                if (!key.isNullOrBlank() && values != null) {
                    put(key.lowercase(), values.joinToString(", "))
                }
            }
        }
        if (connection.requestMethod.equals("HEAD", ignoreCase = true)) {
            return MStreamHttpResponse(status, headers = headers)
        }
        val stream = if (status in 200..299) connection.inputStream else connection.errorStream
        return MStreamHttpResponse(status, readAll(stream), headers)
    }

    private fun readAll(stream: java.io.InputStream?): ByteArray {
        if (stream == null) return ByteArray(0)
        return stream.use { it.readBytes() }
    }

    private fun contentTypeFor(file: File): String {
        val lower = file.name.lowercase()
        return when {
            lower.endsWith(".json") -> "application/json"
            lower.endsWith(".ghostify") -> "application/octet-stream"
            lower.endsWith(".flac") -> "audio/flac"
            lower.endsWith(".wav") -> "audio/wav"
            lower.endsWith(".ogg") || lower.endsWith(".opus") -> "audio/ogg"
            lower.endsWith(".m4a") || lower.endsWith(".aac") -> "audio/mp4"
            else -> "audio/mpeg"
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 15_000
        const val READ_TIMEOUT_MS = 30_000
        const val UPLOAD_READ_TIMEOUT_MS = 120_000
        const val DOWNLOAD_READ_TIMEOUT_MS = 120_000
        const val UPLOAD_CHUNK_SIZE = 64 * 1024
        const val UPLOAD_BUFFER_SIZE = 16 * 1024
        const val DOWNLOAD_BUFFER_SIZE = 32 * 1024
        const val TRAFFIC_TAG = 0x4D535452
    }
}
