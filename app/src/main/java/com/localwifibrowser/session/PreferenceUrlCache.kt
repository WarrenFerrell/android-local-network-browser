package com.localwifibrowser.session

import android.content.Context
import com.localwifibrowser.discovery.UrlCache

class PreferenceUrlCache(context: Context) : UrlCache {
    private val preferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    override fun read(cacheKey: String): String? = preferences.getString(cacheKey, null)

    override fun write(cacheKey: String, url: String) {
        preferences.edit().putString(cacheKey, url).apply()
    }

    private companion object {
        const val FILE = "verified_local_urls"
    }
}
