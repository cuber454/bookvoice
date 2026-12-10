package com.cuber.bookvoice

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * DOCX и ODT — «офисные» книги (msg5025). Оба формата это zip-архив с XML
 * внутри, ровно как EPUB, поэтому сторонних библиотек не нужно: zip и разбор
 * XML в приложении уже есть, APK не растёт и разрешений не прибавляется.
 *
 * Сноски читаются ПО МЕСТУ — тем же правилом, что в FB2 (msg4789): заметка
 * идёт сразу за абзацем, где стоит ссылка на неё, со словом-подсказкой
 * «Сноска.». Отличие от FB2 одно: у DOCX и ODT номера сноски в самом тексте
 * нет (разметка хранит только «здесь сноска»), поэтому вырезать из абзаца
 * нечего — меток не бывает, а заметка просто встаёт следом.
 *
 * Главы. В офисных книгах заголовок — это абзац со стилем заголовка, а не
 * отдельный тег. Стиль берём по имени (`heading 1`, «Заголовок 1», `Title`) и
 * по уровню структуры (`outlineLvl` / `outline-level`); у ODT заголовки — это
 * прямо `<text:h>`. Книга без единого заголовка читается одной главой без
 * названия: резать нечем, и терять нечего.
 */
internal object OfficeParser {

    // ---------------- Общее для обоих форматов ----------------

    private const val WORD = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    private const val WORD_STRICT = "http://purl.oclc.org/ooxml/wordprocessingml/main"
    private const val DC = "http://purl.org/dc/elements/1.1/"
    private const val ODF_OFFICE = "urn:oasis:names:tc:opendocument:xmlns:office:1.0"
    private const val ODF_TEXT = "urn:oasis:names:tc:opendocument:xmlns:text:1.0"
    private const val ODF_META = "urn:oasis:names:tc:opendocument:xmlns:meta:1.0"
    private val whitespace = Regex("\\s+")

