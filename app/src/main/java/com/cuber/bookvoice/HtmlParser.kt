package com.cuber.bookvoice

import java.net.URLDecoder
import java.util.Locale

/** Извлекает текст, главы и сноски из отдельной HTML-книги (msg5025). */
internal object HtmlParser {
    private val spaces = Regex("[\\s\\u00A0\\u2002-\\u2009\\u202F]+")
    private val entities = Regex("&(?:#[xX][0-9a-fA-F]+|#[0-9]+|[A-Za-z][A-Za-z0-9]*);")
    private val attributes = Regex("""([^\s/="'<>]+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+)))?""")
    private val voidTags = setOf("area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr")
    private val hiddenTags = setOf("template", "svg", "math", "object")
    private val rawClosers = listOf("title", "script", "style", "textarea", "iframe", "noscript").associateWith { name ->
        Regex("</(?:[A-Za-z][\\w-]*:)?$name(?=[\\s/>])", RegexOption.IGNORE_CASE)
    }
    private val noteGroups = setOf("div", "section", "ol", "ul", "aside", "dl")
    private val noteElements = noteGroups + setOf("li", "p", "footer", "header")
    private val noteMarker = Regex("footnote|endnote|сноск|примеч", RegexOption.IGNORE_CASE)

    private class Tag(
        val name: String,
        val start: Int,
        val end: Int,
        val attrStart: Int = end,
        val closing: Boolean = false,
        val single: Boolean = false,
        val rawText: String? = null,
    ) {
        var parent: Tag? = null
        var hidden = false
        var innerEnd = -1
        var outerEnd = end
        var closed = false

        fun attrs(html: String): Map<String, String> {
            if (closing || attrStart >= end - 1) return emptyMap()
            val out = HashMap<String, String>()
            for (m in attributes.findAll(html.substring(attrStart, end - 1))) {
                val value = (2..4).firstNotNullOfOrNull { m.groups[it]?.value }.orEmpty()
                out.putIfAbsent(m.groupValues[1].lowercase(Locale.ROOT), decode(value))
            }
            return out
        }
    }

    private fun isHeading(name: String): Boolean = name.length == 2 && name[0] == 'h' && name[1] in '1'..'6'

    private fun decode(text: String): String = entities.replace(text) { match ->
        val value = match.value
        if (!value.startsWith("&#")) return@replace BookParser.unescape(value)
        val hex = value[2] == 'x' || value[2] == 'X'
        val code = if (hex) value.substring(3, value.lastIndex).toIntOrNull(16)
            else value.substring(2, value.lastIndex).toIntOrNull()
        if (code == null || code !in 1..0x10FFFF || code in 0xD800..0xDFFF) "\uFFFD"
        else String(Character.toChars(code))
    }

    private fun normalized(text: String): String = spaces.replace(text, " ").trim()

    fun parse(data: ByteArray): BookDocument? {
        val html = BookParser.decodeText(data)
        val tags = indexTags(html)
        val meta = metadata(html, tags.asSequence())
        val body = tags.firstOrNull { it.name == "body" && !it.closing && !it.hidden }
        val from = body?.end ?: 0
        val to = body?.innerEnd?.takeIf { it >= from } ?: html.length
        val notes = notes(html, tags, from, to)
        val blocks = blocks(html, tags, from, to, notes)
        val chapters = BookParser.blocksToChapters(blocks).ifEmpty {
            // Если в файле одни заголовки, их текст — всё, что можно прочитать.
            BookParser.blocksToChapters(blocks.map { BookParser.BlockParagraph(it.text, notes = it.notes) })
        }
        if (chapters.isEmpty()) return null
        return BookDocument(meta?.title, meta?.author, chapters)
    }

    fun peek(data: ByteArray): BookParser.BookMeta? {
        val html = BookParser.decodeText(data)
        return metadata(html, scan(html))
    }

