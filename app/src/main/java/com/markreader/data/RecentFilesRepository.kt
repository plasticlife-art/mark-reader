package com.markreader.data

import android.content.ContentResolver.SCHEME_CONTENT
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

private const val DATASTORE_NAME = "markreader_recent_files"

private val Context.recentFilesDataStore: DataStore<Preferences> by preferencesDataStore(
    name = DATASTORE_NAME
)

data class RecentFile(
    val uri: String,
    val displayName: String,
    val lastOpenedMillis: Long,
    /** Recognises the same file when an app hands it over under another URI. Null if not known. */
    val contentHash: String? = null
)

class RecentFilesRepository private constructor(private val context: Context) {
    private val copies = RecentFileCopies(context)

    private object Keys {
        val RECENT_FILES = stringPreferencesKey("recent_files")
    }

    val recentFiles: Flow<List<RecentFile>> = context.recentFilesDataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { prefs -> parse(prefs[Keys.RECENT_FILES]) }

    /**
     * Records a file open, and returns the URI the file is listed under. See [recordRecentFile]
     * for when that is not [uriString].
     *
     * A file another app lent for this one reading is listed too, with a copy of [bytes] to
     * open later. Without [bytes] it is skipped, since there would be nothing to reopen.
     */
    suspend fun recordOpen(
        uriString: String,
        displayName: String,
        bytes: ByteArray? = null,
        timestamp: Long = System.currentTimeMillis()
    ): RecentFileRecord = withContext(Dispatchers.IO) {
        val skipped = RecentFileRecord(uriString)
        if (displayName.isBlank()) return@withContext skipped
        val hasLastingAccess = hasPersistedReadPermission(uriString)
        // Text shared from another app is a cache file the next share overwrites, not a document.
        val canCopy = bytes != null && uriString.startsWith("$SCHEME_CONTENT://")
        if (!hasLastingAccess && !canCopy) return@withContext skipped

        val entry = RecentFile(uriString, displayName, timestamp, bytes?.let(::sha256))
        var record = skipped
        context.recentFilesDataStore.edit { prefs ->
            val current = parse(prefs[Keys.RECENT_FILES])
            val updated = recordRecentFile(current, entry, ::hasPersistedReadPermission)
            if (hasLastingAccess) {
                copies.delete(uriString)
            } else if (updated.record.uri == uriString && bytes != null) {
                if (!copies.write(uriString, bytes)) return@edit
            }
            updated.dropped.forEach(::forget)
            prefs[Keys.RECENT_FILES] = serialize(updated.files)
            record = updated.record
        }
        record
    }

    /** The name [uriString] was listed under, for when its provider no longer answers. */
    suspend fun displayNameFor(uriString: String): String? =
        recentFiles.first().firstOrNull { it.uri == uriString }?.displayName

    suspend fun remove(uriString: String): Unit = withContext(Dispatchers.IO) {
        context.recentFilesDataStore.edit { prefs ->
            val current = parse(prefs[Keys.RECENT_FILES])
            val kept = current.filterNot { it.uri == uriString }
            if (kept.size != current.size) {
                forget(uriString)
                prefs[Keys.RECENT_FILES] = serialize(kept)
            }
        }
    }

    /** Gives up everything held to reopen a file that is no longer listed. */
    private fun forget(uriString: String) {
        releasePermission(uriString)
        copies.delete(uriString)
    }

    private fun hasPersistedReadPermission(uriString: String): Boolean {
        return context.contentResolver.persistedUriPermissions.any {
            it.isReadPermission && it.uri.toString() == uriString
        }
    }

    private fun releasePermission(uriString: String) {
        val grant = context.contentResolver.persistedUriPermissions
            .firstOrNull { it.uri.toString() == uriString } ?: return
        var flags = 0
        if (grant.isReadPermission) flags = flags or Intent.FLAG_GRANT_READ_URI_PERMISSION
        if (grant.isWritePermission) flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try {
            context.contentResolver.releasePersistableUriPermission(Uri.parse(uriString), flags)
        } catch (_: SecurityException) {
            // Grant already revoked by the provider.
        } catch (_: IllegalArgumentException) {
            // Grant no longer held.
        }
    }

    private fun parse(json: String?): List<RecentFile> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(json)
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    val uri = obj.optString("uri")
                    val name = obj.optString("name")
                    if (uri.isNotBlank() && name.isNotBlank()) {
                        val hash = obj.optString("hash").takeIf { it.isNotBlank() }
                        add(RecentFile(uri, name, obj.optLong("openedAt"), hash))
                    }
                }
            }.sortedByDescending { it.lastOpenedMillis }
        }.getOrDefault(emptyList())
    }

    private fun serialize(files: List<RecentFile>): String {
        val array = JSONArray()
        files.forEach { file ->
            array.put(
                JSONObject()
                    .put("uri", file.uri)
                    .put("name", file.displayName)
                    .put("openedAt", file.lastOpenedMillis)
                    .putOpt("hash", file.contentHash)
            )
        }
        return array.toString()
    }

    companion object {
        @Volatile
        private var instance: RecentFilesRepository? = null

        fun getInstance(context: Context): RecentFilesRepository {
            return instance ?: synchronized(this) {
                instance ?: RecentFilesRepository(context.applicationContext).also { instance = it }
            }
        }
    }
}

/** How many files the list holds. */
internal const val MAX_RECENT_FILES = 15

/**
 * Where an opened file ended up in the list: under [uri], and in place of the entry for
 * [replacedUri] if it was already there under another URI.
 */
data class RecentFileRecord(val uri: String, val replacedUri: String? = null)

internal class RecentFilesUpdate(
    val files: List<RecentFile>,
    val record: RecentFileRecord,
    /** The URIs that were listed before and are not now. */
    val dropped: List<String>
)

/**
 * [current] with [opened] at the front, capped at [MAX_RECENT_FILES].
 *
 * Another app may give the same file a new URI every time. So a file with the same name and
 * contents counts as the same one, unless both URIs have lasting access: those are two files.
 * The URI with lasting access is the one kept, or else the newer one.
 */
internal fun recordRecentFile(
    current: List<RecentFile>,
    opened: RecentFile,
    hasLastingAccess: (uri: String) -> Boolean
): RecentFilesUpdate {
    val openedLasts = hasLastingAccess(opened.uri)
    val twins = current.filter {
        it.uri != opened.uri && it.displayName == opened.displayName &&
            it.contentHash != null && it.contentHash == opened.contentHash &&
            !(openedLasts && hasLastingAccess(it.uri))
    }
    val lastingTwin = twins.firstOrNull { hasLastingAccess(it.uri) }
    val listed = lastingTwin?.copy(lastOpenedMillis = opened.lastOpenedMillis) ?: opened
    val superseded = twins.map { it.uri } + opened.uri
    val files = (listOf(listed) + current.filterNot { it.uri in superseded }).take(MAX_RECENT_FILES)
    val kept = files.map { it.uri }
    return RecentFilesUpdate(
        files = files,
        record = RecentFileRecord(
            uri = listed.uri,
            replacedUri = twins.firstOrNull()?.uri.takeIf { lastingTwin == null }
        ),
        dropped = current.map { it.uri }.filterNot { it in kept }
    )
}
