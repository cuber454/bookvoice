package com.cuber.bookvoice

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import java.io.File
import java.io.OutputStream
import java.util.zip.ZipFile
import androidx.core.content.edit
import androidx.core.net.toUri

/**
 * Куда положить скачанную книгу (0.4.83, msg7004).
 *
 * Раньше это умело только окно каталога ([CatalogActivity]), потому что и
 * скачивание жило в нём. Теперь загрузку ведёт служба ([DownloadService]) — она
 * продолжает работать, когда окно закрыли, — поэтому запись вынесена сюда и
 * работает от одного [Context].
 *
 * Порядок и правила прежние (msg1165/1167, msg1170/1172, 0.4.69):
 * 1) выбрана своя папка (SAF) — пишем в неё через DocumentsContract;
 * 2) папка не умеет createDocument (сторонние проводники вроде MixPlorer) —
 *    пробуем реальным путём по разрешению «Доступ ко всем файлам»;
 * 3) и это не вышло — кладём во внутреннюю память приложения и говорим об этом
 *    владельцу ([Placed.fallback]).
 *
 * 06.12.2026 (из правки участника): книга может приходить ФАЙЛОМ на диске, а не
 * байтами в памяти. Скачивание теперь пишет во временный файл, и в память
 * поднимаются только небольшие архивы, которые надо развернуть. Книга в сто
 * мегабайт раньше валила приложение по нехватке памяти ещё до записи.
 */
object DownloadStore {

    /** Результат записи: uri книги, имя файла и оговорка «легло не туда, куда
     *  просили» — по ней служба предупреждает владельца. */
    data class Placed(val uri: String, val name: String, val fallback: Boolean)

    /** Форматы, у которых zip — это и есть сам формат: их не разворачиваем
     *  никогда. EPUB — контейнер из zip по стандарту, DOCX и ODT тоже архивы
     *  (из чужого каталога они тоже могут прийти). */
    private val zippedFormats = setOf(".epub", ".docx", ".odt")

    /** Что записываем: байты в памяти или уже готовый файл на диске. */
    private sealed class Payload {
        abstract val size: Long

        class Bytes(val data: ByteArray) : Payload() {
            override val size: Long get() = data.size.toLong()
        }

        class Streamed(val file: File) : Payload() {
            override val size: Long get() = file.length()
        }

        fun writeTo(out: OutputStream) {
            when (this) {
                is Bytes -> out.write(data)
                is Streamed -> file.inputStream().use { it.copyTo(out) }
            }
        }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("reader", Context.MODE_PRIVATE)

    fun write(ctx: Context, title: String, fmt: OpdsFormat, bytes: ByteArray): Placed =
        write(ctx, title, fmt, bytes, null)

    /** [sub] — подпапка внутри папки скачивания («Автор», «Автор — Серия»).
     *  Нужна пакетному скачиванию всей серии или автора (20.11.2026, просьба
     *  Сержа): сотни файлов плоским списком в папке разбирать невозможно, а
     *  полочный скан подпапки видит (ходит на пять уровней). null — пишем
     *  прямо в папку, как раньше; старые вызовы не меняются. Не удалось
     *  создать подпапку — пишем в корень: книга важнее порядка на диске. */
    fun write(
        ctx: Context,
        title: String,
        fmt: OpdsFormat,
        bytes: ByteArray,
        sub: String?,
    ): Placed {
        val (clean, base) = target(ctx, sub, title)
        val (data, ext) = honestFile(ctx, fmt, bytes)
        return place(ctx, clean, base, ext, Payload.Bytes(data))
    }

    /** То же, но книга уже лежит файлом (06.12.2026). Память при этом не растёт:
     *  файл переносится потоком, а в байты читается только архив, который надо
     *  развернуть (внутри одна книга, она небольшая). */
    fun write(
        ctx: Context,
        title: String,
        fmt: OpdsFormat,
        source: File,
        sub: String?,
    ): Placed {
        val (clean, base) = target(ctx, sub, title)
        val (payload, ext) = honestFile(ctx, fmt, source)
        return place(ctx, clean, base, ext, payload)
    }

