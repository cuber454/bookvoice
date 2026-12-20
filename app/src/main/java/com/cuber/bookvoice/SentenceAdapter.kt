package com.cuber.bookvoice

import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.util.Linkify
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.RecyclerView

/**
 * Список всей книги одной лентой («портянка», msg4292/4308). Раньше здесь была
 * одна глава и кнопка «Следующая глава» в конце — из-за этого на границе главы
 * список упирался в тупик. Теперь главы идут подряд, между ними — строка с
 * названием главы (когда оно есть в книге).
 *
 * Читалка продолжает думать в терминах «глава + предложение»: в этой системе
 * живут закладки, история переходов, поиск, выделение и само чтение. Поэтому
 * адаптер держит перевод между двумя мирами: [flatOf] — из «глава, предложение»
 * в строку ленты, [placeOf] — обратно.
 *
 * Строка ленты — АБЗАЦ, а не предложение (msg6322). Пока строкой было
 * предложение, зрячий читатель видел список строк: каждое предложение всегда
 * начиналось с новой строки, а перенос через границу предложения был
 * невозможен. Теперь абзац собирается в один кусок текста и выглядит как
 * книжная страница, а предложения внутри него отданы диктору виртуальными
 * узлами ([ParagraphView]): свайп по предложениям работает как раньше.
 *
 * Прокрутка — обычная, родная для RecyclerView: рука и чтение двигают ОДИН
 * список, поэтому назад из текста в титульную страницу и начало книги теперь
 * можно вернуться свободно.
 */
