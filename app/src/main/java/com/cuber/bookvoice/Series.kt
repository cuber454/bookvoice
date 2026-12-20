package com.cuber.bookvoice

import android.net.Uri
import java.util.Locale

/**
 * Серия книги: имя, номер и ключ группы (16.12.2026, просьба Сержа — сворачивать
 * серии на полке, чтобы они не сваливались в один список).
 *
 * Зачем отдельный файл и почему НИЧЕГО НЕ ПЕРЕПИСЫВАЕТ. Настоящее имя и номер
 * серии знает только FB2 (`<sequence name= number=>`), и они лежат в записи
 * (`BookRecord.series`, `seriesNo`). У EPUB, TXT, PDF и у файлов, скачанных
 * не из каталога, серии в метаданных нет вовсе — такие книги падали в блок
 * «без серии», группировать было нечего. Переписывать запись ради догадки нельзя:
 * синхронизация узнаёт книгу по «имя + размер», а авто-скан сравнивает путь, —
 * лишние правки в записях стоили бы потерянных мест чтения. Поэтому здесь чистые
 * функции: они берут то, что УЖЕ есть в записи и в пути файла, и отдают имя и
 * номер для показа и порядка. Сохранённые значения не меняются ни на байт.
 *
 * Откуда берётся серия, в порядке доверия:
 * 1. метаданные файла (`seriesNo` и `series` из FB2) — точные;
 * 2. имя книги («Война и мир. Том 3», «Хроники Амбера 2»);
 * 3. имя файла («03 - Рыцарь семи частей.fb2», «Том 2.epub»);
 * 4. папка: пачка из каталога ложится в «Автор/Серия/файл» (правило 20.11.2026),
 *    так что для EPUB и TXT путь — единственный источник имени серии.
 *
 * Номер НИКОГДА не выдумывается. Если скачаны первая и пятая книги, на полке
 * так и останется 1 и 5: числа, которых мы не знаем, не показываем, а книги без
 * номера встают после пронумерованных той же серии. Иначе человек решит, что
 * читает третью книгу серии, которой не существует.
 */
object Series {

    /** Имя серии для показа. Пусто — серии нет; `""` в записи значит «проверено,
     *  серии нет» и подстановку из пути НЕ включает (так решение разбора
     *  уважается: там серии искали честно).
     *
     *  Оговорка 17.12.2026: если книга скачана ИЗ ЛЕНТЫ СЕРИИ (`seriesFeed` есть),
     *  каталог сам сказал, что книга серийная, — и пустой ответ разбора (в файле
     *  тега sequence просто нет) не имеет права прятать книгу в «Без серии». Папку
     *  под такую книгу мы завели сами, значит имя серии там настоящее. */
    fun nameOf(rec: BookRecord, booksRoot: String?): String? {
        rec.series?.takeIf { it.isNotBlank() }?.let { return it.trim() }
        if (rec.series != null && rec.seriesFeed.isNullOrBlank()) return null
        return seriesFromPath(rec, booksRoot)
    }

    /** Номер книги в серии: сначала из метаданных, потом из названия, потом из
     *  имени файла. null — номера нет, и показывать его нельзя. */
    fun numberOf(rec: BookRecord): String? {
        rec.seriesNo?.takeIf { it.isNotBlank() }?.let { return normalizeNumber(it) }
        numberFromText(rec.displayTitle)?.let { return it }
        return numberFromText(fileNameOf(rec))
    }

    /** Ключ группы: автор + имя серии, приведённые к одному виду. Разные авторы с
     *  одинаковым названием серии («Избранное», «Зарубежная проза») не должны
     *  слипаться в одну группу. null — группа не нужна. */
    fun keyOf(author: String?, name: String?): String? {
        val n = norm(name) ?: return null
        if (n.isEmpty()) return null
        return norm(author).orEmpty() + "\u0001" + n
    }

    /** Порядковый ключ внутри серии: числом, чтобы «1.5» встало между 1 и 2.
     *  Без номера — в конец своей серии. */
    fun orderKey(no: String?): Double =
        no?.trim()?.replace(',', '.')?.toDoubleOrNull() ?: Double.MAX_VALUE

    /** Имя серии из пути «…/Автор/Серия/файл»: родительский каталог файла, если
     *  он не совпадает с папкой автора и не является корнем папки книг.
     *  Работает и для file://, и для SAF-адресов вида …/document/primary:Books/… */
    fun seriesFromPath(rec: BookRecord, booksRoot: String?): String? {
        val segs = pathSegments(rec.uri) ?: return null
        if (segs.size < 2) return null
        val file = segs.last()
        val parent = segs[segs.size - 2]
        // Файл лежит прямо в корне книг — это не серия.
        if (booksRoot != null && norm(parent) == norm(lastSegment(booksRoot))) return null
        if (norm(parent) == norm(rec.author)) return null
        if (parent.isBlank() || parent == file) return null
        // Служебные имена папок серией быть не могут.
        if (parent.equals("Books", ignoreCase = true) || parent.equals("Книги", ignoreCase = true)) return null
        return parent.trim().takeIf { it.length in 2..80 }
    }

