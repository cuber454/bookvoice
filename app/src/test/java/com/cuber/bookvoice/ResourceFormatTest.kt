package com.cuber.bookvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/**
 * Проверка ресурсных строк с подстановками — на компьютере, до сборки.
 *
 *  Почему он появился. 20.12.2026 журнал Сержа принёс падение настроек: в
 *  `R.plurals.removed_log_count` было написано `%1 запись` без буквы типа
 *  аргумента. Форматировщик читает «1» как ширину, видит после неё пробел и
 *  бросает `UnknownFormatConversionException: Conversion = ' '`. Строка
 *  использовалась в `getQuantityString`, то есть падало всё окно «Библиотека и
 *  скачанные», и только у тех, кто хоть одну книгу убрал с полки. Жило с 0.9.3
 *  (сборка 261) и ловилось только пальцем по экрану.
 *
 *  Что проверяет.
 *  1. Берёт ВСЕ строки и множественные формы из `res/values*` и собирает каждую
 *     настоящим `String.format` с dummy-аргументами ПОДХОДЯЩИХ ТИПОВ. Тип
 *     берётся по номеру аргумента, а не по порядку появления: форма «one» вправе
 *     число не показывать вовсе (`shelf_dead_removed` так и делает: «С полки
 *     убрана книга, которой больше нет на месте: %2$s»), и это не ошибка.
 *  2. Смотрит, чтобы в разных формах одной plurals у одного и того же номера
 *     аргумента был ОДИН класс: иначе «2 книги» соберутся, а «5 книг» уронят
 *     экран посреди вызова.
 *  3. Строки с `formatted="false"` не трогает: там знак «%» пишется как есть.
 *
 *  Чего он НЕ проверяет: сколько аргументов передаёт конкретное место в коде.
 *  Аргументы подбираются по самим спецификаторам, поэтому вызов `getString(id)`
 *  без аргументов от строки с `%1$s` мимо. Ловится именно класс «битая форматная
 *  строка» — тот, что валил приложение.
 *
 *  Как запустить перед выпуском вместе с линтом:
 *  `.\gradlew.bat :app:testDebugUnitTest :app:lintDebug`.
 */
class ResourceFormatTest {

    /** Буквы преобразования, которые понимает форматировщик Android. Латиница:
     *  кириллическая «з» или «с» после «%» — как раз та опечатка, что уронила
     *  настройки, и она должна быть отвергнута. */
    private companion object {
        const val ALLOWED_CONV = "aAbBcCdDeEfFgGhHnNoOsStTxX"
    }

    @Test
    fun `каждая ресурсная строка с подстановкой собирается форматировщиком`() {
        val module = moduleDir()
        val values = File(module, "src/main/res").listFiles { f ->
            f.isDirectory && f.name.startsWith("values")
        }?.sortedBy { it.name } ?: emptyList()
        assertTrue("не нашёл res/values в $module", values.isNotEmpty())

        val problems = ArrayList<String>()
        var stringCount = 0
        var pluralCount = 0
        for (dir in values) {
            val files = (dir.listFiles { x -> x.isFile && x.name.endsWith(".xml") } ?: emptyArray()).sortedBy { it.name }
            for (f in files) {
                val doc = newDoc(f) ?: continue
                val kids = doc.documentElement.childNodes
                for (i in 0 until kids.length) {
                    val e = kids.item(i) as? Element ?: continue
                    when (e.tagName) {
                        "string" -> {
                            stringCount++
                            if (e.getAttribute("formatted") == "false") continue
                            val why = formatProbe(e.textContent)
                            if (why != null) {
                                problems += "${dir.name}/${f.name} :: строка «${e.getAttribute("name")}»: $why"
                            }
                        }
                        "plurals" -> {
                            pluralCount++
                            val name = e.getAttribute("name")
                            val shapes = ArrayList<Pair<String, Map<Int, String>>>()
                            val ch = e.childNodes
                            for (q in 0 until ch.length) {
                                val it = ch.item(q) as? Element ?: continue
                                if (it.tagName != "item") continue
                                val quantity = it.getAttribute("quantity")
                                val text = it.textContent
                                val why = formatProbe(text)
                                if (why != null) {
                                    problems += "${dir.name}/${f.name} :: plurals «$name» [$quantity]: $why"
                                }
                                shapes += quantity to classesOf(text)
                            }
                            // Один и тот же номер аргумента во всех формах обязан
                            // быть одного класса; отсутствие номера в форме — норм.
                            val byIndex = HashMap<Int, MutableSet<String>>()
                            for ((_, cls) in shapes) {
                                for ((idx, c) in cls) byIndex.getOrPut(idx) { HashSet() }.add(c)
                            }
                            val mixed = byIndex.filterValues { it.size > 1 }
                            if (mixed.isNotEmpty()) {
                                problems += "${dir.name}/${f.name} :: plurals «$name»: аргументы разного класса по формам " +
                                    mixed.entries.joinToString("; ") { "${it.key}=${it.value}" } +
                                    " — собранные формы: " + shapes.joinToString("; ") { "${it.first}:${it.second}" }
                            }
                        }
                    }
                }
            }
        }
        if (problems.isNotEmpty()) {
            throw AssertionError(
                "битые форматные строки в ресурсах (${problems.size}):\n" +
                    problems.joinToString("\n") +
                    "\nПравило: подстановка пишется как %1\$d или %1\$s; настоящий знак «%» — как %%, " +
                    "либо строке ставится formatted=\"false\".",
            )
        }
        assertTrue("в ресурсах вообще нет строк", stringCount > 0 && pluralCount > 0)
    }