    private fun metadata(html: String, tags: Sequence<Tag>): BookParser.BookMeta? {
        var title: String? = null
        var author: String? = null
        val hidden = ArrayDeque<String>()
        for (tag in tags) {
            if (tag.name in hiddenTags) {
                if (tag.closing) {
                    if (hidden.lastOrNull() == tag.name) hidden.removeLast()
                } else if (!tag.single) hidden.addLast(tag.name)
                continue
            }
            if (tag.closing || hidden.isNotEmpty()) continue
            when (tag.name) {
                "body", in BookParser.blockTagNames -> break
                "title" -> if (title == null) {
                    title = tag.rawText?.let { normalized(decode(it)).ifEmpty { null } }
                }
                "meta" -> if (author == null) {
                    val attrs = tag.attrs(html)
                    if (attrs["name"]?.trim().equals("author", ignoreCase = true)) {
                        author = attrs["content"]?.let { normalized(it).ifEmpty { null } }
                    }
                }
            }
            if (title != null && author != null) break
        }
        return if (title == null && author == null) null else BookParser.BookMeta(title, author)
    }

    private fun tagEnd(html: String, from: Int): Int {
        var quote = '\u0000'
        for (i in from until html.length) {
            val ch = html[i]
            if (quote != '\u0000') {
                if (ch == quote) quote = '\u0000'
            } else when (ch) {
                '\'', '"' -> quote = ch
                '>' -> return i + 1
                '<' -> return -1
            }
        }
        return -1
    }

    /** Пропускаем комментарии и сырое содержимое script/style до их настоящих границ. */
    private fun scan(html: String): Sequence<Tag> = sequence {
        var cursor = 0
        while (cursor < html.length) {
            val start = html.indexOf('<', cursor)
            if (start < 0 || start + 1 == html.length) break
            cursor = start + 1
            val marker = html[cursor]
            if (html.startsWith("<![CDATA[", start)) {
                val dataStart = start + 9
                val close = html.indexOf("]]>", dataStart)
                val dataEnd = if (close < 0) html.length else close
                cursor = if (close < 0) dataEnd else close + 3
                yield(Tag("#cdata", start, cursor, single = true, rawText = html.substring(dataStart, dataEnd)))
                continue
            }
            if (marker == '!' || marker == '?') {
                val end = if (html.startsWith("<!--", start)) {
                    val close = html.indexOf("-->", start + 4)
                    if (close < 0) html.length else close + 3
                } else tagEnd(html, cursor + 1)
                if (end > 0) {
                    yield(Tag("", start, end, single = true))
                    cursor = end
                }
                continue
            }
            val closing = marker == '/'
            val nameStart = cursor + if (closing) 1 else 0
            val first = html.getOrNull(nameStart)
            if (first == null || (first !in 'a'..'z' && first !in 'A'..'Z')) continue
            var nameEnd = nameStart + 1
            while (nameEnd < html.length && !html[nameEnd].isWhitespace() && html[nameEnd] !in "/><") nameEnd++
            val end = tagEnd(html, nameEnd)
            if (end < 0) continue
            val name = html.substring(nameStart, nameEnd).substringAfter(':').lowercase(Locale.ROOT)
            val single = name in voidTags || html[end - 2] == '/' &&
                (html[end - 3].isWhitespace() || html[end - 3] in "'\"" || end - 2 == nameEnd)
            val rawCloser = if (closing || single) null else rawClosers[name]
            if (rawCloser != null) {
                val close = rawCloser.find(html, end)
                val rawEnd = close?.let { tagEnd(html, it.range.last + 1) }?.takeIf { it > 0 } ?: html.length
                val title = if (name == "title") html.substring(end, close?.range?.first ?: rawEnd) else null
                yield(Tag(name, start, rawEnd, single = true, rawText = title))
                cursor = rawEnd
            } else {
                yield(Tag(name, start, end, nameEnd, closing, single))
                cursor = end
            }
        }
    }

