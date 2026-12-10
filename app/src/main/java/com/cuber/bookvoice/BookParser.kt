package com.cuber.bookvoice

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/**
 * Разбор книги из байтов по имени файла. Поддерживает FB2, TXT, ZIP
 * (внутри ищет первую книгу .fb2/.txt/.epub), EPUB, PDF (текстовый слой),
 * DOCX/ODT (Word и OpenDocument, см. [OfficeParser]) и HTML.
 */
object BookParser {

    fun parse(fileName: String, data: ByteArray): BookDocument? {
        val byExt = parseByExt(fileName, data)
        if (byExt != null) return byExt
        // У пустого или повреждённого офисного документа служебный XML
        // не должен стать текстом книги при повторном разборе как ZIP.
        if (fileName.endsWith(".docx", ignoreCase = true) && isOfficePackage(data, docx = true) ||
            fileName.endsWith(".odt", ignoreCase = true) && isOfficePackage(data, docx = false)
        ) return null
        // 06.12.2026: расширение может врать — каталог пометил книгу EPUB, а
        // внутри FB2 (или наоборот). Тогда по расширению разбор не находит своё
        // и говорит «формат не поддерживается», хотя книга целая. Пробуем ещё
        // раз по СОДЕРЖИМОМУ: так открываются и книги, которые уже лежат на
        // полке с неверным именем, без повторного скачивания.
        return parseByContent(data)
    }

    /** Разбор по первым байтам, без опоры на имя файла (06.12.2026). */
    private fun parseByContent(data: ByteArray): BookDocument? {
        if (data.isEmpty()) return null
        if (isZip(data)) return tryParse { parseEpub(data) ?: parseZip(data) }
        val head = String(data, 0, minOf(data.size, 4096), Charsets.UTF_8)
        return when {
            head.contains("<FictionBook", ignoreCase = true) -> tryParse { parseFb2(data) }
            head.trimStart().startsWith("%PDF") -> tryParse { PdfParser.parse(data) }
            head.contains("<html", ignoreCase = true) ||
                head.contains("<!doctype html", ignoreCase = true) -> tryParse { HtmlParser.parse(data) }
            else -> null
        }
    }

    private fun parseByExt(fileName: String, data: ByteArray): BookDocument? {
        if (data.isEmpty()) return null
        // Заметки о разборе — про ЭТУ книгу: старые значения сбили бы с толку
        // журнал (см. MainActivity.lastOpenWhy).
        lastFb2Error = null
        lastRepairNote = null
        val lower = fileName.lowercase(Locale.ROOT)
        // 0.4.70: файл описания flibusta (см. [FBD_EXT]) — не книга: в нём одни
        // метаданные и ни одной главы. Разобравшись как FB2, он открылся бы
        // пустой книгой, поэтому честно говорим «не читается».
        if (lower.endsWith(FBD_EXT)) return null
        // DOCX и ODT — ТОЖЕ zip, и раскладка у них другая. Проверяем их по
        // расширению ДО общей zip-ветки: иначе epub-парсер не найдёт у них
        // META-INF/container.xml, отвалится в parseZip, тот возьмёт первую
        // запись архива ([Content_Types].xml), прочитает её как «текст» — и
        // книга откроется мусором вместо «формат не читается». Обычный ZIP
        // читаем по-прежнему, если ему дали офисное расширение по ошибке.
        if (lower.endsWith(".docx")) {
            return tryParse { OfficeParser.parseDocx(data) }
        }
        if (lower.endsWith(".odt")) {
            return tryParse { OfficeParser.parseOdt(data) }
        }
        // HTML читается как есть: текст в файле готов, снимаем разметку.
        // (.xhtml здесь — САМОСТОЯТЕЛЬНЫЙ файл; главы внутри EPUB идут другим
        // путём, через parseEpub, и сюда не попадают.)
        if (lower.endsWith(".html") || lower.endsWith(".htm") || lower.endsWith(".xhtml")) {
            return tryParse { HtmlParser.parse(data) }
        }
        // EPUB — тоже zip; пробуем сначала его (быстро отвалится, если внутри
        // архива нет META-INF/container.xml), иначе ищем fb2/txt как раньше.
        if (isZip(data)) return tryParse { parseEpub(data) ?: parseZip(data) }
        return when {
            lower.endsWith(".pdf") -> PdfParser.parse(data)
            lower.endsWith(".fb2") -> parseFb2(data)
            lower.endsWith(".xml") -> parseFb2(data) ?: parseTxt(decodeText(data))
            lower.endsWith(".txt") -> parseTxt(decodeText(data))
            lower.endsWith(".zip") -> parseZip(data)
            else -> {
                if (looksBinary(data)) null
                else tryParse { parseFb2(data) } ?: parseTxt(decodeText(data))
            }
        }
    }

    internal fun isZip(data: ByteArray): Boolean =
        data.size >= 4 && data[0] == 'P'.code.toByte() &&
            data[1] == 'K'.code.toByte() &&
            (data[2] == 3.toByte() || data[2] == 5.toByte() || data[2] == 7.toByte())

    private fun looksBinary(data: ByteArray): Boolean {
        var zero = 0
        for (b in data) if (b == 0.toByte()) zero++
        return data.size > 0 && zero * 20 > data.size
    }

    // ---------------- Чтение архива по центральному каталогу ----------------

    /** Одна запись архива, уже распакованная в память. */
    private class ZipItem(val name: String, val bytes: ByteArray)

    private fun sig(b: ByteArray, at: Int, a: Int, c: Int, d: Int, e: Int): Boolean =
        at >= 0 && at + 3 < b.size &&
            b[at] == a.toByte() && b[at + 1] == c.toByte() &&
            b[at + 2] == d.toByte() && b[at + 3] == e.toByte()

    private fun le16(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xff) or ((b[at + 1].toInt() and 0xff) shl 8)

    private fun le32(b: ByteArray, at: Int): Long =
        (b[at].toLong() and 0xff) or
            ((b[at + 1].toLong() and 0xff) shl 8) or
            ((b[at + 2].toLong() and 0xff) shl 16) or
            ((b[at + 3].toLong() and 0xff) shl 24)

    /**
     * Прочитать нужные записи архива ЧЕРЕЗ ЦЕНТРАЛЬНЫЙ КАТАЛОГ (06.12.2026).
     *
     * Зачем не [ZipInputStream]. Книга с домашнего каталога Сержа пришла
     * правильным EPUB, но с записью `mimetype`, положенной без сжатия и с
     * признаком «размер в конце» (data descriptor). По спецификации это
     * допустимо, .NET и Android такой архив открывают, а `java.util.zip.
     * ZipInputStream` отказывается на первой же записи: «only DEFLATED entries
     * can have EXT descriptor». Разбор падал, и книга не открывалась с
     * сообщением «формат не поддерживается или файл повреждён», хотя файл целый.
     *
     * Центральный каталог лежит в конце архива и знает размеры и смещения всех
     * записей заранее, поэтому такие архивы читаются штатно.
     *
     * [accept] — какие записи вообще распаковывать (шрифты и картинки EPUB нам
     * не нужны и в память не попадают). [maxEntry] — потолок на одну запись.
     * null — центральный каталог не разобрать (тогда вызывающий берёт прежний
     * путь через ZipInputStream).
     */
    private fun zipItems(
        data: ByteArray,
        maxEntry: Int,
        accept: (String) -> Boolean,
    ): List<ZipItem>? {
        if (data.size < 22) return null
        // Подпись конца центрального каталога (PK\x05\x06) ищем в последних
        // 66 КБ: комментарий архива не длиннее 64 КБ.
        var eocd = -1
        val from = maxOf(0, data.size - 66 * 1024)
        for (i in data.size - 22 downTo from) {
            if (sig(data, i, 0x50, 0x4B, 0x05, 0x06)) {
                eocd = i
                break
            }
        }
        if (eocd < 0) return null
        val total = le16(data, eocd + 10)
        val cdSize = le32(data, eocd + 12)
        val cdOff = le32(data, eocd + 16)
        // ZIP64 (0xffff/0xffffffff) книжными архивами не бывает; если пришёл —
        // отдаём прежнему пути.
        if (total == 0xffff || cdSize > data.size || cdOff > data.size) return null
        var p = cdOff.toInt()
        val out = ArrayList<ZipItem>()
        for (n in 0 until total) {
            if (p + 46 > data.size || !sig(data, p, 0x50, 0x4B, 0x01, 0x02)) break
            val method = le16(data, p + 10)
            val compSize = le32(data, p + 20)
            val nameLen = le16(data, p + 28)
            val extraLen = le16(data, p + 30)
            val commentLen = le16(data, p + 32)
            val localOff = le32(data, p + 42)
            if (p + 46 + nameLen > data.size) break
            val name = runCatching { String(data, p + 46, nameLen, Charsets.UTF_8) }.getOrDefault("")
            p += 46 + nameLen + extraLen + commentLen
            if (name.isEmpty() || name.endsWith("/")) continue
            if (!accept(name.lowercase(Locale.ROOT))) continue
            val bytes = readZipEntry(data, localOff.toInt(), method, compSize, maxEntry)
            if (bytes != null) out.add(ZipItem(name, bytes))
        }
        return out
    }