    @Test
    fun `валидатор ловит именно тот класс ошибки что уронил настройки`() {
        // Так было написано в removed_log_count: цифра без «$d» — это ширина, а
        // следом пробел, то есть не буква типа.
        assertNotNull(formatProbe("%1 запись"))
        assertNotNull(formatProbe("%1\$d записей %2"))
        assertNotNull(formatProbe("Обрыв на %"))
        assertNotNull(formatProbe("Тут %z букв"))
        assertNotNull(formatProbe("Время %1\$t без суффикса"))
        // Одиночный «%d» без индекса форматировать можно — это не ошибка.
        assertNull(formatProbe("Собрано %d книг"))
        assertNull(formatProbe("%1\$d запись"))
        assertNull(formatProbe("Громкость: %1\$d%%"))
        assertNull(formatProbe("Тон: %1\$s, темп %2\$s"))
        assertNull(formatProbe("Просто текст без подстановок"))
        assertNull(formatProbe("Книга «%1\$s» дочитана. Следующая — «%2\$s»."))
        // Форма без числа, но с вторым аргументом: законно, звоним двум аргументам.
        assertNull(formatProbe("С полки убрана книга: %2\$s"))
        assertEquals(mapOf(2 to "текст"), classesOf("С полки убрана книга: %2\$s"))
        assertEquals(mapOf(1 to "число", 2 to "текст"), classesOf("%1\$d книги: %2\$s"))
    }

    @Test
    fun `подстраховка склонения оставляет читаемое число`() {
        assertEquals("7 запись", salvageQty("%1 запись", 7))
        assertEquals("7 записей", salvageQty("%1\$d записей", 7))
        assertEquals("7", salvageQty("Очень хитрая строка", 7))
        assertEquals("73 книги", salvageQty("%d книги", 73))
    }

    /** Классы аргументов по номерам: «1 → число, 2 → текст» — для сверки форм. */
    private fun classesOf(text: String): Map<Int, String> {
        val (byIndex, _) = parse(text)
        return byIndex.mapValues { (_, conv) -> classOf(conv) }
    }

    private fun classOf(conv: Char): String = when (conv) {
        'd', 'o', 'x', 'X' -> "число"
        'e', 'E', 'f', 'g', 'G', 'a', 'A' -> "дробное"
        't', 'T' -> "время"
        'c' -> "знак"
        'b', 'B' -> "да-нет"
        else -> "текст"
    }

    /**
     * null — строка собирается, иначе причина. Аргументы раскладываются по
     * НОМЕРАМ спецификаторов, поэтому форма вправе число пропустить, а битая
     * буква типа, обрыв и непредставимое сочетание остаются видны.
     */
    private fun formatProbe(text: String): String? {
        val (byIndex, why) = parse(text)
        if (why != null) return why
        if (byIndex.isEmpty()) return null
        val args = Array(byIndex.keys.max()) { i -> dummyOf(byIndex[i + 1] ?: 's') }
        return try {
            String.format(Locale.ROOT, text, *args)
            null
        } catch (e: RuntimeException) {
            "форматирование бросило ${e.javaClass.simpleName}: ${e.message} — подстановки " +
                byIndex.entries.joinToString(", ") { "%${it.key}\$${it.value}" }
        }
    }

