package com.hurghadanav.app.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class AppDatabase private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    companion object {
        private const val DB_NAME = "hurghada_nav.db"
        private const val DB_VERSION = 2

        @Volatile
        private var instance: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase {
            return instance ?: synchronized(this) {
                instance ?: AppDatabase(context.applicationContext).also { instance = it }
            }
        }
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE speed_bumps (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                lat REAL NOT NULL,
                lon REAL NOT NULL,
                bearing REAL DEFAULT -1,
                note TEXT DEFAULT 'مطب',
                confirmed INTEGER DEFAULT 1,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_speed_bumps_created_at ON speed_bumps(created_at DESC)")

        db.execSQL(
            """
            CREATE TABLE saved_places (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                lat REAL NOT NULL,
                lon REAL NOT NULL,
                note TEXT DEFAULT '',
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE avoided_ways (
                way_id INTEGER PRIMARY KEY,
                reason TEXT DEFAULT 'تجنب',
                expires_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_speed_bumps_created_at ON speed_bumps(created_at DESC)")
        }
    }

    fun insertBump(bump: SpeedBump): Long {
        val cv = ContentValues().apply {
            put("lat", bump.lat)
            put("lon", bump.lon)
            put("bearing", bump.bearing)
            put("note", bump.note)
            put("confirmed", if (bump.confirmed) 1 else 0)
            put("created_at", bump.createdAt)
        }
        return writableDatabase.insert("speed_bumps", null, cv)
    }

    fun deleteBump(id: Long) {
        writableDatabase.delete("speed_bumps", "id=?", arrayOf(id.toString()))
    }

    fun getBumpCount(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM speed_bumps", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun getAllBumps(): List<SpeedBump> {
        val list = ArrayList<SpeedBump>()
        readableDatabase.rawQuery(
            "SELECT id, lat, lon, bearing, note, confirmed, created_at FROM speed_bumps ORDER BY created_at DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    SpeedBump(
                        id = c.getLong(0),
                        lat = c.getDouble(1),
                        lon = c.getDouble(2),
                        bearing = c.getFloat(3),
                        note = c.getString(4) ?: "مطب",
                        confirmed = c.getInt(5) == 1,
                        createdAt = c.getLong(6)
                    )
                )
            }
        }
        return list
    }

    fun insertSavedPlace(place: SavedPlace): Long {
        val cv = ContentValues().apply {
            put("name", place.name)
            put("lat", place.lat)
            put("lon", place.lon)
            put("note", place.note)
            put("created_at", place.createdAt)
        }
        return writableDatabase.insert("saved_places", null, cv)
    }

    fun deleteSavedPlace(id: Long) {
        writableDatabase.delete("saved_places", "id=?", arrayOf(id.toString()))
    }

    fun getAllSavedPlaces(): List<SavedPlace> {
        val list = ArrayList<SavedPlace>()
        readableDatabase.rawQuery(
            "SELECT id, name, lat, lon, note, created_at FROM saved_places ORDER BY created_at DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    SavedPlace(
                        id = c.getLong(0),
                        name = c.getString(1),
                        lat = c.getDouble(2),
                        lon = c.getDouble(3),
                        note = c.getString(4) ?: "",
                        createdAt = c.getLong(5)
                    )
                )
            }
        }
        return list
    }

    fun addAvoidedWay(wayId: Long, reason: String = "شارع متكسر/مقفول", days: Int = 7) {
        val expiresAt = System.currentTimeMillis() + days * 24L * 3600L * 1000L
        addAvoidedWayWithExpiry(wayId, reason, expiresAt)
    }

    fun addAvoidedWayWithExpiry(wayId: Long, reason: String, expiresAt: Long) {
        val cv = ContentValues().apply {
            put("way_id", wayId)
            put("reason", reason)
            put("expires_at", expiresAt)
        }
        writableDatabase.insertWithOnConflict("avoided_ways", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun deleteAvoidedWay(wayId: Long) {
        writableDatabase.delete("avoided_ways", "way_id=?", arrayOf(wayId.toString()))
    }

    fun getActiveAvoidedWayIds(): Set<Long> {
        val now = System.currentTimeMillis()
        writableDatabase.delete("avoided_ways", "expires_at < ?", arrayOf(now.toString()))
        val set = HashSet<Long>()
        readableDatabase.rawQuery(
            "SELECT way_id FROM avoided_ways WHERE expires_at >= ?",
            arrayOf(now.toString())
        ).use { c ->
            while (c.moveToNext()) set.add(c.getLong(0))
        }
        return set
    }

    fun getAllAvoidedWays(): List<AvoidedWay> {
        val now = System.currentTimeMillis()
        writableDatabase.delete("avoided_ways", "expires_at < ?", arrayOf(now.toString()))
        val list = ArrayList<AvoidedWay>()
        readableDatabase.rawQuery(
            "SELECT way_id, reason, expires_at FROM avoided_ways WHERE expires_at >= ? ORDER BY expires_at DESC",
            arrayOf(now.toString())
        ).use { c ->
            while (c.moveToNext()) {
                list.add(AvoidedWay(c.getLong(0), c.getString(1) ?: "", c.getLong(2)))
            }
        }
        return list
    }

    fun clearAvoidedWays() {
        writableDatabase.delete("avoided_ways", null, null)
    }
}
