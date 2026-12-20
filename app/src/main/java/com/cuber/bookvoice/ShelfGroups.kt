package com.cuber.bookvoice

import androidx.core.content.edit

/**
 * Группы серий в списке полки (16.12.2026, просьба Сержа: «если книг автора в
 * серии больше одной — сделать сворачиваемый список, чтобы они не сваливались в
 * один; и на любой вкладке, где мы сидим»).
 *
 * Что получается. Список полки перестаёт быть списком книг: в нём появляются
 * заголовки серий. Серия из четырёх книг на вкладке — это ОДНА строка-заголовок
 * (свёрнута по умолчанию) и четыре строки книги под ней, когда человек её
 * развернул. Работает на любой вкладке («Читаю», «Новые», «Прочитанные»,
 * «Избранное», «Все») и при любой сортировке: группа встаёт на то место, где по
 * текущей сортировке стояла бы её первая книга, поэтому привычный порядок полки
 * не ломается, а серии перестают расти по всему списку.
 *
 * Счёт — по текущему списку, не по всей полке. На вкладке «Читаю» лежат три
 * книги из пяти: заголовок скажет «3 книги на полке в этом списке», а не «5».
 * Иначе число расходилось бы с тем, что человек найдёт внутри, а для незрячего
 * это ровно та ложь, из-за которой списку перестаёшь верить.

 * Внутри серии книги идут ПО НОМЕРУ СЕРИИ, а не по алфавиту названий: 1, 2, 3.
 * Скачаны первая и пятая — так и будет 1 и 5; книги без номера встают после
 * пронумерованных. Номер нигде не додумывается (см. [Series]).
 */
sealed class ShelfItem {

    /** Книга. [numberLabel] — номер в серии («3», «1.5»), если он известен; по нему
     *  строка подписывается «3. Название», чтобы порядок внутри серии был слышен. */
    data class Book(val rec: BookRecord, val numberLabel: String?) : ShelfItem()

    /** Заголовок сворачиваемой серии. */
    data class Header(
        val key: String,
        val name: String,
        val author: String?,
        /** Сколько книг серии в ЭТОМ списке. */
        val count: Int,
        /** Сколько книг той же серии на полке вообще, с учётом других вкладок
         *  (16.12.2026). На «Новых» группа может показывать две книги, а третья
         *  уже начата и лежит на «Читаю»: без этого числа удаление серии
         *  выглядело бы так, будто оно забыло книгу (жалоба Сержа). */
        val totalAll: Int,
        /** Номер книги, которую читают сейчас (для подзаголовка), null — не читали. */
        val readingNumber: String?,
        val expanded: Boolean,
        /** Книги группы в порядке серии — нужны, когда заголовок разворачивают. */
        val books: List<Book>,
    ) : ShelfItem() {
        /** Дешёвая подпись содержимого группы — для сверки в DiffUtil
         *  (18.12.2026, жалоба тестера на 5000 книгах): сравнивать `books` целиком
         *  значит на каждой серии из сотен книг перебирать все поля всех записей, и
         *  на большой полке одна смена сортировки стоила полсекунды главной нитки.
         *  Считается один раз на объект (в `equals` data class не входит), поэтому
         *  подмена любой книги внутри группы всё равно замечается. */
        val membersHash: Int by lazy {
            var h = books.size
            for (b in books) {
                h = 31 * h + b.rec.uri.hashCode()
                h = 31 * h + (b.numberLabel?.hashCode() ?: 0)
            }
            h
        }
    }
}

object ShelfGroups {

    /** Ключ prefs: какие серии человек развернул. Хранится между показами полки,
     *  чтобы возврат из читалки не сворачивал всё обратно. */
    const val KEY_EXPANDED = "series_expanded"

    /** Развёрнутые серии (пустое множество — всё свёрнуто, так по умолчанию). */
    fun expanded(prefs: android.content.SharedPreferences): Set<String> =
        prefs.getStringSet(KEY_EXPANDED, emptySet()) ?: emptySet()

    fun setExpanded(
        prefs: android.content.SharedPreferences,
        key: String,
        on: Boolean,
    ) {
        val now = HashSet(expanded(prefs))
        if (on) now.add(key) else now.remove(key)
        prefs.edit { putStringSet(KEY_EXPANDED, now) }
    }