// Подсказка линта про notifyDataSetChanged отключена для класса намеренно: лента
// читалки пересобирается целиком ровно в те моменты, когда изменилось ВСЁ сразу —
// набор абзацев (submitBook), размер шрифта (он перекладывает строки), цвет
// подсветки, выделение. Точечные уведомления для этих случаев значат то же
// самое, но их проще просмотреть: пропустив одну строку, получили бы старый
// шрифт или старую подсветку на половине экрана.
@android.annotation.SuppressLint("NotifyDataSetChanged")
class SentenceAdapter(
    private val onSentenceClick: (Int, Int) -> Unit,
    private val onSentenceLongClick: (Int, Int) -> Unit = { _, _ -> },
    /** «Добавить в словарь» из меню действий диктора (27.09.2026). */
    private val onSentenceDict: (Int, Int) -> Unit = { _, _ -> },
    /** «Убрать такие строки» из меню действий диктора (28.09.2026). */
    private val onSentenceDrop: (Int, Int) -> Unit = { _, _ -> },
    /** «Считать такие строки репликами» из меню действий диктора (30.09.2026). */
    private val onSentenceReply: (Int, Int) -> Unit = { _, _ -> },
    /** «Вернуть такие строки» из меню действий диктора (30.09.2026): снимает
     *  книжное правило, убравшее эту строку. */
    private val onSentenceUndrop: (Int, Int) -> Unit = { _, _ -> },
    /** Показывать ли у предложения пункт «Вернуть такие строки»: спрашивает
     *  читалка, потому что правила знает словарь, а не текст абзаца. */
    private val canUndrop: (Int, Int) -> Boolean = { _, _ -> false },
    /** Диктор подвёл предложение к экрану (ACTION_SHOW_ON_SCREEN, 29.09.2026):
     *  узел предложения виртуальный, строка сама не поедет — прокрутку
     *  заказывает читалка. */
    private val onSentenceShow: (Int, Int) -> Unit = { _, _ -> },
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    /** Строка ленты: заголовок главы ([first] == -1) или абзац.
     *  [first] — номер первого предложения абзаца внутри главы, [text] — текст
     *  строки, [starts]/[ends] — границы предложений в нём (смещения в
     *  символах). По ним диктор ходит по предложениям, а читалка подсвечивает
     *  читаемое. [indent] — красная строка (не у первого абзаца главы). */
    private class Row(
        val chapter: Int,
        val first: Int,
        val title: String?,
        val text: String,
        val starts: IntArray,
        val ends: IntArray,
        val indent: Boolean,
    )

    private val rows = ArrayList<Row>()

    /** Размер текста абзацев в sp (30.10.2026, [BookFont]). Абзац применяет его
     *  при каждой привязке, поэтому смена размера — это [setFontSp] плюс
     *  перерисовка ленты: уже разложенные на экране абзацы тоже обязаны
     *  переехать, иначе половина экрана осталась бы прежнего размера. */
    var fontSp = BookFont.DEFAULT
        private set

    fun setFontSp(sp: Int) {
        if (sp == fontSp) return
        fontSp = sp
        notifyDataSetChanged()
    }

    /** Перекрасить подсветку (30.10.2026): цвет читаемой фразы выбирают в
     *  настройках, а звать надо у открытой книги — иначе новый цвет появился бы
     *  только после перезахода в книгу. */
    fun refreshHighlight() = notifyDataSetChanged()

    /** С какой строки ленты начинается глава; размер — число глав. */
    private var rowStart = IntArray(0)

    // Место чтения и выделение — в терминах «глава + предложение», как и всё
    // остальное в читалке. Строка ленты из них выводится через [flatOf].
    private var curChapter = -1
    private var curSentence = -1

    // #105: выделение фрагмента. anchor — начало (подсвечивается), from/to —
    // границы отмеченного куска. Фрагмент может пересекать границу глав, и
    // подсветка это покажет.
    private var anchorChapter = -1
    private var anchorSentence = -1
    private var selFrom: Pair<Int, Int>? = null
    private var selTo: Pair<Int, Int>? = null

    val isEmpty: Boolean get() = rows.isEmpty()

    /** Собрать ленту по всей книге. Заголовок главы отдельной строкой появляется
     *  только если он в книге есть и не повторяет первое предложение главы
     *  (движок речи уже пропускает такой дубль — см. ReaderEngine.spokenText).
     *
     *  Абзац — предложения от [Sentence.paragraphStart] до следующего начала
     *  абзаца: границы расставил парсер (TextSplit.fromParagraphs). */
    fun submitBook(chapters: List<Chapter>) {
        rows.clear()
        rowStart = IntArray(chapters.size)
        for (ch in chapters.indices) {
            rowStart[ch] = rows.size
            val c = chapters[ch]
            val title = c.title?.trim().orEmpty()
            val first = c.sentences.firstOrNull()?.text?.trim()
            if (title.isNotEmpty() && title != first) {
                rows.add(Row(ch, -1, title, title, IntArray(0), IntArray(0), indent = false))
            }
            var s = 0
            var firstParagraph = true
            while (s < c.sentences.size) {
                // 14.12.2026: абзац режем на КУСКИ не длиннее [CHUNK_CHARS].
                // Причина — доступность. Строка ленты высотой в два-три экрана
                // ломала обход диктора: он прокручивал «страницей», попадал
                // внутрь такой строки, и после прокрутки вставал не туда —
                // фразы повторялись и терялись (журналы 12-13.12). Высота
                // строки теперь не больше примерно половины экрана, поэтому
                // прокрутка всегда попадает на границу строки, как в обычном
                // списке. Для глаза это тот же книжный текст: куски абзаца
                // нарисованы встык, красная строка — только у первого.
                var e = s + 1
                var chars = charCount(c.sentences[s])
                var sameParagraph = true
                while (sameParagraph && e < c.sentences.size && chars < CHUNK_CHARS) {
                    if (c.sentences[e].paragraphStart) {
                        sameParagraph = false
                    } else {
                        chars += charCount(c.sentences[e])
                        e++
                    }
                }
                rows.add(
                    paragraphRow(ch, s, c.sentences.subList(s, e), indent = !firstParagraph)
                )
                firstParagraph = false
                s = e
            }
        }
        resetState()
        notifyDataSetChanged()
    }

    /** Сколько знаков в предложении (по нему режем абзац на куски). */
    private fun charCount(s: Sentence): Int = s.text.length + 1

    /** Абзац: предложения сшиваются в один текст, их границы запоминаем. */
    private fun paragraphRow(
        chapter: Int,
        from: Int,
        items: List<Sentence>,
        indent: Boolean,
    ): Row {
        val sb = StringBuilder()
        val starts = IntArray(items.size)
        val ends = IntArray(items.size)
        for (i in items.indices) {
            // Вид книжного текста — одна строка без переводов и двойных пробелов;
            // для чтения вслух текст не меняется (движок берёт предложения как есть).
            val t = items[i].text.replace(WS, " ").trim()
            if (i > 0 && ends[i - 1] > starts[i - 1]) sb.append(' ')
            starts[i] = sb.length
            sb.append(t)
            ends[i] = sb.length
        }
        return Row(chapter, from, null, sb.toString(), starts, ends, indent)
    }

    fun clear() {
        if (rows.isEmpty()) return
        rows.clear()
        rowStart = IntArray(0)
        resetState()
        notifyDataSetChanged()
    }

    /** Сколько глав и строк знает лента — для журнала (0.4.79). Нужно, чтобы
     *  отличить «строки нет, потому что книга такая» от «лента разошлась с
     *  книгой»: жалоба «текст стоит, а чтение уходит». */
    val chapterCount: Int get() = rowStart.size
    val rowCount: Int get() = rows.size

    private fun resetState() {
        curChapter = -1
        curSentence = -1
        anchorChapter = -1
        anchorSentence = -1
        selFrom = null
        selTo = null
    }

    /** Строка ленты с этим предложением (у заголовка главы предложений нет,
     *  поэтому заголовок не вернётся). -1 — главы или предложения нет.
     *
     *  0.4.81: тут была ошибка поиска, из-за которой лента не ехала за чтением.
     *  Строки главы идут по возрастанию `first`: сначала строка-заголовок
     *  (`first = -1`), потом абзацы (`first = 0, 3, 7…`). Поиск же считал
     *  заголовок «строкой дальше» (`first` не попадал в `0..s`) и уходил ВЛЕВО —
     *  то есть от нужного абзаца. Пока в главе было три и больше строк, середина
     *  попадала на абзац и ошибка не проявлялась; а если у главы ровно два ряда
     *  (заголовок и один абзац — так устроена каждая страница книги-скана),
     *  поиск всегда возвращал -1: текст стоял, чтение уходило вперёд. Сравниваем
     *  по-настоящему: `first <= s` — тогда идём вправо, иначе влево. */
    fun flatOf(chapter: Int, sentence: Int): Int {
        val from = rowStart.getOrNull(chapter) ?: return -1
        val to = if (chapter + 1 < rowStart.size) rowStart[chapter + 1] else rows.size
        val s = sentence.coerceAtLeast(0)
        var lo = from
        var hi = to - 1
        var best = -1
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            if (rows[mid].first <= s) {
                best = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        // Строку-заголовок не отдаём: предложений у неё нет (если абзацев в
        // главе не нашлось, последней подходящей осталась она — значит строки нет).
        if (best >= 0 && rows[best].first < 0) return -1
        return best
    }

    /** Первое предложение строки ленты: по нему читалка считает, какое
     *  предложение какого абзаца подсвечено/доводится прокруткой. -1 — строки
     *  нет или это заголовок главы. */
    fun firstInRow(row: Int): Int = rows.getOrNull(row)?.first ?: -1

    /** Обратный перевод: строка ленты → «глава + предложение». У абзаца это его
     *  первое предложение, у заголовка — начало главы. */
    fun placeOf(row: Int): Pair<Int, Int>? {
        if (row !in rows.indices) return null
        val r = rows[row]
        return r.chapter to r.first.coerceAtLeast(0)
    }

    /** Подсветить начало выделения. */
    fun setSelectionAnchor(chapter: Int?, sentence: Int?) {
        val c = chapter ?: -1
        val s = if (c < 0) -1 else (sentence ?: 0)
        if (c == anchorChapter && s == anchorSentence) return
        val old = anchorRow()
        anchorChapter = c
        anchorSentence = s
        val new = anchorRow()
        if (old >= 0 && old != new) notifyItemChanged(old)
        if (new >= 0) notifyItemChanged(new)
    }

    /** Подсветить отмеченный кусок целиком (границы — включительно). */
    fun setSelectionRange(from: Pair<Int, Int>?, to: Pair<Int, Int>?) {
        if (selFrom == from && selTo == to) return
        selFrom = from
        selTo = to
        notifyDataSetChanged()
    }

    fun clearSelection() {
        if (anchorChapter == -1 && selFrom == null && selTo == null) return
        anchorChapter = -1
        anchorSentence = -1
        selFrom = null
        selTo = null
        notifyDataSetChanged()
    }

    /** Отметить читаемое предложение.
     *
     *  Возвращает false, если строки для этого места в ленте нет (лента разошлась
     *  с книгой) — читалка пишет об этом в журнал.
     *
     *  ВАЖНО (12.12.2026). Прежде строку перерисовывали ВСЕГДА, даже когда место
     *  не менялось (29.10.2026 так лечили «подсветка осталась на прежнем
     *  месте»). При обходе свайпами диктора это оказалось хуже болезни: каждое
     *  обновление места — `notifyItemChanged` — пересобирало абзац и сбрасывало
     *  дерево доступности, и диктор вставал на то же предложение второй раз
     *  (жалоба Сержа «ходит по одному и тому же элементу дважды»). Теперь
     *  перерисовываем только при СМЕНЕ места; та прежняя беда возникала именно
     *  на смене и этим путём остаётся закрытой. */
    fun setCurrent(chapter: Int, sentence: Int): Boolean {
        val old = currentRow()
        val same = chapter == curChapter && sentence == curSentence
        if (same) return currentRow() >= 0
        curChapter = chapter
        curSentence = sentence
        val new = currentRow()
        if (old >= 0 && old != new) repaint(old)
        if (new >= 0) repaint(new)
        return new >= 0
    }

    /** Перерисовать строку — но НЕ во время раскладки: звать `notifyItemChanged`
     *  в этот момент значит упасть с «Cannot call this method while RecyclerView is
     *  computing a layout». Прежде этим не страдали, потому что при том же месте
     *  функция выходила молча; теперь подсветку обновляем всегда, и окно для
     *  падения стало шире. Просим перерисовать сразу после раскладки. */
    private fun repaint(position: Int) {
        val rv = attachedRecycler
        if (rv != null && rv.isComputingLayout) {
            rv.post { notifyItemChanged(position) }
        } else {
            notifyItemChanged(position)
        }
    }

    private var attachedRecycler: RecyclerView? = null

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        attachedRecycler = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        if (attachedRecycler === recyclerView) attachedRecycler = null
    }

    fun clearCurrent() = setCurrent(-1, -1)

    private fun currentRow(): Int = flatOf(curChapter, curSentence)

    private fun anchorRow(): Int = if (anchorChapter < 0) -1 else flatOf(anchorChapter, anchorSentence)

    /** Попадает ли предложение в отмеченный кусок. Главы и предложения внутри
     *  них идут по порядку, поэтому сравниваем парами. */
    private fun inSelection(chapter: Int, sentence: Int): Boolean {
        val f = selFrom ?: return false
        val t = selTo ?: return false
        return compare(chapter, sentence, f.first, f.second) >= 0 &&
            compare(chapter, sentence, t.first, t.second) <= 0
    }

    private fun compare(c1: Int, s1: Int, c2: Int, s2: Int): Int =
        if (c1 != c2) c1.compareTo(c2) else s1.compareTo(s2)

    override fun getItemCount(): Int = rows.size

    override fun getItemViewType(position: Int): Int = if (rows[position].title != null) 1 else 0

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == 1) {
            HeadVH(inflater.inflate(R.layout.item_chapter_header, parent, false) as TextView)
        } else {
            ParagraphVH(inflater.inflate(R.layout.item_paragraph, parent, false) as ParagraphView)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val row = rows[position]
        when (holder) {
            is HeadVH -> {
                holder.tv.text = row.title
                // 26.09.2026: заголовок помечаем ЗАГОЛОВКОМ для диктора —
                // он читает «заголовок» и умеет по ним ходить своим обходом.
                ViewCompat.setAccessibilityHeading(holder.tv, true)
                // Тап по заголовку — переход в начало главы.
                holder.tv.setOnClickListener {
                    onSentenceClick(row.chapter, 0)
                }
            }
            is ParagraphVH -> {
                val v = holder.tv
                // 12.12.2026 (жалоба Сержа «фразы повторяются»): при прокрутке
                // RecyclerView перепривязывает строки, и `setText` тем же самым
                // текстом заставлял диктора переспрашивать узел и повторять
                // предложение. Если на строке уже нарисовано ровно это, текст не
                // трогаем; слушатели обновляем всегда — они держат номер строки.
                val key = bindKey(row, v)
                if (v.bindKey != key) {
                    v.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSp.toFloat())
                    v.text = highlight(row, v)
                    v.bindSentences(row.starts, row.ends)
                    v.bindKey = key
                }
                v.onSentenceClick = { i -> onSentenceClick(row.chapter, row.first + i) }
                v.onSentenceLongClick = { i -> onSentenceLongClick(row.chapter, row.first + i) }
                v.onSentenceDict = { i -> onSentenceDict(row.chapter, row.first + i) }
                v.onSentenceDrop = { i -> onSentenceDrop(row.chapter, row.first + i) }
                v.onSentenceReply = { i -> onSentenceReply(row.chapter, row.first + i) }
                v.onSentenceUndrop = { i -> onSentenceUndrop(row.chapter, row.first + i) }
                v.canUndrop = { i -> canUndrop(row.chapter, row.first + i) }
                v.onSentenceShow = { i -> onSentenceShow(row.chapter, row.first + i) }
            }
        }
    }

    /** Текст абзаца с подсветкой: читаемое предложение, начало выделения и сам
     *  отмеченный кусок — как раньше красились строки, только теперь красится
     *  именно предложение внутри абзаца. */
    private fun highlight(row: Row, view: View): CharSequence {
        val text = SpannableString(row.text)
        // 30.10.2026: цвет подсветки читаемой фразы выбирается в настройках
        // («Внешний вид»): у «обратных цветов» перекрашиваются и буквы, потому что
        // на светлом фоне буквы цвета страницы были бы не видны. Спрашиваем раз на
        // абзац, а не на предложение: значение одно на всё приложение.
        val ctx = view.context
        val curBg = SelColor.bg(ctx)
        val curFg = SelColor.fg(ctx)
        for (i in row.starts.indices) {
            val from = row.starts[i]
            val to = row.ends[i]
            if (to <= from) continue
            val chapter = row.chapter
            val sentence = row.first + i
            if (chapter == curChapter && sentence == curSentence) {
                text.setSpan(
                    BackgroundColorSpan(curBg), from, to, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                if (curFg != 0) {
                    text.setSpan(
                        ForegroundColorSpan(curFg), from, to, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
                continue
            }
            val color = when {
                chapter == anchorChapter && sentence == anchorSentence -> Palette.SEL_ANCHOR
                inSelection(chapter, sentence) -> Palette.SEL_RANGE
                else -> 0
            }
            if (color != 0) {
                text.setSpan(
                    BackgroundColorSpan(color), from, to, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
        // Красная строка абзаца.
        if (row.indent && text.isNotEmpty()) {
            text.setSpan(
                LeadingMarginSpan.Standard(dp(view), 0), 0, text.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        // 29.09.2026 (просьба Сержа): адреса в тексте становятся ссылками —
        // «http://…», «www.…» и просто имена сайтов вроде «flibusta.net».
        // Разметку ставит Linkify: он кладёт URLSpan, а это ровно то, что нужно, —
        // диктор читает такой кусок как ССЫЛКУ (URLSpan платформенный, он переживает
        // передачу узла в TalkBack, в отличие от своей пометки), а касание по нему
        // открывает браузер (см. [ParagraphView.openLinkAt]). Рисуется тоже как
        // ссылка: подчёркнуто и цветом.
        runCatching { Linkify.addLinks(text, Linkify.WEB_URLS) }
        return text
    }

    /** Всё, от чего зависит нарисованный вид строки: текст, подсветка, красная
     *  строка, размер шрифта и цвета. Совпал — перерисовывать нечего
     *  (12.12.2026). */
    private fun bindKey(row: Row, v: ParagraphView): String {
        val ctx = v.context
        return row.text + "|" + row.indent + "|" + row.chapter + "," + row.first +
            "|" + curChapter + "," + curSentence +
            "|" + anchorChapter + "," + anchorSentence +
            "|" + selFrom + "|" + selTo + "|" + fontSp +
            "|" + SelColor.bg(ctx) + "," + SelColor.fg(ctx)
    }

    private fun dp(view: View): Int = (INDENT_DP * view.resources.displayMetrics.density).toInt()

    class ParagraphVH(val tv: ParagraphView) : RecyclerView.ViewHolder(tv)
    class HeadVH(val tv: TextView) : RecyclerView.ViewHolder(tv)

    private companion object {
        const val INDENT_DP = 24f

        /** Потолок куска абзаца в знаках (14.12.2026). Примерно 8–10 строк при
         *  шрифте 20sp: строка ленты не должна быть выше экрана, иначе диктор
         *  теряет место при прокрутке. */
        const val CHUNK_CHARS = 600

        /** Пробелы и переводы строки внутри предложения — к одному пробелу:
         *  абзац должен выглядеть одной строкой, как в книге. */
        val WS = Regex("\\s+")
    }
}