    /** Подготовка папки и имени — общая для обоих входов. */
    private fun target(ctx: Context, sub: String?, title: String): Pair<String?, String> {
        // 20.11.2026 (Серж: «пускай всё в одну папку качается, в нашу для
        // книг»): отдельная папка скачивания упразднена — цель та же, что у
        // полки, tree-uri папки книг. Старый ключ подметается один раз.
        val p = prefs(ctx)
        if (p.contains(OpdsPrefs.KEY_DL_DIR)) {
            Diag.log(ctx, "opds", "старая папка скачивания (${p.getString(OpdsPrefs.KEY_DL_DIR, "")}) убрана: качаем в папку книг")
            p.edit { remove(OpdsPrefs.KEY_DL_DIR) }
        }
        val base = safeName(title)
        val clean = sub?.split("/")
            ?.joinToString("/") { safeName(it).takeIf { s -> s != "book" } ?: "book" }
            ?.takeIf { it.isNotBlank() && it != "book" }
        return clean to base
    }

    /** Разложить готовое содержимое: папка книг (SAF) → реальный путь → внутренняя. */
    private fun place(
        ctx: Context,
        clean: String?,
        base: String,
        ext: String,
        payload: Payload,
    ): Placed {
        val tree = prefs(ctx).getString(LibraryActivity.KEY_TREE, null)
        if (tree == null) return writeInternalTo(ctx, clean, base, ext, payload)

        return try {
            writeToTree(ctx, tree.toUri(), clean, base, ext, payload)
        } catch (e: Exception) {
            // 0.3.47 (msg1165/1167): выбранная SAF-папка не умеет createDocument
            // (сторонние проводники вроде MixPlorer). Раньше каждая загрузка сюда
            // падала с непонятным «книга не скачалась».
            Diag.log(ctx, "opds", "SAF-папка не пишет (createDocument): ${e.message}")
            val real = runCatching {
                if (!AllFiles.granted(ctx)) return@runCatching null
                val dir = AllFiles.resolveDir(ctx, tree.toUri()) ?: return@runCatching null
                val under = if (clean != null) File(dir, clean) else dir
                if (!under.isDirectory) under.mkdirs()
                val f = uniqueFile(under, base, ext)
                f.outputStream().use { payload.writeTo(it) }
                // 06.12.2026: недописанный файл на полке — это «скачано» и
                // «файл повреждён» в одном флаконе. Проверяем размер.
                if (f.length() != payload.size) {
                    Diag.log(ctx, "opds", "запись по пути короче данных: ${f.length()} из ${payload.size} байт")
                    f.delete()
                    return@runCatching null
                }
                f
            }.getOrNull()
            if (real != null) {
                Diag.log(ctx, "opds", "записал реальным путём: ${real.absolutePath}")
                Placed(Uri.fromFile(real).toString(), real.name, fallback = false)
            } else {
                // Реальный путь не вышел — ЭТА книга ляжет во внутреннюю память
                // (как 0.4.47 предупреждало). НИКАКОГО сброса папки: с
                // 20.11.2026 это папка КНИГ, её право живёт своей жизнью
                // (перевыбор — только через строку «Папка книг»).
                Diag.log(ctx, "opds", "папка не пишет файлы, книга легла во внутреннюю: ${e.message}")
                writeInternalTo(ctx, clean, base, ext, payload).copy(fallback = true)
            }
        }
    }

    /** Внутренняя папка приложения (всегда работает). */
    private fun writeInternalTo(
        ctx: Context,
        sub: String?,
        base: String,
        ext: String,
        payload: Payload,
    ): Placed {
        val root = File(ctx.filesDir, "books")
        val dir = if (sub != null) File(root, sub) else root
        dir.mkdirs()
        val file = uniqueFile(dir, base, ext)
        file.outputStream().use { payload.writeTo(it) }
        // 06.12.2026: та же проверка, что и на внешнем пути.
        if (file.length() != payload.size) {
            Diag.log(ctx, "opds", "во внутренней папке записалось короче: ${file.length()} из ${payload.size} байт")
            file.delete()
            throw OpdsException("файл записался не полностью — попробуй ещё раз")
        }
        return Placed(Uri.fromFile(file).toString(), file.name, fallback = false)
    }