    fun clearExpanded(prefs: android.content.SharedPreferences) {
        prefs.edit { putStringSet(KEY_EXPANDED, emptySet()) }
    }

    /**
     * Всё, что полка вычисляет по записям, — ОДИН проход на сборку
     * (18.12.2026, жалоба тестера: «после обновления библиотека грузится дольше»,
     * книг почти две тысячи). Замер на эмуляторе по этой жалобе показал: прежняя
     * сборка пересчитывала ключи серий ПЯТЬ раз за показ полки — `countOf` для
     * журнала, `groupKeys`, `seriesTotals` и `readingSeries` (каждый звал
     * `groupKeys` внутри себя) и сам `build`. В сумме ~980 мс на пустом месте, и
     * это только группы; на телефоне тестера в несколько раз медленнее.
     * Теперь считается один раз, а totals, имена групп и номера книг — готовые
     * поля этого же прохода.
     */
    class Derived internal constructor(
        /** Ключ серии для записи; нет ключа — книга вне серий. */
        val keys: Map<BookRecord, String>,
        /** Имя серии по записи (из метаданных, названия, файла или папки). */
        val names: Map<BookRecord, String>,
        /** Номер книги в серии — посчитан для ВСЕХ записей, а не только для
         *  серийных: режим «по сериям» и внутри блока без серии порядок держит по
         *  числу из названия («книга 3»), как и до пересчёта. */
        val numbers: Map<BookRecord, String?>,
        /** Имя группы по её ключу. Группы без имени тут нет вовсе: показать её
         *  полка не может, а выдумывать название договорились не можем. */
        val groupNames: Map<String, String>,
        /** Сколько книг каждой серии на полке целиком, по всем записям. */
        val totals: Map<String, Int>,
        /** Какую книгу каждой серии читали последний раз — её номер; null — ни
         *  одна книга серии ещё не открывалась. Смотрим по всем записям, а не по
         *  текущей вкладке: на «Новых» начатая книга не видна, и сказать «ещё не
         *  читали» при открытой третьей книге было бы неправдой (16.12.2026). */
        val reading: Map<String, String?>,
    )

    /** Посчитать [Derived] по всем записям полки. [booksRoot] — папка книг: по ней
     *  путь книги отличают серию от папки автора. */
    fun derive(all: List<BookRecord>, booksRoot: String?): Derived {
        // Замер по стадиям (18.12.2026, жалоба тестера «полка падает» на 5000
        // книгах): пересчёт стоил ~0,7 с, и без разбивки по стадиям нельзя было
        // сказать, что именно дорого — разбор пути, регулярки в номере или карты.
        // Правило проекта: если скорость — предмет жалобы, границы этапов должны
        // быть видны в журнале, а не угадываться.
        val t0 = android.os.SystemClock.elapsedRealtime()
        val names = HashMap<BookRecord, String>(all.size)
        val groups = LinkedHashMap<String, MutableList<BookRecord>>()
        for (r in all) {
            val name = Series.nameOf(r, booksRoot)
            if (name != null) names[r] = name
            // Ключ: лента серии сильнее пары «автор + имя» (см. [keyFor]). Имя для
            // ключа по ленте не нужно — но группу без имени полка не показывает,
            // это решает `groupNames` ниже.
            val k = feedKey(r.seriesFeed) ?: if (name != null) Series.keyOf(r.author, name) else null
            if (k != null) groups.getOrPut(k) { ArrayList() }.add(r)
        }
        val t1 = android.os.SystemClock.elapsedRealtime()
        mergeAnonymousGroups(groups)
        mergeFeedGroups(groups, booksRoot)
        val t2 = android.os.SystemClock.elapsedRealtime()

        val keys = HashMap<BookRecord, String>(all.size)
        val groupNames = HashMap<String, String>(groups.size)
        val totals = HashMap<String, Int>(groups.size)
        for ((k, recs) in groups) {
            // Имя группы берём у первой записи, у которого оно есть: анонимная
            // книга серии не обязана называть её именем «Без серии».
            val t = recs.firstNotNullOfOrNull { names[it] }
            if (t != null) groupNames[k] = t
            totals[k] = recs.size
            for (r in recs) keys[r] = k
        }
        val t3 = android.os.SystemClock.elapsedRealtime()
        val numbers = HashMap<BookRecord, String?>(all.size)
        for (r in all) numbers[r] = Series.numberOf(r)
        val t4 = android.os.SystemClock.elapsedRealtime()
        val newest = HashMap<String, Long>()
        val reading = HashMap<String, String?>(groups.size)
        for (r in all) {
            val k = keys[r] ?: continue
            if (r.lastOpenedAt <= 0L) {
                if (!reading.containsKey(k)) reading[k] = null
                continue
            }
            if (r.lastOpenedAt > (newest[k] ?: 0L)) {
                newest[k] = r.lastOpenedAt
                reading[k] = Series.numberLabel(numbers[r])
            } else if (!reading.containsKey(k)) {
                reading[k] = null
            }
        }
        Diag.log(
            "shelf",
            "пересчёт серий по стадиям: имена и ключи ${t1 - t0} мс, слияние групп ${t2 - t1} мс, " +
                "счёт ${t3 - t2} мс, номера ${t4 - t3} мс, чтение ${android.os.SystemClock.elapsedRealtime() - t4} мс"
        )
        return Derived(keys, names, numbers, groupNames, totals, reading)
    }