    /** Файл книги (для имён в строках и журнала). */
    fun fileNameOf(rec: BookRecord): String {
        val segs = pathSegments(rec.uri) ?: return rec.displayTitle
        return segs.lastOrNull().orEmpty()
    }

    /** Части пути книги: для file:// — обычный путь, для SAF — расшифрованная
     *  ветка документа («primary:Books/Автор/Серия/файл.fb2»).
     *  Каждую часть раскодуем (17.12.2026): запись книги, скачанной из каталога,
     *  пришла адресом с `%D0%9F…`, и по такому пути папка серии читалась как
     *  непонятная азбука — книга попадала в «Без серии», хотя лежала в своей папке.
     *
     *  Разбор — чистая функция от строки адреса, поэтому результат запоминаем
     *  (18.12.2026, жалоба тестера на долгую загрузку библиотеки): за одну
     *  сборку полки путь одной и той же книги спрашивают несколько раз, а
     *  `Uri.parse` с расшифровкой на двух тысячах записей — это заметная часть
     *  времени показа списка. Пустой список в кэше значит «частей нет» (настоящий
     *  ответ пустым не бывает — пустые части мы отбрасываем). Кэш живёт в памяти
     *  процесса; при достижении потолка очищается целиком, чтобы разросшаяся
     *  библиотека не удерживала память вечно.
     *
     *  18.12.2026 (жалоба тестера «полка падает» на пяти тысячах книг). Разбор шёл
     *  через `Uri.parse`, и замер стадий пересчёта серий показал, что на нём стоит
     *  около полсекунды ГЛАВНОЙ нитки: адреса книг уникальны, поэтому на первом
     *  показе кэш промахивается по каждой записи, а объект Uri с расшифровкой пути
     *  — дорогое удовольствие. Те же части собираются простой работой со строкой:
     *  у `file://` путь идёт сразу после схемы, у SAF-адреса всё дерево лежит в
     *  последнем сегменте, разделённое `%2F` и `%3A`. Результат прежний. */
    private fun pathSegments(uri: String?): List<String>? {
        if (uri.isNullOrBlank()) return null
        pathCache[uri]?.let { return it.ifEmpty { null } }
        val raw = runCatching {
            val head = uri.indexOf('?').let { if (it < 0) uri else uri.substring(0, it) }
                .let { val h = it.indexOf('#'); if (h < 0) it else it.substring(0, h) }
            val parts = if (head.startsWith("file://")) {
                head.substring(7).split('/')
            } else {
                Uri.decode(head.substringAfterLast('/')).split('/', ':')
            }
            parts.map { Uri.decode(it) ?: it }
                .filter { it.isNotBlank() }
                .takeIf { it.isNotEmpty() }
        }.getOrNull().orEmpty()
        if (pathCache.size >= PATH_CACHE_MAX) pathCache.clear()
        pathCache[uri] = raw
        return raw.ifEmpty { null }
    }

    private val pathCache = java.util.concurrent.ConcurrentHashMap<String, List<String>>()
    private const val PATH_CACHE_MAX = 8000

    private fun lastSegment(path: String): String =
        path.trimEnd('/').substringAfterLast('/')

    /**
     * Номер из текста. Разрешены только явные формы, где число заведомо про
     * порядок книг, а не про год или часть названия:
     * «книга 2», «том 3», «часть 4», «выпуск 5», «book 2», «vol. 3», «№ 7», «#7»,
     * начало имени «03 - Название», «3. Название», «(2)» в конце, и римские
     * цифры после того же слова («том II»).
     * Год («1984», «(2012)») отсекается пределом в 999 и требованием служебного
     * слова или разделителя.
     */
    fun numberFromText(text: String?): String? {
        val t = text ?: return null
        if (t.isBlank()) return null
        // Дешёвый предохранитель перед регулярками (18.12.2026, жалоба тестера
        // «полка падает» на 5000 книгах): замер по стадиям пересчёта серий показал,
        // что на пяти тысячах записях разбор номера стоит 375 мс ГЛАВНОЙ нитки —
        // это восемь поисков регулярным выражением на каждую книгу, из них три
        // ищут цифры. Без цифры в тексте эти три ничего найти не могут по своей
        // форме, поэтому их просто не запускаем. Порядки и результаты не меняются:
        // «том II» без цифр по-прежнему проверяется последней регуляркой.
        var hasDigit = false
        var hasRomanLetter = false
        for (ch in t) {
            if (!hasDigit && ch in '0'..'9') hasDigit = true
            if (!hasRomanLetter && (ch == 'i' || ch == 'I' || ch == 'v' || ch == 'V' ||
                    ch == 'x' || ch == 'X')
            ) hasRomanLetter = true
            if (hasDigit && hasRomanLetter) break
        }
        if (hasDigit) {
            KEYWORD.find(t)?.let { return normalizeNumber(it.groupValues[1]) }
            // «03 - Название»: число обязано стоять в самом начале, проверять
            // якорный шаблон по всей строке незачем.
            val head = t.trimStart()
            if (head.isNotEmpty() && head[0] in '0'..'9') {
                LEADING.find(t)?.let { return normalizeNumber(it.groupValues[1]) }
            }
            // «(2)» только в конце имени и только до 99: скобка в середине — обычно
            // издательство или год.
            if (t.endsWith(')') || t.endsWith(' ')) {
                TRAILING_PAREN.find(t)?.let {
                    val n = it.groupValues[1].toIntOrNull() ?: return@let
                    if (n in 1..99) return n.toString()
                }
            }
        }
        // Римские цифры пишутся латинскими i, v и x — без них шаблон искать нечего.
        if (hasRomanLetter) {
            KEYWORD_ROMAN.find(t)?.let { return romanToNumber(it.groupValues[1])?.toString() }
        }
        return null
    }

