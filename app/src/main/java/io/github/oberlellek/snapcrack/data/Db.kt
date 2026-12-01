package io.github.oberlellek.snapcrack.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class Friend(
    val userId: String,
    val username: String,
    val boxKey: ByteArray,
    val signKey: ByteArray,
    val verified: Boolean,
    val keyChanged: Boolean,
    val active: Boolean,
    val lastActivity: Long,
)

/** One line in a chat: a snap, a text message or an event (screenshot, saved, ...). */
data class Item(
    val id: String,
    val peerId: String,
    val outgoing: Boolean,
    val kind: String,
    val text: String? = null,
    val mediaType: String? = null,
    val mediaPath: String? = null,
    val seconds: Int? = null,
    val status: String,
    val flags: Set<String> = emptySet(),
    val createdAt: Long,
    /** When an incoming snap was first viewed (it may be replayed once for a while after that). */
    val viewedAt: Long? = null,
) {
    val isVideo: Boolean get() = mediaType?.startsWith("video/") == true

    companion object {
        const val KIND_SNAP = "snap"
        const val KIND_TEXT = "text"
        const val KIND_EVENT = "event"

        const val STATUS_SENDING = "sending"
        const val STATUS_SENT = "sent"
        const val STATUS_FAILED = "failed"
        const val STATUS_OPENED = "opened"
        const val STATUS_NEW = "new"
        /** Incoming snap that was viewed once and can still be replayed once. */
        const val STATUS_REPLAYABLE = "replayable"
        const val STATUS_UNREAD = "unread"
        const val STATUS_READ = "read"
    }
}

data class PendingReceipt(val id: Long, val peerId: String, val kind: String, val ref: String)

/**
 * Everything the app keeps, stored only on this phone. Chats are never uploaded anywhere;
 * received media is deleted after viewing unless saved to the gallery.
 */
