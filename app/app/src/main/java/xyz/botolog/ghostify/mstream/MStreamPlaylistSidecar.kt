package xyz.botolog.ghostify.mstream

import xyz.botolog.ghostify.data.db.entity.PlaylistEntity
import xyz.botolog.ghostify.data.db.entity.SongEntity

/**
 * Opaque metadata file stored next to a playlist's audio on mStream.
 *
 * mStream itself only stores playlist entries (file paths), so title/artist
 * edits, lyrics and playlist presentation details would otherwise be lost on a
 * restore. This sidecar carries them back without being an audio file mStream
 * can play or scan into the library.
 */
internal data class MStreamSidecarPlaylist(
    val name: String? = null,
    val owner: String? = null,
    val origin: String? = null,
    val sourceId: String? = null,
    val coverUrl: String? = null,
    val sortOrder: Int = 0,
    val sortField: String = PlaylistEntity.SORT_FIELD_PLAYLIST_ORDER,
    val sortDescending: Boolean = false,
    val createdAt: Long? = null,
    val lastSyncedAt: Long? = null,
)

internal data class MStreamTrackFingerprint(
    val fileSize: Long,
    val sha256: String,
    val fileModifiedAt: Long? = null,
)

internal data class MStreamSidecarSong(
    val filepath: String,
    val spotifyId: String? = null,
    val title: String? = null,
    val artists: String? = null,
    val album: String? = null,
    val durationMs: Int? = null,
    val coverUrl: String? = null,
    val lyrics: String? = null,
    val lyricsSource: String? = null,
    val lyricsEdited: Boolean? = null,
    val metadataEdited: Boolean? = null,
    val ytId: String? = null,
    val ytUrl: String? = null,
    val ytName: String? = null,
    val ytChannel: String? = null,
    val bitrate: Int? = null,
    val addedAt: Long? = null,
    val fileSize: Long? = null,
    val sha256: String? = null,
    val fileModifiedAt: Long? = null,
) {
    internal fun toFingerprint(): MStreamTrackFingerprint? {
        val size = fileSize ?: return null
        val hash = sha256?.takeIf { it.isNotBlank() } ?: return null
        return MStreamTrackFingerprint(size, hash, fileModifiedAt)
    }
}

internal data class MStreamSidecar(
    val playlist: MStreamSidecarPlaylist,
    val songs: Map<String, MStreamSidecarSong>,
)

internal object MStreamPlaylistSidecar {

    /** File name written inside each playlist folder; not an audio extension. */
    const val FILE_NAME = "ghostify-playlist.ghostify"

    private const val SCHEMA = 3

    fun encode(
        playlist: PlaylistEntity,
        songs: List<SongEntity>,
        pathOverrides: Map<String, String> = emptyMap(),
        fingerprints: Map<String, MStreamTrackFingerprint> = emptyMap(),
    ): String {
        val songRows = songs.mapNotNull { song ->
            val path = pathOverrides[song.id] ?: song.mstreamFilepath
            if (path.isNullOrBlank()) return@mapNotNull null
            val fingerprint = fingerprints[song.id]
            linkedMapOf<String, Any?>(
                "filepath" to path,
                "spotifyId" to song.spotifyId,
                "title" to song.title,
                "artists" to song.artists,
                "album" to song.album,
                "durationMs" to song.durationMs,
                "coverUrl" to song.coverUrl,
                "lyrics" to song.lyrics,
                "lyricsSource" to song.lyricsSource,
                "lyricsEdited" to song.lyricsEdited,
                "metadataEdited" to song.metadataEdited,
                "ytId" to song.ytId,
                "ytUrl" to song.ytUrl,
                "ytName" to song.ytName,
                "ytChannel" to song.ytChannel,
                "bitrate" to song.bitrate,
                "addedAt" to song.addedAt,
                "fileSize" to fingerprint?.fileSize,
                "sha256" to fingerprint?.sha256,
                "fileModifiedAt" to fingerprint?.fileModifiedAt,
            )
        }
        return SimpleJson.stringify(
            linkedMapOf<String, Any?>(
                "schema" to SCHEMA,
                "generator" to "Ghostify",
                "playlist" to linkedMapOf<String, Any?>(
                    "name" to playlist.name,
                    "owner" to playlist.owner,
                    "origin" to playlist.origin.name,
                    "sourceId" to playlist.spotifyId,
                    "coverUrl" to playlist.coverUrl,
                    "sortOrder" to playlist.sortOrder,
                    "sortField" to playlist.sortField,
                    "sortDescending" to playlist.sortDescending,
                    "createdAt" to playlist.createdAt,
                    "lastSyncedAt" to playlist.lastSyncedAt,
                ),
                "songs" to songRows,
            ),
        )
    }