    /** Индекс границ нужен для сносок. У li и p закрывающие теги могут отсутствовать. */
    private fun indexTags(html: String): List<Tag> {
        val tags = ArrayList<Tag>()
        val stack = ArrayDeque<Tag>()
        val open = HashMap<String, ArrayDeque<Tag>>()
        var hidden: Tag? = null

        fun last(name: String): Tag? = open[name]?.lastOrNull()

        fun closeThrough(target: Tag, at: Int, explicitEnd: Int? = null) {
            do {
                val item = stack.removeLast()
                open.getValue(item.name).removeLast()
                if (item === hidden) hidden = null
                item.innerEnd = at
                item.closed = item === target && explicitEnd != null
                item.outerEnd = if (item.closed) explicitEnd ?: at else at
            } while (item !== target)
        }

        for (tag in scan(html)) {
            if (tag.closing) {
                val hiddenStart = hidden?.start ?: -1
                last(tag.name)?.takeIf { it.start >= hiddenStart }?.let { closeThrough(it, tag.start, tag.end) }
            } else {
                if (hidden == null) {
                    if (tag.name == "body" || tag.name in BookParser.blockTagNames) {
                        last("head")?.let { closeThrough(it, tag.start) }
                        last("p")?.let { closeThrough(it, tag.start) }
                    }
                    if (tag.name == "li") {
                        val listStart = maxOf(last("ol")?.start ?: -1, last("ul")?.start ?: -1)
                        last("li")?.takeIf { it.start > listStart }?.let { closeThrough(it, tag.start) }
                    }
                    if (tag.name == "a") last("a")?.let { closeThrough(it, tag.start) }
                }
                tag.parent = stack.lastOrNull()
                tag.hidden = hidden != null
                if (!tag.single) {
                    stack.addLast(tag)
                    open.getOrPut(tag.name, ::ArrayDeque).addLast(tag)
                    if (hidden == null && tag.name in hiddenTags) hidden = tag
                }
            }
            tags.add(tag)
        }
        return tags
    }

    private fun fragment(value: String?): String? {
        val id = value?.trim()?.takeIf { it.startsWith('#') }?.drop(1)?.takeIf { it.isNotEmpty() } ?: return null
        return try {
            URLDecoder.decode(id.replace("+", "%2B"), "UTF-8")
        } catch (_: IllegalArgumentException) {
            id
        }
    }

    private data class Candidate(val tag: Tag, val id: String, val regionEnd: Int)
    private data class Reference(val tag: Tag, val origin: String?)
    private class Notes(val byAnchor: Map<Int, String> = emptyMap(), val removed: Map<Int, Int> = emptyMap())

    private fun notes(html: String, tags: List<Tag>, from: Int, to: Int): Notes {
        val candidates = ArrayList<Candidate>()
        val references = HashMap<String, MutableList<Reference>>()
        var hiddenThrough = from
        var regionEnd = from
        for (tag in tags) {
            if (tag.start >= to) break
            if (tag.start < hiddenThrough || tag.closing) continue
            if (tag.name == "head" || tag.name in hiddenTags) {
                hiddenThrough = tag.outerEnd
                continue
            }
            val inRegion = tag.start < regionEnd
            if (!inRegion && tag.name != "a" && tag.name !in noteElements) continue
            val attrs = tag.attrs(html)
            if (attrs.isEmpty()) continue
            val id = attrs["id"] ?: if (tag.name == "a") attrs["name"] else null
            val role = attrs["role"]
            val type = attrs["epub:type"]
            val markers = spaces.split(attrs["class"].orEmpty())
            val single = role == "doc-footnote" || role == "doc-endnote" ||
                type == "footnote" || type == "endnote" || markers.any { it.equals("footnote", true) || it.equals("endnote", true) }
            val group = tag.name in noteGroups && (role == "doc-endnotes" || type == "footnotes" ||
                type == "endnotes" || noteMarker.containsMatchIn("${attrs["class"].orEmpty()} ${id.orEmpty()}"))
            if ((single || group) && tag.innerEnd >= tag.end) regionEnd = maxOf(regionEnd, tag.innerEnd)
            if (id != null && (inRegion || single)) candidates.add(Candidate(tag, id, regionEnd))
            if (!inRegion && !single && tag.name == "a" && (tag.closed || tag.single)) {
                fragment(attrs["href"])?.let { references.getOrPut(it, ::ArrayList).add(Reference(tag, id)) }
            }
        }

        val moved = HashMap<Int, Int>()
        val byAnchor = HashMap<Int, String>()
        for ((i, candidate) in candidates.withIndex()) {
            val refs = references[candidate.id] ?: continue
            val tag = candidate.tag
            if (tag.innerEnd > candidate.regionEnd || tag.innerEnd < 0 && !tag.single) continue
            val backTo = refs.mapNotNullTo(HashSet()) { it.origin }
            var end = tag.outerEnd
            var text = noteText(html, tags, tag.end, maxOf(tag.end, tag.innerEnd), backTo)
            // Старый HTML ставит пустой <a name="fn1"></a> перед текстом заметки.
            if (text.isEmpty() && tag.name == "a") {
                val next = candidates.getOrNull(i + 1)?.tag?.start ?: candidate.regionEnd
                val parent = tag.parent?.innerEnd?.takeIf { it >= end } ?: candidate.regionEnd
                val limit = minOf(next, parent, candidate.regionEnd)
                text = noteText(html, tags, end, limit, backTo)
                end = limit
            }
            if (text.isEmpty()) continue
            references.remove(candidate.id)
            moved[tag.start] = end
            for (ref in refs) byAnchor[ref.tag.start] = text
        }
        return Notes(byAnchor, moved)
    }

