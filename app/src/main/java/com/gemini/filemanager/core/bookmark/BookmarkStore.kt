package com.gemini.filemanager.core.bookmark

import android.content.Context
import com.gemini.filemanager.data.model.BookmarkItem
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

class BookmarkStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    init {
        ensureDefaultsInitialized()
    }

    private fun ensureDefaultsInitialized() {
        if (prefs.getBoolean(KEY_INITIALIZED, false)) return
        val defaults = listOf(
            BookmarkItem(
                id = "default_baidu",
                title = "百度搜索",
                url = "https://www.baidu.com",
                note = "常用搜索引擎"
            ),
            BookmarkItem(
                id = "default_bing",
                title = "Bing 必应",
                url = "https://cn.bing.com",
                note = "微软必应搜索"
            ),
            BookmarkItem(
                id = "default_github",
                title = "GitHub",
                url = "https://github.com",
                note = "开源代码托管平台"
            ),
            BookmarkItem(
                id = "default_bilibili",
                title = "哔哩哔哩",
                url = "https://m.bilibili.com",
                note = "视频社区"
            )
        )
        saveBookmarks(defaults)
        prefs.edit().putBoolean(KEY_INITIALIZED, true).apply()
    }

    fun getBookmarks(): List<BookmarkItem> {
        cachedBookmarks?.let { return it }
        synchronized(cacheLock) {
            cachedBookmarks?.let { return it }
            val raw = prefs.getString(KEY_BOOKMARKS, null)
            val decoded = if (raw == null) {
                emptyList()
            } else {
                try {
                    json.decodeFromString<List<BookmarkItem>>(raw)
                } catch (_: Exception) {
                    emptyList()
                }
            }
            cachedBookmarks = decoded
            return decoded
        }
    }

    fun saveBookmarks(list: List<BookmarkItem>) {
        synchronized(cacheLock) {
            cachedBookmarks = list
            val raw = json.encodeToString(list)
            prefs.edit().putString(KEY_BOOKMARKS, raw).apply()
        }
    }

    fun addOrUpdateBookmark(
        id: String? = null,
        title: String,
        rawUrl: String,
        note: String = ""
    ): List<BookmarkItem> {
        val normalizedUrl = normalizeUrl(rawUrl)
        val cleanTitle = title.trim().ifBlank {
            extractHostTitle(normalizedUrl)
        }
        val cleanNote = note.trim()
        val current = getBookmarks().toMutableList()
        val existingIdx = if (!id.isNullOrBlank()) current.indexOfFirst { it.id == id } else -1

        if (existingIdx >= 0) {
            val old = current[existingIdx]
            current[existingIdx] = old.copy(
                title = cleanTitle,
                url = normalizedUrl,
                note = cleanNote
            )
        } else {
            val item = BookmarkItem(
                id = UUID.randomUUID().toString(),
                title = cleanTitle,
                url = normalizedUrl,
                note = cleanNote
            )
            current.add(0, item)
        }
        saveBookmarks(current)
        return current
    }

    fun deleteBookmark(id: String): List<BookmarkItem> {
        val updated = getBookmarks().filterNot { it.id == id }
        saveBookmarks(updated)
        return updated
    }

    fun findByUrl(url: String): BookmarkItem? {
        val target = normalizeUrl(url).trimEnd('/')
        return getBookmarks().firstOrNull {
            it.url.trimEnd('/').equals(target, ignoreCase = true)
        }
    }

    companion object {
        private const val PREFS_NAME = "q_bookmark_prefs"
        private const val KEY_BOOKMARKS = "bookmarks_json"
        private const val KEY_INITIALIZED = "initialized_defaults"

        private val cacheLock = Any()

        @Volatile
        private var cachedBookmarks: List<BookmarkItem>? = null

        fun normalizeUrl(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return "https://www.baidu.com"
            if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("file://", ignoreCase = true)
            ) {
                return trimmed
            }
            return "https://$trimmed"
        }

        fun extractHostTitle(url: String): String {
            return try {
                val uri = android.net.Uri.parse(normalizeUrl(url))
                uri.host?.removePrefix("www.")?.takeIf { it.isNotBlank() } ?: url
            } catch (_: Exception) {
                url
            }
        }
    }
}

