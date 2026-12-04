package com.animemusic.app

import android.content.Context
import java.io.File
import java.security.MessageDigest

class DiskImageCache(context: Context, private val maxBytes: Long = 150L * 1024L * 1024L) {

    data class CachedImage(val bytes: ByteArray, val contentType: String)

    private val dir = File(context.cacheDir, "img_cache").apply { mkdirs() }
    private val lock = Any()

    fun get(key: String): CachedImage? {
        val hash = sha256(key)
        val dataFile = File(dir, "$hash.bin")
        val metaFile = File(dir, "$hash.ct")
        synchronized(lock) {
            if (!dataFile.exists() || dataFile.length() <= 0L) return null
            return try {
                val now = System.currentTimeMillis()
                dataFile.setLastModified(now)
                val ct = if (metaFile.exists()) metaFile.readText().trim().ifEmpty { "image/jpeg" } else "image/jpeg"
                CachedImage(dataFile.readBytes(), ct)
            } catch (_: Exception) {
                null
            }
        }
    }

    fun put(key: String, bytes: ByteArray, contentType: String) {
        if (bytes.isEmpty() || bytes.size > 15 * 1024 * 1024) return
        val hash = sha256(key)
        val dataFile = File(dir, "$hash.bin")
        val metaFile = File(dir, "$hash.ct")
        synchronized(lock) {
            try {
                dataFile.writeBytes(bytes)
                metaFile.writeText(contentType.ifBlank { "image/jpeg" })
                trimIfNeededLocked()
            } catch (_: Exception) {
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            dir.listFiles()?.forEach { it.delete() }
        }
    }

    private fun trimIfNeededLocked() {
        val files = dir.listFiles()?.filter { it.name.endsWith(".bin") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return

        val sorted = files.sortedBy { it.lastModified() }
        for (f in sorted) {
            if (total <= (maxBytes * 8L) / 10L) break
            val len = f.length()
            val ctFile = File(dir, f.name.removeSuffix(".bin") + ".ct")
            if (f.delete()) {
                total -= len
            }
            ctFile.delete()
        }
    }

    private fun sha256(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