    private fun noteText(html: String, tags: List<Tag>, from: Int, to: Int, backTo: Set<String>): String {
        val text = blocks(html, tags, from, to, Notes(), backTo).joinToString(" ") { it.text }
        return BookParser.withoutMarks(text, emptyList())
    }

    private fun blocks(
        html: String,
        tags: List<Tag>,
        from: Int,
        to: Int,
        notes: Notes,
        backTo: Set<String>? = null,
    ): List<BookParser.BlockParagraph> {
        if (from >= to) return emptyList()
        val out = ArrayList<BookParser.BlockParagraph>()
        val buf = StringBuilder()
        val here = ArrayList<String>()
        var heading: String? = null

        fun flush() {
            val text = normalized(buf.toString())
            if (heading != null && text.isNotEmpty()) {
                out.add(BookParser.BlockParagraph(text, text))
                if (here.isNotEmpty()) out.add(BookParser.BlockParagraph("", notes = here.toList()))
            } else if (text.isNotEmpty() || here.isNotEmpty()) {
                out.add(BookParser.BlockParagraph(text, notes = here.toList()))
            }
            buf.setLength(0)
            here.clear()
            heading = null
        }

        var cursor = from
        val index = tags.binarySearchBy(from) { it.start }.let { if (it >= 0) it else -it - 1 }
        for (i in index until tags.size) {
            val tag = tags[i]
            if (tag.start >= to) break
            if (tag.start < cursor) continue
            buf.append(decode(html.substring(cursor, tag.start)))
            cursor = tag.end
            val moved = notes.removed[tag.start]
            val note = notes.byAnchor[tag.start]
            when {
                moved != null -> {
                    if (tag.name in BookParser.blockTagNames) flush()
                    cursor = moved
                }
                note != null -> {
                    here.add(note)
                    cursor = tag.outerEnd
                }
                tag.name == "#cdata" -> buf.append(tag.rawText)
                tag.name == "head" || tag.name in hiddenTags -> cursor = tag.outerEnd
                backTo != null && tag.name == "a" && tag.closed -> {
                    val attrs = tag.attrs(html)
                    if (attrs["role"] == "doc-backlink" ||
                        spaces.split(attrs["class"].orEmpty()).any { it == "footnote-backref" || it == "footnote-back" } ||
                        fragment(attrs["href"]) in backTo) cursor = tag.outerEnd
                }
                backTo == null && isHeading(tag.name) -> {
                    if (!tag.closing || heading == tag.name) flush()
                    if (!tag.closing) heading = tag.name
                }
                tag.name == "br" && heading != null -> buf.append(' ')
                tag.name == "br" || tag.name in BookParser.blockTagNames -> flush()
            }
        }
        if (cursor < to) buf.append(decode(html.substring(cursor, to)))
        flush()
        return out
    }
}
