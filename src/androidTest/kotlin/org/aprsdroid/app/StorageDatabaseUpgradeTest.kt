package org.aprsdroid.app

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StorageDatabaseUpgradeTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun upgradesV1() = verifyUpgrade(1)
    @Test fun upgradesV2() = verifyUpgrade(2)
    @Test fun upgradesV3BeforeFlagsWereAdded() = verifyUpgrade(3)
    @Test fun upgradesV4() = verifyUpgrade(4)
    @Test fun upgradesV5() = verifyUpgrade(5)
    @Test fun upgradesV6WithExistingFlags() = verifyUpgrade(6)
    @Test fun repairsV6PreviouslyUpgradedFromV3() = verifyUpgrade(6, hasFlags = false)

    private fun verifyUpgrade(version: Int, hasFlags: Boolean = version >= 4) {
        val name = "migration-${UUID.randomUUID()}.db"
        try {
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
                createHistoricalSample(db, version, hasFlags)
            }
            verifyData(name, version, hasFlags)
            verifyData(name, version, hasFlags)
        } finally {
            context.deleteDatabase(name)
        }
    }

    private fun verifyData(name: String, version: Int, hasFlags: Boolean) {
        val storage = StorageDatabase(context, name)
        try {
            val db = storage.writableDatabase
            assertEquals(7, db.version)
            assertTrue(db.isWriteAheadLoggingEnabled)
            db.rawQuery("PRAGMA integrity_check", null).use {
                assertTrue(it.moveToFirst())
                assertEquals("ok", it.getString(0))
            }
            db.rawQuery("SELECT ts, lat, lon, comment, phg, rng, flags FROM stations WHERE call = 'N0TEST-7'", null).use {
                assertTrue(it.moveToFirst())
                assertEquals(200L, it.getLong(0))
                assertEquals(39900000, it.getInt(1))
                assertEquals(116400000, it.getInt(2))
                assertEquals("Field test", it.getString(3))
                assertEquals("PHG5130", it.getString(4))
                assertEquals(12.0, it.getDouble(5), 0.0)
                if (hasFlags) assertEquals(5, it.getInt(6)) else assertNull(it.getString(6))
                assertFalse(it.moveToNext())
            }
            db.rawQuery("SELECT _id, ts, lat, lon FROM positions WHERE call = 'N0TEST-7' ORDER BY ts", null).use {
                assertTrue(it.moveToNext())
                assertEquals(12L, it.getLong(0))
                assertEquals(100L, it.getLong(1))
                assertEquals(39800000, it.getInt(2))
                assertEquals(116300000, it.getInt(3))
                assertTrue(it.moveToNext())
                assertEquals(11L, it.getLong(0))
                assertEquals(200L, it.getLong(1))
                assertEquals(39900000, it.getInt(2))
                assertEquals(116400000, it.getInt(3))
                assertFalse(it.moveToNext())
            }
            storage.getMessages("N0TEST-7").use {
                assertEquals(if (version == 1) 0 else 1, it.count)
                if (it.moveToFirst()) {
                    assertEquals(21L, it.getLong(it.getColumnIndexOrThrow("_id")))
                    assertEquals(201L, it.getLong(it.getColumnIndexOrThrow("ts")))
                    assertEquals(2, it.getInt(it.getColumnIndexOrThrow("retrycnt")))
                    assertEquals("1A", it.getString(it.getColumnIndexOrThrow("msgid")))
                    assertEquals("Old outbound message", it.getString(it.getColumnIndexOrThrow("text")))
                }
            }
            storage.getStaPosts("N0TEST-7", null).use {
                assertEquals(1, it.count)
                assertTrue(it.moveToFirst())
                assertEquals(31L, it.getLong(it.getColumnIndexOrThrow("_id")))
                assertEquals("N0TEST-7>APRS:historic packet", it.getString(it.getColumnIndexOrThrow("message")))
            }
            db.rawQuery("SELECT call FROM posts WHERE _id = 32", null).use {
                assertTrue(it.moveToFirst())
                assertNull(it.getString(0))
            }
            db.rawQuery("SELECT name FROM sqlite_master WHERE type = 'index' AND name LIKE 'idx_%'", null).use {
                val names = buildSet {
                    while (it.moveToNext()) add(it.getString(0))
                }
                assertEquals(
                    setOf("idx_posts_call", "idx_posts_ts", "idx_stations_lat", "idx_stations_lon",
                        "idx_stations_ts", "idx_positions_ts", "idx_messages_call", "idx_messages_type"),
                    names,
                )
            }
        } finally {
            storage.close()
        }
    }

    private fun createHistoricalSample(db: SQLiteDatabase, version: Int, hasFlags: Boolean) {
        val postColumns = "ts LONG, type INTEGER, status TEXT, message TEXT"
        val postCall = if (version >= 6) ", call TEXT" else ""
        createTable(db, "posts", postColumns + postCall)
        db.execSQL("INSERT INTO posts (_id, ts, type, status, message) VALUES (31, 200, 0, 'rx', 'N0TEST-7>APRS:historic packet')")
        db.execSQL("INSERT INTO posts (_id, ts, type, status, message) VALUES (32, 201, 1, 'info', 'log > detail')")
        if (version >= 6) {
            db.execSQL("CREATE INDEX idx_posts_call ON posts (call)")
            db.execSQL("CREATE INDEX idx_posts_ts ON posts (ts)")
            db.execSQL("UPDATE posts SET call = 'N0TEST-7' WHERE _id = 31")
        }

        if (version >= 2) {
            val table = if (version == 2) "message" else "messages"
            createTable(db, table, "ts LONG, retrycnt INT, call TEXT, msgid TEXT, type INTEGER, text TEXT")
            db.execSQL("INSERT INTO $table VALUES (21, 201, 2, 'N0TEST-7', '1A', 2, 'Old outbound message')")
        }

        // V1 and V2 used one table for tracks and metadata. V3 split it into two tables.
        // DDL from 8dd2237^, 8dd2237, 748fcdb, fc2885d^, fc2885d and e33859f.
        val metadata = "speed INTEGER, course INTEGER, alt INTEGER, symbol TEXT, comment TEXT, origin TEXT, qrg TEXT"
        if (version <= 2) {
            createTable(db, "position", "ts LONG, call TEXT, lat INTEGER, lon INTEGER, $metadata")
            db.execSQL("INSERT INTO position (_id, ts, call, lat, lon, comment) VALUES (11, 200, 'N0TEST-7', 39900000, 116400000, 'PHG5130 RNG0012 Field test')")
            db.execSQL("INSERT INTO position (_id, ts, call, lat, lon, comment) VALUES (12, 100, 'N0TEST-7', 39800000, 116300000, 'Earlier')")
        } else {
            val flags = if (hasFlags) ", flags INTEGER" else ""
            val extra = if (version >= 5) ", phg TEXT, rng REAL" else ""
            createTable(db, "stations", "ts LONG, call TEXT UNIQUE, lat INTEGER, lon INTEGER, $metadata$flags$extra")
            createTable(db, "positions", "ts LONG, call TEXT, lat INTEGER, lon INTEGER")
            db.execSQL("INSERT INTO positions VALUES (11, 200, 'N0TEST-7', 39900000, 116400000)")
            db.execSQL("INSERT INTO positions VALUES (12, 100, 'N0TEST-7', 39800000, 116300000)")
            val comment = if (version >= 5) "Field test" else "PHG5130 RNG0012 Field test"
            db.execSQL("INSERT INTO stations (_id, ts, call, lat, lon, comment) VALUES (13, 200, 'N0TEST-7', 39900000, 116400000, ?)", arrayOf(comment))
            if (hasFlags) db.execSQL("UPDATE stations SET flags = 5")
            if (version >= 5) db.execSQL("UPDATE stations SET phg = 'PHG5130', rng = 12")
            if (version >= 4) {
                db.execSQL("CREATE INDEX idx_positions_ts ON positions (ts)")
                db.execSQL("CREATE INDEX idx_stations_ts ON stations (ts)")
                db.execSQL("CREATE INDEX idx_messages_call ON messages (call)")
                db.execSQL("CREATE INDEX idx_messages_type ON messages (type)")
            }
            if (hasFlags) {
                db.execSQL("CREATE INDEX idx_stations_lat ON stations (lat)")
                db.execSQL("CREATE INDEX idx_stations_lon ON stations (lon)")
            }
        }
        db.version = version
    }

    private fun createTable(db: SQLiteDatabase, name: String, columns: String) {
        db.execSQL("CREATE TABLE $name (_id INTEGER PRIMARY KEY AUTOINCREMENT, $columns)")
    }
}