    /**
     * Разбор строки на «номер аргумента → буква типа» плюс первая найденная
     * причина отказа. Один номер с двумя буквами трактует в пользу самой
     * требовательной: «%1$d» и «%1$s» на одном значении живут вместе, а вот
     * «%1$d» с дробным — уже падение.
     */
    private fun parse(text: String): Pair<LinkedHashMap<Int, Char>, String?> {
        val out = LinkedHashMap<Int, Char>()
        var implicit = 0
        var sawPositional = false
        var sawPlain = false
        var i = 0
        while (i < text.length) {
            if (text[i] != '%') { i++; continue }
            val from = i
            var j = i + 1
            if (j >= text.length) return out to "строка обрывается на «%»"
            if (text[j] == '%') { i = j + 1; continue }
            var k = j
            while (k < text.length && text[k].isDigit()) k++
            var index = 0
            val positional = k > j && k < text.length && text[k] == '$'
            if (positional) {
                index = text.substring(j, k).toInt()
                k++
                sawPositional = true
            }
            while (k < text.length && text[k] in " +-0#(<") k++
            while (k < text.length && (text[k].isDigit() || text[k] == '$')) k++
            if (k < text.length && text[k] == '.') {
                k++
                while (k < text.length && (text[k].isDigit() || text[k] == '$')) k++
            }
            if (k >= text.length) {
                return out to "спецификатор «${text.substring(from)}» обрывается: нет буквы типа (нужно %1\$d или %1\$s)"
            }
            val conv = text[k]
            val shown = text.substring(from, minOf(k + 1, text.length))
            if (!ALLOWED_CONV.contains(conv)) {
                return out to "неверная буква типа «$conv» в «$shown»: нужен d, s, c, o, x, e, f, g, b, n или t"
            }
            when (conv) {
                'n' -> { i = k + 1; continue }
                'h', 'H' -> { i = k + 1; continue } // JVM это не умеет, в ресурсах не встречается
                't', 'T' -> {
                    if (k + 1 >= text.length) return out to "после «$shown» нет суффикса времени (%1\$tF)"
                    i = k + 2
                }
                else -> i = k + 1
            }
            if (!positional) {
                implicit++
                index = implicit
                sawPlain = true
            }
            if (index == 0) return out to "спецификатор «$shown» ссылается на нулевой аргумент"
            val prev = out[index]
            out[index] = if (prev == null || rank(conv) < rank(prev)) conv else prev
        }
        if (sawPositional && sawPlain) {
            return out to "смешаны позиционные (%1\$d) и обычные (%d) спецификаторы в одной строке"
        }
        return out to null
    }

    /** Чем требовательнее буква, тем меньше её номер в очереди. */
    private fun rank(conv: Char): Int = when (conv) {
        'd', 'o', 'x', 'X' -> 0
        'e', 'E', 'f', 'g', 'G', 'a', 'A' -> 1
        't', 'T' -> 2
        'c' -> 3
        'b', 'B' -> 4
        else -> 5
    }

    private fun dummyOf(conv: Char): Any = when (conv) {
        'd', 'o', 'x', 'X' -> 7
        'e', 'E', 'f', 'g', 'G', 'a', 'A' -> 1.5
        't', 'T' -> 0L
        'c' -> 'к'
        'b', 'B' -> true
        else -> "текст"
    }

    private fun newDoc(f: File) = try {
        val bf = DocumentBuilderFactory.newInstance()
        bf.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        bf.newDocumentBuilder().parse(f)
    } catch (e: Exception) {
        throw AssertionError("не разобрал ${f.name}: $e")
    }

    private fun moduleDir(): File {
        val start = File(System.getProperty("user.dir") ?: ".")
        var d: File? = start
        while (d != null) {
            if (File(d, "src/main/res/values").isDirectory) return d
            val a = File(d, "app")
            if (File(a, "src/main/res/values").isDirectory) return a
            d = d.parentFile
        }
        throw AssertionError("не нашёл папку модуля от ${start.path}")
    }
}
