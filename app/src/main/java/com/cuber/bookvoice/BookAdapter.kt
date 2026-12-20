package com.cuber.bookvoice

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView

/**
 * Полка книг: каждый доступный скринридеру элемент — одна книга ИЛИ один
 * заголовок сворачиваемой серии (16.12.2026, просьба Сержа: «если книг автора в
 * серии больше одной — сворачиваемый список, чтобы они не сваливались в один»).
 *
 * Два вида (msg649): «список» — полная строка «название + мета»; «сетка» —
 * карточка с обложкой. Вид живёт в [viewMode]; тип элемента (книга или заголовок)
 * кодируется вместе с ним в itemViewType, поэтому RecyclerView не смешивает
 * холдеры и при смене вида пересоздаёт их начисто.
 *
 * Заголовок серии в сетке занимает ВСЮ ширину (см. [spanAt]): карточки стоят
 * колонками, а строка серии — через весь экран, иначе она превращается в
 * четвертую карточку и смысл «это группа, а не книга» теряется.
 *
 * Обложка (23.09.2026) приходит из [covers] и для диктора не существует: узел по
 * прежнему один — карточка, её текст задаёт [cardText].
 *
 * Обновление списка идёт через [DiffUtil], а не `notifyDataSetChanged`: при
 * разворачивании серии добавляются строки ПОД заголовком, сам заголовок живёт на
 * месте, и диктор не теряет фокус (пересборка всего списка сбрасывала бы его в
 * начало — ровно та жалоба, из-за которой в читалке отказались от `invalidateRoot`
 * на каждое движение).
 */
