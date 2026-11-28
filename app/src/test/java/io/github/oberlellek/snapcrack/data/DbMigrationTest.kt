package io.github.oberlellek.snapcrack.data

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Phones that already ran the first chat version must keep their chats after updating. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class DbMigrationTest {
    @Test
    fun upgradeFromVersion1KeepsItemsAndAddsReplayColumn() {
        val context = RuntimeEnvironment.getApplication()
        val file = context.getDatabasePath("migration.db").apply { parentFile?.mkdirs(); delete() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL(
                """CREATE TABLE items (id TEXT PRIMARY KEY, peer_id TEXT NOT NULL, outgoing INTEGER NOT NULL,
                kind TEXT NOT NULL, text TEXT, media_type TEXT, media_path TEXT, seconds INTEGER,
                status TEXT NOT NULL, flags TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL)""",
            )
            db.execSQL(
                "CREATE TABLE friends (user_id TEXT PRIMARY KEY, username TEXT NOT NULL, box_key BLOB NOT NULL, " +
                    "sign_key BLOB NOT NULL, verified INTEGER NOT NULL DEFAULT 0, key_changed INTEGER NOT NULL DEFAULT 0, " +
                    "active INTEGER NOT NULL DEFAULT 1, last_activity INTEGER NOT NULL DEFAULT 0)",
            )
            db.execSQL("CREATE TABLE pending_receipts (id INTEGER PRIMARY KEY AUTOINCREMENT, peer_id TEXT NOT NULL, kind TEXT NOT NULL, ref TEXT NOT NULL)")
            db.execSQL("INSERT INTO items (id, peer_id, outgoing, kind, text, status, created_at) VALUES ('a', 'p', 0, 'text', 'hi', 'read', 1)")
            db.version = 1
        }

        val upgraded = Db(context, "migration.db")
        val item = upgraded.item("a")!!
        assertEquals("hi", item.text)
        assertNull(item.viewedAt)
        upgraded.setViewed("a", 42)
        assertEquals(42L, upgraded.item("a")!!.viewedAt)
        upgraded.close()
    }
}