    /**
     * Собрать список из отсортированных книг. [books] — уже отфильтрованы по
     * вкладке и отсортированы по режиму; [d] — посчитанные [derive] ключи, имена
     * и номера; на выходе — книги и заголовки серий.
     */
    fun build(
        books: List<BookRecord>,
        expanded: Set<String>,
        d: Derived,
    ): List<ShelfItem> {
        if (books.size < 2) return books.map { ShelfItem.Book(it, null) }

        // Группируем; в группу идут серии с двумя книгами и больше И с именем:
        // без имени заголовок показать нечем (17.12.2026 лента есть, имени нет).
        val groups = LinkedHashMap<String, MutableList<BookRecord>>()
        for (b in books) {
            val k = d.keys[b] ?: continue
            if (!d.groupNames.containsKey(k)) continue
            groups.getOrPut(k) { ArrayList() }.add(b)
        }
        val multi = groups.filterValues { it.size > 1 }.keys
        if (multi.isEmpty()) return books.map { ShelfItem.Book(it, null) }

        val out = ArrayList<ShelfItem>(books.size + multi.size)
        val done = HashSet<String>()
        for (b in books) {
            val k = d.keys[b]
            if (k == null || k !in multi) {
                out.add(ShelfItem.Book(b, null))
                continue
            }
            if (!done.add(k)) continue
            val members = groups.getValue(k).sortedWith(
                compareBy<BookRecord> { Series.orderKey(d.numbers[it]) }
                    .thenBy { titleKey(it) }
            ).map { ShelfItem.Book(it, Series.numberLabel(d.numbers[it])) }
            // Какую книгу серии читают — смотрим по всей полке, а не только по
            // этой вкладке: на «Новых» начатая книга не видна, и сказать «ещё не
            // читали» при открытой третьей книге было бы неправдой (16.12.2026).
            out.add(
                ShelfItem.Header(
                    key = k,
                    name = d.groupNames.getValue(k),
                    // Автора показываем, только если он у группы один: серия своей
                    // библиотеки может собирать книги разных авторов, и подпись
                    // «первый попавшийся автор» ввела бы в заблуждение (17.12.2026).
                    author = membersOfAuthor(members),
                    count = members.size,
                    totalAll = d.totals[k] ?: members.size,
                    readingNumber = d.reading[k],
                    expanded = k in expanded,
                    books = members,
                )
            )
            if (k in expanded) out.addAll(members)
        }
        return out
    }

    /** Ключ группы по ОДНОЙ записи. Лента серии сильнее, чем «автор + имя»: если
     *  каталог сам сказал, что книги лежат в одной серии (одна и та же ссылка
     *  «Все книги серии…»), они одна серия даже при разных авторах — так у Сержа
     *  устроена своя библиотека на роутере: серия «Travel Story. Километры
     *  приключений» собирает книги шести авторов, и полка резала её на шесть
     *  групп по одному автору (журнал 17.12.2026: «докачано 6 книг», а в группе
     *  по-прежнему две). Ленты нет — прежний ключ «автор + имя серии», и два
     *  автора с серией «Избранное» по-прежнему не слипаются. */
    fun keyFor(rec: BookRecord, booksRoot: String?): String? {
        feedKey(rec.seriesFeed)?.let { return it }
        val name = Series.nameOf(rec, booksRoot) ?: return null
        return Series.keyOf(rec.author, name)
    }

