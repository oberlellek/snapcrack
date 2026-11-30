package io.github.oberlellek.snapcrack.messaging

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import io.github.oberlellek.snapcrack.data.SecretBox
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** The logged-in Matrix account on this device. */
data class MatrixAccount(
    val serverUrl: String,
    val userId: String,
    val deviceId: String,
) {
    /** "@anna:matrix.example.org" -> "anna" */
    val username: String get() = localpart(userId)

    companion object {
        fun localpart(userId: String) = userId.removePrefix("@").substringBefore(':')
    }
}

/** Login data of the Matrix SDK plus the key of its local database, encrypted at rest. */
@Serializable
data class StoredSession(
    val serverUrl: String,
    val userId: String,
    val deviceId: String,
    val accessToken: String,
    val refreshToken: String? = null,
    val oauthData: String? = null,
    val slidingSyncVersion: String = "NATIVE",
    /** Encrypts the SDK's SQLite stores (keys, messages) on this device. */
    val storePassphrase: String,
)

class SessionStore(context: Context, fileName: String, private val box: SecretBox) {
    private val file = File(context.filesDir, fileName)
    private val json = Json { ignoreUnknownKeys = true }

    fun exists(): Boolean = file.exists()

    /** null: nobody is logged in. Throws if a session is stored but cannot be read. */
    @Synchronized
    fun load(): StoredSession? {
        if (!file.exists()) return null
        return json.decodeFromString<StoredSession>(box.open(file.readBytes()).decodeToString())
    }

    @Synchronized
    fun save(session: StoredSession) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeBytes(box.seal(json.encodeToString(session).encodeToByteArray()))
        check(tmp.renameTo(file)) { "Could not store session" }
    }

    @Synchronized
    fun clear() {
        file.delete()
    }
}

/**
 * Which Matrix events this device has already turned into chat items, and where incoming snaps
 * came from (needed to delete them on the server after viewing).
 */
class EventIndex(context: Context, name: String) : SQLiteOpenHelper(context, name, null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE processed (event_id TEXT PRIMARY KEY, at INTEGER NOT NULL)")
        // viewed = 1: the snap was watched here and still has to be deleted (redacted) on the server.
        db.execSQL("CREATE TABLE snap_events (item_id TEXT PRIMARY KEY, room_id TEXT NOT NULL, event_id TEXT NOT NULL, viewed INTEGER NOT NULL DEFAULT 0)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun isProcessed(eventId: String): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM processed WHERE event_id = ?", arrayOf(eventId)).use { it.moveToFirst() }

    fun markProcessed(eventId: String) {
        writableDatabase.insertWithOnConflict(
            "processed", null,
            ContentValues().apply { put("event_id", eventId); put("at", System.currentTimeMillis()) },
            SQLiteDatabase.CONFLICT_IGNORE,
        )
    }

    fun rememberSnap(itemId: String, roomId: String, eventId: String) {
        writableDatabase.insertWithOnConflict(
            "snap_events", null,
            ContentValues().apply { put("item_id", itemId); put("room_id", roomId); put("event_id", eventId) },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    fun markViewed(itemId: String) {
        writableDatabase.update("snap_events", ContentValues().apply { put("viewed", 1) }, "item_id = ?", arrayOf(itemId))
    }

    /** Viewed snaps whose event is still on the server: (item id, room id, event id). */
    fun pendingRedactions(): List<Triple<String, String, String>> =
        readableDatabase.rawQuery("SELECT item_id, room_id, event_id FROM snap_events WHERE viewed = 1", null).use {
            buildList { while (it.moveToNext()) add(Triple(it.getString(0), it.getString(1), it.getString(2))) }
        }

    fun forgetRoom(roomId: String) {
        writableDatabase.delete("snap_events", "room_id = ?", arrayOf(roomId))
    }

    fun forgetSnap(itemId: String) {
        writableDatabase.delete("snap_events", "item_id = ?", arrayOf(itemId))
    }

    /** The server forgets events after the retention period; so can we. */
    fun prune(olderThan: Long) {
        writableDatabase.delete("processed", "at < ?", arrayOf(olderThan.toString()))
    }

    fun wipe() {
        writableDatabase.delete("processed", null, null)
        writableDatabase.delete("snap_events", null, null)
    }
}
