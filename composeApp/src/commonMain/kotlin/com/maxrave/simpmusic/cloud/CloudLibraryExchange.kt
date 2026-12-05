package com.maxrave.simpmusic.cloud

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

private const val PREFERENCES = "preferences"
private val DELETABLE = setOf("local_playlist", "playback_event", "search_history", "deleted_lyrics", PREFERENCES)

@Serializable
internal data class CloudChange(val before: JsonObject?, val after: JsonObject?)

@Serializable
internal data class ExchangeRequest(
    val device: String,
    val revision: String?,
    val changes: Map<String, Map<String, CloudChange>>,
)

@Serializable
internal data class PendingCloudExchange(val request: ExchangeRequest, val sent: CloudTables)

@Serializable
private data class ExchangeResponse(val revision: String?, val tables: CloudTables?)

internal class CloudLibraryExchange(
    private val store: CloudLibraryStore,
    private val preferences: DataStore<Preferences>,
    private val preferenceKeys: Set<String>,
    private val device: String,
) {
    private val settingsBaseline = stringPreferencesKey("tzacalie_cloud_settings_$device")

    suspend fun synchronize(client: HttpClient, baseUrl: String, token: String) {
        val (dbBaseline, rows) = store.read()
        val settings = preferences.data.first()
        val syncedPreferences = settings[settingsBaseline]?.let { Json.decodeFromString<CloudRows>(it) }.orEmpty()
        val local = rows + (PREFERENCES to capture(settings))
        val baseline = dbBaseline.tables + (PREFERENCES to syncedPreferences)
        val pending = dbBaseline.pending ?: prepareExchange(dbBaseline, local, baseline)
        val response = client.post("$baseUrl/v2/library") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(pending.request))
        }
        check(response.status.isSuccess()) { "Shared library returned HTTP ${response.status.value}" }
        val reply = Json.decodeFromString<ExchangeResponse>(response.bodyAsText())
        val remote = reply.tables ?: return
        applySettings(pending.sent.getValue(PREFERENCES), remote[PREFERENCES].orEmpty())
        store.apply(pending.sent, CloudState(reply.revision, remote - PREFERENCES))
    }

    private suspend fun prepareExchange(
        state: CloudState,
        local: CloudTables,
        baseline: CloudTables,
    ): PendingCloudExchange {
        val changes = local.mapValues { (table, current) ->
            val previous = baseline[table].orEmpty()
            val keys = if (table in DELETABLE) current.keys + previous.keys else current.keys
            keys.mapNotNull { key ->
                val before = previous[key]
                val after = current[key]
                if (before == after) null else key to CloudChange(before, after)
            }.toMap()
        }.filterValues { it.isNotEmpty() }
        val pending = PendingCloudExchange(ExchangeRequest(device, state.revision, changes), local)
        if (changes.isNotEmpty()) store.remember(state, pending)
        return pending
    }

    private suspend fun applySettings(sent: CloudRows, received: CloudRows) {
        preferences.edit { store ->
            val current = capture(store)
            val baseline = mutableMapOf<String, JsonObject>()
            for (key in current.keys + sent.keys + received.keys) {
                val local = current[key]
                val atSend = sent[key]
                val incoming = received[key]
                if (local != atSend) {
                    if (atSend != null) baseline[key] = atSend
                    continue
                }
                if (incoming != null) {
                    val name = incoming.getValue("name").jsonPrimitive.content
                    val kind = incoming.getValue("kind").jsonPrimitive.content
                    if (name !in preferenceKeys) continue
                    // A client with a different DataStore type keeps its local preference.
                    if (local != null && kind != local.getValue("kind").jsonPrimitive.content) {
                        baseline[key] = local
                        continue
                    }
                    if (local != incoming) write(store, name, kind, incoming.getValue("value"))
                    baseline[key] = incoming
                } else if (local != null) {
                    val name = local.getValue("name").jsonPrimitive.content
                    val kind = local.getValue("kind").jsonPrimitive.content
                    write(store, name, kind, null)
                }
            }
            store[settingsBaseline] = Json.encodeToString(baseline)
        }
    }

    private fun capture(settings: Preferences): CloudRows =
        settings.asMap().entries.mapNotNull { (key, value) ->
            if (key.name !in preferenceKeys) return@mapNotNull null
            val (kind, encoded) = when (value) {
                is Boolean -> "boolean" to JsonPrimitive(value)
                is Int -> "int" to JsonPrimitive(value)
                is Long -> "long" to JsonPrimitive(value)
                is Float -> "float" to JsonPrimitive(value)
                is Double -> "double" to JsonPrimitive(value)
                is String -> "text" to JsonPrimitive(value)
                is Set<*> -> "set" to JsonArray(value.filterIsInstance<String>().sorted().map(::JsonPrimitive))
                else -> return@mapNotNull null
            }
            val name = JsonPrimitive(key.name)
            JsonArray(listOf(name)).toString() to buildJsonObject {
                put("name", name)
                put("kind", JsonPrimitive(kind))
                put("value", encoded)
            }
        }.toMap()

    private fun write(preferences: MutablePreferences, name: String, kind: String, value: JsonElement?) {
        fun <T> update(key: Preferences.Key<T>, decode: (JsonElement) -> T) {
            if (value == null) preferences.remove(key) else preferences[key] = decode(value)
        }
        when (kind) {
            "boolean" -> update(booleanPreferencesKey(name)) { it.jsonPrimitive.boolean }
            "int" -> update(intPreferencesKey(name)) { it.jsonPrimitive.content.toInt() }
            "long" -> update(longPreferencesKey(name)) { it.jsonPrimitive.content.toLong() }
            "float" -> update(floatPreferencesKey(name)) { it.jsonPrimitive.content.toFloat() }
            "double" -> update(doublePreferencesKey(name)) { it.jsonPrimitive.content.toDouble() }
            "text" -> update(stringPreferencesKey(name)) { it.jsonPrimitive.content }
            "set" -> update(stringSetPreferencesKey(name)) { it.jsonArray.map { item -> item.jsonPrimitive.content }.toSet() }
        }
    }
}
