package com.cuber.bookvoice

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Память убранного с полки (16.12.2026, просьба Сержа: «прочитал две книги серии,
 * удалил, потом хочу докачать остальные — чтобы удалённое не возвращалось само»).
 *
 * Зачем отдельный журнал. Метка удаления в [SyncStore] есть, но она решает другую
 * задачу: сказать ВТОРОМУ устройству, что книги здесь больше нет. Она ставится
 * только при включённой синхронизации и не хранит ни автора, ни серию, ни главное —
 * стёрт файл или книга осталась лежать на диске. Для докачки серии нужна именно
 * память «эту книгу он читал и убрал сам».
 *
 * Что пишется: название, автор, серия и номер, дата, и признак `filesGone` — файл
 * стёрт или остался (если остался, качать второй раз нельзя: достаточно вернуть
 * книгу на полку в менеджере файлов).
 *
 * Сколько живёт: не больше [MAX] записей и [KEEP_DAYS] дней. Журнал не должен
 * разрастаться до размера полки и вечно утверждать, что книгу читали пять лет
 * назад. Плюс человек может стереть память самому — одной строкой в настройках или
 * пунктом в меню серии.
 *
 * Честная граница: журнал начинается с этой версии. Книги, удалённые в ноябре, для
 * него не существуют, и приложение этого не скрывает — в окне докачки оно говорит
 * только про то, что помнит.
 */
object RemovedLog {

    /** Ключ в общих настройках чтения — тот же файл, что у полки. */
    private const val KEY = "removed_books_log"

    /** Потолок списка и срок жизни записи. */
    private const val MAX = 400
    private const val KEEP_DAYS = 180

    data class Entry(
        val title: String,
        val author: String?,
        val series: String?,
        val seriesNo: String?,
        val at: Long,
        val filesGone: Boolean,
    )

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences("reader", Context.MODE_PRIVATE)

    /** Разбор журнала запоминан по той же строке настроек, из которой вырос
     *  (18.12.2026, жалоба тестера «полка падает» на 5000 книгах): `readOfSeries`
     *  зовётся из меню каждой сворачиваемой серии, то есть на каждую привязанную
     *  строку заголовка, а журнал — до 400 записей. Парсить его на каждый тап —
     *  лишняя работа на главной нитке. После любой правки prefs отдаёт ДРУГОЙ
     *  объект строки, поэтому сверки по ссылке хватает: кэш сам протухает. */
    private var lastRaw: String? = null
    private var lastParsed: List<Entry> = emptyList()