    /** Число к виду, в котором его хранят в `seriesNo`: «3», «1.5», без пробелов. */
    fun normalizeNumber(raw: String): String? {
        val v = raw.trim().replace(',', '.').trimEnd('.')
        if (v.isEmpty()) return null
        val d = v.toDoubleOrNull() ?: return null
        if (d <= 0.0 || d > 9999.0) return null
        return if (d == d.toLong().toDouble()) d.toLong().toString() else v
    }

    /** Порядковое число прописью для заголовка серии и списка внутри неё. */
    fun numberLabel(no: String?): String? = normalizeNumber(no ?: "")

    private fun norm(s: String?): String? {
        if (s.isNullOrBlank()) return null
        // Автор и имя серии ПОВТОРЯЮТСЯ от книги к книге: на полке в две тысячи
        // записей авторов десятки. Приведение к общему виду — чистая функция от
        // строки, поэтому запоминаем ответ (18.12.2026, жалоба тестера на долгую
        // загрузку: на просчёт серий уходило полсекунды, и почти всё это была
        // обработка одних и тех же имён). Потолок — чтобы огромная библиотека не
        // держала память вечно; при переполнении кэш очищается целиком.
        normCache[s]?.let { return it }
        val v = s.lowercase(Locale.ROOT)
            .replace(NORM_STRIP, " ")
            .replace(NORM_SPACES, " ")
            .trim()
        if (normCache.size >= NORM_CACHE_MAX) normCache.clear()
        normCache[s] = v
        return v
    }

    private val normCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private const val NORM_CACHE_MAX = 4000

    // 18.12.2026 (жалоба тестера: «после обновления библиотека грузится дольше»,
    // книг у него почти две тысячи): эти две регулярки стояли ВНУТРИ функции, а
    // `Regex(...)` компилирует шаблон при каждом вызове. `norm` зовётся по два-три
    // раза на книгу, книг на полке тысячи — только компиляция шаблонов съедала
    // сотни миллисекунд на каждом показе полки. Шаблон неизменный, поэтому
    // скомпилирован один раз в поле объекта.
    private val NORM_STRIP = Regex("[^\\p{L}\\p{N} ]")
    private val NORM_SPACES = Regex("\\s+")

    private fun romanToNumber(raw: String): Int? = ROMAN[raw.lowercase(Locale.ROOT)]

    private val KEYWORD = Regex(
        "(?i)\\b(?:книг[аи]|том[ау]?|часть|части|выпуск|кн\\.|т\\.|ч\\.|book|vol\\.?|volume|part)\\s*(?:№|#)?\\s*(\\d{1,3})(?![\\d.])"
    )
    private val KEYWORD_ROMAN = Regex(
        "(?i)\\b(?:книг[аи]|том[ау]?|часть|части|выпуск|book|vol\\.?|volume|part)\\s+(i{1,3}|iv|vi{0,3}|ix|x|xi|xiv|viii)(?![a-zа-я])"
    )
    private val LEADING = Regex("^\\s*(\\d{1,3})\\s*[-–—.:]\\s*\\p{L}")
    private val TRAILING_PAREN = Regex("\\((\\d{1,3})\\)\\s*$")

    private val ROMAN = mapOf(
        "i" to 1, "ii" to 2, "iii" to 3, "iv" to 4, "v" to 5, "vi" to 6,
        "vii" to 7, "viii" to 8, "ix" to 9, "x" to 10, "xi" to 11, "xii" to 12,
        "xiv" to 14,
    )
}
