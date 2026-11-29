package com.cuber.bookvoice

import android.content.Context
import android.provider.OpenableColumns
import androidx.core.net.toUri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Запись библиотеки: одна книга. [uri] — content-uri (SAF), по нему же
 * хранится позиция чтения и статус. [name] — имя файла, [title]/[author] —
 * разобранные из FB2/EPUB, если доступны. [annotation] — текст из
 * <description><annotation> (FB2), если он есть; null = файл ради аннотации
 * ещё не читался, "" (пустая строка) = читался, аннотации в файле нет.
 * [sourceUrl] — прямая ссылка скачивания из каталога (для доскачивания, #100).
 * [voiceEngine]/[voice]/[voiceSpeed] — свой голос книги (#102): пишутся только
 * когда для книги включено «Запомнить для этой книги»; null = своего нет.
 */
data class BookRecord(
    val uri: String,
    val name: String,
    val title: String? = null,
    val author: String? = null,
    val annotation: String? = null,
    val sourceUrl: String? = null,
    val voiceEngine: String? = null,
    val voice: String? = null,
    val voiceSpeed: Float? = null,
    val addedAt: Long,
    val lastOpenedAt: Long = 0L,
    val status: Int = BookRecord.STATUS_NEW,
    val chapter: Int = 0,
    val sentence: Int = 0,
    // Сколько прочитано в процентах — по месту среди предложений книги, той же
    // «линейкой», что слайдер читалки (msg1380). Считает и сохраняет MainActivity
    // при открытии/паузе — библиотека только читает готовое значение и озвучивает
    // его, не открывая файл.
    val readPct: Int = 0,
    // «Избранное» (msg2555): пользовательская пометка, НЕ статус — книга может
    // стоять в любой статусной вкладке и одновременно в «Избранном». Вкладка
    // «Избранное» фильтрует по этому флагу; ставится/снимается из меню книги.
    val favorite: Boolean = false,
    // Ручное «название для полки» (msg2559): задаёт владелец в «Переименовать».
    // Показывается вместо [title]/[name] (см. [displayTitle]); файл и его имя
    // на диске не трогаются. null = своё название не задано.
    val customTitle: String? = null,
    // msg6042: серия книги и номер в ней (из fb2). null = «ещё не проверяли»,
    // "" = «проверено, серии нет» — та же разница, что у [annotation].
    val series: String? = null,
    val seriesNo: String? = null,
) {
    // Своё название важнее метаданных из файла (title), те — важнее имени
    // файла. У ручного названия приоритет и оно не перезаписывается при чтении
    // файла: пишется в отдельное поле, title живёт своей жизнью.
    // 09.10.2026: название из метаданных берём, только если оно похоже на название
    // (см. [usableTitle]). У книги Сержа «Звонок для родителя» в title лежало
    // «(=^..^=)» — полка показывала ЭТО, а годное имя файла пряталось за ним.
    val displayTitle: String
        get() = customTitle?.takeIf { it.isNotBlank() }
            ?: title?.takeIf { usableTitle(it) }
            ?: fileTitle

    /** Имя файла без расширения — запасное название строки полки: «.pdf» в
     *  названии книги не нужно (скринридер читает его как отдельное слово). */
    val fileTitle: String
        get() = name.substringBeforeLast('.', name).trim().ifBlank { name }

    companion object {
        const val STATUS_NEW = 0
        const val STATUS_READING = 1
        const val STATUS_FINISHED = 2

        /** Похоже ли название из метаданных файла на настоящее название. Требуем
         *  минимум три буквы и половину знаков буквами или цифрами: служебные
         *  строки сканов и PDF («(=^..^=)», «untitled», «Microsoft Word — 1»)
         *  названиями не считаем — лучше имя файла, чем мусор. Те же правила, что
         *  в `PdfParser.looksLikeTitle` (09.10.2026). */
        fun usableTitle(t: String?): Boolean {
            if (t.isNullOrBlank()) return false
            if (t.count { it.isLetter() } < 3) return false
            return t.count { it.isLetterOrDigit() } * 2 >= t.length
        }

        fun fromJson(o: JSONObject) = BookRecord(
            uri = o.getString("uri"),
            name = o.getString("name"),
            title = o.optString("title").ifBlank { null },
            author = o.optString("author").ifBlank { null },
            annotation = if (o.has("annotation")) o.optString("annotation") else null,
            sourceUrl = o.optString("sourceUrl").ifBlank { null },
            voiceEngine = o.optString("voiceEngine").ifBlank { null },
            voice = o.optString("voice").ifBlank { null },
            voiceSpeed = if (o.has("voiceSpeed"))
                o.optDouble("voiceSpeed", 0.0).toFloat().takeIf { it > 0f } else null,
            addedAt = o.optLong("addedAt"),
            lastOpenedAt = o.optLong("lastOpenedAt"),
            status = o.optInt("status", STATUS_NEW),
            chapter = o.optInt("chapter"),
            sentence = o.optInt("sentence"),
            readPct = o.optInt("readPct"),
            favorite = o.optBoolean("favorite"),
            customTitle = o.optString("customTitle").ifBlank { null },
            // Пустая строка здесь значима («проверено, серии нет») — в отличие от
            // названия, её не схлопываем в null (как annotation).
            series = if (o.has("series")) o.optString("series") else null,
            seriesNo = o.optString("seriesNo").ifBlank { null },
        )
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("uri", uri)
        put("name", name)
        title?.let { put("title", it) }
        author?.let { put("author", it) }
        annotation?.let { put("annotation", it) }
        sourceUrl?.let { put("sourceUrl", it) }
        voiceEngine?.let { put("voiceEngine", it) }
        voice?.let { put("voice", it) }
        voiceSpeed?.let { put("voiceSpeed", it) }
        put("addedAt", addedAt)
        put("lastOpenedAt", lastOpenedAt)
        put("status", status)
        put("chapter", chapter)
        put("sentence", sentence)
        put("readPct", readPct)
        put("favorite", favorite)
        customTitle?.let { put("customTitle", it) }
        series?.let { put("series", it) }
        seriesNo?.let { put("seriesNo", it) }
    }
}

/**
 * Реестр книг. Хранится в filesDir/library.json, держит кэш в памяти.
 * Все мутации — через [upsert]/[remove]; потокобезопасно через @Synchronized.
 */
object BookStore {

    private class Snapshot(val file: File, val books: List<BookRecord>, val writable: Boolean = true) {
        val byUri = books.associateBy { it.uri }
    }

    @Volatile
    private var cache: Snapshot? = null

    private val titleWhitespace = Regex("\\s+")
    private val copySuffix = Regex("\\s*\\(\\d+\\)(?=\\.[^.]+$)")

    fun all(context: Context): List<BookRecord> = snapshot(context).books

    private fun snapshot(context: Context): Snapshot {
        val path = file(context)
        cache?.takeIf { it.file == path }?.let { return it }
        return synchronized(this) {
            cache?.takeIf { it.file == path } ?: load(context, path).also { cache = it }
        }
    }

    private fun load(context: Context, f: File): Snapshot {
        if (!f.exists()) return Snapshot(f, emptyList())
        val loaded = try {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).map { BookRecord.fromJson(arr.getJSONObject(it)) }
        } catch (e: Exception) {
            Diag.log(context, "lib", "реестр книг не прочитан: ${e.message}")
            return Snapshot(f, emptyList(), writable = false)
        }
        // 09.10.2026: чиним мусорные названия из метаданных, оставшиеся от старых
        // версий. Записи реестра живут своей жизнью: новый разбор такой мусор уже
        // не берёт, но у Сержа в title у «Звонка для родителя» лежало «(=^..^=)» и
        // полка показывала его вместо названия. Чистим при чтении, файл
        // переписываем один раз, в журнал пишем что и сколько.
        var healed = 0
        var sample: String? = null
        val list = loaded.map { r ->
            if (r.title != null && !BookRecord.usableTitle(r.title)) {
                healed++
                if (sample == null) sample = r.title
                r.copy(title = null)
            } else {
                r
            }
        }
        if (healed > 0) {
            Diag.log(
                "lib",
                "мусорных названий из метаданных убрано: $healed " +
                    "(например «${sample.orEmpty().take(40)}») — на полке будет имя файла",
            )
            writeRegistry(context, f, list)
        }
        return Snapshot(f, list)
    }

    fun byUri(context: Context, uri: String): BookRecord? =
        snapshot(context).byUri[uri]

    /** Последние открывавшиеся книги (долгое нажатие «Продолжить»): с записью
     *  времени чтения, кроме [excludeUri] (её открывает обычный тап кнопки), по
     *  убыванию [BookRecord.lastOpenedAt], не больше [limit]. Служат быстрым
     *  доступом к другим читаемым книгам, не прячась в списке полки. */
    fun recent(context: Context, excludeUri: String?, limit: Int): List<BookRecord> =
        all(context)
            .filter { it.lastOpenedAt > 0L && it.uri != excludeUri }
            .sortedByDescending { it.lastOpenedAt }
            .take(limit)

    /** Жив ли файл книги по uri. file:// — путь существует на диске; content:// —
     *  документ доступен (query DISPLAY_NAME что-то вернул). Запись в реестре
     *  может пережить свой файл: msg3202 — удалили одну из сдвоенных копий,
     *  файл стёрся, вторая запись осталась, но книгу открыть нельзя. Кнопка
     *  «Открыть книгу…» и авто-старт должны на такую запись не вести. */
    fun openable(context: Context, uri: String): Boolean {
        val u = uri.toUri()
        return try {
            if (u.scheme == "file") {
                val p = u.path
                // 14.10.2026: без «Доступа ко всем файлам» про внешний файл
                // сказать нечего — File.exists() на разных версиях Android
                // отвечает то «нет», то «да» (журнал Сержа на Android 17: файл
                // «есть», а чтение падает). Молчание трактуем в пользу книги:
                // иначе полка предлагала бы УБРАТЬ запись живого файла — так
                // теряются место чтения, закладки и цитаты. Правду скажет
                // читалка: [MainActivity.openBook] отвечает «нет доступа» и
                // предлагает его включить.
                if (p != null && externalPath(p) && !AllFiles.granted(context)) return true
                p != null && File(p).exists()
            } else {
                // 07.11.2026 (журнал тестера, Samsung SM-S931B): спросить у
                // провайдера имя документа МАЛО. Часть проводников на такой запрос
                // отвечает пусто или отказом, хотя файл исправно отдаёт. Полка
                // тогда говорила «файла нет» про живую книгу: в журнале
                // «нажата запись без файла», а через минуту та же ссылка
                // открывалась в читалке, и fileGone (он смотрит ПОТОК)
                // пропавшей её не считал. Отсюда и жалоба «библиотека не видит
                // книгу». Поэтому пустой или упавший запрос — повод проверить сам
                // поток: книга жива, если провайдер открыл его.
                val byName = runCatching {
                    context.contentResolver.query(
                        u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
                    )?.use { it.moveToFirst() }
                }.getOrNull() ?: false
                if (byName) {
                    true
                } else {
                    try {
                        context.contentResolver.openInputStream(u)?.close()
                        true
                    } catch (_: java.io.FileNotFoundException) {
                        // Честный ответ «документа нет» — как в fileGone.
                        false
                    } catch (_: SecurityException) {
                        // 07.11.2026: доступа к адресу больше нет. Файл может лежать
                        // на месте, но по этой ссылке его не открыть (жалоба Сержа:
                        // «нажимаю книгу — файла нет на месте», а книга в папке).
                        // Настоящее лечение — переписать адрес сканом (deadTwins),
                        // он ищет файл в папке книг заново и место чтения сохраняет.
                        false
                    } catch (e: Exception) {
                        // 23.11.2026: та же цепочка, что в fileGone: провайдер прячет
                        // «файла нет» внутри IllegalArgumentException. Не открываем
                        // то, чего нет; настоящую неизвестность трактуем в пользу
                        // книги, как и раньше.
                        var t: Throwable? = e
                        var chain = ""
                        while (t != null) {
                            chain += " " + t.javaClass.name + ": " + t.message
                            t = t.cause
                        }
                        !(chain.contains("FileNotFoundException") || chain.contains("Missing file"))
                    }
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    /** msg3206: книга, в которую ведёт кнопка «Открыть книгу…» (полка и каталог).
     *  Сначала [keyUri] — последняя открывавшаяся, пока её файл жив. Файл стёрли
     *  (удалили сдвоенную копию, msg3202) — самая свежая из остальных
     *  открывавшихся книг, чей файл ещё жив. Ни одной открывавшейся с живым
     *  файлом не осталось — null: кнопка остаётся видимой, но неактивной, с
     *  текстом «Нет открытых книг» (не исчезает). */
    fun continueTarget(context: Context, keyUri: String?): BookRecord? {
        keyUri?.let { u ->
            if (openable(context, u)) {
                return byUri(context, u) ?: BookRecord(
                    uri = u,
                    name = fileName(context, u),
                    addedAt = 0L,
                )
            }
        }
        // Открывавшиеся по убыванию свежести; первая с живым файлом. Проверка
        // файла у content:// — query к провайдеру, не дешёвая: firstOrNull
        // останавливается, как только нашлась живая, не гоняя по всей полке.
        return all(context)
            .asSequence()
            .filter { it.lastOpenedAt > 0L && it.uri != keyUri }
            .sortedByDescending { it.lastOpenedAt }
            .firstOrNull { openable(context, it.uri) }
    }

    /** Имя файла по uri для записи без реестра (keyUri жив, записи уже нет):
     *  у content:// это DISPLAY_NAME, у file:// — последний сегмент пути. */
    private fun fileName(context: Context, uri: String): String {
        val u = uri.toUri()
        val fromResolver = if (u.scheme == "content") {
            try {
                context.contentResolver.query(
                    u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
                )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
        return fromResolver ?: u.lastPathSegment ?: uri
    }

    /** Файла нет. Пропал ли он НАВЕРНЯЯ или просто «не видно»:
     *  23.11.2026 (разбор журнала Сержа, жалоба «удалил пачку файлов
     *  сторонним менеджером — записи на полке висят, скан их не убирает,
     *  приходится давить по одной»). Прежнее правило требовало, чтобы
     *  РОДИТЕЛЬСКАЯ ПАПКА файла осталась. Пачка же ложится в папку
     *  «Автор\Серия», и менеджер, убирая её целиком, стирает и папку:
     *  «папки нет» раньше считалось отключённым диском, запись оставалась
     *  навечно. Теперь вверх по пути ищем первый существующий предок:
     *  нашёлся — папки были, их удалили, запись мертва; не нашёлся вовсе —
     *  это правда отключённый том, не трогаем. Сменные карты (не
     *  «emulated») при отсутствии themselves тоже НЕ решаем: их корень —
     *  граница суждения (тома монтируются целиком, их отсутствие — не
     *  удаление книг). */
    private fun folderDeleted(path: String): Boolean {
        var d = File(path).parentFile
        while (d != null && !d.isDirectory) {
            val name = d.name
            val parent = d.parentFile
            // /storage/AAAA-1111/... без самого AAAA-1111 — карта не
            // примонтирована, не «удалена папка».
            if (parent != null && parent.name == "storage" &&
                parent.parentFile?.path == "/" && name != "emulated"
            ) return false
            d = parent ?: return false
        }
        return d?.isDirectory == true
    }

    /** Файла за записью больше нет — запись мёртвая (28.09.2026).
     *
     *  Отличаем «файла нет» от «проверить нечем»:
     *   — у file:// файла нет, но родительский каталог на месте — значит, книгу
     *     убрали или перенесли (это и есть мёртвая запись); если и каталога нет,
     *     том мог отключиться, и запись не трогаем;
     *   — у content:// верим только честному ответу провайдера «документа нет»
     *     (FileNotFoundException — так отвечает и проводник Mixplorer, проверено
     *     28.09.2026). Прочие ошибки и пустой поток считаем «не знаем»: облачная
     *     папка бывает недоступна минуту, а запись хранит место чтения. */
    fun fileGone(context: Context, uri: String): Boolean {
        val u = uri.toUri()
        return when (u.scheme) {
            "file" -> {
                val path = u.path ?: return false
                // 30.09.2026, найдено по журналу Сержа: без «Доступа ко всем файлам»
                // Android прячет от приложения чужие файлы, и File.exists() честно
                // отвечает «нет» про файл, который лежит на месте. В журнале это
                // выглядело так: «записей без файлов 27 из 47», хотя 42 из 44 путей
                // были на диске. Пока доступа нет, внешние пути НЕ считаем
                // пропавшими: иначе полка молча теряла бы записи с местом чтения,
                // закладками и цитатами (внутренние файлы приложения видны всегда —
                // их проверяем как раньше).
                if (externalPath(path) && !AllFiles.granted(context)) return false
                val f = File(path)
                if (f.exists()) false else folderDeleted(path)
            }
            "content" -> try {
                val stream = context.contentResolver.openInputStream(u)
                if (stream == null) false else {
                    stream.close()
                    false
                }
            } catch (_: java.io.FileNotFoundException) {
                true
            } catch (_: SecurityException) {
                // 07.11.2026 (жалоба Сержа: «нажимаю книгу — говорит, что файла нет,
                // предлагает убрать запись», хотя книга лежит в папке книг):
                // провайдер отказал в доступе, потому что наш грант на ЭТОТ адрес
                // кончился (книгу брали ссылкой из проводника, а такая ссылка живёт
                // до перезапуска). Файл при этом на месте, поэтому адрес надо не
                // оплакивать, а переписать: скан папки считает запись мёртвой
                // (deadTwins) и находит тот же файл заново, сохраняя место чтения.
                // «Не знаем» здесь означало бы мёртвую строку на полке навсегда.
                true
            } catch (e: Exception) {
                // 23.11.2026 (найдено на эмуляторе; жалоба Сержа «удалил файлы
                // сторонним менеджером — запись не убирается, надо по одной»):
                // проводник на СТЕРТЫЙ документ дерева отвечает НЕ
                // FileNotFoundException, а IllegalArgumentException, внутри которого
                // спрятан тот же FileNotFoundException («Missing file for
                // primary:…»). Это шло в «не знаем» — и мёртвая запись висела
                // вечно. Цепочка причин с «FileNotFoundException» / «Missing file»
                // — честная смерть файла; прочее и далее «не знаем».
                var t: Throwable? = e
                var chain = ""
                while (t != null) {
                    chain += " " + t.javaClass.name + ": " + t.message
                    t = t.cause
                }
                chain.contains("FileNotFoundException") || chain.contains("Missing file")
            }
            else -> false
        }
    }

    /** Путь лежит во внешнем хранилище — там Android прячет чужие файлы без
     *  «Доступа ко всем файлам» (см. [fileGone]). Внутренние файлы приложения
     *  (/data/user/0/…) видны всегда. Спрашивают и снаружи (MainActivity
     *  отличает «файла нет» от «файл есть, а читать нечем»). */
    fun externalPath(path: String): Boolean =
        path.startsWith("/storage/") || path.startsWith("/sdcard") || path.startsWith("/mnt/")

    /** Сколько записей полки лежит во внешнем хранилище (30.09.2026). Нужно,
     *  чтобы сказать вслух, сколько книг не видно, пока «Доступ ко всем файлам»
     *  выключен: иначе полка просто выглядит короче, и это похоже на пропажу. */
    fun externalCount(context: Context): Int = all(context).count { rec ->
        val u = rec.uri.toUri()
        u.scheme == "file" && externalPath(u.path ?: "")
    }

    @Synchronized
    fun upsert(context: Context, rec: BookRecord) {
        val list = all(context).filterNot { it.uri == rec.uri }.toMutableList()
        list.add(rec)
        save(context, list)
    }

    /** Результаты сканирования могут прийти после открытия той же книги. */
    @Synchronized
    fun addNew(context: Context, records: List<BookRecord>): Int {
        if (records.isEmpty()) return 0
        val current = snapshot(context)
        val added = records.distinctBy { it.uri }.filterNot { it.uri in current.byUri }
        return if (added.isNotEmpty() && save(context, current.books + added)) added.size else 0
    }

    @Synchronized
    fun updateIfUnchanged(context: Context, old: BookRecord, updated: BookRecord): Boolean {
        val current = snapshot(context)
        if (current.byUri[old.uri] != old) return false
        return save(context, current.books.map { if (it.uri == old.uri) updated else it })
    }

    /** Пакетное обновление поверх актуальной полки с одной записью на диск. */
    @Synchronized
    internal fun updateRecords(
        context: Context, update: (List<BookRecord>) -> List<BookRecord>,
    ): Boolean {
        val current = snapshot(context)
        if (!current.writable) return false
        val books = update(current.books)
        return books == current.books || save(context, books)
    }

    fun remove(context: Context, uri: String) {
        removeAll(context, listOf(uri))
    }

    fun removeAll(context: Context, uris: Collection<String>): List<BookRecord> {
        val targets = uris.toHashSet()
        return removeMatching(context) { it.uri in targets }.orEmpty()
    }

    @Synchronized
    internal fun removeMatching(context: Context, shouldRemove: (BookRecord) -> Boolean): List<BookRecord>? {
        // Книга уходит с полки — её книжные правила в словаре уходят вместе с ней
        // (28.09.2026, просьба Сержа: «чтобы это уходило вместе с книгой удаляемой»).
        val current = snapshot(context)
        if (!current.writable) return null
        val (removed, retained) = current.books.partition(shouldRemove)
        if (removed.isEmpty()) return emptyList()
        if (!save(context, retained)) return null
        val retainedNames = retained.mapTo(HashSet()) { it.name }
        for (record in removed.distinctBy { it.name }) {
            if (record.name !in retainedNames) {
                runCatching { Dict.forgetBook(context, record.name) }
            }
        }
        return removed
    }

    /** Переписать адрес записи, оставив книгу на полке как была (30.09.2026).
     *  Так лечится умерший адрес: проводники вроде Mixplorer выдают адреса,
     *  живущие ровно столько, сколько живёт их грант на папку, а файл лежит на
     *  месте. Отдельный метод, а не remove + upsert: правила словаря за книгой
     *  забывать нельзя — книга-то никуда не ушла. */
    @Synchronized
    fun changeUri(context: Context, fromUri: String, rec: BookRecord): Boolean {
        val current = snapshot(context)
        val previous = current.byUri[fromUri] ?: return false
        if (fromUri != rec.uri && rec.uri in current.byUri) return false
        val list = current.books
            .filterNot { it.uri == fromUri || it.uri == rec.uri }
            .toMutableList()
        list.add(previous.copy(uri = rec.uri, name = rec.name))
        return save(context, list)
    }

    /** Склейка дублей скачанных книг (msg1333/1336). Записи с одинаковым
     *  [BookRecord.sourceUrl] — это одна и та же книга из каталога, попавшая
     *  в библиотеку дважды: раньше кнопка «Скачать» после первого открытия
     *  возвращалась (название/автор переписывались файловыми), повторное
     *  скачивание через [com.cuber.bookvoice.CatalogActivity] плодило копии
     *  «… (n)». Оставляем [betterForKeep]'шую запись, остальные убираем из
     *  реестра. Возвращает (чистый список, uri удалённых дублей — файлы на
     *  диске чистит вызывающий). */
    @Synchronized
    fun mergeSourceDuplicates(context: Context): Pair<List<BookRecord>, List<String>> {
        val list = all(context)
        val byUrl = HashMap<String, MutableList<BookRecord>>()
        list.forEach { r ->
            val u = r.sourceUrl
            if (!u.isNullOrBlank()) byUrl.getOrPut(u) { ArrayList() }.add(r)
        }
        val removed = ArrayList<String>()
        for (g in byUrl.values) {
            if (g.size < 2) continue
            var best = g[0]
            for (r in g) best = betterForKeep(best, r)
            for (r in g) if (r.uri != best.uri) removed.add(r.uri)
        }
        if (removed.isNotEmpty()) {
            val drop = removed.toSet()
            if (!save(context, list.filterNot { it.uri in drop })) return list to emptyList()
        }
        return all(context) to removed
    }

    /** Склейка записей, которые читатель не различит на слух: одно и то же
     *  название книги. msg4348: на полке «100 научных опытов…» стояла ДВУМЯ
     *  строками — с местом глава 21 (19%) и глава 0 (0%); обе звучали
     *  одинаково, и место чтения зависело от того, какую строку он откроет.
     *  Отсюда и «книга не запоминает место».
     *
     *  Сравниваем только настоящее название (из файла или заданное вручную) —
     *  записи без метаданных различаются хотя бы именем файла, их не трогаем.
     *  Файлы на диске не удаляем, убираем лишь лишнюю запись; её адрес от
     *  авто-скана прячет вызывающий. Возвращает (список, uri удалённых). */
    @Synchronized
    fun mergeSameTitleCopies(context: Context): Pair<List<BookRecord>, List<String>> {
        val list = all(context)
        val byTitle = HashMap<String, MutableList<BookRecord>>()
        list.forEach { r ->
            // Порядок как у displayTitle: своё название важнее метаданных.
            val t = r.customTitle?.takeIf { it.isNotBlank() }
                ?: r.title?.takeIf { BookRecord.usableTitle(it) }
                ?: return@forEach
            // 29.10.2026, найдено сверкой папки книг с полкой: склейка по ОДНОМУ
            // названию съедала ВТОРЫЕ ЧАСТИ учебников. У «Литературное чтение.
            // 2 класс. Часть 2» название в метаданных то же, что у части 1, и запись
            // второй части просто удалялась: файл лежит в папке, а книги на полке
            // нет. Поэтому склеиваем только НАСТОЯЩИЕ копии — те, у которых
            // совпадает и название, и имя файла без добавки « (1)», « (2)».
            byTitle.getOrPut(normTitle(t) + "\u0000" + copyBase(r.name)) { ArrayList() }
                .add(r)
        }
        val removed = ArrayList<String>()
        for (g in byTitle.values) {
            if (g.size < 2) continue
            var best = g[0]
            for (r in g) best = betterForKeep(best, r)
            for (r in g) if (r.uri != best.uri) removed.add(r.uri)
        }
        if (removed.isNotEmpty()) {
            val drop = removed.toSet()
            if (!save(context, list.filterNot { it.uri in drop })) return list to emptyList()
        }
        return all(context) to removed
    }

    /** Ключ сравнения названий: регистр и лишние пробелы не в счёт. */
    private fun normTitle(s: String): String =
        s.trim().lowercase(java.util.Locale.ROOT).replace(titleWhitespace, " ")

    /** Имя файла без добавки-копии « (1)», « (2)» перед расширением. По нему
     *  отличаем настоящую копию от ДРУГОЙ книги с тем же названием (вторые части
     *  учебников называются одинаково, а файлы у них разные). */
    private fun copyBase(name: String): String {
        val n = name.trim().lowercase(java.util.Locale.ROOT)
        return n.replace(copySuffix, "")
    }

    /** Какая из двух записей-дублей одной книги ценнее для сохранения.
     *  Сначала прогресс чтения (статус, проценты, позиция — см. [dupRank]);
     *  затем избранное (msg2555): пометку «в избранном» пользователь ставил
     *  руками, дубль её потерять не должен; при равенстве — запись, связанная
     *  с каталогом ([sourceUrl] есть: каталог узнаёт книгу как скачанную, #100);
     *  дальше — открывавшуюся позже; и лишь потом — первую добавленную
     *  (исходный файл без « (n)»). */
    fun betterForKeep(a: BookRecord, b: BookRecord): BookRecord {
        val pa = dupRank(a)
        val pb = dupRank(b)
        if (pa != pb) return if (pa > pb) a else b
        if (a.favorite != b.favorite) return if (a.favorite) a else b
        // Ручное название задано руками (msg2559) — дубль его не должен терять.
        val ta = !a.customTitle.isNullOrBlank()
        val tb = !b.customTitle.isNullOrBlank()
        if (ta != tb) return if (ta) a else b
        val sa = !a.sourceUrl.isNullOrBlank()
        val sb = !b.sourceUrl.isNullOrBlank()
        if (sa != sb) return if (sa) a else b
        if (a.lastOpenedAt != b.lastOpenedAt) {
            return if (a.lastOpenedAt > b.lastOpenedAt) a else b
        }
        return if (a.addedAt <= b.addedAt) a else b
    }

    /** Насколько запись «ценнее» для сохранения из пары дублей. Выше — лучше:
     *  статус (дочитанная/читаемая ценнее новой), затем процент прочитанного,
     *  затем позиция внутри книги. */
    private fun dupRank(r: BookRecord): Long =
        r.status * 100_000_000L +
            r.readPct.coerceIn(0, 100) * 1_000_000L +
            r.chapter.coerceIn(0, 999_999) * 1_000L +
            r.sentence.coerceIn(0, 999)

    private fun save(context: Context, list: List<BookRecord>): Boolean {
        val current = snapshot(context)
        if (!current.writable || !writeRegistry(context, current.file, list)) return false
        cache = Snapshot(current.file, list)
        return true
    }

    private fun writeRegistry(context: Context, path: File, list: List<BookRecord>): Boolean = try {
        path.writeAtomically { out ->
            out.write("[")
            list.forEachIndexed { i, record ->
                if (i != 0) out.write(",")
                out.write(record.toJson().toString())
            }
            out.write("]")
        }
        true
    } catch (e: Exception) {
        Diag.log(context, "lib", "реестр книг не сохранён: ${e.message}")
        false
    }

    private fun file(context: Context): File = File(context.filesDir, "library.json")
}
