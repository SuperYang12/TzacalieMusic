package com.maxrave.simpmusic.utils

import com.maxrave.domain.data.model.browse.album.Track
import kotlin.random.Random

internal fun shuffledWithoutRepeats(
    tracks: List<Track>,
    allowExplicit: Boolean,
    random: Random = Random.Default,
): List<Track> =
    tracks
        .filter { allowExplicit || !it.isExplicit }
        .distinctBy { it.videoId }
        .shuffled(random)

/** Returns null if the complete playlist cannot be read. An empty page may still have a continuation. */
internal suspend fun readPlaylistPages(
    firstPage: List<Track>,
    continuation: String?,
    nextPage: suspend (String) -> Pair<List<Track>?, String?>?,
): List<Track>? {
    val tracks = firstPage.toMutableList()
    val seenContinuations = mutableSetOf<String>()
    var cursor = continuation
    while (!cursor.isNullOrEmpty()) {
        if (!seenContinuations.add(cursor)) return null
        val (page, next) = nextPage(cursor) ?: return null
        tracks += page ?: return null
        cursor = next
    }
    return tracks
}