class Db(context: Context, name: String = "snapcrack.db") : SQLiteOpenHelper(context, name, null, 2) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE friends (
                user_id TEXT PRIMARY KEY,
                username TEXT NOT NULL,
                box_key BLOB NOT NULL,
                sign_key BLOB NOT NULL,
                verified INTEGER NOT NULL DEFAULT 0,
                key_changed INTEGER NOT NULL DEFAULT 0,
                active INTEGER NOT NULL DEFAULT 1,
                last_activity INTEGER NOT NULL DEFAULT 0)""",
        )
        db.execSQL(
            """CREATE TABLE items (
                id TEXT PRIMARY KEY,
                peer_id TEXT NOT NULL,
                outgoing INTEGER NOT NULL,
                kind TEXT NOT NULL,
                text TEXT,
                media_type TEXT,
                media_path TEXT,
                seconds INTEGER,
                status TEXT NOT NULL,
                flags TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                viewed_at INTEGER)""",
        )
        db.execSQL("CREATE INDEX items_peer ON items (peer_id, created_at)")
        db.execSQL(
            """CREATE TABLE pending_receipts (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                peer_id TEXT NOT NULL,
                kind TEXT NOT NULL,
                ref TEXT NOT NULL)""",
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) db.execSQL("ALTER TABLE items ADD COLUMN viewed_at INTEGER")
    }

    // --- friends ---

    fun upsertFriend(f: Friend) {
        writableDatabase.insertWithOnConflict(
            "friends", null,
            ContentValues().apply {
                put("user_id", f.userId)
                put("username", f.username)
                put("box_key", f.boxKey)
                put("sign_key", f.signKey)
                put("verified", f.verified.int)
                put("key_changed", f.keyChanged.int)
                put("active", f.active.int)
                put("last_activity", f.lastActivity)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    fun friends(activeOnly: Boolean = true): List<Friend> =
        readableDatabase.rawQuery(
            "SELECT * FROM friends" + (if (activeOnly) " WHERE active = 1" else "") + " ORDER BY last_activity DESC, username",
            null,
        ).use { c -> c.list { it.toFriend() } }

    fun friend(userId: String): Friend? =
        readableDatabase.rawQuery("SELECT * FROM friends WHERE user_id = ?", arrayOf(userId)).use { c ->
            if (c.moveToFirst()) c.toFriend() else null
        }

    fun setFriendActive(userId: String, active: Boolean) = update("friends", "user_id", userId) { put("active", active.int) }

    fun setVerified(userId: String, verified: Boolean) = update("friends", "user_id", userId) {
        put("verified", verified.int)
        if (verified) put("key_changed", 0)
    }

    fun touch(userId: String, time: Long) {
        writableDatabase.execSQL(
            "UPDATE friends SET last_activity = MAX(last_activity, ?) WHERE user_id = ?",
            arrayOf<Any>(time, userId),
        )
    }

    // --- items ---

    /** Returns false if an item with this ID already exists (duplicate delivery). */
    fun insertItem(item: Item): Boolean =
        writableDatabase.insertWithOnConflict(
            "items", null,
            ContentValues().apply {
                put("id", item.id)
                put("peer_id", item.peerId)
                put("outgoing", item.outgoing.int)
                put("kind", item.kind)
                put("text", item.text)
                put("media_type", item.mediaType)
                put("media_path", item.mediaPath)
                item.seconds?.let { put("seconds", it) }
                put("status", item.status)
                put("flags", item.flags.joinToString(","))
                put("created_at", item.createdAt)
            },
            SQLiteDatabase.CONFLICT_IGNORE,
        ) != -1L

    fun item(id: String): Item? =
        readableDatabase.rawQuery("SELECT * FROM items WHERE id = ?", arrayOf(id)).use { c ->
            if (c.moveToFirst()) c.toItem() else null
        }

    fun items(peerId: String): List<Item> =
        readableDatabase.rawQuery("SELECT * FROM items WHERE peer_id = ? ORDER BY created_at, rowid", arrayOf(peerId))
            .use { c -> c.list { it.toItem() } }

    fun lastItem(peerId: String): Item? =
        readableDatabase.rawQuery(
            "SELECT * FROM items WHERE peer_id = ? ORDER BY created_at DESC, rowid DESC LIMIT 1",
            arrayOf(peerId),
        ).use { c -> if (c.moveToFirst()) c.toItem() else null }

    fun newSnaps(peerId: String): List<Item> =
        readableDatabase.rawQuery(
            "SELECT * FROM items WHERE peer_id = ? AND outgoing = 0 AND kind = ? AND status = ? ORDER BY created_at, rowid",
            arrayOf(peerId, Item.KIND_SNAP, Item.STATUS_NEW),
        ).use { c -> c.list { it.toItem() } }

    fun unreadCount(peerId: String? = null): Int {
        val where = "outgoing = 0 AND status IN ('${Item.STATUS_NEW}', '${Item.STATUS_UNREAD}')" +
            if (peerId != null) " AND peer_id = ?" else ""
        return readableDatabase.rawQuery("SELECT COUNT(*) FROM items WHERE $where", peerId?.let { arrayOf(it) })
            .use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    fun failedItemsUsing(path: String): Int =
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM items WHERE media_path = ? AND status IN (?, ?)",
            arrayOf(path, Item.STATUS_FAILED, Item.STATUS_SENDING),
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    fun setStatus(id: String, status: String) = update("items", "id", id) { put("status", status) }

    fun setMedia(id: String, path: String?) = update("items", "id", id) { put("media_path", path) }

    fun setViewed(id: String, time: Long) = update("items", "id", id) {
        put("status", Item.STATUS_REPLAYABLE)
        put("viewed_at", time)
    }

    /** Snaps whose replay window is over. */
    fun expiredReplays(viewedBefore: Long): List<Item> =
        readableDatabase.rawQuery(
            "SELECT * FROM items WHERE status = ? AND viewed_at < ?",
            arrayOf(Item.STATUS_REPLAYABLE, viewedBefore.toString()),
        ).use { c -> c.list { it.toItem() } }

    fun addFlag(id: String, flag: String) {
        val item = item(id) ?: return
        update("items", "id", id) { put("flags", (item.flags + flag).joinToString(",")) }
    }

    fun markTextsRead(peerId: String) {
        writableDatabase.execSQL(
            "UPDATE items SET status = ? WHERE peer_id = ? AND outgoing = 0 AND kind = ? AND status = ?",
            arrayOf(Item.STATUS_READ, peerId, Item.KIND_TEXT, Item.STATUS_UNREAD),
        )
    }

    fun deleteItems(peerId: String) {
        writableDatabase.delete("items", "peer_id = ?", arrayOf(peerId))
    }

    /** Returns true if there was such an item. */
    fun deleteItem(id: String): Boolean = writableDatabase.delete("items", "id = ?", arrayOf(id)) > 0

    fun deleteFriend(userId: String) {
        writableDatabase.delete("friends", "user_id = ?", arrayOf(userId))
    }

    fun deleteReceiptsFor(peerId: String) {
        writableDatabase.delete("pending_receipts", "peer_id = ?", arrayOf(peerId))
    }

    // --- receipts waiting to be sent ---

    fun queueReceipt(peerId: String, kind: String, ref: String) {
        writableDatabase.insert("pending_receipts", null, ContentValues().apply {
            put("peer_id", peerId)
            put("kind", kind)
            put("ref", ref)
        })
    }

    fun pendingReceipts(): List<PendingReceipt> =
        readableDatabase.rawQuery("SELECT id, peer_id, kind, ref FROM pending_receipts ORDER BY id", null).use { c ->
            c.list { PendingReceipt(it.getLong(0), it.getString(1), it.getString(2), it.getString(3)) }
        }

    fun removeReceipt(id: Long) {
        writableDatabase.delete("pending_receipts", "id = ?", arrayOf(id.toString()))
    }

    fun wipe() {
        writableDatabase.apply {
            delete("items", null, null)
            delete("friends", null, null)
            delete("pending_receipts", null, null)
        }
    }

    // --- helpers ---

    private fun update(table: String, keyColumn: String, key: String, values: ContentValues.() -> Unit) {
        writableDatabase.update(table, ContentValues().apply(values), "$keyColumn = ?", arrayOf(key))
    }

    private val Boolean.int get() = if (this) 1 else 0

    private inline fun <T> Cursor.list(map: (Cursor) -> T): List<T> {
        val out = ArrayList<T>(count)
        while (moveToNext()) out += map(this)
        return out
    }

    private fun Cursor.str(column: String): String? = getColumnIndexOrThrow(column).let { if (isNull(it)) null else getString(it) }
    private fun Cursor.int(column: String): Int? = getColumnIndexOrThrow(column).let { if (isNull(it)) null else getInt(it) }
    private fun Cursor.long(column: String): Long = getLong(getColumnIndexOrThrow(column))
    private fun Cursor.blob(column: String): ByteArray = getBlob(getColumnIndexOrThrow(column))

    private fun Cursor.toFriend() = Friend(
        userId = str("user_id")!!,
        username = str("username")!!,
        boxKey = blob("box_key"),
        signKey = blob("sign_key"),
        verified = int("verified") == 1,
        keyChanged = int("key_changed") == 1,
        active = int("active") == 1,
        lastActivity = long("last_activity"),
    )

    private fun Cursor.toItem() = Item(
        id = str("id")!!,
        peerId = str("peer_id")!!,
        outgoing = int("outgoing") == 1,
        kind = str("kind")!!,
        text = str("text"),
        mediaType = str("media_type"),
        mediaPath = str("media_path"),
        seconds = int("seconds"),
        status = str("status")!!,
        flags = str("flags").orEmpty().split(',').filter { it.isNotEmpty() }.toSet(),
        createdAt = long("created_at"),
        viewedAt = getColumnIndexOrThrow("viewed_at").let { if (isNull(it)) null else getLong(it) },
    )
}
