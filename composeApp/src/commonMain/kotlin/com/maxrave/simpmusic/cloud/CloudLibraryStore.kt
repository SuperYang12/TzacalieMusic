package com.maxrave.simpmusic.cloud

import androidx.room.PooledConnection
import androidx.room.Transactor.SQLiteTransactionType.DEFERRED
import androidx.room.Transactor.SQLiteTransactionType.IMMEDIATE
import androidx.room.useReaderConnection
import androidx.room.useWriterConnection
import androidx.sqlite.SQLITE_DATA_FLOAT
import androidx.sqlite.SQLITE_DATA_INTEGER
import androidx.sqlite.SQLITE_DATA_NULL
import androidx.sqlite.SQLITE_DATA_TEXT
import androidx.sqlite.SQLiteStatement
import com.maxrave.data.db.MusicDatabase
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

internal typealias CloudRows = Map<String, JsonObject>
internal typealias CloudTables = Map<String, CloudRows>

@Serializable
internal data class CloudTable(
    val key: List<String>,
    val columns: List<String>,
    val defaults: Map<String, JsonElement> = emptyMap(),
)

@Serializable
internal data class CloudState(
    val revision: String? = null,
    val tables: CloudTables = emptyMap(),
    val pending: PendingCloudExchange? = null,
)

private const val STATE_TABLE = "tzacalie_cloud_state"
private val deleteAcrossDevices = setOf("local_playlist", "playback_event", "search_history", "deleted_lyrics")

