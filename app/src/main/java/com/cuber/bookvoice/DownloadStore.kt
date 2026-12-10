package com.cuber.bookvoice

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import java.io.File
import java.io.OutputStream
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
        val doc = DocumentsContract.createDocument(
            ctx.contentResolver, parent, mimeForExt(ext), base + ext,
        ) ?: throw OpdsException("не удалось создать файл в выбранной папке")
        val out = ctx.contentResolver.openOutputStream(doc)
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
    private fun ensureChildDir(ctx: Context, tree: Uri, parent: Uri, name: String): Uri? {
        val docId = dirDocId(ctx, tree, parent)
        val probe = if (docId != null) DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId) else return null
        val found = runCatching {
            ctx.contentResolver.query(
                probe,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    // 06.12.2026: имя папки обязано быть в ЗАПРОСЕ. Раньше его
                    // здесь не было, провайдер не отдавал колонку, сравнение с
                    // именем всегда давало «не нашли» — и каждая загрузка
                    // создавала папку заново («Халеви Маша (1)», «(2)»…).
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                ),
                null, null, null,
            )?.use { c ->
                val iId = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val iMime = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val iName = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                while (c.moveToNext()) {
                    if (c.getString(iMime) != DocumentsContract.Document.MIME_TYPE_DIR) continue
                    val got = if (iName >= 0) c.getString(iName) else null
                    if (got.equals(name, ignoreCase = true)) {
                        return@use DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(iId))
                    }
                }
                null
            }
        }.getOrNull()
        if (found != null) return found
        return runCatching {
            DocumentsContract.createDocument(
                ctx.contentResolver, parent, DocumentsContract.Document.MIME_TYPE_DIR, name,
            )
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

    /** Что сохранить и под каким расширением (0.4.69).
     *
     *  Каталог помечает упакованные ссылки «+zip», и файл приходит архивом с
     *  книжным расширением. Разворачиваем один файл книги и сохраняем под его
     *  собственным расширением. Не вышло (внутри не книга, архив битый, запись
     *  больше потолка) — сохраняем как есть, но с честным `.zip`: читалка
     *  открывает архив по содержимому, а имя больше не врёт.
     *
     *  Решаем по СОДЕРЖИМОМУ, а не по типу ссылки: архив — это первые байты PK,
     *  как и везде у нас. Тип ссылки врёт и сам (flibusta отдаёт pdf как
     *  application/pdf файлом, а fb2 и txt — архивом под тем же «application/
     *  fb2+zip»/«txt+zip»), а содержимое не врёт никогда. */
    fun honestFile(ctx: Context, fmt: OpdsFormat, bytes: ByteArray): Pair<ByteArray, String> {
        // 06.12.2026: сначала проверяем, что архив ДОШЁЛ ЦЕЛИКОМ. Обрезанный zip
        // (сервер отдал половину файла) выглядит как скачанная книга, а при
        // открытии говорит «формат не поддерживается или файл повреждён» —
        // ровно так Серж и попал: на полке лежали 787 457 байт вместо полной
        // книги. Центральный каталог zip лежит в конце файла, его подпись
        // (PK\x05\x06) и ищем.
        if (BookParser.isZip(bytes) && !zipComplete(bytes)) {
            Diag.log(ctx, "opds", "книга пришла обрезанной: архив ${bytes.size} байт без конца архива")
            throw OpdsException("файл пришёл не целиком — сервер оборвал загрузку, попробуй ещё раз")
        }
        // 06.12.2026: имя формата врёт и в ОБРАТНУЮ сторону — не архив под
        // книжным расширением, а голая книга под чужим. Домашний каталог Сержа
        // отдал FB2, помеченный как EPUB: файл лёг «.epub», а читалка выбирает
        // разбор ПО РАСШИРЕНИЮ и говорила «формат не поддерживается или файл
        // повреждён» — книга целая, а открыть нельзя. Смотрим на содержимое и
        // пишем в имени правду; дальше читалка открывает её своим разбором.
        if (fmt.ext in zippedFormats) {
            if (BookParser.isZip(bytes)) return bytes to fmt.ext
            val real = realExtOf(bytes)
            if (real != null && real != fmt.ext) {
                Diag.log(ctx, "opds", "каталог пометил книгу как ${fmt.ext}, внутри $real — сохраняю $real")
                return bytes to real
            }
            return bytes to fmt.ext
        }
        if (!BookParser.isZip(bytes)) return bytes to fmt.ext
        val inner = BookParser.unpackBookFile(bytes)
        if (inner == null) {
            Diag.log(
                ctx, "opds",
                "книга пришла архивом, а книги внутри нет (${bytes.size} байт) — сохраняю как .zip"
            )
            return bytes to ".zip"
        }
        Diag.log(
            ctx, "opds",
            "книга пришла архивом ${fmt.ext} — разворачиваю: ${bytes.size} → ${inner.first.size} байт, ${inner.second}"
        )
        return inner
    }

    /** То же решение, но когда книга уже лежит файлом (06.12.2026). В байты
     *  читаем только архив под разбор: он содержит одну книгу и большим не
     *  бывает, а всё остальное переносим потоком. */
    private fun honestFile(
        ctx: Context,
        fmt: OpdsFormat,
        source: File,
    ): Pair<Payload, String> {
        val head = readHead(source, 4096)
        val zip = BookParser.isZip(head)
        if (zip && !zipCompleteFile(source)) {
            Diag.log(ctx, "opds", "книга пришла обрезанной: архив ${source.length()} байт без конца архива")
            throw OpdsException("файл пришёл не целиком — сервер оборвал загрузку, попробуй ещё раз")
        }
        if (fmt.ext in zippedFormats) {
            if (zip) return Payload.Streamed(source) to fmt.ext
            val real = realExtOf(head)
            if (real != null && real != fmt.ext) {
                Diag.log(ctx, "opds", "каталог пометил книгу как ${fmt.ext}, внутри $real — сохраняю $real")
                return Payload.Streamed(source) to real
            }
            return Payload.Streamed(source) to fmt.ext
        }
        if (!zip) return Payload.Streamed(source) to fmt.ext
        val bytes = source.readBytes()
        val inner = BookParser.unpackBookFile(bytes)
        if (inner == null) {
            Diag.log(ctx, "opds", "книга пришла архивом, а книги внутри нет (${bytes.size} байт) — сохраняю как .zip")
            return Payload.Streamed(source) to ".zip"
        }
        Diag.log(
            ctx, "opds",
            "книга пришла архивом ${fmt.ext} — разворачиваю: ${bytes.size} → ${inner.first.size} байт, ${inner.second}"
        )
        return Payload.Bytes(inner.first) to inner.second
    }

    /** Первые [n] байт файла — по ним узнаём формат, не читая книгу целиком. */
    private fun readHead(f: File, n: Int): ByteArray {
        val size = minOf(f.length(), n.toLong()).toInt()
        if (size <= 0) return ByteArray(0)
        val out = ByteArray(size)
        f.inputStream().use { it.read(out) }
        return out
    }

    /** Дошёл ли zip целиком, когда он лежит файлом: смотрим только конец. */
    private fun zipCompleteFile(f: File): Boolean {
        val len = f.length()
        if (len < 4) return false
        val tail = minOf(len, 66L * 1024).toInt()
        val buf = ByteArray(tail)
        java.io.RandomAccessFile(f, "r").use { raf ->
            raf.seek(len - tail)
            raf.readFully(buf)
        }
        for (i in buf.size - 4 downTo 0) {
            if (buf[i] == 0x50.toByte() && buf[i + 1] == 0x4B.toByte() &&
                buf[i + 2] == 0x05.toByte() && buf[i + 3] == 0x06.toByte()
            ) return true
        }
        return false
    }

    /** Дошёл ли zip целиком: ищем подпись конца центрального каталога
     *  (`PK\x05\x06`) в последних 66 КБ — по формату она не может быть дальше
     *  (комментарий архива не длиннее 64 КБ). 06.12.2026. */
    private fun zipComplete(bytes: ByteArray): Boolean {
        val from = maxOf(0, bytes.size - 66 * 1024)
        for (i in bytes.size - 4 downTo from) {
            if (bytes[i] == 0x50.toByte() && bytes[i + 1] == 0x4B.toByte() &&
                bytes[i + 2] == 0x05.toByte() && bytes[i + 3] == 0x06.toByte()
            ) return true
        }
        return false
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

    private fun uniqueFile(dir: File, base: String, ext: String): File {
        var f = File(dir, base + ext)
        var n = 1
        while (f.exists()) {
            f = File(dir, "$base ($n)$ext")
            n++
        }
        return f
    }

    /** Имя файла из названия книги: буквы, цифры и безобидная пунктуация;
     *  пустое — «book». Длина ограничена, чтобы длинные названия не упирались
     *  в предел файловой системы. */
    fun safeName(s: String): String {
        val clean = s.replace(Regex("[^\\p{L}\\p{N}._ -]"), "_").trim().trim('.').take(90)
        return clean.ifBlank { "book" }
    }
}
