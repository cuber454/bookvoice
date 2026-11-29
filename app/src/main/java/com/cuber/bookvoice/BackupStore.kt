package com.cuber.bookvoice

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.content.edit
import androidx.core.net.toUri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Резервная копия и восстановление (#100). Файл .bvbak — JSON из двух блоков,
 * каждый выбирается галочками и при создании, и при восстановлении:
 *  - «settings» — настройки программы без закладок и данных входа;
 *  - «library» + «bookmarks» + «quotes» — книги с прогрессом, закладки, цитаты.
 * Файлы книг в копию НЕ входят — после восстановления книги сопоставляются с
 * файлами по имени при сканировании/открытии; прямой адрес скачивания
 * (sourceUrl) для новых скачиваний копится в записи книги и попадает в блок 2.
 * Автобэкап (#100, msg996/999): по расписанию при открытии приложения пишет
 * копию в выбранную один раз папку (SAF-tree), хранит последние ~3 файла.
 */
object BackupStore {

    const val KEY_DIR = "backup_dir"
    const val KEY_AUTO = "backup_auto"          // off / day / week / month
    const val KEY_LAST = "backup_last_at"       // epoch-millis последней копии
    const val AUTO_DEFAULT = "week"
    const val AUTO_OFF = "off"

    private const val FILE_PREFIX = "BookVoice"
    private val generatedBackupName =
        Regex("""BookVoice_\d{4}-\d{2}-\d{2}_\d{2}-\d{2}(?:(?: \(\d+\))?\.bvbak(?:\.json)?|\.bvbak \(\d+\)\.json)""")

    /** Частота → миллисекунды периода. */
    fun autoPeriodMs(mode: String): Long? = when (mode) {
        "day" -> 24L * 3600_000
        "week" -> 7L * 24L * 3600_000
        "month" -> 30L * 24L * 3600_000
        else -> null
    }

    fun lastBackupAt(context: Context): Long =
        prefs(context).getLong(KEY_LAST, 0L)

    fun recordBackupTime(context: Context) {
        prefs(context).edit { putLong(KEY_LAST, System.currentTimeMillis()) }
    }

    // ——— Создание ———

    /** Собирает байты .bvbak по включённым блокам. */
    fun build(context: Context, includeSettings: Boolean, includeBooks: Boolean): ByteArray {
        val root = JSONObject()
        root.put("app", "BookVoice")
        root.put("kind", "bvbak")
        root.put("createdAt", System.currentTimeMillis())
        if (includeSettings) root.put("settings", settingsEntries(context))
        if (includeBooks) {
            val lib = JSONArray()
            BookStore.all(context).forEach { lib.put(it.toJson()) }
            root.put("library", lib)
            root.put("bookmarks", bookmarkBlock(context))
            val q = JSONArray()
            QuoteStore.all(context).forEach { q.put(it.toJson()) }
            root.put("quotes", q)
        }
        return root.toString().toByteArray(Charsets.UTF_8)
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences("reader", Context.MODE_PRIVATE)

    /** Настройки списком записей {k, type, v} — тип сохраняется, чтобы
     *  восстановление вызвало правильный putString/putInt/… */
    private fun isBackupSetting(key: String): Boolean =
        !key.startsWith(BookmarkStore.PREFIX) &&
            !OpdsAuth.isLegacyCredentialKey(key) && !YandexDisk.isAccountKey(key) &&
            !GoogleDrive.isAccountKey(key)

    private fun settingsEntries(context: Context): JSONArray {
        val arr = JSONArray()
        prefs(context).all.forEach { (k, v) ->
            if (isBackupSetting(k)) {
                val e = JSONObject().put("k", k)
                when (v) {
                    is String -> e.put("type", "string").put("v", v)
                    is Int -> e.put("type", "int").put("v", v)
                    is Long -> e.put("type", "long").put("v", v)
                    is Float -> e.put("type", "float").put("v", v.toDouble())
                    is Boolean -> e.put("type", "bool").put("v", v)
                    is Set<*> -> e.put("type", "strings").put("v", JSONArray(v.toList()))
                    else -> return@forEach
                }
                arr.put(e)
            }
        }
        return arr
    }

    /** Блок закладок: ключ «bookmarks_<uri>» → JSON-массив закладок. */
    private fun bookmarkBlock(context: Context): JSONObject {
        val out = JSONObject()
        prefs(context).all.forEach { (k, v) ->
            if (k.startsWith(BookmarkStore.PREFIX) && v is String) {
                runCatching { out.put(k, JSONArray(v)) }
            }
        }
        return out
    }

    // ——— Разбор и восстановление ———

    /** Разобранная копия (для диалога «что внутри»). */
    class BackupFile internal constructor(
        val createdAt: Long,
        val hasSettings: Boolean,
        val hasBooks: Boolean,
        val bookCount: Int,
        val bookmarkCount: Int,
        val quoteCount: Int,
        internal val root: JSONObject,
    )

    data class RestoreResult(
        val booksAdded: Int,
        val booksUpdated: Int,
        val quotesAdded: Int,
    )

    fun parse(bytes: ByteArray): BackupFile? = runCatching {
        val o = JSONObject(String(bytes, Charsets.UTF_8))
        if (o.optString("kind") != "bvbak") return null
        val settings = if (o.has("settings")) o.getJSONArray("settings") else null
        val books = if (o.has("library")) o.getJSONArray("library") else null
        val bm = if (o.has("bookmarks")) o.getJSONObject("bookmarks") else null
        val quotes = if (o.has("quotes")) o.getJSONArray("quotes") else null
        if (settings == null && books == null) return null
        val bmCount = bm?.let { b ->
            var n = 0
            b.keys().forEach { k -> n += b.getJSONArray(k).length() }
            n
        } ?: 0
        BackupFile(
            createdAt = o.optLong("createdAt"),
            hasSettings = settings != null,
            hasBooks = books != null,
            bookCount = books?.length() ?: 0,
            bookmarkCount = bmCount,
            quoteCount = quotes?.length() ?: 0,
            root = o,
        )
    }.getOrNull()

    /** Сначала проверяет все блоки, затем сохраняет изменения по хранилищам. */
    @Synchronized
    fun restore(context: Context, backup: BackupFile,
                includeSettings: Boolean, includeBooks: Boolean): RestoreResult? = runCatching {
        val root = backup.root
        val settings = if (includeSettings && backup.hasSettings) {
            readSettings(context, root.getJSONArray("settings"))
        } else null
        val books = if (includeBooks && backup.hasBooks) root.getJSONArray("library") else JSONArray()
        val records = List(books.length()) { BookRecord.fromJson(books.getJSONObject(it)) }
        val bookmarks = LinkedHashMap<String, List<Bookmark>>()
        val block = if (includeBooks) root.optJSONObject("bookmarks") else null
        block?.keys()?.forEach { key ->
            require(key.startsWith(BookmarkStore.PREFIX))
            bookmarks[key.removePrefix(BookmarkStore.PREFIX)] = BookmarkStore.decode(block.getJSONArray(key))
        }
        val quotes = if (includeBooks) root.optJSONArray("quotes") else null
        val incoming = if (quotes == null) emptyList() else {
            List(quotes.length()) { Quote.fromJson(quotes.getJSONObject(it)) }
        }

        val uriMap = HashMap<String, String>()
        var added = 0
        var updated = 0
        if (records.isNotEmpty() && !BookStore.updateRecords(context) { current ->
                val byUri = current.associateByTo(LinkedHashMap()) { it.uri }
                val byName = current.groupBy { it.name }
                val incomingNameCounts = records.groupingBy { it.name }.eachCount()
                for (saved in records) {
                    val sameName = byName[saved.name]?.singleOrNull()
                    val local = byUri[saved.uri] ?: sameName?.takeIf {
                        incomingNameCounts[saved.name] == 1 && compatibleBook(it, saved)
                    }?.let { byUri[it.uri] }
                    val result = if (local == null) saved else mergeRecord(local, saved)
                    byUri[result.uri] = result
                    uriMap[saved.uri] = result.uri
                    if (local == null) added++ else if (result != local) updated++
                }
                byUri.values.toList()
            }) return null

        val quotesAdded = QuoteStore.addNew(context, incoming.map { quote ->
            quote.copy(uri = uriMap[quote.uri] ?: quote.uri)
        }) ?: return null
        val remappedBookmarks = LinkedHashMap<String, MutableList<Bookmark>>()
        bookmarks.forEach { (uri, marks) ->
            remappedBookmarks.getOrPut(uriMap[uri] ?: uri) { ArrayList() }.addAll(marks)
        }
        BookmarkStore.merge(context, remappedBookmarks)
        settings?.apply()
        RestoreResult(added, updated, quotesAdded)
    }.getOrNull()

    private fun readSettings(context: Context, array: JSONArray): SharedPreferences.Editor {
        val edit = prefs(context).edit()
        for (i in 0 until array.length()) {
            val entry = array.getJSONObject(i)
            val key = entry.getString("k")
            if (!isBackupSetting(key)) continue
            when (entry.getString("type")) {
                "string" -> edit.putString(key, entry.getString("v"))
                "int" -> edit.putInt(key, entry.getInt("v"))
                "long" -> edit.putLong(key, entry.getLong("v"))
                "float" -> edit.putFloat(key, entry.getDouble("v").toFloat().also { require(it.isFinite()) })
                "bool" -> edit.putBoolean(key, entry.getBoolean("v"))
                "strings" -> {
                    val values = entry.getJSONArray("v")
                    edit.putStringSet(key, (0 until values.length()).mapTo(LinkedHashSet()) { values.getString(it) })
                }
            }
        }
        return edit
    }

    private fun compatibleBook(local: BookRecord, saved: BookRecord): Boolean =
        listOf(local.sourceUrl to saved.sourceUrl, local.title to saved.title, local.author to saved.author)
            .all { (a, b) -> a == null || b == null || a.equals(b, ignoreCase = true) }

    private fun mergeRecord(local: BookRecord, saved: BookRecord): BookRecord {
        val useSaved = saved.lastOpenedAt > local.lastOpenedAt ||
            (local.lastOpenedAt == 0L && local.status == BookRecord.STATUS_NEW &&
                (saved.status != BookRecord.STATUS_NEW || saved.chapter != 0 ||
                    saved.sentence != 0 || saved.readPct != 0))
        val reading = if (useSaved) saved else local
        val voice = if (local.voiceEngine != null || local.voice != null || local.voiceSpeed != null) local else saved
        return local.copy(
            title = local.title ?: saved.title,
            author = local.author ?: saved.author,
            annotation = local.annotation ?: saved.annotation,
            sourceUrl = local.sourceUrl ?: saved.sourceUrl,
            voiceEngine = voice.voiceEngine,
            voice = voice.voice,
            voiceSpeed = voice.voiceSpeed,
            lastOpenedAt = reading.lastOpenedAt,
            status = reading.status,
            chapter = reading.chapter,
            sentence = reading.sentence,
            readPct = reading.readPct,
            favorite = if (local.lastOpenedAt == 0L && saved.lastOpenedAt == 0L) {
                local.favorite || saved.favorite
            } else reading.favorite,
            customTitle = local.customTitle ?: saved.customTitle,
            series = local.series ?: saved.series,
            seriesNo = local.seriesNo ?: saved.seriesNo,
        )
    }

    // ——— Папка для копий (SAF-tree), автобэкап ———

    fun dirUri(context: Context): Uri? =
        prefs(context).getString(KEY_DIR, null)?.toUri()

    /** Создаёт в выбранной папке файл копии и возвращает его content-uri
     *  (им можно шериться). null — папка не выбрана или запись не удалась.
     *  Сначала — штатный SAF через provider папки. Если он не умеет
     *  createDocument (MixPlorer и др., msg1170/1172) — пишем реальным путём
     *  через «Доступ ко всем файлам» (AllFiles), как сам проводник. */
    fun writeAutoFile(context: Context, bytes: ByteArray): Uri? {
        val tree = dirUri(context) ?: return null
        val name = filename(System.currentTimeMillis())
        // 1) SAF-запись через provider (работает для обычных папок).
        val saf = runCatching {
            // createDocument в runCatching: если у приложения нет живого права на
            // запись в выбранную папку (отозвано, provider отказал), он кидает
            // SecurityException/IllegalArgumentException — автобэкап не должен
            // из-за этого ронять приложение.
            val resolver = context.contentResolver
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            val doc = DocumentsContract.createDocument(
                resolver, parent, "application/json", name
            ) ?: return@runCatching null
            try {
                val out = resolver.openOutputStream(doc) ?: error("папка не дала поток для копии")
                out.use { it.write(bytes) }
            } catch (e: Exception) {
                deleteDoc(context, doc)
                throw e
            }
            doc
        }.getOrNull()
        if (saf != null) {
            pruneOld(context, tree, saf, keep = 3)
            return saf
        }
        // 2) Реальный путь (All-files): MixPlorer и т.п. не умеют createDocument,
        //    но выбранная папка лежит на диске — пишем File, как сам проводник.
        return runCatching {
            val f = AllFiles.writeViaRealPath(context, tree, name, bytes)
                ?: return@runCatching null
            pruneReal(f, keep = 3)
            Uri.fromFile(f)
        }.getOrNull()
    }

    /** Имя файла копии: BookVoice_2026-09-05_12-33.bvbak */
    fun filename(ts: Long): String {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm", java.util.Locale.US)
        return "${FILE_PREFIX}_${fmt.format(java.util.Date(ts))}.bvbak"
    }

    /** Хранит только последние резервные копии с именами, которые создаёт BookVoice. */
    private fun pruneOld(context: Context, tree: Uri, saved: Uri, keep: Int) {
        val list = listFiles(context, tree) ?: return
        list.filter { it.uri != saved }.sortedByDescending { it.lastModified }
            .drop(keep - 1)
            .forEach { deleteDoc(context, it.uri) }
    }

    /** Подчистка старых копий реальным путём — для папок, где SAF не умеет даже
     *  список/удаление (MixPlorer и т.п.); зовётся после записи реальным путём. */
    private fun pruneReal(saved: File, keep: Int) {
        val files = saved.parentFile?.listFiles { f ->
            f.isFile && f != saved && generatedBackupName.matches(f.name)
        } ?: return
        files.sortedByDescending { it.lastModified() }
            .drop(keep - 1)
            .forEach { it.delete() }
    }

    private data class DocEntry(val uri: Uri, val name: String, val lastModified: Long)

    private fun listFiles(context: Context, tree: Uri): List<DocEntry>? = runCatching {
        // getTreeDocumentId тоже в runCatching: на URI не-дерева кидает
        // IllegalArgumentException, и он не должен валить фон автобэкапа.
        val treeDoc = DocumentsContract.getTreeDocumentId(tree)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeDoc)
        val out = ArrayList<DocEntry>()
        context.contentResolver.query(
            children,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            ),
            null, null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0) ?: continue
                val name = c.getString(1) ?: ""
                if (!generatedBackupName.matches(name) ||
                    c.getString(3) == DocumentsContract.Document.MIME_TYPE_DIR
                ) continue
                val docUri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                out.add(DocEntry(docUri, name, c.getLong(2)))
            }
        }
        out
    }.getOrNull()

    private fun deleteDoc(context: Context, doc: Uri) {
        runCatching {
            DocumentsContract.deleteDocument(context.contentResolver, doc)
        }
    }
}