    /** Ключ-идентификатор ленты серии: хост и путь безscheme и косой черты в
     *  конце. Разные зеркала одного и того же каталога дадут разные ключи — и
     *  правильно: смешивать их приложение права не имеет. */
    fun feedKey(url: String?): String? {
        val u = url?.trim()?.trimEnd('/')?.lowercase(java.util.Locale.ROOT) ?: return null
        if (u.length < 6) return null
        return "feed" + SEPARATOR + u.removePrefix("https://").removePrefix("http://")
    }

    /** Разделитель внутри ключа: `feed` + знак + адрес ленты. */
    private const val SEPARATOR = '\u0001'

    /** Разделитель внутри ключа серии (`Series.keyOf`: автор, знак, имя). */
    private const val SEP = '\u0001'

    /** Книги без автора не должны раскалывать серию на два одинаковых заголовка.
     *  17.12.2026 на эмуляторе вышла полка с «Sea_archive · 2 книги» и рядом
     *  «Sea_archive · 1 книга»: третья книга вернулась на полку записью без автора
     *  (FB2 с автором в `<nickname>` разбирается без него), и ключ «пустой автор +
     *  серия» оказался другим. Если по этому имени серии есть ровно одна группа с
     *  автором, анонимные книги вливаются в неё — аноним ничего не отрицает. Если
     *  групп с таким именем несколько (два автора с серией «Избранное»), не
     *  угадываем: анонимная книга живёт своей группой. */
    private fun mergeAnonymousGroups(groups: LinkedHashMap<String, MutableList<BookRecord>>) {
        val byName = LinkedHashMap<String, ArrayList<String>>()
        for (k in groups.keys) byName.getOrPut(k.substringAfter(SEP)) { ArrayList() }.add(k)
        val targets = HashMap<String, String>()
        for ((_, keys) in byName) {
            if (keys.size < 2) continue
            val named = keys.filter { it.substringBefore(SEP).isNotBlank() }
            val anon = keys.filter { it.substringBefore(SEP).isBlank() }
            if (named.size == 1 && anon.isNotEmpty()) for (a in anon) targets[a] = named[0]
        }
        if (targets.isEmpty()) return
        for ((anon, named) in targets) {
            val moved = groups.remove(anon) ?: continue
            groups.getOrPut(named) { ArrayList() }.addAll(moved)
        }
    }

    /** Группы «автор + имя» вливаются в группу той же серии, у которой есть лента,
     *  но только если лента у этой имени одна. Две разные ленты с одинаковым именем
     *  серии (два зеркала, два каталога) не сливаются: нечего смешивать. */
    private fun mergeFeedGroups(
        groups: LinkedHashMap<String, MutableList<BookRecord>>,
        booksRoot: String?,
    ) {
        val feedByName = HashMap<String, String>()
        val clashes = HashSet<String>()
        for ((k, recs) in groups) {
            if (!k.startsWith("feed" + SEPARATOR)) continue
            val n = fold(Series.nameOf(recs.first(), booksRoot))
            if (n.isEmpty()) continue
            if (feedByName.containsKey(n)) clashes.add(n) else feedByName[n] = k
        }
        if (feedByName.isEmpty()) return
        val targets = HashMap<String, String>()
        for (k in groups.keys) {
            if (k.startsWith("feed" + SEPARATOR)) continue
            val n = k.substringAfter(SEPARATOR)
            if (n.isBlank() || n in clashes) continue
            feedByName[n]?.let { targets[k] = it }
        }
        for ((from, to) in targets) {
            val moved = groups.remove(from) ?: continue
            groups.getOrPut(to) { ArrayList() }.addAll(moved)
        }
    }

    private fun fold(s: String?): String =
        (s ?: "").lowercase(java.util.Locale.ROOT).trim()

