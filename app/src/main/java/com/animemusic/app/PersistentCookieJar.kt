package com.animemusic.app

import android.content.Context
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject

class PersistentCookieJar(context: Context) : CookieJar {

    private val prefs = context.getSharedPreferences("amd_cookies_v1", Context.MODE_PRIVATE)
    private val lock = Any()
    private val cookies = linkedMapOf<String, Cookie>()

    init {
        loadFromPrefs()
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        synchronized(lock) {
            val now = System.currentTimeMillis()
            for (c in cookies) {
                val key = cookieKey(c)
                if (c.expiresAt <= now && c.expiresAt != 0L) {
                    this.cookies.remove(key)
                } else {
                    this.cookies[key] = c
                }
            }
            saveToPrefs()
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val matched = mutableListOf<Cookie>()
            val toRemove = mutableListOf<String>()

            for ((key, c) in cookies) {
                if (c.expiresAt != 0L && c.expiresAt < now) {
                    toRemove.add(key)
                    continue
                }
                if (c.matches(url)) {
                    matched.add(c)
                }
            }
            if (toRemove.isNotEmpty()) {
                for (k in toRemove) cookies.remove(k)
                saveToPrefs()
            }
            return matched
        }
    }

    fun getCookieValue(name: String): String? {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            for (c in cookies.values) {
                if (c.name == name) {
                    if (c.expiresAt != 0L && c.expiresAt < now) return null
                    return c.value
                }
            }
            return null
        }
    }

    fun hasValidCookie(name: String): Boolean = !getCookieValue(name).isNullOrBlank()

    fun clearSessionCookie() {
        synchronized(lock) {
            val keys = cookies.keys.filter { it.endsWith("|amd_sid") }
            for (k in keys) cookies.remove(k)
            saveToPrefs()
        }
    }

    private fun cookieKey(c: Cookie): String = "${c.domain}|${c.path}|${c.name}"

    private fun loadFromPrefs() {
        val raw = prefs.getString("cookies", null) ?: return
        try {
            val arr = JSONArray(raw)
            val now = System.currentTimeMillis()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val expiresAt = o.optLong("expiresAt", Long.MAX_VALUE)
                if (expiresAt < now) continue
                val builder = Cookie.Builder()
                    .name(o.getString("name"))
                    .value(o.getString("value"))
                    .path(o.optString("path", "/"))
                    .expiresAt(expiresAt)
                if (o.optBoolean("hostOnly", false)) {
                    builder.hostOnlyDomain(o.getString("domain"))
                } else {
                    builder.domain(o.getString("domain"))
                }
                if (o.optBoolean("secure", false)) builder.secure()
                if (o.optBoolean("httpOnly", false)) builder.httpOnly()
                val cookie = builder.build()
                cookies[cookieKey(cookie)] = cookie
            }
        } catch (_: Exception) {
        }
    }

    private fun saveToPrefs() {
        val arr = JSONArray()
        for (c in cookies.values) {
            val o = JSONObject()
                .put("name", c.name)
                .put("value", c.value)
                .put("domain", c.domain)
                .put("path", c.path)
                .put("expiresAt", c.expiresAt)
                .put("hostOnly", c.hostOnly)
                .put("secure", c.secure)
                .put("httpOnly", c.httpOnly)
            arr.put(o)
        }
        prefs.edit().putString("cookies", arr.toString()).apply()
    }
}