    fun all(ctx: Context): List<Entry> {
        val raw = prefs(ctx).getString(KEY, null) ?: return emptyList()
        if (raw === lastRaw) return lastParsed
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<Entry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                Entry(
                    title = o.optString("t"),
                    author = o.optString("a").ifBlank { null },
                    series = o.optString("s").ifBlank { null },
                    seriesNo = o.optString("n").ifBlank { null },
                    at = o.optLong("at"),
                    filesGone = o.optBoolean("g"),
                )
            )
        }
        lastRaw = raw
        lastParsed = out
        return out
    }

    fun count(ctx: Context): Int = all(ctx).size

    /** Записать убранную книгу. Зовётся из [BookDelete] один раз на удаление — и
     *  при «убрать с полки», и при «удалить с файлом»: разница в `filesGone`. */
    fun add(ctx: Context, rec: BookRecord, filesGone: Boolean) {
        val title = rec.displayTitle
        if (title.isBlank()) return
        val entry = Entry(
            title = title,
            author = rec.author,
            series = Series.nameOf(rec, null),
            seriesNo = Series.numberOf(rec),
            at = System.currentTimeMillis(),
            filesGone = filesGone,
        )
        synchronized(this) {
            if (deferDepth > 0) {
                deferred.add(entry)
                return
            }
        }
        addEntries(ctx, listOf(entry))
    }

    /** Пачка убранного за один шаг (19.12.2026, замер на 5000 книгах): «убрать
     *  серию» из 67 книг дёргала `add` 67 раз — это 67 сериализаций всего журнала,
     *  67 перезаписей файла настроек и 67 открытий журнала, отсюда «Skipped 88
     *  frames» на пачке, где реестр ради того же шага сохранялся ОДИН раз. Внутри
     *  [batch] правки копятся и уходят одной записью prefs и одной строкой журнала. */
    private var deferDepth = 0
    private val deferred = ArrayList<Entry>()

    fun <T> batch(ctx: Context, block: () -> T): T {
        synchronized(this) { deferDepth++ }
        try {
            return block()
        } finally {
            val flush = synchronized(this) {
                deferDepth--
                if (deferDepth > 0 || deferred.isEmpty()) null
                else ArrayList(deferred).also { deferred.clear() }
            }
            if (flush != null) addEntries(ctx, flush)
        }
    }

    /** Добавить готовые записи журнала: перезапись, а не вторая строка (ту же книгу
     *  могли убрать и вернуть несколько раз, помнить надо последнее состояние),
     *  потолок [MAX] и срок [KEEP_DAYS]. */
    private fun addEntries(ctx: Context, fresh: List<Entry>) {
        if (fresh.isEmpty()) return
        val now = System.currentTimeMillis()
        // Сверка через множество, а не `fresh.any { sameBook(…) }` на каждую старую
        // запись (19.12.2026, замер на «очистить вкладку» из 2643 книг): при потолке
        // журнала в 400 записей это давало больше миллиона вызовов `sameBook`, каждый
        // с нормализацией, — и 13 секунд главной нитки на пачке, где реестр уже
        // сохранялся один раз. Здесь: одна нормализация на запись и поиск по имени.
        val byTitle = HashMap<String, MutableList<String>>(fresh.size * 2)
        for (e in fresh) {
            val t = norm(e.title)
            if (t.isEmpty()) continue
            byTitle.getOrPut(t) { ArrayList() }.add(norm(e.author))
        }
        val keep = all(ctx).filterNot { old ->
            val t = norm(old.title)
            if (t.isEmpty()) return@filterNot false
            val authors = byTitle[t] ?: return@filterNot false
            val a = norm(old.author)
            authors.any { it.isEmpty() || a.isEmpty() || it == a }
        }
        val list = (fresh + keep)
            .sortedByDescending { it.at }
            .take(MAX)
            .filter { it.at > now - KEEP_DAYS * 86_400_000L }
        writeAll(ctx, list)
        val first = fresh.first()
        Diag.log(
            ctx, "lib",
            if (fresh.size == 1) {
                "память убранного: «${first.title}» " +
                    "${if (first.filesGone) "с файлом" else "без файла"}, записей ${list.size}"
            } else {
                "память убранного: добавлено книг ${fresh.size}, например " +
                    "«${first.title}», всего записей ${list.size}"
            }
        )
    }

    /** Помнит ли журнал эту книгу (та же пара «название + автор», что у дедупа
     *  пачки — иначе «уже скачано» и «уже читал» считались бы по-разному). */
    fun contains(ctx: Context, title: String?, author: String?): Boolean {
        if (title.isNullOrBlank()) return false
        return matches(all(ctx), title, author)
    }

    /** Пары «название + автор» книг одной серии — чтобы докачка могла сказать
     *  словами, сколько именно книг он уже читал и убрал. */
    fun readOfSeries(ctx: Context, seriesName: String): Set<String> {
        val want = norm(seriesName)
        return all(ctx)
            .filter { norm(it.series ?: "") == want }
            .map { pairOf(it.title, it.author) }
            .toSet()
    }

    /** Забыть одну книгу: человек вернул её на полку (скачал заново или добавил
     *  файлом) — и утверждать, что он её уже читал и убрал, больше нельзя. */
    fun forget(ctx: Context, title: String?, author: String?) {
        if (title.isNullOrBlank()) return
        val old = all(ctx)
        val left = old.filterNot { sameBook(it.title, it.author, title, author) }
        if (left.size == old.size) return
        writeAll(ctx, left)
        Diag.log(ctx, "lib", "память убранного: «$title» снова на полке, запись снята")
    }

    /** Забыть записи одной серии (пункт в меню серии после «удалить серию»). */
    fun forgetSeries(ctx: Context, seriesName: String) {
        val want = norm(seriesName)
        val left = all(ctx).filter { norm(it.series ?: "") != want }
        writeAll(ctx, left)
    }

    fun clear(ctx: Context) {
        writeAll(ctx, emptyList())
    }

    private fun writeAll(ctx: Context, list: List<Entry>) {
        if (list.isEmpty()) {
            prefs(ctx).edit { remove(KEY) }
            return
        }
        val arr = JSONArray()
        list.forEach { o ->
            arr.put(
                JSONObject()
                    .put("t", o.title)
                    .put("a", o.author ?: "")
                    .put("s", o.series ?: "")
                    .put("n", o.seriesNo ?: "")
                    .put("at", o.at)
                    .put("g", o.filesGone)
            )
        }
        prefs(ctx).edit { putString(KEY, arr.toString()) }
    }

    private fun pairOf(title: String?, author: String?): String =
        norm(title) + "|" + norm(author)

    /** Совпадают ли две книги. Строго по паре «название + автор», но если автора
     *  нет с одной из сторон — только по названию (17.12.2026, проверка на
     *  эмуляторе): FB2 с автором в `<nickname>` разбирается без автора, книга
     *  возвращается на полку записью без автора — и прежняя пара «название + пусто»
     *  не совпадала с «название + автор», а память обязана уйти. Тот же оговорка,
     *  что и в синхронизации: «одно имя — одна книга». */
    private fun sameBook(
        titleA: String?, authorA: String?,
        titleB: String?, authorB: String?,
    ): Boolean {
        if (norm(titleA) != norm(titleB) || norm(titleA).isEmpty()) return false
        val a = norm(authorA)
        val b = norm(authorB)
        return a.isEmpty() || b.isEmpty() || a == b
    }

    /** Совпадает ли книга с одной из записей журнала. */
    private fun matches(entries: List<Entry>, title: String?, author: String?): Boolean =
        entries.any { sameBook(it.title, it.author, title, author) }

    /** Шаблон вынесен в поле (19.12.2026): `norm` зовётся по нескольку раз на пару
     *  при сверке книг, а сборка шаблона на каждый вызов — это ровно та ошибка, из-
     *  которой склейка дублей на большой полке стоила секунд. */
    private val NORM = Regex("[^\\p{L}\\p{N}]+")

    /** Та же нормализация, что у дедупа пачки: регистр, знаки, лишние пробелы. */
    private fun norm(s: String?): String =
        (s ?: "").lowercase(Locale.ROOT).replace(NORM, " ").trim()
}