internal class CloudLibraryStore(
    private val database: MusicDatabase,
    private val definitions: Map<String, CloudTable>,
    private val device: String,
) {
    @OptIn(ExperimentalUuidApi::class)
    suspend fun read(): Pair<CloudState, CloudTables> {
        database.useWriterConnection {
            it.withTransaction(IMMEDIATE) {
                execute("CREATE TABLE IF NOT EXISTS $STATE_TABLE (device TEXT PRIMARY KEY NOT NULL, state TEXT NOT NULL)")
                for (table in listOf("local_playlist", "playback_event")) {
                    val primaryKey = if (table == "local_playlist") "id" else "eventId"
                    val ids = usePrepared("SELECT $primaryKey FROM $table WHERE syncId IS NULL") { statement ->
                        buildList { while (statement.step()) add(statement.getLong(0)) }
                    }
                    usePrepared("UPDATE $table SET syncId = ? WHERE $primaryKey = ? AND syncId IS NULL") { statement ->
                        for (id in ids) {
                            statement.bindText(1, Uuid.random().toString())
                            statement.bindLong(2, id)
                            statement.step()
                            statement.reset()
                        }
                    }
                }
            }
        }
        return database.useReaderConnection {
            it.withTransaction(DEFERRED) {
                val state = usePrepared("SELECT state FROM $STATE_TABLE WHERE device = ?") { statement ->
                    statement.bindText(1, device)
                    if (statement.step()) Json.decodeFromString<CloudState>(statement.getText(0)) else CloudState()
                }
                state to snapshot()
            }
        }
    }

    suspend fun apply(sent: CloudTables, remote: CloudState) {
        database.useWriterConnection {
            it.withTransaction(IMMEDIATE) {
                val current = snapshot()
                val nextBase = mutableMapOf<String, CloudRows>()
                for ((table, definition) in definitions) {
                    val previous = sent[table].orEmpty()
                    val now = current[table].orEmpty()
                    val incoming = remote.tables[table].orEmpty()
                    val baseline = mutableMapOf<String, JsonObject>()
                    for (key in now.keys + previous.keys + incoming.keys) {
                        val local = now[key]
                        val atSend = previous[key]
                        val fromCloud = incoming[key]
                        val synced = when {
                            local != atSend -> atSend
                            fromCloud == local -> local
                            fromCloud != null -> {
                                write(table, definition, fromCloud)
                                fromCloud
                            }
                            local != null && table in deleteAcrossDevices -> {
                                delete(table, definition, local)
                                null
                            }
                            else -> local
                        }
                        if (synced != null) baseline[key] = synced
                    }
                    nextBase[table] = baseline
                }
                writeState(CloudState(remote.revision, nextBase))
            }
        }
        database.invalidationTracker.refreshAsync()
    }

    suspend fun remember(state: CloudState, pending: PendingCloudExchange) {
        database.useWriterConnection { it.writeState(state.copy(pending = pending)) }
    }

    private suspend fun PooledConnection.writeState(state: CloudState) {
        execute(
            "INSERT OR REPLACE INTO $STATE_TABLE(device, state) VALUES (?, ?)",
            listOf(JsonPrimitive(device), JsonPrimitive(Json.encodeToString(state))),
        )
    }

    private suspend fun PooledConnection.snapshot(): CloudTables {
        val entries = childRows(
            """SELECT lp.syncId, p.songId, p.inPlaylist FROM pair_song_local_playlist p
               JOIN local_playlist lp ON lp.id = p.playlistId ORDER BY p.position, p.id""",
        ) { statement ->
            buildJsonObject {
                put("songId", statement.value(1))
                put("inPlaylist", statement.value(2))
            }
        }
        val artists = childRows(
            """SELECT event.syncId, artist.channelId FROM event_artist artist
               JOIN playback_event event ON event.eventId = artist.eventId ORDER BY artist.channelId""",
        ) { it.value(1) }
        return definitions.mapValues { (table, definition) ->
            usePrepared("SELECT ${definition.columns.joinToString { quote(it) }} FROM ${quote(table)}") { statement ->
                buildMap {
                    while (statement.step()) {
                        // A new play or playlist can arrive after this round assigned IDs.
                        // It will be sent in the next round once it has an ID.
                        if ((table == "local_playlist" || table == "playback_event") && statement.isNull(0)) continue
                        val row = buildJsonObject {
                            definition.columns.forEachIndexed { index, name -> put(name, statement.value(index)) }
                            when (table) {
                                "local_playlist" -> put("entries", JsonArray(entries[statement.getText(0)].orEmpty()))
                                "playback_event" -> put("artists", JsonArray(artists[statement.getText(0)].orEmpty()))
                            }
                        }
                        put(JsonArray(definition.key.map(row::getValue)).toString(), row)
                    }
                }
            }
        }
    }

    private suspend fun PooledConnection.childRows(
        sql: String,
        read: (SQLiteStatement) -> JsonElement,
    ): Map<String, List<JsonElement>> =
        usePrepared(sql) { statement ->
            val result = mutableMapOf<String, MutableList<JsonElement>>()
            while (statement.step()) {
                if (!statement.isNull(0)) result.getOrPut(statement.getText(0), ::mutableListOf).add(read(statement))
            }
            result
        }

    private suspend fun PooledConnection.write(table: String, definition: CloudTable, row: JsonObject) {
        val localDefaults = if (table == "playback_event") {
            definition.defaults + ("deviceId" to JsonPrimitive("mongo"))
        } else {
            definition.defaults
        }
        val values = definition.columns.associateWith(row::getValue) + localDefaults
        val mutableColumns = definition.columns - definition.key.toSet()
        val update = mutableColumns.joinToString { "${quote(it)} = excluded.${quote(it)}" }
        val conflict = if (update.isEmpty()) "DO NOTHING" else "DO UPDATE SET $update"
        val insert = values.keys.joinToString { quote(it) }
        val placeholders = values.keys.joinToString { "?" }
        val key = definition.key.joinToString { quote(it) }
        execute(
            "INSERT INTO ${quote(table)} ($insert) VALUES ($placeholders) ON CONFLICT ($key) $conflict",
            values.values.toList(),
        )
        when (table) {
            "local_playlist" -> {
                val id = localId(table, "id", row.getValue("syncId"))
                execute("DELETE FROM pair_song_local_playlist WHERE playlistId = ?", listOf(id))
                row.getValue("entries").jsonArray.forEachIndexed { position, entry ->
                    val song = entry.jsonObject
                    execute(
                        "INSERT INTO pair_song_local_playlist(playlistId, songId, position, inPlaylist) VALUES (?, ?, ?, ?)",
                        listOf(id, song.getValue("songId"), JsonPrimitive(position), song.getValue("inPlaylist")),
                    )
                }
            }
            "playback_event" -> {
                val id = localId(table, "eventId", row.getValue("syncId"))
                execute("DELETE FROM event_artist WHERE eventId = ?", listOf(id))
                for (artist in row.getValue("artists").jsonArray) {
                    execute(
                        "INSERT INTO event_artist(eventId, channelId, timestamp) VALUES (?, ?, ?)",
                        listOf(id, artist, row.getValue("timestamp")),
                    )
                }
            }
        }
    }

    private suspend fun PooledConnection.delete(table: String, definition: CloudTable, row: JsonObject) {
        val condition = definition.key.joinToString(" AND ") { "${quote(it)} = ?" }
        execute("DELETE FROM ${quote(table)} WHERE $condition", definition.key.map(row::getValue))
    }

    private suspend fun PooledConnection.localId(table: String, id: String, syncId: JsonElement): JsonPrimitive =
        usePrepared("SELECT ${quote(id)} FROM ${quote(table)} WHERE syncId = ?") { statement ->
            statement.bind(1, syncId)
            check(statement.step())
            JsonPrimitive(statement.getLong(0))
        }

    private suspend fun PooledConnection.execute(sql: String, values: List<JsonElement> = emptyList()) {
        usePrepared(sql) { statement ->
            values.forEachIndexed { index, element -> statement.bind(index + 1, element) }
            statement.step()
        }
    }
}

internal fun quote(identifier: String): String = "\"${identifier.replace("\"", "\"\"")}\""

internal fun SQLiteStatement.value(index: Int): JsonElement =
    when (getColumnType(index)) {
        SQLITE_DATA_INTEGER -> JsonPrimitive(getLong(index))
        SQLITE_DATA_FLOAT -> JsonPrimitive(getDouble(index))
        SQLITE_DATA_TEXT -> JsonPrimitive(getText(index))
        SQLITE_DATA_NULL -> JsonNull
        else -> error("Unsupported column type in MongoDB library schema")
    }

private fun SQLiteStatement.bind(index: Int, element: JsonElement) {
    val value = element.jsonPrimitive
    when {
        value == JsonNull -> bindNull(index)
        value.isString -> bindText(index, value.content)
        value.content.toLongOrNull() != null -> bindLong(index, value.content.toLong())
        else -> bindDouble(index, value.content.toDouble())
    }
}