    /** Автор группы, если он один на всех; null — авторов несколько (тогда в
     *  подзаголовке их не показываем: имени серии достаточно). */
    private fun membersOfAuthor(members: List<ShelfItem.Book>): String? {
        val first = members.firstOrNull()?.rec?.author?.takeIf { it.isNotBlank() } ?: return null
        return if (members.all { (it.rec.author?.trim() ?: "").let { a -> a.isEmpty() || a == first } }) first else null
    }

    /** ИТОГОВЫЕ ключи групп для всех записей: те же ключи, что считает [derive].
     *  Полка обязана спрашивать именно их — иначе заголовок, счёт «всего N книг»
     *  и удаление серии считают группы по-разному. Горячий путь (сборка списка)
     *  держит готовый [Derived] и сюда не ходит. */
    fun groupKeys(all: List<BookRecord>, booksRoot: String?): Map<BookRecord, String> =
        derive(all, booksRoot).keys

    /** Режим «только серии» (16.12.2026, просьба Сержа: «при 200 книгах серию надо
     *  искать, добавь показ только серий»). Список становится коротким: по строке на
     *  каждую серию — даже если в ней одна книга, — и последней строкой «Без
     *  серии». Ничего не теряется: и серия, и «Без серии» раскрываются в те же
     *  книги, что и обычный список.
     *  18.12.2026: книга, у которой ключ серии есть (например, известна лента), а
     *  имени серии найти не удалось ни в метаданных, ни в пути, идёт в «Без серии»
     *  вместе с остальными книгами без серии. Раньше для такой группы строил
     *  отдельный заголовок с тем же словом «Без серии» — на слух две одинаковые
     *  группы, и непонятно, почему они по-разному раскрываются. */
    fun buildOnlySeries(
        books: List<BookRecord>,
        expanded: Set<String>,
        noneLabel: String,
        d: Derived,
    ): List<ShelfItem> {
        val byKey = LinkedHashMap<String, MutableList<BookRecord>>()
        val none = ArrayList<BookRecord>()
        for (b in books) {
            val k = d.keys[b]
            if (k == null || !d.groupNames.containsKey(k)) none.add(b)
            else byKey.getOrPut(k) { ArrayList() }.add(b)
        }

        fun members(recs: List<BookRecord>): List<ShelfItem.Book> = recs
            .sortedWith(
                compareBy<BookRecord> { Series.orderKey(d.numbers[it]) }
                    .thenBy { titleKey(it) }
            )
            .map { ShelfItem.Book(it, Series.numberLabel(d.numbers[it])) }

        fun header(key: String, name: String, recs: List<BookRecord>): ShelfItem.Header {
            val ms = members(recs)
            // Читаемую книгу и полное число берём по всей полке: на «Читаю» из
            // серии может лежать одна книга, а «всего 3» человек обязан видеть —
            // иначе режим «только серии» повторяет ту же жалобу, что и удаление
            // серии (17.12.2026).
            val read = d.reading[key]
                ?: ms.firstOrNull { it.rec.lastOpenedAt > 0L }?.let { Series.numberLabel(d.numbers[it.rec]) }
            return ShelfItem.Header(
                key = key,
                name = name,
                // Автора показываем только когда он у группы один (см. [membersOfAuthor]).
                author = membersOfAuthor(ms),
                count = ms.size,
                totalAll = maxOf(d.totals[key] ?: ms.size, ms.size),
                readingNumber = read,
                expanded = key in expanded,
                books = ms,
            )
        }

        val out = ArrayList<ShelfItem>(byKey.size + 2)
        byKey.entries
            .sortedBy { (d.groupNames[it.key] ?: "").lowercase(java.util.Locale.ROOT) }
            .forEach { e ->
                val h = header(e.key, d.groupNames.getValue(e.key), e.value)
                out.add(h)
                if (h.expanded) out.addAll(h.books)
            }
        if (none.isNotEmpty()) {
            val h = header(KEY_NONE, noneLabel, none)
            out.add(h)
            if (h.expanded) out.addAll(h.books)
        }
        return out
    }

    /** Ключ группы «Без серии» в режиме «только серии». */
    const val KEY_NONE = "без серии"

    /** Название для сортировки внутри серии — тот же умный ключ, что у полки. */
    private fun titleKey(rec: BookRecord): String =
        (rec.displayTitle ?: "").lowercase(java.util.Locale.ROOT).trim()
}