    fun decode(raw: String): MStreamSidecar? {
        val root = runCatching { SimpleJson.parse(raw) }.getOrNull() as? Map<*, *>
            ?: return null
        val schema = (root["schema"] as? Number)?.toInt() ?: 0
        if (schema <= 0) return null
        val playlist = (root["playlist"] as? Map<*, *>).orEmptyMap()
        val songs = (root["songs"] as? List<*>)
            .orEmpty()
            .mapNotNull { item -> (item as? Map<*, *>)?.let(::decodeSong) }
            .associateBy { it.filepath }
        return MStreamSidecar(
            playlist = MStreamSidecarPlaylist(
                name = playlist.text("name"),
                owner = playlist.text("owner"),
                origin = playlist.text("origin"),
                sourceId = playlist.text("sourceId"),
                coverUrl = playlist.text("coverUrl"),
                sortOrder = playlist.number("sortOrder")?.toInt() ?: 0,
                sortField = playlist.text("sortField")
                    ?: PlaylistEntity.SORT_FIELD_PLAYLIST_ORDER,
                sortDescending = playlist.boolean("sortDescending") ?: false,
                createdAt = playlist.number("createdAt")?.toLong(),
                lastSyncedAt = playlist.number("lastSyncedAt")?.toLong(),
            ),
            songs = songs,
        )
    }

    private fun decodeSong(map: Map<*, *>): MStreamSidecarSong? {
        val filepath = map.text("filepath") ?: return null
        return MStreamSidecarSong(
            filepath = filepath,
            spotifyId = map.text("spotifyId"),
            title = map.text("title"),
            artists = map.text("artists"),
            album = map.text("album"),
            durationMs = map.number("durationMs")?.toInt(),
            coverUrl = map.text("coverUrl"),
            lyrics = map.text("lyrics"),
            lyricsSource = map.text("lyricsSource"),
            lyricsEdited = map.boolean("lyricsEdited"),
            metadataEdited = map.boolean("metadataEdited"),
            ytId = map.text("ytId"),
            ytUrl = map.text("ytUrl"),
            ytName = map.text("ytName"),
            ytChannel = map.text("ytChannel"),
            bitrate = map.number("bitrate")?.toInt(),
            addedAt = map.number("addedAt")?.toLong(),
            fileSize = map.number("fileSize")?.toLong(),
            sha256 = map.text("sha256"),
            fileModifiedAt = map.number("fileModifiedAt")?.toLong(),
        )
    }

    private fun Map<*, *>.text(key: String): String? =
        this[key]?.toString()?.takeIf { it.isNotBlank() }

    private fun Map<*, *>.number(key: String): Number? =
        this[key] as? Number ?: this[key]?.toString()?.toDoubleOrNull()

    private fun Map<*, *>.boolean(key: String): Boolean? = when (val value = this[key]) {
        is Boolean -> value
        is Number -> value.toInt() != 0
        is String -> value.equals("true", ignoreCase = true) || value == "1"
        else -> null
    }

    private fun Map<*, *>?.orEmptyMap(): Map<*, *> = this ?: emptyMap<Any?, Any?>()
}
