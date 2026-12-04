package com.animemusic.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class AppCacheDb(context: Context) :
    SQLiteOpenHelper(context, "amd_local_cache.db", null, 1) {

    data class CacheEntry(
        val status: Int,
        val contentType: String,
        val body: ByteArray,
        val updatedAt: Long,
        val ttlMs: Long,
    ) {
        fun isFresh(now: Long = System.currentTimeMillis()): Boolean =
            now - updatedAt <= ttlMs
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS http_cache (
                cache_key TEXT PRIMARY KEY,
                scope TEXT NOT NULL,
                content_type TEXT NOT NULL,
                status INTEGER NOT NULL,
                body BLOB NOT NULL,
                updated_at INTEGER NOT NULL,
                ttl_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_cache_scope ON http_cache(scope)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_cache_updated ON http_cache(updated_at)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS http_cache")
        onCreate(db)
    }

    fun get(key: String, allowExpired: Boolean = false): CacheEntry? {
        return try {
            val db = readableDatabase
            db.rawQuery(
                "SELECT status, content_type, body, updated_at, ttl_ms FROM http_cache WHERE cache_key = ? LIMIT 1",
                arrayOf(key)
            ).use { cursor ->
                if (!cursor.moveToFirst()) return null
                val entry = CacheEntry(
                    status = cursor.getInt(0),
                    contentType = cursor.getString(1),
                    body = cursor.getBlob(2),
                    updatedAt = cursor.getLong(3),
                    ttlMs = cursor.getLong(4),
                )
                if (!allowExpired && !entry.isFresh()) null else entry
            }
        } catch (_: Exception) {
            null
        }
    }

    fun put(
        key: String,
        scope: String,
        status: Int,
        contentType: String,
        body: ByteArray,
        ttlMs: Long,
    ) {
        try {
            val db = writableDatabase
            val cv = ContentValues().apply {
                put("cache_key", key)
                put("scope", scope)
                put("content_type", contentType)
                put("status", status)
                put("body", body)
                put("updated_at", System.currentTimeMillis())
                put("ttl_ms", ttlMs)
            }
            db.insertWithOnConflict("http_cache", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        } catch (_: Exception) {
        }
    }

    fun clearScope(scope: String) {
        try {
            writableDatabase.delete("http_cache", "scope = ?", arrayOf(scope))
        } catch (_: Exception) {
        }
    }

    fun invalidateByPrefix(prefix: String) {
        try {
            writableDatabase.delete("http_cache", "cache_key LIKE ?", arrayOf("$prefix%"))
        } catch (_: Exception) {
        }
    }

    fun clearAll() {
        try {
            writableDatabase.delete("http_cache", null, null)
        } catch (_: Exception) {
        }
    }

    fun pruneOld(maxRows: Int = 500) {
        try {
            writableDatabase.execSQL(
                """
                DELETE FROM http_cache
                WHERE cache_key NOT IN (
                    SELECT cache_key FROM http_cache ORDER BY updated_at DESC LIMIT ?
                )
                """.trimIndent(),
                arrayOf(maxRows)
            )
        } catch (_: Exception) {
        }
    }
}
