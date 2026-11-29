package com.cuber.bookvoice

import android.content.Context
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject

internal data class Bookmark(val chapter: Int, val sentence: Int, val label: String) {
    val place get() = chapter to sentence
}

internal object BookmarkStore {
    const val PREFIX = "bookmarks_"

    fun decode(array: JSONArray): List<Bookmark> = List(array.length()) { i ->
        val item = array.getJSONObject(i)
        Bookmark(item.getInt("ch"), item.getInt("s"), item.optString("t"))
    }

    fun encode(bookmarks: List<Bookmark>) = JSONArray().apply {
        bookmarks.forEach {
            put(JSONObject().put("ch", it.chapter).put("s", it.sentence).put("t", it.label))
        }
    }

    fun union(local: List<Bookmark>, incoming: List<Bookmark>): List<Bookmark> =
        (local + incoming).distinctBy { it.place }

    fun read(context: Context, uri: String): List<Bookmark> = runCatching {
        val raw = prefs(context).getString(PREFIX + uri, null) ?: return emptyList()
        decode(JSONArray(raw))
    }.getOrDefault(emptyList())

    /** Преобразование выполняется над текущими данными даже из давно открытого диалога. */
    @Synchronized
    fun update(
        context: Context, uri: String, change: (List<Bookmark>) -> List<Bookmark>,
    ): List<Bookmark> {
        val previous = read(context, uri)
        val updated = change(previous)
        if (updated != previous) {
            prefs(context).edit { putString(PREFIX + uri, encode(updated).toString()) }
        }
        return updated
    }

    @Synchronized
    fun merge(context: Context, incoming: Map<String, List<Bookmark>>) {
        if (incoming.isEmpty()) return
        prefs(context).edit {
            for ((uri, bookmarks) in incoming) {
                val previous = read(context, uri)
                val updated = union(previous, bookmarks)
                if (updated != previous) putString(PREFIX + uri, encode(updated).toString())
            }
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences("reader", Context.MODE_PRIVATE)
}