    /** Распаковать одну запись по её смещению в файле. */
    private fun readZipEntry(
        data: ByteArray,
        localOff: Int,
        method: Int,
        compSize: Long,
        maxEntry: Int,
    ): ByteArray? {
        if (localOff < 0 || localOff > data.size - 30) return null
        if (!sig(data, localOff, 0x50, 0x4B, 0x03, 0x04)) return null
        val nameLen = le16(data, localOff + 26)
        val extraLen = le16(data, localOff + 28)
        val start = localOff + 30 + nameLen + extraLen
        if (compSize < 0 || compSize > maxEntry.toLong()) return null
        val end = start + compSize.toInt()
        if (end > data.size || start < 0) return null
        val raw = data.copyOfRange(start, end)
        if (method == 0) return raw
        if (method != 8) return null
        return runCatching {
            val inf = java.util.zip.Inflater(true)
            try {
                inf.setInput(raw)
                val out = java.io.ByteArrayOutputStream(maxOf(compSize.toInt() * 3, 8192))
                val buf = ByteArray(64 * 1024)
                while (!inf.finished()) {
                    val n = inf.inflate(buf)
                    if (n == 0) break
                    if (out.size() + n > maxEntry) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            } finally {
                inf.end()
            }
        }.getOrNull()
    }

    // ---------------- Быстрые метаданные (название/автор) ----------------

    data class BookMeta(
        val title: String?,
        val author: String?,
        val annotation: String? = null,
        // msg6042: серия книги и номер в ней — тег <sequence> внутри <title-info>
        // (там же, где автор и название). Номер держим строкой: в FB2 он бывает
        // «1.5» или пустым, а его ещё и показывать словами («книга 2»).
        val series: String? = null,
        val seriesNo: String? = null,
    )

    /** Не разбираем всю книгу — только вытаскиваем название, автора и аннотацию
     *  для полки и окна «Информация о книге». */
    fun peekMeta(fileName: String, data: ByteArray): BookMeta? {
        if (data.isEmpty()) return null
        val lower = fileName.lowercase(Locale.ROOT)
        // DOCX/ODT — тоже zip, но их опись лежит в своём месте. Разбираем по
        // расширению раньше общей zip-ветки: та назвала бы книгу по имени
        // внутренней записи ([Content_Types].xml) — на полке вышло бы «файл».
        if (lower.endsWith(".docx")) {
            return tryParse { OfficeParser.peekDocx(data) }
                ?: if (isOfficePackage(data, docx = true)) null else tryParse { zipMeta(data) }
        }
        if (lower.endsWith(".odt")) {
            return tryParse { OfficeParser.peekOdt(data) }
                ?: if (isOfficePackage(data, docx = false)) null else tryParse { zipMeta(data) }
        }
        if (lower.endsWith(".html") || lower.endsWith(".htm") || lower.endsWith(".xhtml")) {
            return tryParse { HtmlParser.peek(data) }
        }
        // EPUB-метаданные проверяем первыми: иначе zipMeta принял бы
        // META-INF/container.xml за книгу и назвал бы её «container».
        // tryParse обязателен: данные бывают УСЕЧЁННЫМИ (полка читает только
        // начало файла, см. META_PREFIX), а разбор архива на обрыве бросает
        // EOFException — см. nextEntry. Разбор метаданных не имеет права ронять
        // приложение (msg6161).
        if (isZip(data)) return tryParse { epubPeekMeta(data) ?: zipMeta(data) }
        return when {
            lower.endsWith(".fb2") || lower.endsWith(".xml") ->
                metaFromText(data.copyOfRange(0, minOf(data.size, META_PREFIX)))
            else -> null
        }
    }

    /** Следующая запись архива; null — конец файла ИЛИ обрыв.
     *  msg6161: полка читает у книги только начало ([META_PREFIX]), поэтому в
     *  zip-ветку приходит усечённый массив. На обрыве `nextEntry` дочитывает
     *  остаток текущей записи (`closeEntry`) и бросает EOFException «Unexpected
     *  end of ZLIB input stream» — раньше оно улетало в сторож падений
     *  (BookVoiceApp) и клало процесс целиком: приложение перезапускалось,
     *  полка снова сканировала и падала опять — «падает и запускается по кругу».
     *  Обрыв для нас просто конец архива: что успели прочитать, то и наше. */
    private fun nextEntry(zis: ZipInputStream): ZipEntry? = try {
        zis.nextEntry
    } catch (_: Exception) {
        null
    }

    /** Достаточно опознать структуру пакета, даже если на полке прочитан лишь префикс файла. */
    private fun isOfficePackage(data: ByteArray, docx: Boolean): Boolean {
        ZipInputStream(ByteArrayInputStream(data)).use { zis ->
            while (true) {
                val entry = nextEntry(zis) ?: return false
                if (entry.isDirectory) continue
                val name = normName(entry.name)
                if (docx) {
                    if (name == "[content_types].xml" || name == "word/document.xml") return true
                } else {
                    if (name == "content.xml") return true
                    if (name == "mimetype" && String(readPrefix(zis, 64), Charsets.US_ASCII) ==
                        "application/vnd.oasis.opendocument.text") return true
                }
            }
        }
    }

    private fun zipMeta(data: ByteArray): BookMeta? {
        var fb2: BookMeta? = null
        var anyTxt: BookMeta? = null
        ZipInputStream(ByteArrayInputStream(data)).use { zis ->
            var entry = nextEntry(zis)
            while (entry != null && fb2 == null) {
                if (!entry.isDirectory) {
                    val en = entry.name.lowercase(Locale.ROOT)
                    val isBook = en.endsWith(".fb2") || en.endsWith(".xml") || en.endsWith(".txt")
                    if (isBook) {
                        // Читаем только начало записи: метаданные FB2 лежат в начале.
                        val prefix = readPrefix(zis, META_PREFIX)
                        val base = cleanBookName(entry.name)
                        if (en.endsWith(".fb2") || en.endsWith(".xml")) {
                            val m = metaFromText(prefix)
                            // Своего названия внутри не нашлось (битый или
                            // неполный архив) — берём имя записи: у книг,
                            // скачанных как download.fb2.zip, все строки полки
                            // иначе звучали бы одинаково (жалоба Сержа
                            // 12.10.2026).
                            val title = m?.title?.takeIf { it.isNotBlank() }
                                ?: soleFb2Title(data) ?: base
                            fb2 = BookMeta(title, m?.author, m?.annotation, m?.series, m?.seriesNo)
                        } else if (anyTxt == null) {
                            // У TXT названия нет — показываем имя файла внутри архива.
                            anyTxt = BookMeta(base, null)
                        }
                    }
                }
                entry = nextEntry(zis)
            }
        }
        return fb2 ?: anyTxt
    }

    private fun readPrefix(zis: ZipInputStream, max: Int): ByteArray {
        val buf = ByteArray(64 * 1024)
        val out = java.io.ByteArrayOutputStream()
        var total = 0
        try {
            while (total < max) {
                val n = zis.read(buf, 0, minOf(buf.size, max - total))
                if (n < 0) break
                if (n > 0) {
                    out.write(buf, 0, n)
                    total += n
                }
            }
        } catch (_: Exception) {
            // Обрыв записи на усечённом файле (msg6161) — отдаём прочитанное:
            // метаданные FB2 лежат в начале, их обычно хватает.
        }
        return out.toByteArray()
    }

    /** Имя файла внутри архива без пути и расширения — запасное «название». */
    private fun cleanBookName(entryName: String): String {
        val base = entryName.substringAfterLast('/').trim()
        val dot = base.lastIndexOf('.')
        val noExt = if (dot > 0) base.substring(0, dot) else base
        return noExt.trim().takeIf { it.isNotBlank() } ?: base
    }

    /** Название по имени файла ВНУТРИ архива, когда в самом fb2 названия нет
     *  (битый или неполный архив). Годится только ЕДИНСТВЕННЫЙ `.fb2`: у книги из
     *  нескольких файлов имя наугад назвало бы её чужой частью. Имя записи видно и
     *  у неполного архива — перечисление идёт по заголовкам, — а подчёркивания
     *  читаем как пробелы. Мусор отбрасываем правилом полки
     *  ([BookRecord.usableTitle]): лучше тогда имя файла снаружи, чем «download». */
    private fun soleFb2Title(data: ByteArray): String? {
        var name: String? = null
        var count = 0
        ZipInputStream(ByteArrayInputStream(data)).use { zis ->
            var entry = nextEntry(zis)
            while (entry != null) {
                if (!entry.isDirectory && entry.name.lowercase(Locale.ROOT).endsWith(".fb2")) {
                    count++
                    if (count > 1) return null
                    name = entry.name
                }
                entry = nextEntry(zis)
            }
        }
        val title = name?.let { cleanBookName(it).replace('_', ' ').trim() } ?: return null
        return title.takeIf { BookRecord.usableTitle(it) }
    }

    private fun metaFromText(prefix: ByteArray): BookMeta? {
        val t = decodeText(prefix)
        val title = bookTitleRe.find(t)?.groupValues?.get(1)
            ?.let { unescape(it.trim()) }?.takeIf { it.isNotBlank() }
        val authorBlock = authorRe.find(t)?.value
        var author: String? = null
        if (authorBlock != null) {
            val names = nameRe.findAll(authorBlock)
                .map { unescape(it.groupValues[1].trim()) }
                .filter { it.isNotEmpty() }
                .toList()
            if (names.isNotEmpty()) author = names.joinToString(" ")
        }
        // Аннотация FB2 живёт в <description><annotation>. Внутри — теги
        // абзацев (<p>): снимаем их, потом сущности и схлопываем пробелы,
        // чтобы для окна «Информация» получился сплошной читаемый текст.
        val ann = annotationRe.find(t)?.let { m ->
            unescape(stripTags(m.groupValues[1])).replace(Regex("\\s+"), " ").trim()
        }?.takeIf { it.isNotEmpty() }
        // msg6042: серия. Атрибуты name и number могут стоять в любом порядке,
        // поэтому тег достаём целиком, а атрибуты ищем в нём по отдельности.
        // Серия без имени (бывает у самодельных fb2) нам не серия.
        val seqTag = sequenceTagRe.find(t)?.value
        val series = seqTag?.let { xmlAttr(it, "name") }?.takeIf { it.isNotBlank() }
        val seriesNo = if (series == null) null
        else seqTag?.let { xmlAttr(it, "number") }?.takeIf { it.isNotBlank() }
        if (title == null && author == null && ann == null && series == null) return null
        return BookMeta(title, author, ann, series, seriesNo)
    }

    /** Значение атрибута XML по имени, с раскрытием сущностей. */
    private fun xmlAttr(tag: String, name: String): String? =
        Regex("\\b$name\\s*=\\s*[\"']([^\"']*)[\"']", RegexOption.IGNORE_CASE)
            .find(tag)?.groupValues?.get(1)?.let { unescape(it.trim()) }

    /** Может ли имя файла нести серию: она живёт только в fb2 (и в архиве с
     *  fb2 внутри). У pdf/docx/txt брать её неоткуда. */
    fun canCarrySeries(fileName: String): Boolean {
        val lower = fileName.lowercase(Locale.ROOT)
        return lower.endsWith(".fb2") || lower.endsWith(".xml") || lower.endsWith(".zip")
    }

    internal fun unescape(s: String): String = s
        .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&apos;", "'")
        .replace("&nbsp;", " ")
        .replace("&mdash;", "—").replace("&ndash;", "–")
        .replace("&laquo;", "«").replace("&raquo;", "»")
        .replace("&ldquo;", "“").replace("&rdquo;", "”")
        .replace("&lsquo;", "‘").replace("&rsquo;", "’")
        .replace("&hellip;", "…").replace("&middot;", "·")
        .replace("&shy;", "").replace("&copy;", "©")
        .replace(Regex("&#(\\d+);")) { m ->
            m.groupValues[1].toIntOrNull()?.let { String(Character.toChars(it)) } ?: m.value
        }
        .replace(Regex("&#[xX]([0-9a-fA-F]+);")) { m ->
            m.groupValues[1].toIntOrNull(16)?.let { String(Character.toChars(it)) } ?: m.value
        }

    private val bookTitleRe = Regex(
        "<book-title[^>]*>(.*?)</book-title>",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )
    private val authorRe = Regex(
        "<author>.*?</author>",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )
    private val nameRe = Regex(
        "<(?:first-name|last-name|middle-name)[^>]*>(.*?)</(?:first-name|last-name|middle-name)>",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )
    private val annotationRe = Regex(
        "<annotation[^>]*>(.*?)</annotation>",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )
    /** Тег серии FB2 целиком (атрибуты разбираем отдельно — порядок их свободен). */
    private val sequenceTagRe = Regex("<sequence\\b[^>]*>", RegexOption.IGNORE_CASE)

    /** Сколько байт начала файла разбираем ради метаданных. internal: тем же
     *  пределом ограничивает чтение дозаполнение серии на полке (msg6042). */
    internal const val META_PREFIX = 256 * 1024

    /** Сколько первых абзацев главы считаем возможным заголовком и сверяем с
     *  названием (29.10.2026). Заголовок в книге — одна-три строки, больше не
     *  бывает; дальше сверять незачем. */
    private const val HEADING_PARAS_MAX = 4

    internal inline fun <T> tryParse(block: () -> T?): T? = try {
        block()
    } catch (_: Exception) {
        null
    }

    // ---------------- TXT ----------------

    private val headingRe = Regex(
        "^(?:глава|часть|книга|пролог|эпилог|том|chapter|part)\\b.*",
        RegexOption.IGNORE_CASE,
    )

    private fun parseTxt(text: String): BookDocument {
        val norm = text.replace("\r\n", "\n").replace('\r', '\n')
        val blocks = norm.split(Regex("\n\\s*\n")).map { it.trim() }.filter { it.isNotEmpty() }
        val chapters = ArrayList<Chapter>()
        var curTitle: String? = null
        val curParagraphs = ArrayList<String>()

        fun close() {
            val s = TextSplit.fromParagraphs(curParagraphs)
            if (s.isNotEmpty()) chapters.add(Chapter(curTitle?.takeIf { it.isNotEmpty() }, s))
            curTitle = null
            curParagraphs.clear()
        }

        for (block in blocks) {
            val singleLine = !block.contains('\n')
            if (singleLine && block.length <= 70 && headingRe.containsMatchIn(block)) {
                close()
                curTitle = block.trim().trimEnd(' ', ':', '.', '…')
            } else {
                curParagraphs.add(block.replace('\n', ' ').trim())
            }
        }
        close()
        return BookDocument(null, null, chapters)
    }

    // ---------------- ZIP ----------------

    /** Потолок распаковки одной записи архива. Архив приходит из чужого
     *  каталога и может развернуться во что угодно, а памяти у нас не
     *  бесконечно: книга в 64 МБ — это уже подозрительно (fb2 такого размера
     *  не бывает), и лучше оставить файл архивом, чем уронить приложение. */
    private const val UNPACK_MAX = 64 * 1024 * 1024

    /** Расширения, которые бывают в упаковках каталога, и как их сохранять:
     *  `.htm` пишем как `.html`. Порядок = предпочтение (первое, что нашли,
     *  побеждает только внутри своего ранга). `.xml` здесь НАМЕРЕННО нет: под
     *  него маскируются чужие архивы, которые сами являются форматом, —
     *  META-INF/container.xml у EPUB, word/document.xml у DOCX,
     *  `[Content_Types].xml` у OOXML. Приняв такую запись за книгу, мы
     *  сохранили бы обломок вместо книги. */
    /** Служебный файл описания flibusta: `.fbd` — это FB2, в котором есть только
     *  `<description>` (название, автор, аннотация), но нет ни одной главы.
     *  Лежит в архиве рядом с самой книгой и книгой не является (см. [parseZip]). */
    internal const val FBD_EXT = ".fbd"

    private val UNPACK_EXT = listOf(
        ".fb2" to ".fb2",
        ".html" to ".html",
        ".htm" to ".html",
        ".txt" to ".txt",
        ".rtf" to ".rtf",
        ".pdf" to ".pdf",
    )

    /**
     * Книга внутри архива, пришедшего вместо файла: байты и расширение.
     *
     * Нужна там, где файл надо СОХРАНИТЬ честно, а не просто прочитать
     * ([CatalogActivity] при скачивании из каталога). flibusta помечает такие
     * ссылки «+zip» (fb2+zip, txt+zip, html+zip, rtf+zip) и отдаёт
     * `application/zip` с именем «Название.fb2.zip»; мы писали это под книжным
     * расширением — .fb2, внутри которого архив. Внутри BookVoice это не мешало
     * (архив определяется по содержимому, [isZip]), но в папке и на Диске файл
     * врал о себе, и любая другая программа видела архив.
     *
     * null — книги внутри нет или архив битый: тогда файл сохраняют архивом.
     *
     * Картинки, которые лежат в упаковке рядом с книгой (у txt и html на
     * flibusta это обложка и иллюстрации), не сохраняем: текст книги целиком в
     * самом файле, а картинки мы всё равно не показываем. Служебный файл
     * `.fbd` (см. [FBD_EXT]) тоже не книга и в списке расширений его нет.
     */
    fun unpackBookFile(data: ByteArray): Pair<ByteArray, String>? {
        if (!isZip(data)) return null
        // 06.12.2026: сначала по центральному каталогу (см. [zipItems]).
        zipItems(data, UNPACK_MAX) { name -> UNPACK_EXT.any { name.endsWith(it.first) } }?.let { items ->
            var best: Pair<ByteArray, String>? = null
            var bestRank = UNPACK_EXT.size
            for (it in items) {
                val en = it.name.lowercase(Locale.ROOT)
                val rank = UNPACK_EXT.indexOfFirst { en.endsWith(it.first) }
                if (rank in 0 until bestRank) {
                    best = it.bytes to UNPACK_EXT[rank].second
                    bestRank = rank
                    if (rank == 0) break
                }
            }
            return best
        }
        var best: Pair<ByteArray, String>? = null
        var bestRank = UNPACK_EXT.size
        ZipInputStream(ByteArrayInputStream(data)).use { zis ->
            var entry = nextEntry(zis)
            while (entry != null) {
                if (!entry.isDirectory) {
                    val en = entry.name.lowercase(Locale.ROOT)
                    val rank = UNPACK_EXT.indexOfFirst { en.endsWith(it.first) }
                    if (rank in 0 until bestRank) {
                        val bytes = readCapped(zis, UNPACK_MAX) ?: return null
                        best = bytes to UNPACK_EXT[rank].second
                        bestRank = rank
                        // Верхний ранг — это FB2: лучше уже не будет.
                        if (rank == 0) return@use
                    }
                }
                entry = nextEntry(zis)
            }
        }
        return best
    }

    /** Прочитать запись архива целиком, но не больше [max] байт. null — запись
     *  больше потолка или оборвалась: и то и другое значит «книги тут нет». */
    private fun readCapped(zis: ZipInputStream, max: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = try {
                zis.read(buf)
            } catch (_: Exception) {
                return null
            }
            if (n < 0) break
            if (out.size() + n > max) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /**
     * Найти внутри архива любую читаемую книжку: .fb2, .txt, .xml или даже
     * вложенный архив. Не обрывается на первом попавшемся битом файле —
     * предпочитает корректный FB2, иначе берёт первый любой удавшийся файл.
     */
    private fun parseZip(data: ByteArray): BookDocument? {
        // 06.12.2026: сначала по центральному каталогу (см. [zipItems]) — им
        // читаются архивы, которые ZipInputStream отвергает с «only DEFLATED
        // entries can have EXT descriptor».
        zipItems(data, UNPACK_MAX) { name -> !name.endsWith(FBD_EXT) }?.let { items ->
            var fb2: BookDocument? = null
            var any: BookDocument? = null
            for (it in items) {
                if (fb2 != null) break
                val en = it.name.lowercase(Locale.ROOT)
                val bytes = it.bytes
                if (bytes.isEmpty()) continue
                when {
                    en.endsWith(".fb2") || en.endsWith(".xml") -> {
                        val d = parseFb2(bytes) ?: if (en.endsWith(".xml")) {
                            parseTxt(decodeText(bytes))
                        } else {
                            null
                        }
                        if (d != null) fb2 = d
                    }
                    any == null -> any = tryParse { parse(it.name, bytes) }
                }
            }
            return fb2 ?: any
        }
        var fb2: BookDocument? = null
        var any: BookDocument? = null
        ZipInputStream(ByteArrayInputStream(data)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null && fb2 == null) {
                if (!entry.isDirectory) {
                    val en = entry.name.lowercase(Locale.ROOT)
                    // 0.4.70 (архив «Жизнь в поместье» от Сергея): рядом с книгой
                    // flibusta кладёт СЛУЖЕБНЫЙ файл описания `.fbd` — а это
                    // настоящий FB2 из одной `<description>`: название, автор,
                    // аннотация, ни одной главы. Идёт он ПЕРВОЙ записью архива,
                    // разбирается как FB2 и закрывал дорогу самой книге: она
                    // открывалась пустой. Файл описания книгой не считаем.
                    if (en.endsWith(FBD_EXT)) {
                        entry = zis.nextEntry
                        continue
                    }
                    val bytes = zis.readBytes()
                    if (bytes.isEmpty()) {
                        entry = zis.nextEntry
                        continue
                    }
                    when {
                        en.endsWith(".fb2") || en.endsWith(".xml") -> {
                            val d = parseFb2(bytes) ?: if (en.endsWith(".xml")) {
                                parseTxt(decodeText(bytes))
                            } else {
                                null
                            }
                            if (d != null) fb2 = d
                        }
                        any == null -> any = tryParse { parse(entry.name, bytes) }
                    }
                }
                entry = zis.nextEntry
            }
        }
        return fb2 ?: any
    }

    // ---------------- EPUB ----------------

    private data class OpfItem(val href: String, val mediaType: String, val properties: String)

    private const val CONTAINER_PATH = "meta-inf/container.xml"
    private val EPUB_TEXT_EXT = listOf(".xhtml", ".html", ".htm", ".opf", ".ncx", ".xml")
    private val opfItemRe = Regex("<item\\b[^>]*>", RegexOption.DOT_MATCHES_ALL)
    private val opfItemrefRe = Regex("<itemref\\b[^>]*>", RegexOption.DOT_MATCHES_ALL)
    private val opfSpineRe = Regex("<spine\\b[^>]*>", RegexOption.DOT_MATCHES_ALL)

    /** EPUB — zip с книгой: контейнер указывает на OPF, OPF описывает порядок
     *  глав (spine), каждая глава — отдельный XHTML-файл. */
    private fun parseEpub(data: ByteArray): BookDocument? {
        val files = epubFiles(data)
        val container = files[CONTAINER_PATH] ?: return null
        val opfRel = containerRootfile(container) ?: return null
        val opfKey = normName(opfRel)
        val opfText = files[opfKey]?.let { decodeText(it) } ?: return null
        val opfDir = opfKey.substringBeforeLast('/', "")

        // Манифест (id -> файл) и порядок чтения глав (spine).
        val manifest = HashMap<String, OpfItem>()
        for (m in opfItemRe.findAll(opfText)) {
            val id = attr(m.value, "id") ?: continue
            val href = attr(m.value, "href") ?: continue
            manifest[id] = OpfItem(
                href = href,
                mediaType = attr(m.value, "media-type").orEmpty(),
                properties = attr(m.value, "properties").orEmpty(),
            )
        }
        val spineTocId = opfSpineRe.find(opfText)?.let { attr(it.value, "toc") }
        val spine = ArrayList<String>()
        for (m in opfItemrefRe.findAll(opfText)) {
            val id = attr(m.value, "idref") ?: continue
            val href = manifest[id]?.href ?: continue
            val doc = normName(opfDir + "/" + href)
            if (doc.isNotEmpty() && !spine.contains(doc)) spine.add(doc)
        }
        if (spine.isEmpty()) return null

        // Названия глав берём из NCX-оглавления (если есть), иначе — из первой
        // рубрики h1-h6 самой страницы.
        val tocItem = spineTocId?.let { manifest[it] }?.takeIf { it.mediaType.contains("ncx") }
            ?: manifest.values.firstOrNull { it.mediaType.contains("ncx") }
        val titles = HashMap<String, String>()
        tocItem?.let { item ->
            val tocKey = normName(opfDir + "/" + item.href)
            val tocDir = tocKey.substringBeforeLast('/', "")
            files[tocKey]?.let { toc ->
                val navRe = Regex(
                    "(?s)<navLabel>.*?<text>(.*?)</text>.*?<content[^>]*\\bsrc=\"([^\"]+)\"",
                )
                for (m in navRe.findAll(decodeText(toc))) {
                    val label = unescape(m.groupValues[1].trim()).takeIf { it.isNotBlank() } ?: continue
                    val doc = normName(tocDir + "/" + m.groupValues[2].substringBefore('#'))
                    if (doc.isNotEmpty()) titles.putIfAbsent(doc, label)
                }
            }
        }

        val chapters = ArrayList<Chapter>()
        for (doc in spine) {
            val text = files[doc]?.let { decodeText(it) } ?: continue
            val paragraphs = xhtmlParagraphs(stripNoise(text))
            if (paragraphs.isEmpty()) continue
            val title = titles[doc] ?: firstHeading(text)
            // 29.10.2026, жалоба Сержа «глава вторая, глава вторая» (книга «Троян.
            // ГУЛАГ нашего времени»): заголовок страницы попадал и в НАЗВАНИЕ главы
            // (из оглавления), и в ТЕКСТ главы — читалка приклеивала название к
            // первой фразе, и голос говорил его второй раз.
            val body = dropHeadingParagraphs(paragraphs, title)
            chapters.add(Chapter(
                title?.takeIf { it.isNotBlank() },
                TextSplit.fromParagraphs(body),
            ))
        }
        if (chapters.isEmpty()) return null

        return BookDocument(
            title = opfMeta(opfText, "title"),
            author = opfMeta(opfText, "creator"),
            chapters = chapters,
        )
    }

    /** dc:title / dc:creator из OPF. */
    private fun opfMeta(opf: String, tag: String): String? {
        val re = Regex(
            "<(?:dc|dcterms):" + tag + "[^>]*>(.*?)</(?:dc|dcterms):" + tag + ">",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        return re.find(opf)?.let { m ->
            unescape(stripTags(m.groupValues[1])).trim().takeIf { it.isNotEmpty() }
        }
    }

    /** Снять с начала главы абзацы, которые на самом деле ЗАГОЛОВОК (29.10.2026).
     *
     *  Заголовок страницы (`<h1>глава 2.<br>незабываемый отпуск</h1>`) разбор
     *  режет на абзацы и кладёт в ТЕКСТ главы, а название той же главы приходит из
     *  оглавления. Читалка приклеивает название к первой фразе — заголовок звучит
     *  дважды. Пока первый абзац целиком «влезает» в название — считаем его
     *  заголовком и из текста убираем (в оглавлении и строкой на экране он
     *  остаётся). Сверяем без регистра, знаков и лишних пробелов. */
    private fun dropHeadingParagraphs(paragraphs: List<String>, title: String?): List<String> {
        val t = normHeading(title ?: return paragraphs)
        if (t.isEmpty()) return paragraphs
        var from = 0
        while (from < paragraphs.size && from < HEADING_PARAS_MAX) {
            val p = normHeading(paragraphs[from])
            if (p.length < 3) break
            if (!t.contains(p)) break
            from++
        }
        if (from == 0) return paragraphs
        // Если вся глава оказалась одним заголовком — не выбрасываем текст целиком.
        return if (from < paragraphs.size) paragraphs.drop(from) else paragraphs
    }

    /** Строка для сверки заголовка с текстом: без регистра и знаков. */
    private fun normHeading(s: String): String =
        s.lowercase(java.util.Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    /** Прочитать только текстовые файлы EPUB (xhtml/opf/ncx) в память.
     *  Обрыв усечённого файла (msg6161) — не повод падать: отдаём то, что
     *  успели прочитать, и следующая запись уже не запрашивается (см. [nextEntry]). */
    private fun epubFiles(data: ByteArray): HashMap<String, ByteArray> {
        val files = HashMap<String, ByteArray>()
        // 06.12.2026: сначала по центральному каталогу — так читаются архивы, на
        // которых спотыкается ZipInputStream (см. [zipItems]). Именно из-за него
        // книга с домашнего каталога Сержа не открывалась.
        val viaCentral = zipItems(data, UNPACK_MAX) { key ->
            key == CONTAINER_PATH || EPUB_TEXT_EXT.any { key.endsWith(it) }
        }
        if (viaCentral != null) {
            for (item in viaCentral) {
                if (item.bytes.isNotEmpty()) files[normName(item.name)] = item.bytes
            }
            return files
        }
        ZipInputStream(ByteArrayInputStream(data)).use { zis ->
            var e = nextEntry(zis)
            while (e != null) {
                if (!e.isDirectory) {
                    val key = normName(e.name)
                    if (key == CONTAINER_PATH || EPUB_TEXT_EXT.any { key.endsWith(it) }) {
                        val b = try {
                            zis.readBytes()
                        } catch (_: Exception) {
                            ByteArray(0)
                        }
                        if (b.isNotEmpty()) files[key] = b
                    }
                }
                e = nextEntry(zis)
            }
        }
        return files
    }

    /** Путь к OPF из META-INF/container.xml. */
    private fun containerRootfile(container: ByteArray): String? =
        Regex("full-path\\s*=\\s*\"([^\"]+)\"").find(decodeText(container))?.groupValues?.get(1)

    /** Нормализация пути внутри zip: без "./" и "../", всё в нижний регистр. */
    internal fun normName(path: String): String {
        val stack = ArrayList<String>()
        for (seg in path.replace('\\', '/').split('/')) {
            when {
                seg.isEmpty() || seg == "." -> {}
                seg == ".." -> if (stack.isNotEmpty()) stack.removeAt(stack.size - 1)
                else -> stack.add(seg)
            }
        }
        return stack.joinToString("/").lowercase(Locale.ROOT)
    }

    /** Значение атрибута из строки XML-тега (в двойных или одинарных кавычках). */
    internal fun attr(tag: String, name: String): String? {
        Regex("\\b" + name + "\\s*=\\s*\"([^\"]*)\"", RegexOption.IGNORE_CASE)
            .find(tag)?.let { return it.groupValues[1] }
        return Regex("\\b" + name + "\\s*=\\s*'([^']*)'", RegexOption.IGNORE_CASE)
            .find(tag)?.groupValues?.get(1)
    }

    /** Метаданные EPUB для полки — только container + OPF, без чтения глав. */
    private fun epubPeekMeta(data: ByteArray): BookMeta? {
        val files = epubFiles(data)
        val container = files[CONTAINER_PATH] ?: return null
        val opfRel = containerRootfile(container) ?: return null
        val opfText = files[normName(opfRel)]?.let { decodeText(it) } ?: return null
        val title = opfMeta(opfText, "title")
        val author = opfMeta(opfText, "creator")
        if (title == null && author == null) return null
        return BookMeta(title, author)
    }

    // ---- XHTML главы -> абзацы ----

    /** Блочные теги XHTML — граница абзаца. */
    internal val blockTagNames = setOf(
        "p", "div", "li", "h1", "h2", "h3", "h4", "h5", "h6", "blockquote",
        "pre", "section", "article", "aside", "header", "footer", "figure",
        "table", "tr", "td", "th", "ul", "ol", "dl", "dt", "dd", "hr",
        "center", "address", "nav", "main",
    )

    /** Выкинуть из страницы то, что не несёт текста книги: скрипты, стили, шапку. */
    internal fun stripNoise(html: String): String {
        var s = html
        for (tag in arrayOf("script", "style", "head", "svg", "math", "object", "embed")) {
            s = Regex("(?s)<" + tag + "\\b.*?</" + tag + "\\s*>", RegexOption.IGNORE_CASE)
                .replace(s, " ")
        }
        return s
    }

    /** XHTML -> абзацы: блочные теги и <br> начинают новый абзац, разметка выкинута. */
    internal fun xhtmlParagraphs(html: String): List<String> {
        val paragraphs = ArrayList<String>()
        val cur = StringBuilder()
        val n = html.length
        var i = 0
        fun flush() {
            val t = cur.toString().trim()
            if (t.isNotEmpty()) paragraphs.add(t)
            cur.setLength(0)
        }
        while (i < n) {
            val c = html[i]
            if (c != '<') {
                val next = html.indexOf('<', i)
                val end = if (next < 0) n else next
                val norm = unescape(html.substring(i, end).replace(Regex("\\s+"), " ").trim())
                if (norm.isNotEmpty()) {
                    if (cur.isNotEmpty() && cur.last() != ' ') cur.append(' ')
                    cur.append(norm)
                }
                i = end
                continue
            }
            if (html.startsWith("<!--", i)) {
                val end = html.indexOf("-->", i + 4)
                if (end < 0) break
                i = end + 3
                continue
            }
            val close = html.indexOf('>', i)
            if (close < 0) break
            var raw = html.substring(i + 1, close).trim()
            i = close + 1
            if (raw.startsWith("/")) raw = raw.substring(1).trim()
            val name = raw.substringBefore(' ').substringBefore('\t')
                .substringAfter(':').substringBefore('/').lowercase(Locale.ROOT)
            if (name == "br" || blockTagNames.contains(name)) flush()
        }
        flush()
        return paragraphs
    }

    /** Первая рубрика h1-h6 страницы — запасное название главы. */
    internal fun firstHeading(html: String): String? {
        val re = Regex(
            "<h[1-6][^>]*>(.*?)</h[1-6]>",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        return re.find(html)?.let { m ->
            unescape(stripTags(m.groupValues[1])).trim().takeIf { it.isNotEmpty() }
        }
    }

    internal fun stripTags(s: String): String = s.replace(Regex("<[^>]*>"), " ")

    // ---------------- FB2 ----------------

    /** Последняя книга открылась только после починки разметки (28.09.2026).
     *  Читалка говорит об этом в журнале: по такой строке видно, сколько книг
     *  приходит с битой разметкой, и не пора ли чинить их при скачивании. */
    @Volatile var lastRepaired: Boolean = false
        private set

    /** Чем кончился строгий разбор FB2 — для журнала (сообщение парсера со
     *  строкой и столбцом). null — разбор не падал. */
    @Volatile var lastFb2Error: String? = null
        private set

    /** Что сделала починка разметки — для журнала. null — чинить не пробовали. */
    @Volatile var lastRepairNote: String? = null
        private set

    private fun parseFb2(data: ByteArray): BookDocument? {
        // Сначала декодируем байты в текст: многие FB2 лежат в windows-1251 или
        // UTF-16, и отдавать их XML-парсеру «как есть» ненадёжно.
        val text = decodeText(data).trimStart()
        lastRepaired = false
        if (!text.startsWith('<')) {
            lastFb2Error = "текст не начинается со знака «<» (${data.size} байт)"
            lastRepairNote = null
            return null
        }
        val strict = runCatching { parseFb2Body(text) }
        strict.getOrNull()?.let {
            lastFb2Error = null
            lastRepairNote = null
            return it
        }
        lastFb2Error = strict.exceptionOrNull()
            ?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "разбор вернул пусто"
        // Строгий разбор не прошёл — в книге сломана разметка. Такие книги
        // попадаются на Флибусте (журнал Сергея 28.09.2026: вместо «<p>» стоит
        // «<p  Диалог Адам с Богом: >»), и строгий XML отказывается читать весь
        // файл из-за одной строки, хотя другие читалки книгу показывают.
        for (fixed in listOfNotNull(sanitizeTags(text), repairBrokenTags(text))) {
            val doc = runCatching { parseFb2Body(fixed) }.getOrNull()
            if (doc != null) {
                lastRepaired = true
                lastRepairNote = "починил разметку и разобрал"
                return doc
            }
        }
        lastRepairNote = "починка не помогла"
        return null
    }

    private val TAG_NAME = Regex("[A-Za-z_:][-A-Za-z0-9_:.]*")
    private val TAG_ATTRS = Regex("""(\s+[A-Za-z_:][-A-Za-z0-9_:.]*\s*=\s*("[^"]*"|'[^']*'))*\s*""")

    /**
     * Терпимый проход по разметке (28.09.2026): сломанный тег превращаем в текст,
     * лишний закрывающий — тоже, а незакрытые закрываем перед концом корня. Так
     * делают мягкие читалки, и книга с одной поломанной строкой остаётся читаемой.
     *
     * Почему не «спросить парсер и поправить там, где он ругается» (как в
     * [repairBrokenTags]): строка и столбец есть не у всех реализаций парсера, а
     * этот проход идёт по самому тексту и находит все поломки сразу. null — текст
     * оказался правильным, чинить нечего.
     */
    private fun sanitizeTags(text: String): String? {
        val out = StringBuilder(text.length + 64)
        val open = ArrayList<String>()
        var i = 0
        var changed = false
        while (i < text.length) {
            val c = text[i]
            if (c != '<') {
                out.append(c)
                i++
                continue
            }
            // Комментарии, CDATA и объявления пропускаем целиком: внутри них знаки
            // «<» и «>» — обычный текст.
            val special = when {
                text.startsWith("<!--", i) -> "-->" to 4
                text.startsWith("<![CDATA[", i) -> "]]>" to 9
                text.startsWith("<?", i) -> "?>" to 2
                text.startsWith("<!", i) -> ">" to 2
                else -> null
            }
            if (special != null) {
                val end = text.indexOf(special.first, i + special.second)
                val stop = if (end < 0) text.length else end + special.first.length
                out.append(text, i, stop)
                i = stop
                continue
            }
            val close = tagEnd(text, i)
            if (close < 0) {
                out.append("&lt;")
                i++
                changed = true
                continue
            }
            val raw = text.substring(i + 1, close)
            val selfClosing = raw.endsWith("/")
            val body = raw.removeSuffix("/").trim()
            val end = body.startsWith("/")
            val name = (if (end) body.substring(1) else body)
                .substringBefore(' ').substringBefore('\t').substringBefore('\n')
                .trim().lowercase(Locale.ROOT)
            val attrs = if (end) "" else body.substring(name.length.coerceAtMost(body.length))
            val good = TAG_NAME.matches(name) && (end || TAG_ATTRS.matches(attrs))
            when {
                // Сломанный тег: в XML так нельзя (атрибут без значения, знак
                // внутри тега) — оставляем как текст.
                !good -> {
                    out.append("&lt;")
                    i++
                    changed = true
                }
                end -> {
                    if (open.isNotEmpty() && open.last() == name) {
                        open.removeAt(open.size - 1)
                        out.append(text, i, close + 1)
                    } else {
                        // Закрывающий, которому нет пары: тоже в текст.
                        out.append("&lt;")
                        i++
                        changed = true
                    }
                }
                else -> {
                    if (!selfClosing) open.add(name)
                    out.append(text, i, close + 1)
                }
            }
            i = close + 1
        }
        if (open.size > 1) {
            // Незакрытые теги: закрываем перед концом корня, иначе разбор упадёт на
            // конце документа, хотя текст книги цел.
            val root = open.first()
            val tail = "</" + root + ">"
            val at = out.lastIndexOf(tail)
            if (at >= 0) {
                val closers = StringBuilder()
                for (k in open.indices.reversed()) {
                    if (open[k] != root) closers.append("</").append(open[k]).append('>')
                }
                out.insert(at, closers)
                changed = true
            }
        }
        return if (changed) out.toString() else null
    }

    /** Конец тега, начавшегося в [from]: индекс «>» вне кавычек. -1 — тег не
     *  закрылся или внутри него начался новый («<» без «>»). */
    private fun tagEnd(text: String, from: Int): Int {
        var quote = ' '
        var i = from + 1
        while (i < text.length) {
            val c = text[i]
            if (quote != ' ') {
                if (c == quote) quote = ' '
            } else {
                when (c) {
                    '"', '\'' -> quote = c
                    '>' -> return i
                    '<' -> return -1
                }
            }
            i++
        }
        return -1
    }

    /**
     * Починка сломанной разметки: экранируем «<», на который жалуется парсер.
     *
     * Идём по жалобам строгого разбора: он называет строку и столбец — там и
     * ставим `&lt;` вместо знака. Так чинится и один сломанный абзац, и десяток:
     * каждая следующая попытка идёт до следующей ошибки. Больше [tries] правок не
     * делаем — если файл битый целиком, честнее сказать «повреждён», чем крутить
     * его минуту. null — починить не вышло.
     */
    private fun repairBrokenTags(text: String, tries: Int = 24): String? {
        // Очень большие книги чинить построчным перебором накладно: там на каждый
        // заход новый разбор с начала. Пусть лучше скажет «повреждён».
        if (text.length > 8 * 1024 * 1024) return null
        var cur = text
        var left = tries
        while (left-- > 0) {
            val err = runCatching {
                val xp = XmlPullParserFactory.newInstance().newPullParser()
                xp.setInput(StringReader(cur))
                while (xp.eventType != XmlPullParser.END_DOCUMENT) xp.next()
            }.exceptionOrNull() ?: return cur
            if (err !is XmlPullParserException) return null
            val at = offsetOf(cur, err.lineNumber, err.columnNumber) ?: return null
            val lt = brokenLtBefore(cur, at) ?: return null
            cur = cur.substring(0, lt) + "&lt;" + cur.substring(lt + 1)
        }
        return null
    }

    /** Смещение в тексте по строке и столбцу из жалобы парсера (нумерация с
     *  единицы). */
    private fun offsetOf(text: String, line: Int, column: Int): Int? {
        if (line <= 0 || column <= 0) return null
        var n = 1
        var i = 0
        while (n < line) {
            val nl = text.indexOf('\n', i)
            if (nl < 0) return null
            i = nl + 1
            n++
        }
        val at = i + column - 1
        return if (at in text.indices) at else null
    }

    /** Ближайший знак «<», на который указывает жалоба парсера: сперва ищем назад
     *  до начала строки (парсер называет место уже внутри тега), а если позади
     *  знака нет — смотрим вперёд по той же строке. null — знака рядом нет, чинить
     *  нечего. */
    private fun brokenLtBefore(text: String, at: Int): Int? {
        var i = at
        while (i >= 0) {
            if (text[i] == '<') return i
            if (text[i] == '\n') break
            i--
        }
        var j = at
        val limit = minOf(text.length - 1, at + 120)
        while (j <= limit) {
            if (text[j] == '<') return j
            if (text[j] == '\n') break
            j++
        }
        return null
    }

    private fun parseFb2Body(text: String): BookDocument? {
        val factory = XmlPullParserFactory.newInstance()
        val xp = factory.newPullParser()
        xp.setInput(StringReader(text))

        // --- Метаданные (<description>) до первого <body> ---
        var bookTitle: String? = null
        val authorParts = ArrayList<String>()
        var inDescription = false
        var authorOpen = false
        var bodyStarted = false
        var target = ""                    // "", "bt", "name", "ann"
        var btBuf = StringBuilder()
        var nameBuf = StringBuilder()
        var annBuf = StringBuilder()
        var inAnnotation = false
        val annParagraphs = ArrayList<String>()

        var type = xp.eventType
        while (type != XmlPullParser.END_DOCUMENT) {
            when (type) {
                XmlPullParser.START_TAG -> when (xp.name) {
                    "description" -> inDescription = true
                    "book-title" -> if (inDescription) { target = "bt"; btBuf = StringBuilder() }
                    "author" -> if (inDescription) authorOpen = true
                    // 08.12.2026: FB2 допускает и короткое <name> вместо
                    // first/last/middle (встречается у самиздата и выгрузок).
                    // Раньше такой автор терялся молча: окно книги говорило
                    // «не указан».
                    "first-name", "last-name", "middle-name", "name" -> if (authorOpen) {
                        target = "name"
                        nameBuf = StringBuilder()
                    }
                    // Аннотация (издательский пересказ книги) — в <description> до
                    // текста; FBReader начинает книгу с неё, читаем её первой главой
                    // (msg4801). Режем по абзацам <p>, как и основной текст.
                    "annotation" -> if (inDescription) { inAnnotation = true; annBuf = StringBuilder() }
                    "p" -> if (inAnnotation) { annBuf = StringBuilder() }
                    "body" -> bodyStarted = true
                }
                XmlPullParser.TEXT -> {
                    val tx = xp.text
                    when (target) {
                        "bt" -> btBuf.append(tx)
                        "name" -> nameBuf.append(tx)
                    }
                    if (inAnnotation) annBuf.append(tx)
                }
                XmlPullParser.END_TAG -> when (xp.name) {
                    "book-title" -> if (target == "bt") {
                        if (bookTitle == null) bookTitle = btBuf.toString().trim()
                        target = ""
                    }
                    "first-name", "last-name", "middle-name", "name" -> if (target == "name") {
                        val t = nameBuf.toString().trim()
                        if (t.isNotEmpty()) authorParts.add(t)
                        target = ""
                    }
                    "author" -> authorOpen = false
                    "p" -> if (inAnnotation) {
                        val t = annBuf.toString().trim()
                        if (t.isNotEmpty()) annParagraphs.add(t)
                        annBuf = StringBuilder()
                    }
                    "annotation" -> {
                        if (inAnnotation) {
                            val t = annBuf.toString().trim()
                            if (t.isNotEmpty()) annParagraphs.add(t)
                        }
                        inAnnotation = false
                    }
                    "description" -> inDescription = false
                }
            }
            if (bodyStarted) break
            type = xp.next()
        }

        // --- Главы из <body> ---
        val chapters = if (bodyStarted) collectFb2Chapters(xp) else emptyList()
        if (chapters.isEmpty()) return null

        // Аннотация идёт первой главой — как первая страница в FBReader.
        val all = ArrayList<Chapter>()
        if (annParagraphs.isNotEmpty()) {
            val s = TextSplit.fromParagraphs(annParagraphs)
            if (s.isNotEmpty()) all.add(Chapter("Аннотация", s))
        }
        all.addAll(chapters)

        val author = authorParts.joinToString(" ").trim().ifEmpty { null }
        val tt = bookTitle?.takeIf { it.isNotEmpty() }
        return BookDocument(tt, author, all)
    }

    /** Ссылка-сноска в абзаце: id заметки и текст метки, как он стоит в книге. */
    private class Fb2NoteRef(val id: String, val mark: String)

    /** Одна секция FB2: заголовок, собственный текст и вложенные секции.
     *  `refs[i]` — сноски абзаца `own[i]` (тексты — в fb2NoteMap). */
    private class Fb2Sec(
        val title: String?,
        val own: List<String>,
        val subs: List<Fb2Sec>,
        val id: String? = null,
        val refs: List<List<Fb2NoteRef>> = emptyList(),
    ) {
        val words: Int get() = own.sumOf { it.split(Regex("\\s+")).size }
    }

    /** Секция <body> FB2 → главы. Главы берём по секциям С СОБСТВЕННЫМ текстом
     *  любой глубины (msg460/#72 — «названия глав из текста»): секции-обёртки
     *  без текста (части I/II, под которыми лежат рассказы) прозрачны, но своё
     *  название отдают первой вложенной главе — иначе часть с одними главами
     *  внутри молчит (msg4797: у книги тестера так пропадали «1. Пламя и сталь»
     *  и «2. Древо и сталь», а «3. Камень и пламя» с «4. Лед и сталь» звучали).
     *  Короткий неназванный текст в самом начале книги (титул, копирайт, «* * *»)
     *  главами не становится — книга начинается с первой названной главы.
     *  FB2, где абзацы лежат прямо в <body> без секций, читаем одной главой,
     *  а не «форматом не поддерживается» (msg4797). */
    private fun collectFb2Chapters(xp: XmlPullParser): List<Chapter> {
        val roots = ArrayList<Fb2Sec>()
        val noteRoots = ArrayList<Fb2Sec>()
        val flat = ArrayList<String>()     // абзацы прямо в <body>, без секций
        var type = xp.next()               // входим внутрь <body>
        var bodies = 0                     // 0 — основной текст, дальше — примечания
        while (type != XmlPullParser.END_DOCUMENT) {
            if (type == XmlPullParser.START_TAG) {
                val name = xp.name
                if (name == "section") {
                    if (bodies == 0) roots.add(readFb2Section(xp))
                    else noteRoots.add(readFb2Section(xp))
                } else if (name == "binary") {
                    // За телами идут картинки <binary> (base64, мегабайты текста) —
                    // дальше в документе нам делать нечего.
                    break
                } else if (bodies == 0 && name in fb2ParagraphTags) {
                    val t = readFb2FlatParagraph(xp, name).trim()
                    if (t.isNotEmpty()) flat.add(t)
                }
            } else if (type == XmlPullParser.END_TAG && xp.name == "body") {
                bodies++
            }
            type = xp.next()
        }
        if (roots.isEmpty() && flat.isNotEmpty()) roots.add(Fb2Sec(null, flat, emptyList()))

        val notes = fb2NoteMap(noteRoots)

        val raw = ArrayList<Chapter>()
        // Для настройки «Кнопки глав шагают» (0.3.37): major = первая текстовая
        // глава корневой секции (начало крупного раздела/части), nested = глава
        // внутри другой главы (подраздел). По корням идём отдельно, чтобы major
        // сбрасывался на каждом крупном разделе.
        for (r in roots) {
            var opened = false
            // Возвращает неистраченный заголовок-обёртку: его получает первая
            // глава под прозрачной секцией, а если такой главы не нашлось —
            // следующий сосед на том же уровне.
            fun walk(sec: Fb2Sec, underChapter: Boolean, prefix: String?): String? {
                var pending = prefix
                val hasOwn = sec.own.isNotEmpty()
                if (hasOwn) {
                    val s = fb2Sentences(sec, notes)
                    if (s.isNotEmpty()) {
                        raw.add(Chapter(fb2Title(pending, sec.title), s, major = !opened, nested = underChapter))
                        opened = true
                        pending = null
                    }
                } else if (!sec.title.isNullOrEmpty()) {
                    pending = fb2Title(pending, sec.title)
                }
                for (sub in sec.subs) pending = walk(sub, underChapter || hasOwn, pending)
                return pending
            }
            walk(r, false, null)
        }

        // Срезаем передний служебный текст: неназванные и очень короткие главы
        // до первой главы с названием (титульный лист, копирайт издательства).
        // Так всегда (msg4653): настройка «Показывать титульный лист» убрана —
        // Сергей: «она ничего не меняет», книга начинается с первой главы.
        val firstTitled = raw.indexOfFirst { it.title != null }
        var from = 0
        while (from < firstTitled && raw[from].title == null && wordsIn(raw[from]) < FRONT_MATTER_MAX_WORDS) from++
        return if (from == 0) raw else ArrayList(raw.subList(from, raw.size))
    }

    /** Название главы с учётом заголовка обёртки-части: «1. Пламя и сталь. Глава 1». */
    private fun fb2Title(prefix: String?, title: String?): String? = when {
        prefix.isNullOrEmpty() -> title
        title.isNullOrEmpty() -> prefix
        else -> "$prefix. $title"
    }

    /** Абзац FB2, лежащий прямо в <body> (книга без секций): собираем его текст
     *  до закрывающего тега и оставляем парсер на этом событии — внешний цикл
     *  продолжит с него. */
    private fun readFb2FlatParagraph(xp: XmlPullParser, tag: String): String {
        val buf = StringBuilder()
        var type = xp.next()
        while (type != XmlPullParser.END_DOCUMENT) {
            if (type == XmlPullParser.TEXT) buf.append(xp.text)
            else if (type == XmlPullParser.END_TAG && xp.name == tag) break
            type = xp.next()
        }
        return buf.toString()
    }

    /** Сноски книги: id заметки → её текст. В FB2 сноски живут отдельными
     *  <body> после основного текста (msg4771/4789, книга тестера @Spartach72 —
     *  40 заметок), а в самом тексте на них ведут ссылки <a type="note">.
     *  Заголовок заметки («1K1») — это метка ссылки, в речь он не идёт. */
    private fun fb2NoteMap(roots: List<Fb2Sec>): Map<String, String> {
        val out = HashMap<String, String>()
        fun walk(sec: Fb2Sec) {
            val body = sec.own.joinToString(" ").trim()
            if (body.isNotEmpty() && sec.id != null) out[sec.id] = body
            for (sub in sec.subs) walk(sub)
        }
        for (r in roots) walk(r)
        return out
    }

    /** Предложения секции с подстановкой сносок: заметка читается сразу после
     *  того абзаца, где стоит ссылка на неё (msg4789 — «переставляй»: в бумаге
     *  сноска стоит на той же странице, а не в конце тома; до конца книги на
     *  слух никто не дойдёт). Метку `[1K1]` из речи убираем, только если заметка
     *  нашлась: битая ссылка остаётся в тексте как есть, ни слова не теряем. */
    private fun fb2Sentences(sec: Fb2Sec, notes: Map<String, String>): List<Sentence> {
        val paras = ArrayList<NoteParagraph>()
        for ((i, para) in sec.own.withIndex()) {
            val refs = sec.refs.getOrNull(i).orEmpty()
            // Заметку читаем, только если она нашлась: битая ссылка остаётся в
            // тексте как есть, ни слова не теряем.
            val found = refs.filter { notes.containsKey(it.id) }
            paras.add(NoteParagraph(
                text = para,
                marks = found.map { it.mark },
                notes = found.mapNotNull { notes[it.id] },
            ))
        }
        return noteSentences(paras)
    }

    // ---------------- Сноски: общий механизм на все форматы ----------------
    //
    // Правило одно и то же для FB2, DOCX, ODT и HTML (msg4789, msg5025):
    // заметка читается сразу за тем абзацем, где стоит ссылка на неё, со
    // словом-подсказкой [NOTE_CUE] впереди. Метка ссылки из речи убирается —
    // но только если заметка нашлась.

    /** Абзац книги вместе со сносками, которые в нём стоят.
     *  [marks] — метки ссылок, как они стоят в тексте (цифра, звёздочка); их
     *  вырезаем. Пустой список — метки в тексте нет вовсе: DOCX и ODT номер
     *  сноски в текст не пишут, разметка хранит только «здесь сноска».
     *  [notes] — тексты НАЙДЕННЫХ заметок, по одной на метку. */
    internal class NoteParagraph(
        val text: String,
        val marks: List<String> = emptyList(),
        val notes: List<String> = emptyList(),
    )

    /** Абзацы со сносками → предложения книги. */
    internal fun noteSentences(paras: List<NoteParagraph>): List<Sentence> {
        val res = ArrayList<Sentence>()
        for (p in paras) {
            val text = if (p.notes.isEmpty()) p.text else withoutMarks(p.text, p.marks)
            res.addAll(TextSplit.fromParagraphs(listOf(text)))
            for (note in p.notes) {
                res.addAll(TextSplit.fromParagraphs(listOf("$NOTE_CUE$note")))
            }
        }
        return res
    }

    /** Абзац готового текста — то, что отдают «офисные» парсеры и HTML: сам
     *  текст, сноски в нём и, если абзац оказался заголовком, его название. */
    internal class BlockParagraph(
        val text: String,
        val title: String? = null,
        val notes: List<String> = emptyList(),
    )

    /** Абзацы → главы: абзац-заголовок открывает новую главу (своим текстом он
     *  в чтение не идёт — он и есть название). Передний неназванный служебный
     *  текст (титул, выходные данные) срезаем по тому же правилу, что в FB2:
     *  книга начинается с первой названной главы. Нет ни одного заголовка —
     *  вся книга одной главой без названия: резать нечем, и терять нечего. */
    internal fun blocksToChapters(paras: List<BlockParagraph>): List<Chapter> {
        val chapters = ArrayList<Chapter>()
        var title: String? = null
        val cur = ArrayList<NoteParagraph>()

        fun close() {
            val s = noteSentences(cur)
            if (s.isNotEmpty()) chapters.add(Chapter(title, s))
            cur.clear()
            title = null
        }

        for (p in paras) {
            val head = p.title?.takeIf { it.isNotBlank() }
            if (head != null) {
                close()
                title = head
                if (p.notes.isNotEmpty()) cur.add(NoteParagraph("", emptyList(), p.notes))
                continue
            }
            if (p.text.isBlank() && p.notes.isEmpty()) continue
            cur.add(NoteParagraph(p.text, emptyList(), p.notes))
        }
        close()

        val firstTitled = chapters.indexOfFirst { it.title != null }
        if (firstTitled <= 0) return chapters
        var from = 0
        while (from < firstTitled && chapters[from].title == null &&
            wordsIn(chapters[from]) < FRONT_MATTER_MAX_WORDS
        ) from++
        return if (from == 0) chapters else ArrayList(chapters.subList(from, chapters.size))
    }

    /** Текст абзаца без найденных меток сносок. Идём по тексту курсором, чтобы
     *  две одинаковые метки в одном абзаце снялись по своим местам. */
    internal fun withoutMarks(para: String, marks: List<String>): String {
        val sb = StringBuilder(para)
        var from = 0
        for (mark in marks) {
            if (mark.isEmpty()) continue
            val idx = sb.indexOf(mark, from)
            if (idx < 0) continue
            sb.delete(idx, idx + mark.length)
            from = idx
        }
        // На месте метки остаются лишние пробелы («метку  в тексте») — подчищаем.
        return sb.toString()
            .replace(Regex("\\s+"), " ")
            .replace(Regex("\\s+([,.;:!?…])"), "$1")
            .trim()
    }

    /** Теги FB2, текст которых становится абзацами книги. `text-author` —
     *  подпись под цитатой или эпиграфом («Из рекламного проспекта», «Дьякон
     *  Равак, Лада, третий сектор»): без неё цитата читается как речь самого
     *  рассказчика, а строка, которая в файле есть, из книги пропадает
     *  (msg4771, книга тестера @Spartach72 — 144 такие строки). */
    private val fb2ParagraphTags = setOf("p", "v", "subtitle", "text-author")

    /** Слово-подсказка перед заметкой: без него сноска посреди абзаца звучит как
     *  продолжение рассказа, и слушатель теряет нить (msg4789). Одно на все
     *  форматы — сноску в DOCX/ODT/HTML читаем ровно так же, как в FB2 (msg5025). */
    internal const val NOTE_CUE = "Сноска. "

    /** Рекурсивно читает один <section> до его закрытия (включая вложенные). */
    private fun readFb2Section(xp: XmlPullParser): Fb2Sec {
        val id = fb2Attr(xp, "id")
        var title: String? = null
        val own = ArrayList<String>()
        val refs = ArrayList<List<Fb2NoteRef>>()
        val subs = ArrayList<Fb2Sec>()
        var collectingTitle = false
        val titleBuf = StringBuilder()
        var inP = false
        val pBuf = StringBuilder()
        var inNote = false                 // внутри <a type="note"> — метки сноски
        var noteId: String? = null
        val noteBuf = StringBuilder()
        var paraRefs = ArrayList<Fb2NoteRef>()
        var inner = 0                      // глубина внутри секции (без вложенных секций)
        var type = xp.next()               // входим внутрь <section>
        while (type != XmlPullParser.END_DOCUMENT) {
            when (type) {
                XmlPullParser.START_TAG -> {
                    val name = xp.name
                    if (name == "section") {
                        subs.add(readFb2Section(xp))
                    } else {
                        inner++
                        when (name) {
                            // Название главы — только собственный <title> секции:
                            // заголовок стиха или эпиграфа внутри главы не должен
                            // подменять её имя (msg4797, проверено пробой).
                            "title" -> if (inner == 1) { collectingTitle = true; titleBuf.setLength(0) }
                            "a" -> {
                                // Ссылка-сноска: её текст — метка ([1K1]), а ведёт она в
                                // тело notes. Не сноска (обычная ссылка) — остаётся как была.
                                val href = fb2Attr(xp, "href")
                                if (inP && fb2Attr(xp, "type") == "note" && href?.startsWith("#") == true) {
                                    inNote = true
                                    noteId = href.substring(1)
                                    noteBuf.setLength(0)
                                }
                            }
                            in fb2ParagraphTags -> if (!collectingTitle) { inP = true; pBuf.setLength(0) }
                        }
                    }
                }
                XmlPullParser.TEXT -> {
                    val tx = xp.text
                    when {
                        collectingTitle -> titleBuf.append(tx)
                        // Метку кладём и в абзац, и в сноску: абзац без метки
                        // собирается уже потом, когда известно, нашлась ли заметка.
                        inNote -> { noteBuf.append(tx); pBuf.append(tx) }
                        inP -> pBuf.append(tx)
                    }
                }
                XmlPullParser.END_TAG -> {
                    val name = xp.name
                    if (name == "section") return Fb2Sec(title, own, subs, id, refs)
                    inner--
                    when (name) {
                        "title" -> if (collectingTitle) {
                            title = titleBuf.toString().trim().takeIf { it.isNotEmpty() }
                            collectingTitle = false
                        }
                        "a" -> if (inNote) {
                            val nid = noteId
                            if (nid != null) paraRefs.add(Fb2NoteRef(nid, noteBuf.toString().trim()))
                            inNote = false
                            noteId = null
                        }
                        in fb2ParagraphTags -> if (inP) {
                            val t = pBuf.toString().trim()
                            if (t.isNotEmpty()) {
                                own.add(t)
                                refs.add(paraRefs)
                            }
                            paraRefs = ArrayList()
                            inP = false
                        }
                    }
                }
            }
            type = xp.next()
        }
        return Fb2Sec(title, own, subs, id, refs)   // документ оборвался — отдаём что собрали
    }

    /** Значение атрибута FB2 по локальному имени. Пространства имён разбираем
     *  руками: атрибут ссылки зовётся `l:href` (xlink), но парсер может отдавать
     *  имя и как `href`, и как `l:href` — зависит от режима разбора. */
    private fun fb2Attr(xp: XmlPullParser, name: String): String? {
        for (i in 0 until xp.attributeCount) {
            val n = xp.getAttributeName(i)
            if (n == name || n.endsWith(":$name")) return xp.getAttributeValue(i)
        }
        return null
    }


    private fun wordsIn(ch: Chapter): Int =
        ch.sentences.sumOf { it.text.split(Regex("\\s+")).size }

    /** Сколько слов в неназванном начале книги терпим, прежде чем считать его
     *  титулом и служебной обвязкой, а не текстом (см. collectFb2Chapters). */
    internal const val FRONT_MATTER_MAX_WORDS = 30

    // ---------------- Декодирование текста ----------------

    internal fun decodeText(data: ByteArray): String {
        if (data.size >= 3 && data[0] == 0xEF.toByte() && data[1] == 0xBB.toByte() && data[2] == 0xBF.toByte())
            return String(data, 3, data.size - 3, Charsets.UTF_8)
        if (data.size >= 2 && data[0] == 0xFF.toByte() && data[1] == 0xFE.toByte())
            return String(data, 2, data.size - 2, Charsets.UTF_16LE)
        if (data.size >= 2 && data[0] == 0xFE.toByte() && data[1] == 0xFF.toByte())
            return String(data, 2, data.size - 2, Charsets.UTF_16BE)
        strictUtf8(data)?.let { return it }
        return String(data, Charset.forName("windows-1251"))
    }

    /** Строгий UTF-8. Если данные обрезаны на середине многобайтового символа
     *  (префикс для метаданных), до 3 хвостовых байт отбрасываем и пробуем снова —
     *  иначе валидный UTF-8 падал бы в windows-1251 и названия книг «портились»
     *  (РєР°С‡… вместо «Нача…»). */
    private fun strictUtf8(data: ByteArray): String? {
        for (cut in 0..3) {
            val len = data.size - cut
            if (len <= 0) return null
            try {
                val dec = Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                return dec.decode(ByteBuffer.wrap(data, 0, len)).toString()
            } catch (_: Exception) {
                // пробуем следующий cut
            }
        }
        return null
    }

    /** Если строка — «побитая» кодировка (UTF-8, прочитанный как windows-1251:
     *  «РќР°С‡Р°Р»Рѕ» вместо «Начало»), возвращает исправленный текст. Хранившиеся
     *  до 0.3.27 испорченные названия чиним при скане, не перечитывая файл. */
    fun unmojibake(s: String): String? {
        if (s.isBlank() || !s.any { it.code > 127 }) return null
        val bytes = try {
            s.toByteArray(Charset.forName("windows-1251"))
        } catch (_: Exception) {
            return null
        }
        val fixed = strictUtf8(bytes) ?: return null
        if (fixed == s) return null
        // Настоящее русское слово обратно в cp1251 не превращается — требуем кириллицу.
        if (!fixed.any { it in 'Ѐ'..'ӿ' }) return null
        return fixed
    }
}