    private fun writeToTree(
        ctx: Context,
        tree: Uri,
        sub: String?,
        base: String,
        ext: String,
        payload: Payload,
    ): Placed {
        // 06.12.2026: createDocument принимает АДРЕС ДОКУМЕНТА, а не адрес
        // дерева. Раньше сюда уходил сам tree-uri, и провайдер отвечал
        // «Invalid URI: content://…/tree/primary%3ABooks» — то есть запись в
        // выбранную папку не работала НИКОГДА, и каждая книга ложилась запасным
        // путём (по разрешению «Доступ ко всем файлам»). Стоило это разрешение
        // отобрать — и скачивание в подпапки ломалось целиком.
        val root = runCatching {
            DocumentsContract.buildDocumentUriUsingTree(
                tree, DocumentsContract.getTreeDocumentId(tree),
            )
        }.getOrNull() ?: tree
        var parent: Uri = root
        if (sub != null) {
            for (seg in sub.split("/").filter { it.isNotBlank() }) {
                // Не вышло создать уровень — пишем в то, что есть выше: книга
                // важнее порядка на диске.
                parent = ensureChildDir(ctx, tree, parent, seg) ?: break
            }
        }
        val name = base + ext
        // 12.12.2026 (жалоба Сержа: «качаю серию ещё раз — получаются дубли»):
        // провайдер на одинаковое имя делает «книга (1).fb2», и на полке
        // появляется вторая строка той же книги. Файл с ТЕМ ЖЕ именем в этой
        // папке перезаписываем: имя построено из названия книги, значит это
        // она и есть.
        val existing = findChildDoc(ctx, tree, parent, name, dirs = false)
        if (existing != null) Diag.log(ctx, "opds", "файл «$name» уже есть — перезаписываю, дубль не плодлю")
        val doc = existing ?: DocumentsContract.createDocument(
            ctx.contentResolver, parent, mimeForExt(ext), name,
        ) ?: throw OpdsException("не удалось создать файл в выбранной папке")
        // «wt» — запись с начала и обрезка: без него старый хвост остался бы в файле.
        val out = (runCatching { ctx.contentResolver.openOutputStream(doc, "wt") }.getOrNull()
            ?: runCatching { ctx.contentResolver.openOutputStream(doc) }.getOrNull())
            ?: throw OpdsException("не удалось записать файл в выбранную папку")
        out.use { payload.writeTo(it) }
        // 06.12.2026: проверяем, что провайдер записал всё. Недописанный файл на
        // полке выглядит как «скачано», а открывается сообщением про битый файл.
        val written = runCatching {
            ctx.contentResolver.openFileDescriptor(doc, "r")?.use { it.statSize }
        }.getOrNull()
        if (written != null && written != payload.size) {
            runCatching { DocumentsContract.deleteDocument(ctx.contentResolver, doc) }
            throw OpdsException("файл записался не полностью ($written из ${payload.size} байт)")
        }
        return Placed(doc.toString(), queryDisplayName(ctx, doc) ?: base + ext, fallback = false)
    }

    /** Подпапка ([name]) внутри [parent] (parent — uri документа-папки дерева;
     *  сам tree-uri понимают некоторые провайдеры как корень) — существующая по
     *  имени или свежесозданная. null — не вышло. */
    /** Кэш путей созданных папок: «родитель|имя» → документ (см. [ensureChildDir]). */
    private val dirCache = java.util.concurrent.ConcurrentHashMap<String, Uri>()

    private fun ensureChildDir(ctx: Context, tree: Uri, parent: Uri, name: String): Uri? {
        // Папки держим в памяти процесса (17.12.2026, журнал Сержа): внешний накопитель
        // отвечает списком детей из MediaStore, и свежесозданная папка появляется в нём
        // НЕ сразу. Без кэша вторая книга той же серии не нашла свою папку через
        // сорок секунд после первой и создала «Travel Story. Километры приключений (1)».
        val cacheKey = parent.toString() + "|" + name
        dirCache[cacheKey]?.let { return it }
        findChildDoc(ctx, tree, parent, name, dirs = true)?.let {
            dirCache[cacheKey] = it
            return it
        }
        return runCatching {
            DocumentsContract.createDocument(
                ctx.contentResolver, parent, DocumentsContract.Document.MIME_TYPE_DIR, name,
            )
        }.getOrNull()?.also { dirCache[cacheKey] = it }
    }

