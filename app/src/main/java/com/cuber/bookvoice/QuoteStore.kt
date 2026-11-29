package com.cuber.bookvoice

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Одна цитата (#104): выделенный фрагмент книги. Живёт в отдельном файле
 * quotes.json, а не в записи книги, чтобы переживать её удаление. Текст
 * [text] дублируется осознанно — цитаты озвучиваются и экспортируются без
 * файла книги. [uri]/[bookTitle]/[author] — откуда цитата (для раздела
 * «Цитаты» и «Открыть в книге», когда файл на месте). [chapter]/[sentence] —
 * место начала фрагмента.
 */
data class Quote(
    val id: String,
    val uri: String,
    val bookTitle: String,
    val author: String?,
    val chapter: Int,
    val sentence: Int,
    val text: String,
    val addedAt: Long,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("uri", uri)
        put("bookTitle", bookTitle)
        author?.let { put("author", it) }
        put("chapter", chapter)
        put("sentence", sentence)
        put("text", text)
        put("addedAt", addedAt)
    }

    companion object {
        fun fromJson(o: JSONObject) = Quote(
            id = o.getString("id"),
            uri = o.getString("uri"),
            bookTitle = o.getString("bookTitle"),
            author = o.optString("author").ifBlank { null },
            chapter = o.optInt("chapter"),
            sentence = o.optInt("sentence"),
            text = o.getString("text"),
            addedAt = o.optLong("addedAt"),
        )
    }
}

/**
 * Реестр цитат: filesDir/quotes.json, кэш в памяти, атомарные записи как у
 * BookStore. Все мутации через [upsert]/[remove]; потокобезопасно.
 */
object QuoteStore {

    private class Snapshot(val file: File, val quotes: List<Quote>, val writable: Boolean = true)

    @Volatile
    private var cache: Snapshot? = null

    fun all(context: Context): List<Quote> = snapshot(context).quotes

    private fun snapshot(context: Context): Snapshot {
        val file = File(context.filesDir, "quotes.json")
        cache?.takeIf { it.file == file }?.let { return it }
        return synchronized(this) {
            cache?.takeIf { it.file == file } ?: load(context, file).also { cache = it }
        }
    }

    private fun load(context: Context, file: File): Snapshot {
        if (!file.exists()) return Snapshot(file, emptyList())
        return try {
            val array = JSONArray(file.readText())
            Snapshot(file, List(array.length()) { Quote.fromJson(array.getJSONObject(it)) })
        } catch (e: Exception) {
            Diag.log(context, "quotes", "цитаты не прочитаны: ${e.message}")
            Snapshot(file, emptyList(), writable = false)
        }
    }

    /** Цитаты книги (для «Открыть в книге» из раздела Цитаты). */
    fun byUri(context: Context, uri: String): List<Quote> =
        all(context).filter { it.uri == uri }

    @Synchronized
    fun upsert(context: Context, q: Quote): Boolean {
        val current = snapshot(context)
        return save(context, current, current.quotes.filterNot { it.id == q.id } + q)
    }

    @Synchronized
    fun remove(context: Context, id: String): Boolean {
        val current = snapshot(context)
        return save(context, current, current.quotes.filterNot { it.id == id })
    }

    /** Цитаты из резервной копии или синхронизации. null при ошибке записи. */
    @Synchronized
    fun addNew(context: Context, incoming: List<Quote>): Int? {
        if (incoming.isEmpty()) return 0
        val current = snapshot(context)
        val ids = current.quotes.mapTo(HashSet()) { it.id }
        val added = incoming.filter { ids.add(it.id) }
        return if (save(context, current, current.quotes + added)) added.size else null
    }

    private fun save(context: Context, current: Snapshot, list: List<Quote>): Boolean {
        if (!current.writable) return false
        if (list == current.quotes) return true
        return try {
            current.file.writeAtomically { out ->
                out.write("[")
                list.forEachIndexed { index, quote ->
                    if (index != 0) out.write(",")
                    out.write(quote.toJson().toString())
                }
                out.write("]")
            }
            cache = Snapshot(current.file, list)
            true
        } catch (e: Exception) {
            Diag.log(context, "quotes", "цитаты не сохранены: ${e.message}")
            false
        }
    }
}
