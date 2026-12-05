package com.maxrave.simpmusic.utils

import com.maxrave.domain.data.model.browse.album.Track
import kotlinx.coroutines.runBlocking
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class PlaylistShuffleTest {
    @Test
    fun keepsEveryUniqueSongInALargePlaylist() {
        val tracks = List(480) { track(it.toString()) }
        val shuffled = shuffledWithoutRepeats(tracks + tracks.take(100), allowExplicit = true, random = Random(21))
        assertEquals(480, shuffled.size)
        assertEquals(tracks.map { it.videoId }.toSet(), shuffled.map { it.videoId }.toSet())
        assertNotEquals(tracks, shuffled)
    }

    @Test
    fun respectsExplicitContentSettingBeforeChoosingTheFirstTrack() {
        val clean = track("clean")
        val explicit = track("explicit").copy(isExplicit = true)
        assertEquals(listOf(clean), shuffledWithoutRepeats(listOf(explicit, clean), allowExplicit = false))
    }

    @Test
    fun readsEveryPageIncludingAfterAnEmptyPage() = runBlocking {
        val first = track("first")
        val last = track("last")
        val requested = mutableListOf<String>()
        val tracks = readPlaylistPages(listOf(first), "one") { token ->
            requested += token
            when (token) {
                "one" -> emptyList<Track>() to "two"
                "two" -> listOf(last) to null
                else -> error("Unexpected continuation")
            }
        }
        assertEquals(listOf("one", "two"), requested)
        assertEquals(listOf(first, last), tracks)
    }

    @Test
    fun refusesIncompleteAndCyclicResults() = runBlocking {
        assertNull(readPlaylistPages(listOf(track("first")), "bad") { null to null })
        assertNull(readPlaylistPages(listOf(track("first")), "cycle") { emptyList<Track>() to "cycle" })
    }

    private fun track(id: String) = Track(
        album = null,
        artists = null,
        duration = null,
        durationSeconds = null,
        isAvailable = true,
        isExplicit = false,
        likeStatus = null,
        thumbnails = null,
        title = id,
        videoId = id,
        videoType = null,
        category = null,
        feedbackTokens = null,
        resultType = null,
    )
}
