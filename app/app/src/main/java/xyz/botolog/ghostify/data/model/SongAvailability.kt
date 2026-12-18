package xyz.botolog.ghostify.data.model

private val UNAVAILABLE_TITLES = setOf(
    "",
    "untitled",
    "[deleted video]",
    "deleted video",
    "[private video]",
    "private video",
    "unavailable video",
    "[unavailable video]",
)

private val UNAVAILABLE_ARTISTS = setOf(
    "",
    "unknown artist",
)

/**
 * True for placeholder rows that YouTube returns for unavailable/deleted videos:
 * no real title or artist and no duration (the 0:00 "Untitled — Unknown Artist"
 * row). Such rows can never be downloaded and should not be shown anywhere.
 */
fun isUnavailableTrackMetadata(
    title: String?,
    artists: String?,
    durationMs: Long,
): Boolean {
    if (durationMs > 0L) return false
    val normalizedTitle = title?.trim()?.lowercase().orEmpty()
    val normalizedArtists = artists?.trim()?.lowercase().orEmpty()
    return normalizedTitle in UNAVAILABLE_TITLES && normalizedArtists in UNAVAILABLE_ARTISTS
}