    /** Открыть только нужные записи архива. Книги тащат внутри картинки и
     *  шрифты — в память их не берём: [wanted] отбирает по имени. */
    private fun readEntries(data: ByteArray, wanted: Set<String>): HashMap<String, ByteArray> {
        val out = HashMap<String, ByteArray>()
        val entries = BookZip.index(data)
        var remaining = BookZip.BOOK_LIMIT
        if (entries != null) {
            for (entry in entries) {
                val key = BookParser.normName(entry.name)
                if (key !in wanted || key in out) continue
                val bytes = entry.read(data, remaining)?.takeIf { it.isNotEmpty() } ?: continue
                out[key] = bytes
                remaining -= bytes.size
                if (out.size == wanted.size) break
            }
            return out
        }
        ZipInputStream(ByteArrayInputStream(data)).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                if (!e.isDirectory) {
                    val key = BookParser.normName(e.name)
                    // 10.12.2026 (слияние PR2 и PR4): ненужные записи не читаем
                    // вовсе (картинки и стили в docx бывают мегабайтами), а
                    // нужные — с потолком remaining: обрезок памяти не плодит.
                    val needed = key in wanted && key !in out
                    if (needed) {
                        val bytes = BookZip.readCapped(zis, remaining) ?: break
                        if (bytes.isNotEmpty()) {
                            out[key] = bytes
                            remaining -= bytes.size
                            if (out.size == wanted.size) break
                        }
                    }
                }
                e = zis.nextEntry
            }
        }
        return out
    }

    private fun parser(xml: ByteArray): XmlPullParser =
        XmlPullParserFactory.newInstance().newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            setInput(ByteArrayInputStream(xml), null)
        }

    private fun XmlPullParser.wordTag(): String? =
        name.takeIf { namespace == WORD || namespace == WORD_STRICT }

    private fun XmlPullParser.wordAttr(name: String): String? = getAttributeValue(namespace, name)

    private fun XmlPullParser.outlineLevel(): Int? = wordAttr("val")?.toIntOrNull()?.takeIf { it in 0..9 }

    private fun XmlPullParser.skipElement() {
        val start = depth
        do {
            next()
        } while (eventType != XmlPullParser.END_DOCUMENT &&
            (eventType != XmlPullParser.END_TAG || depth != start))
    }

    private fun metadata(xml: ByteArray?): BookParser.BookMeta? = if (xml == null) null else try {
        readMetadata(xml)
    } catch (_: XmlPullParserException) {
        null
    } catch (_: IOException) {
        null
    }

    private fun readMetadata(xml: ByteArray): BookParser.BookMeta? {
        val xp = parser(xml)
        var title: String? = null
        var author: String? = null
        var initialAuthor: String? = null
        while (xp.next() != XmlPullParser.END_DOCUMENT) {
            if (xp.eventType != XmlPullParser.START_TAG) continue
            when (xp.namespace) {
                DC -> when (xp.name) {
                    "title" -> if (title == null) title = xp.nextText().trim().ifEmpty { null }
                    "creator" -> if (author == null) author = xp.nextText().trim().ifEmpty { null }
                }
                ODF_META -> if (xp.name == "initial-creator" && initialAuthor == null) {
                    initialAuthor = xp.nextText().trim().ifEmpty { null }
                }
            }
        }
        author = initialAuthor ?: author
        return if (title == null && author == null) null else BookParser.BookMeta(title, author)
    }

    // ---------------- DOCX ----------------

    private const val DOCX_DOCUMENT = "word/document.xml"
    private const val DOCX_FOOTNOTES = "word/footnotes.xml"
    private const val DOCX_ENDNOTES = "word/endnotes.xml"
    private const val DOCX_STYLES = "word/styles.xml"
    private const val DOCX_CORE = "docprops/core.xml"

    fun parseDocx(data: ByteArray): BookDocument? {
        val files = readEntries(
            data,
            setOf(DOCX_DOCUMENT, DOCX_FOOTNOTES, DOCX_ENDNOTES, DOCX_STYLES, DOCX_CORE),
        )
        val document = files[DOCX_DOCUMENT] ?: return null
        val styles = docxStyles(files[DOCX_STYLES])
        // Нумерация сносок внизу страницы и концевых сносок независимая.
        val footnotes = docxNotes(files[DOCX_FOOTNOTES])
        val endnotes = docxNotes(files[DOCX_ENDNOTES])
        val paras = docxParagraphs(document, styles, footnotes, endnotes)
        val chapters = BookParser.blocksToChapters(paras)
        if (chapters.isEmpty()) return null

        val meta = metadata(files[DOCX_CORE])
        return BookDocument(meta?.title, meta?.author, chapters)
    }

    fun peekDocx(data: ByteArray): BookParser.BookMeta? =
        metadata(readEntries(data, setOf(DOCX_CORE))[DOCX_CORE])

    /** Абзацы тела документа. Заголовок отличается по стилю абзаца или по
     *  уровню структуры; сноска — по ссылке внутри абзаца. */
    private fun docxParagraphs(
        xml: ByteArray,
        styles: Map<String, DocxStyle>,
        footnotes: Map<String, String>,
        endnotes: Map<String, String>,
    ): List<BookParser.BlockParagraph> {
        val xp = parser(xml)
        val out = ArrayList<BookParser.BlockParagraph>()
        var inBody = false
        var paraDepth = 0
        var outline: Int? = null
        var style: String? = null
        val buf = StringBuilder()
        val here = ArrayList<String>()

        fun flush() {
            val text = buf.toString().replace(whitespace, " ").trim()
            val isHeading = outline?.let { it < 9 } ?: isHeadingStyle(style, styles)
            if (text.isNotEmpty() || here.isNotEmpty()) {
                out.add(BookParser.BlockParagraph(text, text.takeIf { isHeading }, here.toList()))
            }
            buf.setLength(0)
            here.clear()
            paraDepth = 0
            outline = null
            style = null
        }

        while (xp.next() != XmlPullParser.END_DOCUMENT) {
            val tag = xp.wordTag()
            when (xp.eventType) {
                XmlPullParser.START_TAG -> when {
                    tag == "body" -> inBody = true
                    !inBody -> continue
                    tag == "del" || tag == "moveFrom" || tag == "pPrChange" -> xp.skipElement()
                    tag == "p" -> if (paraDepth == 0) paraDepth = xp.depth else buf.append(' ')
                    paraDepth == 0 -> continue
                    tag == "t" -> buf.append(xp.nextText())
                    tag == "pStyle" && xp.depth == paraDepth + 2 -> style = xp.wordAttr("val")
                    tag == "outlineLvl" && xp.depth == paraDepth + 2 -> outline = xp.outlineLevel()
                    tag == "tab" || tag == "br" || tag == "cr" -> buf.append(' ')
                    tag == "footnoteReference" -> footnotes[xp.wordAttr("id")]?.let(here::add)
                    tag == "endnoteReference" -> endnotes[xp.wordAttr("id")]?.let(here::add)
                }
                XmlPullParser.END_TAG -> when (tag) {
                    "body" -> inBody = false
                    "p" -> if (xp.depth == paraDepth) flush() else if (paraDepth != 0) buf.append(' ')
                }
            }
        }
        return out
    }

    /** Сноски из word/footnotes.xml или word/endnotes.xml: id → текст. Записи
     *  `separator` и `continuationSeparator` — служебные линии-разделители,
     *  у них нет текста заметки; их пропускаем по атрибуту type. */
    private fun docxNotes(xml: ByteArray?): Map<String, String> {
        if (xml == null) return emptyMap()
        val out = HashMap<String, String>()
        val xp = parser(xml)
        var id: String? = null
        val buf = StringBuilder()

        while (xp.next() != XmlPullParser.END_DOCUMENT) {
            val tag = xp.wordTag()
            when (xp.eventType) {
                XmlPullParser.START_TAG -> when (tag) {
                    "footnote", "endnote" -> {
                        val type = xp.wordAttr("type")
                        if (type != null && type != "normal") {
                            xp.skipElement()
                            continue
                        }
                        id = xp.wordAttr("id")
                        buf.setLength(0)
                    }
                    "del", "moveFrom" -> xp.skipElement()
                    "t" -> if (id != null) buf.append(xp.nextText())
                    "tab", "br", "cr" -> if (id != null) buf.append(' ')
                }
                XmlPullParser.END_TAG -> when (tag) {
                    "p" -> if (id != null) buf.append(' ')
                    "footnote", "endnote" -> {
                        val text = buf.toString().replace(whitespace, " ").trim()
                        if (id != null && text.isNotEmpty()) out[id] = text
                        id = null
                    }
                }
            }
        }
        return out
    }

    private data class DocxStyle(val name: String?, val base: String?, val outline: Int?)

    private fun docxStyles(xml: ByteArray?): Map<String, DocxStyle> {
        if (xml == null) return emptyMap()
        val out = HashMap<String, DocxStyle>()
        val xp = parser(xml)
        var id: String? = null
        var name: String? = null
        var base: String? = null
        var outline: Int? = null

        while (xp.next() != XmlPullParser.END_DOCUMENT) {
            val tag = xp.wordTag()
            when (xp.eventType) {
                XmlPullParser.START_TAG -> when (tag) {
                    "style" -> {
                        val type = xp.wordAttr("type")
                        if (type != null && type != "paragraph") {
                            xp.skipElement()
                            continue
                        }
                        id = xp.wordAttr("styleId")?.lowercase(Locale.ROOT)
                        name = null
                        base = null
                        outline = null
                    }
                    "name" -> if (id != null) name = xp.wordAttr("val")
                    "basedOn" -> if (id != null) base = xp.wordAttr("val")
                    "outlineLvl" -> if (id != null) outline = xp.outlineLevel()
                }
                XmlPullParser.END_TAG -> if (tag == "style" && id != null) {
                    out[id] = DocxStyle(name, base, outline)
                    id = null
                }
            }
        }
        return out
    }

    /** Стиль абзаца — заголовок? Машинный id сверяем с таблицей стилей, а если
     *  таблицы нет — по самому id: Word зовёт встроенные заголовки `Heading1`,
     *  русская версия — «Заголовок1». */
    private fun isHeadingStyle(style: String?, styles: Map<String, DocxStyle>): Boolean {
        var id = style?.lowercase(Locale.ROOT) ?: return false
        val visited = HashSet<String>()
        while (visited.add(id)) {
            val def = styles[id]
            def?.outline?.let { return it < 9 }
            if (NAME_IS_HEADING.containsMatchIn(id) ||
                def?.name?.let(NAME_IS_HEADING::containsMatchIn) == true) return true
            id = def?.base?.lowercase(Locale.ROOT) ?: return false
        }
        return false
    }

    private val NAME_IS_HEADING = Regex(
        "^(?:heading|заголовок|title|название|chapter|глава)(?:\\s*[1-9])?(?![\\p{L}\\p{N}_])",
        RegexOption.IGNORE_CASE,
    )

    // ---------------- ODT ----------------

    private const val ODT_CONTENT = "content.xml"
    private const val ODT_META = "meta.xml"

    fun parseOdt(data: ByteArray): BookDocument? {
        val files = readEntries(data, setOf(ODT_CONTENT, ODT_META))
        val content = files[ODT_CONTENT] ?: return null
        val chapters = BookParser.blocksToChapters(odtParagraphs(content))
        if (chapters.isEmpty()) return null

        val meta = metadata(files[ODT_META])
        return BookDocument(meta?.title, meta?.author, chapters)
    }

    fun peekOdt(data: ByteArray): BookParser.BookMeta? =
        metadata(readEntries(data, setOf(ODT_META))[ODT_META])

    /** Абзацы ODT. Заголовки тут — отдельный тег `<text:h>`, а сноска
     *  (`<text:note>`) лежит ПРЯМО ВНУТРИ абзаца: её тело — часть той же
     *  разметки. Пока мы внутри заметки, её абзацы идут в отдельный текст. */
    private fun odtParagraphs(xml: ByteArray): List<BookParser.BlockParagraph> {
        val xp = parser(xml)
        val out = ArrayList<BookParser.BlockParagraph>()
        var inBody = false
        var paraDepth = 0
        var heading = false
        var noteDepth = 0
        val buf = StringBuilder()
        val noteBuf = StringBuilder()
        val notes = ArrayList<String>()

        fun flush() {
            val text = buf.toString().replace(whitespace, " ").trim()
            if (text.isNotEmpty() || notes.isNotEmpty()) {
                out.add(BookParser.BlockParagraph(text, text.takeIf { heading }, notes.toList()))
            }
            buf.setLength(0)
            notes.clear()
            paraDepth = 0
        }

        while (xp.next() != XmlPullParser.END_DOCUMENT) {
            val office = xp.namespace == ODF_OFFICE
            val tag = xp.name.takeIf { xp.namespace == ODF_TEXT }
            when (xp.eventType) {
                XmlPullParser.START_TAG -> when {
                    office && xp.name == "text" -> inBody = true
                    !inBody -> continue
                    (office && xp.name == "annotation") || tag == "tracked-changes" ||
                        tag == "note-citation" -> xp.skipElement()
                    tag == "h" || tag == "p" -> if (paraDepth == 0) {
                        paraDepth = xp.depth
                        heading = tag == "h"
                    } else if (noteDepth == 0) {
                        buf.append(' ')
                    }
                    paraDepth == 0 -> continue
                    tag == "note" && noteDepth == 0 -> noteDepth = xp.depth
                    tag == "line-break" || tag == "tab" || tag == "s" ->
                        (if (noteDepth != 0) noteBuf else buf).append(' ')
                }
                XmlPullParser.TEXT -> when {
                    noteDepth != 0 -> noteBuf.append(xp.text)
                    paraDepth != 0 -> buf.append(xp.text)
                }
                XmlPullParser.END_TAG -> when {
                    office && xp.name == "text" -> inBody = false
                    tag == "note" && xp.depth == noteDepth -> {
                        val text = noteBuf.toString().replace(whitespace, " ").trim()
                        if (text.isNotEmpty()) notes.add(text)
                        noteBuf.setLength(0)
                        noteDepth = 0
                    }
                    tag == "p" || tag == "h" -> when {
                        xp.depth == paraDepth -> flush()
                        noteDepth != 0 -> noteBuf.append(' ')
                        paraDepth != 0 -> buf.append(' ')
                    }
                }
            }
        }
        return out
    }
}