// Подсказка линта про notifyDataSetChanged отключена для класса намеренно: сами
// списки книг идут через DiffUtil (см. submit), а целиком список пересобирается
// только там, где меняется ПРИРОДА строк — вид «список» ↔ «сетка» и показ
// обложек. Тип холдера у всех строк становится другим, точечными уведомлениями
// это не выразить.
@android.annotation.SuppressLint("NotifyDataSetChanged")
class BookAdapter(
    /** Строка книги в списке; [numberLabel] — номер в серии, если группа развёрнута. */
    private val rowText: (BookRecord, String?) -> String,
    private val onBookClick: (BookRecord) -> Unit,
    private val onBookLongClick: (BookRecord) -> Unit = {},
    private val cardText: (BookRecord, String?) -> String = { r, _ -> rowText(r, null) },
    private val covers: CoverSource? = null,
    /** Процент прочитанного для цифры в углу обложки: null — цифру не показывать
     *  (книгу ещё не открывали). Число приходит от библиотеки: она одна знает,
     *  как у нас считается процент. */
    private val progress: ((BookRecord) -> Int?)? = null,
    /** Свои действия строки для меню TalkBack, пункт «Действия» (0.4.83, msg7003): пары
     *  «подпись — что сделать». Те же поступки, что и в меню долгого нажатия,
     *  — чтобы человеку, который не может удержать палец, они тоже достались. */
    private val rowActions: (BookRecord) -> List<Pair<String, () -> Unit>> = { emptyList() },
    // ——— серии (16.12.2026) ———
    /** Что написать в заголовке: название серии и подстрока (автор, счёт). */
    private val headerText: (ShelfItem.Header) -> Pair<String, String> = { it.name to "" },
    /** Касание заголовка или действие диктора: развернуть ([want] = true) или
     *  свернуть. Список пересобирает вызывающий — адаптер только сообщает. */
    private val onHeaderToggle: (ShelfItem.Header, Boolean) -> Unit = { _, _ -> },
    private val onHeaderLongClick: (ShelfItem.Header) -> Unit = {},
    /** Дополнительные действия заголовка в меню «Действия» (убрать серию и т.п.). */
    private val headerActions: (ShelfItem.Header) -> List<Pair<String, () -> Unit>> = { emptyList() },
    private val labelOpen: () -> String = { "Развернуть" },
    private val labelClose: () -> String = { "Свернуть" },
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    companion object {
        const val VIEW_LIST = 0
        const val VIEW_GRID = 1

        /** Типы узла: вид (список/сетка) и роль (книга/заголовок серии). */
        private const val TYPE_BOOK = 0
        private const val TYPE_HEADER = 2
    }

    /** Текущий вид полки. Смена вида немедленно пересоздаёт холдеры. */
    var viewMode: Int = VIEW_LIST
        set(value) {
            if (field == value) return
            field = value
            notifyDataSetChanged()
        }

    /** Показывать ли обложки в карточках-сетки. Галочка живёт в настройках
     *  («Библиотека и скачанные»), по умолчанию включена. Выключенная —
     *  карточка выглядит как раньше, только название и автор, и книгу ради
     *  картинки мы вообще не открываем: выключенное не должно стоить работы. */
    var coversEnabled: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            notifyDataSetChanged()
        }

    private val items = ArrayList<ShelfItem>()

    /** Пересобрать список с минимальными изменениями: развернутая серия даёт
     *  вставку строк, свёрнутая — удаление, заголовок остаётся на месте. */
    fun submit(list: List<ShelfItem>) {
        val old = ArrayList<ShelfItem>(items)
        // Быстрый путь для двух форм, которые на большой полке и случаются:
        // «развернуть серии» (old — подпоследовательность new, добавились строки)
        // и «свернуть серии» (new — подпоследовательность old, строки убрались).
        // 18.12.2026, жалоба тестера «полка падает» на 5000 книгах: общий дифф
        // Myers стоит порядка (числа изменений)², и на вставке 3377 строк это
        // 476 мс ГЛАВНОЙ нитки за один тап («Skipped 34 frames»). Здесь — один
        // проход по спискам: те же уведомления (точечные вставки и изменения),
        // только без квадратичного поиска. Если изменение не чистое (перемешали
        // сортировку, книга переехала между группами) — прежний DiffUtil.
        if (old.isNotEmpty() && tryShiftOnly(old, list)) return
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = old.size
            override fun getNewListSize(): Int = list.size

            override fun areItemsTheSame(from: Int, to: Int): Boolean {
                // Без склейки строк: дифф зовёт это десятки тысяч раз, а сборка
                // ключа выделяла бы по строке на каждый вызов.
                val a = old[from]; val b = list[to]
                return when {
                    a is ShelfItem.Header && b is ShelfItem.Header -> a.key == b.key
                    a is ShelfItem.Book && b is ShelfItem.Book -> a.rec.uri == b.rec.uri
                    else -> false
                }
            }

            override fun areContentsTheSame(from: Int, to: Int): Boolean =
                sameShown(old[from], list[to])
        }, true)
        items.clear()
        items.addAll(list)
        diff.dispatchUpdatesTo(this)
    }

    /** Та же строка на полке: заголовок серии по её ключу, книга — по адресу.
     *  Без склейки ключей: сравнение зовётся по несколько раз на каждую позицию. */
    private fun sameItem(a: ShelfItem, b: ShelfItem): Boolean = when {
        a is ShelfItem.Header && b is ShelfItem.Header -> a.key == b.key
        a is ShelfItem.Book && b is ShelfItem.Book -> a.rec.uri == b.rec.uri
        else -> false
    }

    /**
     * Разобрать обновление как «только вставки» или «только удаления».
     * Возвращает false, если форма не чистая — вызывающий идёт через DiffUtil.
     *
     * Уведомления расходятся в тех же координатах, что и DiffUtil: список данных
     * уже новый, вставки идут снизу вверх по новым позициям, удаления — сверху вниз
     * по старым, а изменившиеся строки (у заголовка серии меняется состояние
     * раскрытия) сообщаются отдельно, уже в согласованных координатах.
     */
    private fun tryShiftOnly(old: List<ShelfItem>, new: List<ShelfItem>): Boolean {
        if (new.size > old.size) {
            // Возможная чистая вставка: старый список должен идти внутри нового
            // тем же порядком. Ключа на полке уникальны (адрес книги, ключ серии),
            // поэтому жадное совпадение и есть единственный возможный ответ.
            var i = 0
            for (j in new.indices) {
                if (i < old.size && sameItem(old[i], new[j])) i++
            }
            if (i != old.size) return false
            items.clear()
            items.addAll(new)
            // Вставки: позиции в новых координатах, по возрастанию.
            var x = 0
            var y = 0
            while (y < new.size) {
                val start = y
                while (y < new.size && !(x < old.size && sameItem(old[x], new[y]))) y++
                if (y > start) notifyItemRangeInserted(start, y - start)
                if (y < new.size) { x++; y++ }
            }
            // Изменившиеся строки (заголовок развернули, у книги поменялся прогресс).
            x = 0
            for (j in new.indices) {
                if (x < old.size && sameItem(old[x], new[j])) {
                    if (!sameShown(old[x], new[j])) notifyItemChanged(j)
                    x++
                }
            }
            return true
        }
        if (new.size < old.size) {
            // Возможное чистое удаление: новый список идёт внутри старого.
            var i = 0
            for (j in old.indices) {
                if (i < new.size && sameItem(new[i], old[j])) i++
            }
            if (i != new.size) return false
            // Сначала изменения — они ещё в старых координатах, которые удаления
            // не сдвинули.
            var x = 0
            for (j in old.indices) {
                if (x < new.size && sameItem(new[x], old[j])) {
                    if (!sameShown(new[x], old[j])) notifyItemChanged(j)
                    x++
                }
            }
            items.clear()
            items.addAll(new)
            // Потом удаления: старые позиции, сверху вниз.
            val ranges = ArrayList<Pair<Int, Int>>()
            var a = 0
            var b = 0
            while (a < old.size) {
                val start = a
                while (a < old.size && !(b < new.size && sameItem(new[b], old[a]))) a++
                if (a > start) ranges.add(start to a - start)
                if (a < old.size) { b++; a++ }
            }
            for (k in ranges.indices.reversed()) {
                val (pos, count) = ranges[k]
                notifyItemRangeRemoved(pos, count)
            }
            return true
        }
        return false
    }

    /**
     * Дешёвая сверка того, что в строке ВИДНО (18.12.2026, жалоба тестера «полка
     * падает» на 5000 книгах). Прежний `old[from] == list[to]` для заголовка серии
     * сравнивал весь список книг группы — до нескольких сотен записей, каждую по
     * двадцати полям. Диффу таких сравнений нужны десятки тысяч, и на полке из пяти
     * тысяч строк одна смена сортировки или «развернуть все» стоила полсекунды
     * главной нитки (замер: «обновление списка 511 мс», в журнале ещё и
     * «Choreographer: Skipped 104 frames»). Здесь сравниваются только те поля, из
     * которых строка собирается: название, автор, счётчики, состояние раскрытия, а
     * состав группы — по готовой подписи [ShelfItem.Header.membersHash] (считается
     * один раз на объект). Подмена любой книги внутри серии по этой подписи
     * видна, поэтому список не «замертвеет».
     *
     * Что при этом НЕ считается изменением: поля записей внутри группы, на подпись
     * не входящие (аннотация, голос). Строку заголовка они не меняют; строки самих
     * книг — отдельные элементы списка, и те сравниваются по записи целиком.
     */
    private fun sameShown(a: ShelfItem, b: ShelfItem): Boolean = when {
        a is ShelfItem.Header && b is ShelfItem.Header ->
            a.key == b.key && a.name == b.name && a.author == b.author &&
                a.count == b.count && a.totalAll == b.totalAll &&
                a.readingNumber == b.readingNumber && a.expanded == b.expanded &&
                a.membersHash == b.membersHash
        a is ShelfItem.Book && b is ShelfItem.Book ->
            a.numberLabel == b.numberLabel && (a.rec === b.rec || a.rec == b.rec)
        else -> false
    }

    /** Обновить записи ПО МЕСТУ: тот же порядок, те же позиции, только свежие
     *  данные в строках, которые изменились. msg4356: после возврата из книги
     *  полку не пересобираем (L1b — чтобы не сдвинуть фокус), но процент в
     *  строке обязан догнать книгу, иначе на полке висит старое «17%». */
    fun updateInPlace(fresh: Map<String, BookRecord>) {
        for (i in items.indices) {
            val book = items[i] as? ShelfItem.Book ?: continue
            val now = fresh[book.rec.uri] ?: continue
            if (now == book.rec) continue
            items[i] = book.copy(rec = now)
            notifyItemChanged(i)
        }
    }

    /** Сколько колонок занимает позиция (для GridLayoutManager): заголовок серии —
     *  всю ширину, книга — одну. */
    fun spanAt(position: Int, spanCount: Int): Int =
        if (position in items.indices && items[position] is ShelfItem.Header) spanCount else 1

    override fun getItemCount(): Int = items.size

    override fun getItemViewType(position: Int): Int {
        val kind = if (items[position] is ShelfItem.Header) TYPE_HEADER else 0
        return kind + if (viewMode == VIEW_GRID) 1 else 0
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when {
            viewType and TYPE_HEADER != 0 ->
                object : RecyclerView.ViewHolder(inflater.inflate(R.layout.item_series, parent, false)) {}
            viewType == VIEW_GRID ->
                object : RecyclerView.ViewHolder(inflater.inflate(R.layout.item_book_grid, parent, false)) {}
            else ->
                object : RecyclerView.ViewHolder(inflater.inflate(R.layout.item_book, parent, false)) {}
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = items[position]) {
            is ShelfItem.Header -> bindHeader(holder.itemView, item)
            is ShelfItem.Book -> bindBook(holder.itemView, item)
        }
    }

    /** Заголовок серии: одна доступная строка целиком. Роль «заголовок» даёт
     *  диктору точку прыжка, `setExpandable` — состояние «развернуто/свернуто» и
     *  жест раскрытия; подписи внутри для диктора не существуют, чтобы строка не
     *  превращалась в три остановки. */
    private fun bindHeader(v: View, h: ShelfItem.Header) {
        val (title, sub) = headerText(h)
        v.findViewById<TextView>(R.id.tvSeriesTitle)?.text = title
        val tvSub = v.findViewById<TextView>(R.id.tvSeriesSub)
        tvSub?.text = sub
        tvSub?.visibility = if (sub.isEmpty()) View.GONE else View.VISIBLE
        v.findViewById<TextView>(R.id.tvSeriesMark)?.text = v.context.getString(
            if (h.expanded) R.string.series_mark_open else R.string.series_mark_closed
        )
        v.contentDescription = if (sub.isEmpty()) title else "$title\n$sub"
        v.markAccessibilityHeading()
        v.setExpandable(
            expanded = h.expanded,
            labelOpen = labelOpen(),
            labelClose = labelClose(),
            extraActions = headerActions(h),
        ) { want -> onHeaderToggle(h, want) }
        v.setOnClickListener { onHeaderToggle(h, !h.expanded) }
        v.setOnLongClickListener { onHeaderLongClick(h); true }
    }

    private fun bindBook(v: View, book: ShelfItem.Book) {
        val rec = book.rec
        if (viewMode == VIEW_GRID) {
            // Подписи под обложкой нет (23.09.2026): название и автор и так
            // написаны на картинке. Без обложек карточка текстовая, и подписи
            // возвращаются: узнавать книгу больше не по чему.
            val showCaptions = !coversShown()
            val tvTitle = v.findViewById<TextView>(R.id.tvCardTitle)
            tvTitle.visibility = if (showCaptions) View.VISIBLE else View.GONE
            tvTitle.text = if (showCaptions) rec.displayTitle else ""
            val tvAuthor = v.findViewById<TextView>(R.id.tvCardAuthor)
            val author = rec.author?.takeIf { it.isNotBlank() }
            val showAuthor = showCaptions && author != null
            tvAuthor.visibility = if (showAuthor) View.VISIBLE else View.GONE
            tvAuthor.text = if (showAuthor) author else ""
            bindProgress(v, if (showCaptions) null else progress?.invoke(rec))
            bindSeriesBadge(v, book.numberLabel)
            v.contentDescription = cardText(rec, book.numberLabel)
            bindCover(v, rec)
        } else {
            (v as TextView).text = rowText(rec, book.numberLabel)
        }
        v.setOnClickListener { onBookClick(rec) }
        v.setOnLongClickListener { onBookLongClick(rec); true }
        // msg7003: те же действия — в меню TalkBack, пункт «Действия», без удержания.
        v.setA11yActions(*rowActions(rec).toTypedArray())
    }

    /** Показывается ли на карточке обложка. От этого зависит и подпись: нет
     *  картинки — карточка текстовая, и название с автором в ней нужны. Условие
     *  ровно то же, что у [bindCover]: галочка включена и источник обложек есть. */
    private fun coversShown(): Boolean = coversEnabled && covers != null

    /** Цифра прочитанного в углу обложки. Только для глаз: диктору процент
     *  приходит текстом карточки. [pct] = null — надпись убираем (книгу ещё не
     *  открывали, «0%» на полке был бы шумом). */
    private fun bindProgress(v: View, pct: Int?) {
        val badge = v.findViewById<TextView>(R.id.tvCardProgress) ?: return
        if (pct == null) {
            badge.visibility = View.GONE
            return
        }
        badge.text = v.context.getString(R.string.lib_cover_progress, pct)
        badge.visibility = View.VISIBLE
    }

    /** Номер книги в серии на карточке-сетке (16.12.2026): на настоящей обложке
     *  номера нет, а порядок внутри серии должен быть виден и в сетке. Только для
     *  глаз — диктор получает его текстом карточки. */
    private fun bindSeriesBadge(v: View, label: String?) {
        val badge = v.findViewById<TextView>(R.id.tvCardSeries) ?: return
        if (label.isNullOrBlank()) {
            badge.visibility = View.GONE
            return
        }
        badge.text = v.context.getString(R.string.series_badge, label)
        badge.visibility = View.VISIBLE
    }

    /** Обложка карточки-сетки. Диктор её не видит (в разметке помечена как
     *  неважная), поэтому на обход и на озвучку она не влияет. Пришедшую из
     *  файла картинку ставим, только если холдер всё ещё показывает ту же
     *  книгу: RecyclerView отдаёт вьюхи по кругу, и обложка соседней книги
     *  иначе оказалась бы не на своём месте. */
    private fun bindCover(v: View, rec: BookRecord) {
        val iv = v.findViewById<ImageView>(R.id.ivCardCover) ?: return
        val source = covers
        if (!coversEnabled || source == null) {
            // Обложки выключены галочкой (или их неоткуда взять): карточка
            // возвращается к прежнему виду — название и автор, без картинки.
            iv.tag = null
            iv.visibility = View.GONE
            iv.setImageDrawable(null)
            return
        }
        iv.visibility = View.VISIBLE
        iv.tag = rec.uri
        val ready = source.cached(rec)
        if (ready != null) {
            iv.setImageBitmap(ready)
            return
        }
        // Ставим заглушку ВСЕГДА, даже если нарисовать её не вышло: холдер
        // приходит из переработки, и в нём могла остаться чужая картинка.
        iv.setImageBitmap(source.placeholder(rec))
        source.request(rec) { bmp ->
            if (iv.tag == rec.uri) iv.setImageBitmap(bmp)
        }
    }
}
