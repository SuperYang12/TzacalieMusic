package com.maxrave.simpmusic.cloud

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.room.Transactor.SQLiteTransactionType.DEFERRED
import androidx.room.useReaderConnection
import androidx.sqlite.SQLITE_DATA_FLOAT
import androidx.sqlite.SQLITE_DATA_INTEGER
import androidx.sqlite.SQLITE_DATA_NULL
import androidx.sqlite.SQLITE_DATA_TEXT
import androidx.sqlite.SQLiteStatement
import com.maxrave.data.db.MusicDatabase
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.BuildKonfig
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import okio.ByteString.Companion.encodeUtf8
import org.jetbrains.compose.resources.ExperimentalResourceApi
import simpmusic.composeapp.generated.resources.Res

@Serializable
private data class BackupSchema(
    val tables: Map<String, List<String>>,
    val settings: Set<String>,
)

internal expect fun mongoBackupDeviceId(): String

internal object MongoLibraryBackup {
    val enabled: Boolean
        get() = BuildKonfig.mongoSyncUrl.isNotBlank()

    @OptIn(ExperimentalResourceApi::class)
    suspend fun run(
        database: MusicDatabase,
        preferences: DataStore<Preferences>,
    ) = withContext(Dispatchers.IO) {
        val client = HttpClient(CIO) {
            followRedirects = false
            install(HttpTimeout) {
                connectTimeoutMillis = 10_000
                requestTimeoutMillis = 90_000
            }
        }
        try {
            var uploadedDigest: String? = null
            var schema: BackupSchema? = null
            var uploadUrl: String? = null
            while (true) {
                try {
                    val activeSchema = schema ?: Json.decodeFromString<BackupSchema>(
                        Res.readBytes("files/mongo_sync_schema.json").decodeToString(),
                    ).also { schema = it }
                    val endpoint = uploadUrl ?: "${BuildKonfig.mongoSyncUrl.trimEnd('/')}/v1/library/${mongoBackupDeviceId()}"
                        .also { uploadUrl = it }
                    val body = snapshot(database, preferences.data.first(), activeSchema)
                    val digest = body.encodeUtf8().sha256().hex()
                    if (digest != uploadedDigest) {
                        val response = client.put(endpoint) {
                            bearerAuth(BuildKonfig.mongoSyncToken)
                            contentType(ContentType.Application.Json)
                            setBody(body)
                        }
                        if (response.status == HttpStatusCode.NoContent) {
                            uploadedDigest = digest
                        } else {
                            Logger.w("MongoLibraryBackup", "Upload returned HTTP ${response.status.value}")
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Logger.w("MongoLibraryBackup", "Upload will retry (${error::class.simpleName})")
                }
                delay(60_000)
            }
        } finally {
            client.close()
        }
    }

    private suspend fun snapshot(database: MusicDatabase, settings: Preferences, schema: BackupSchema): String {
        val tables = database.useReaderConnection { connection ->
            connection.withTransaction(DEFERRED) {
                buildJsonObject {
                    for ((table, columns) in schema.tables) {
                        val projection = columns.joinToString(", ") { quote(it) }
                        val rows = usePrepared("SELECT $projection FROM ${quote(table)} ORDER BY $projection") { statement ->
                            buildList {
                                while (statement.step()) {
                                    add(buildJsonObject {
                                        columns.forEachIndexed { index, name -> put(name, statement.value(index)) }
                                    })
                                }
                            }
                        }
                        put(table, JsonArray(rows))
                    }
                }
            }
        }
        return buildJsonObject {
            put("tables", tables)
            put("settings", buildJsonObject {
                settings.asMap().entries.sortedBy { it.key.name }.forEach { (key, value) ->
                    if (key.name in schema.settings) preferenceValue(value)?.let { put(key.name, it) }
                }
            })
        }.toString()
    }

    private fun quote(identifier: String): String = "\"${identifier.replace("\"", "\"\"")}\""

    private fun SQLiteStatement.value(index: Int): JsonElement =
        when (getColumnType(index)) {
            SQLITE_DATA_INTEGER -> JsonPrimitive(getLong(index))
            SQLITE_DATA_FLOAT -> JsonPrimitive(getDouble(index))
            SQLITE_DATA_TEXT -> JsonPrimitive(getText(index))
            SQLITE_DATA_NULL -> JsonNull
            else -> error("Unsupported column type in MongoDB backup schema")
        }

    private fun preferenceValue(value: Any): JsonElement? =
        when (value) {
            is Boolean -> JsonPrimitive(value)
            is Number -> JsonPrimitive(value)
            is String -> JsonPrimitive(value)
            is Set<*> -> JsonArray(value.filterIsInstance<String>().sorted().map(::JsonPrimitive))
            else -> null
        }
}