    /** Ребёнок папки [parent] с именем [name]: папка ([dirs] = true) или файл
     *  (false). Один запрос на всё: и «есть ли уже такая папка», и «есть ли уже
     *  такой файл». 06.12.2026: имя папки обязано быть в ЗАПРОСЕ — раньше его
     *  здесь не было, сравнение всегда давало «не нашли», и каждая загрузка
     *  создавала папку заново («Халеви Маша (1)», «(2)»…). */
    private fun findChildDoc(ctx: Context, tree: Uri, parent: Uri, name: String, dirs: Boolean): Uri? {
        val docId = dirDocId(ctx, tree, parent) ?: return null
        val probe = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        return runCatching {
            ctx.contentResolver.query(
                probe,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                ),
                null, null, null,
            )?.use { c ->
                val iId = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val iMime = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val iName = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                while (c.moveToNext()) {
                    val isDir = c.getString(iMime) == DocumentsContract.Document.MIME_TYPE_DIR
                    if (isDir != dirs) continue
                    val got = if (iName >= 0) c.getString(iName) else null
                    if (got.equals(name, ignoreCase = true)) {
                        return@use DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(iId))
                    }
                }
                null
            }
        }.getOrNull()
    }

    /** Document id папки внутри дерева: для tree-uri — её корень, для document-uri
     *  — последний сегмент пути ([DocumentsContract.findDocumentPath], API 26+).
     *  На старых Android вложенный уровень не найти — тогда пишем туда, где
     *  достали: книга важнее порядка на диске. */
    private fun dirDocId(ctx: Context, tree: Uri, parent: Uri): String? {
        runCatching { DocumentsContract.getTreeDocumentId(parent) }.getOrNull()?.let { return it }
        if (Build.VERSION.SDK_INT >= 26) {
            // Path.getPath() рамework-версии — это Deque<String> document id'ов,
            // последний = сам документ.
            return runCatching {
                DocumentsContract.findDocumentPath(ctx.contentResolver, parent)?.path?.lastOrNull()
            }.getOrNull()
        }
        return null
    }

    private fun queryDisplayName(ctx: Context, uri: Uri): String? = runCatching {
        ctx.contentResolver.query(
            uri,
            arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
            null, null, null,
        )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull()

    /** Сохраняем контейнеры EPUB, DOCX и ODT целиком. Из обычного ZIP достаём книгу. */
    fun honestFile(ctx: Context, fmt: OpdsFormat, bytes: ByteArray): Pair<ByteArray, String> {
        if (!BookParser.isZip(bytes)) return bytes to plainExtension(ctx, fmt, bytes)
        if (!BookZip.isComplete(bytes)) incompleteZip(ctx, bytes.size.toLong())

        val entries = BookZip.index(bytes)
        val container = entries?.let { BookZip.containerExtension(bytes, it, odtHint = fmt.ext == ".odt") }
        return if (container != null) bytes to container else unpackDownload(ctx, fmt, bytes)
    }

    /** Файл сохраняется потоком. В память читаем только ZIP, который можем развернуть. */
    private fun honestFile(
        ctx: Context,
        fmt: OpdsFormat,
        source: File,
    ): Pair<Payload, String> {
        val head = source.inputStream().use { input ->
            val bytes = ByteArray(minOf(source.length(), 4096L).toInt())
            var read = 0
            while (read < bytes.size) {
                val n = input.read(bytes, read, bytes.size - read)
                if (n <= 0) break
                read += n
            }
            if (read == bytes.size) bytes else bytes.copyOf(read)
        }
        val original = Payload.Streamed(source)
        if (!BookParser.isZip(head)) return original to plainExtension(ctx, fmt, head)
        if (!BookZip.isComplete(source)) incompleteZip(ctx, source.length())
        val container = runCatching {
            ZipFile(source).use { BookZip.containerExtension(it, odtHint = fmt.ext == ".odt") }
        }.getOrNull()
        if (container != null) return original to container
        if (source.length() > BookZip.BOOK_LIMIT) {
            Diag.log(ctx, "opds", "архив ${source.length()} байт — сохраняю как .zip без распаковки")
            return original to ".zip"
        }
        val bytes = source.readBytes()
        val (result, extension) = honestFile(ctx, fmt, bytes)
        return (if (result === bytes) original else Payload.Bytes(result)) to extension
    }

    private fun unpackDownload(ctx: Context, fmt: OpdsFormat, bytes: ByteArray): Pair<ByteArray, String> {
        val inner = BookParser.unpackBookFile(bytes)
        if (inner == null) {
            // Что лежит внутри — в журнал, чтобы в следующий раз не гадать.
            val names = runCatching {
                BookZip.index(bytes)?.take(5)?.joinToString(", ") { it.name }
            }.getOrNull() ?: "каталог архива не прочитан"
            Diag.log(ctx, "opds", "книга пришла архивом, а книги внутри нет (${bytes.size} байт): $names — сохраняю как .zip")
            return bytes to ".zip"
        }
        Diag.log(ctx, "opds", "книга пришла архивом ${fmt.ext} — разворачиваю: ${bytes.size} → ${inner.first.size} байт, ${inner.second}")
        return inner
    }

    private fun plainExtension(ctx: Context, fmt: OpdsFormat, bytes: ByteArray): String {
        if (fmt.ext !in zippedFormats) return fmt.ext
        val real = realExtOf(bytes) ?: return fmt.ext
        if (real != fmt.ext) {
            Diag.log(ctx, "opds", "каталог пометил книгу как ${fmt.ext}, внутри $real — сохраняю $real")
        }
        return real
    }

    private fun incompleteZip(ctx: Context, size: Long): Nothing {
        Diag.log(ctx, "opds", "книга пришла обрезанной: архив $size байт без конца архива")
        throw OpdsException("файл пришёл не целиком — сервер оборвал загрузку, попробуй ещё раз")
    }

    /** Настоящее расширение по первым байтам (06.12.2026). Нужно там, где каталог
     *  назвал книгу одним форматом, а внутри лежит другой: по имени потом
     *  выбирается разбор, и врать нельзя. null — не узнали, оставляем как есть. */
    private fun realExtOf(bytes: ByteArray): String? {
        if (bytes.isEmpty()) return null
        if (BookParser.isZip(bytes)) return ".zip"
        val head = String(bytes, 0, minOf(bytes.size, 4096), Charsets.UTF_8)
        return when {
            head.contains("<FictionBook", ignoreCase = true) -> ".fb2"
            head.trimStart().startsWith("%PDF") -> ".pdf"
            head.contains("<html", ignoreCase = true) ||
                head.contains("<!doctype html", ignoreCase = true) -> ".html"
            else -> null
        }
    }

    private fun mimeForExt(ext: String): String = when (ext.lowercase()) {
        ".epub" -> "application/epub+zip"
        ".fb2" -> "application/x-fictionbook+xml"
        ".txt" -> "text/plain"
        ".pdf" -> "application/pdf"
        else -> "application/octet-stream"
    }

    /** Файл под именем книги. 12.12.2026 (жалоба Сержа «повторная закачка серии
     *  даёт дубли»): если файл с таким именем уже есть — это та же книга, её и
     *  перезаписываем, а не плодим «имя (1).fb2». Имя построено из названия, так
     *  что «(1)» на полке означал бы вторую строку той же книги. */
    private fun uniqueFile(dir: File, base: String, ext: String): File = File(dir, base + ext)

    /** Имя файла из названия книги: буквы, цифры и безобидная пунктуация;
     *  пустое — «book». Длина ограничена, чтобы длинные названия не упирались
     *  в предел файловой системы. */
    fun safeName(s: String): String {
        val clean = s.replace(Regex("[^\\p{L}\\p{N}._ -]"), "_").trim().trim('.').take(90)
        return clean.ifBlank { "book" }
    }
}
