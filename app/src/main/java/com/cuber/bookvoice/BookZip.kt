package com.cuber.bookvoice

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater
import java.util.zip.ZipFile

/** Индекс ZIP позволяет выбирать и распаковывать записи независимо от порядка их хранения. */
internal object BookZip {
    const val BOOK_LIMIT = 64 * 1024 * 1024
    private const val BUFFER_SIZE = 64 * 1024
    private const val END_SIZE = 22
    private const val MAX_TAIL = END_SIZE + 0xffff
    private const val ODT_MIME = "application/vnd.oasis.opendocument.text"

    private class End(val offset: Long, val size: Long, val count: Int)

    class Entry(
        val name: String,
        private val offset: Long,
        private val compressed: Long,
        private val size: Long,
        private val method: Int,
        private val flags: Int,
        private val crc: Long,
    ) {
        fun read(data: ByteArray, limit: Int = BOOK_LIMIT): ByteArray? {
            if (size > limit || compressed > data.size || flags and 1 != 0) return null
            if (offset > data.size - 30L || !signature(data, offset.toInt(), 0x04034b50)) return null
            val local = offset.toInt()
            if (u16(data, local + 8) != method || u16(data, local + 6) and 1 != 0) return null
            val start = offset + 30 + u16(data, local + 26) + u16(data, local + 28)
            if (start + compressed > data.size) return null
            val bytes = when (method) {
                0 -> if (compressed == size) data.copyOfRange(start.toInt(), (start + size).toInt()) else return null
                8 -> inflate(data, start.toInt(), compressed.toInt(), size.toInt()) ?: return null
                else -> return null
            }
            return bytes.takeIf { CRC32().apply { update(it) }.value == crc }
        }
    }

    /** 0 — обычное смещение первой записи. Размеры берём из центрального каталога. */
    fun index(data: ByteArray): List<Entry>? {
        val end = findEnd(data) ?: return null
        // ZIP64 читает потоковый путь. Для небольших записей ZIP64 с обычным
        // центральным каталогом используем 32-битные размеры из каталога.
        if (end.count == 0xffff || end.offset > data.size || end.size > data.size) return null
        var pos = end.offset.toInt()
        val limit = (end.offset + end.size).toInt()
        val entries = ArrayList<Entry>()
        repeat(end.count) {
            if (pos > limit - 46 || !signature(data, pos, 0x02014b50)) return null
            val flags = u16(data, pos + 8)
            val nameLength = u16(data, pos + 28)
            val next = pos.toLong() + 46 + nameLength + u16(data, pos + 30) + u16(data, pos + 32)
            if (next > limit) return null
            val name = String(data, pos + 46, nameLength, Charsets.UTF_8)
            if (name.isNotEmpty() && !name.endsWith('/') && !name.endsWith('\\')) {
                entries.add(Entry(
                    name, u32(data, pos + 42), u32(data, pos + 20), u32(data, pos + 24),
                    u16(data, pos + 10), flags, u32(data, pos + 16),
                ))
            }
            pos = next.toInt()
        }
        return entries
    }

    fun isComplete(data: ByteArray): Boolean = findEnd(data) != null

    fun isComplete(file: File): Boolean = RandomAccessFile(file, "r").use { input ->
        val length = input.length()
        val tail = ByteArray(minOf(length, MAX_TAIL.toLong()).toInt())
        input.seek(length - tail.size)
        input.readFully(tail)
        findEnd(tail, length - tail.size) != null
    }

    fun containerExtension(data: ByteArray, entries: List<Entry>, odtHint: Boolean = false): String? {
        val byPath = entries.associateBy { BookParser.normName(it.name) }
        return containerExtension(byPath.keys, odtHint) { byPath["mimetype"]?.read(data, 256) }
    }

    fun containerExtension(zip: ZipFile, odtHint: Boolean): String? {
        val byPath = zip.entries().asSequence().filterNot { it.isDirectory }
            .associateBy { BookParser.normName(it.name) }
        return containerExtension(byPath.keys, odtHint) {
            byPath["mimetype"]?.let { zip.getInputStream(it).use { input -> readCapped(input, 256) } }
        }
    }

    private fun containerExtension(paths: Set<String>, odtHint: Boolean, mime: () -> ByteArray?): String? {
        // 14.12.2026: путь может лежать В ПАПКЕ («899535/META-INF/container.xml»).
        // Флибуста так и упаковывает часть книг: раньше точное совпадение не
        // находилось, EPUB считался обычным архивом, сохранялся как .zip — и
        // потом не открывался («формат не поддерживается», журнал тестера
        // 13.12). Теперь смотрим и на хвост пути.
        fun has(name: String): Boolean =
            paths.any { it == name || it.endsWith("/$name") }
        return when {
            has("meta-inf/container.xml") -> ".epub"
            has("word/document.xml") -> ".docx"
            has("content.xml") -> {
                val type = mime()?.toString(Charsets.UTF_8)?.trim()
                if (type == ODT_MIME || (type == null && odtHint)) ".odt" else null
            }
            else -> null
        }
    }

    /** Законченная запись, прочитанная целиком в пределах указанного объёма. */
    fun readCapped(input: InputStream, limit: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_SIZE)
        while (true) {
            val n = input.read(buffer, 0, minOf(buffer.size, limit - out.size() + 1))
            if (n < 0) return out.toByteArray()
            if (n == 0 || n > limit - out.size()) return null
            out.write(buffer, 0, n)
        }
    }

    private fun findEnd(data: ByteArray, base: Long = 0): End? {
        for (i in data.size - END_SIZE downTo maxOf(0, data.size - MAX_TAIL)) {
            if (!signature(data, i, 0x06054b50) || u16(data, i + 20) != data.size - i - END_SIZE) continue
            if (u16(data, i + 4) != 0 || u16(data, i + 6) != 0) continue
            val count = u16(data, i + 10)
            if (count != u16(data, i + 8)) continue
            val size = u32(data, i + 12)
            val offset = u32(data, i + 16)
            if (count == 0xffff || size == 0xffffffffL || offset == 0xffffffffL) {
                // Указатель ZIP64 стоит перед обычной записью конца каталога.
                if (signature(data, i - 20, 0x07064b50)) return End(offset, size, 0xffff)
                if (size == 0xffffffffL || offset == 0xffffffffL) continue
            }
            if (size < 46L * count || offset + size > base + i) continue
            return End(offset, size, count)
        }
        return null
    }

    private fun inflate(data: ByteArray, start: Int, compressed: Int, size: Int): ByteArray? {
        val inflater = Inflater(true)
        return try {
            inflater.setInput(data, start, compressed)
            val out = ByteArrayOutputStream(minOf(size, BUFFER_SIZE))
            val buffer = ByteArray(BUFFER_SIZE)
            while (!inflater.finished()) {
                val n = inflater.inflate(buffer, 0, minOf(buffer.size, size - out.size() + 1))
                if (n == 0 && !inflater.finished() || n > size - out.size()) return null
                out.write(buffer, 0, n)
            }
            if (out.size() == size && inflater.remaining == 0) out.toByteArray() else null
        } catch (_: DataFormatException) {
            null
        } finally {
            inflater.end()
        }
    }

    private fun signature(data: ByteArray, at: Int, value: Int): Boolean =
        at >= 0 && at <= data.size - 4 && u32(data, at) == value.toLong()

    private fun u16(data: ByteArray, at: Int): Int =
        (data[at].toInt() and 0xff) or ((data[at + 1].toInt() and 0xff) shl 8)

    private fun u32(data: ByteArray, at: Int): Long =
        u16(data, at).toLong() or (u16(data, at + 2).toLong() shl 16)
}
