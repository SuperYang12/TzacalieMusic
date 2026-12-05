package com.maxrave.simpmusic.cloud

import androidx.room.Room
import androidx.room.execSQL
import androidx.room.useWriterConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.maxrave.data.db.Converters
import com.maxrave.data.db.MusicDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

class CloudLibraryStoreTest {
    private val play = CloudTable(
        listOf("syncId"),
        listOf("syncId", "timestamp", "videoId", "albumBrowseId", "durationSecond", "listenedSecond"),
    )

    @Test
    fun keepsLocalEditsDuringAnExchangeAndRemapsPlaybackIds() = runBlocking {
        val source = database()
        val target = database()
        try {
            source.useWriterConnection {
                it.execSQL(
                    """INSERT INTO playback_event(eventId, timestamp, videoId, durationSecond, listenedSecond, syncId)
                       VALUES (1, 123, 'source', 90, 77, 'source-event')""",
                )
                it.execSQL("INSERT INTO event_artist(eventId, channelId, timestamp) VALUES (1, 'source-artist', 123)")
            }
            target.useWriterConnection {
                it.execSQL(
                    """INSERT INTO playback_event(eventId, timestamp, videoId, durationSecond, listenedSecond, syncId)
                       VALUES (1, 100, 'target', 90, 80, 'target-event')""",
                )
            }
            val sourceStore = CloudLibraryStore(source, mapOf("playback_event" to play), "source")
            val targetStore = CloudLibraryStore(target, mapOf("playback_event" to play), "target")
            val sent = targetStore.read().second
            target.useWriterConnection {
                it.execSQL("UPDATE playback_event SET listenedSecond = 85 WHERE syncId = 'target-event'")
            }
            val combined = sent.getValue("playback_event") + sourceStore.read().second.getValue("playback_event")
            targetStore.apply(sent, CloudState("revision", mapOf("playback_event" to combined)))
            val (baseline, local) = targetStore.read()
            val after = local.getValue("playback_event")
            val targetKey = """["target-event"]"""
            val sourceKey = """["source-event"]"""
            assertEquals(2, after.size)
            assertEquals("85", after.getValue(targetKey).getValue("listenedSecond").toString())
            assertEquals("80", baseline.tables.getValue("playback_event").getValue(targetKey).getValue("listenedSecond").toString())
            assertEquals("""["source-artist"]""", after.getValue(sourceKey).getValue("artists").toString())

            val editedTarget = JsonObject(after.getValue(targetKey) + ("listenedSecond" to JsonPrimitive(87)))
            targetStore.apply(local, CloudState("next", mapOf("playback_event" to (after + (targetKey to editedTarget)))))
            target.useWriterConnection { connection ->
                connection.usePrepared("SELECT deviceId FROM playback_event WHERE syncId = 'target-event'") {
                    check(it.step())
                    assertEquals(true, it.isNull(0))
                }
            }
        } finally {
            source.close()
            target.close()
        }
    }

    private fun database(): MusicDatabase =
        Room.inMemoryDatabaseBuilder<MusicDatabase>()
            .addTypeConverter(Converters())
            .setDriver(BundledSQLiteDriver())
            .build()
}
