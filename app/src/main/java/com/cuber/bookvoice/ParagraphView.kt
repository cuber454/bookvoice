package com.cuber.bookvoice

import android.content.Context
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.text.Spanned
import android.text.TextUtils
import android.text.style.URLSpan
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.customview.widget.ExploreByTouchHelper

/**
 * Абзац книги: обычный текст с переносами по словам, но каждое предложение
 * внутри — отдельный узел для экранного диктора (msg6322).
 *
 * Зачем так. Диктор (TalkBack, Jieshuo) знает гранулярность «знак, слово,
 * строка, абзац» — предложения в ней нет. Пока лента рисовала каждое
 * предложение отдельной строкой списка, диктор ходил по предложениям просто
 * потому, что строка = предложение. А зрячему это давало вид списка: каждое
 * предложение всегда начиналось с новой строки, перенос через границу
 * предложения был невозможен.
 *
 * Теперь строкой ленты стал абзац (см. [SentenceAdapter]), а предложения
 * отданы диктору виртуальными узлами: [ExploreByTouchHelper] описывает их
 * внутри одного TextView. Диктор свайпает по предложениям, зрячий видит
 * нормальный книжный текст.
 *
 * Сам абзац как узел диктору не отдаём (текст хоста гасится,
 * [ExploreByTouchHelper.onPopulateNodeForHost]): иначе он прочитал бы абзац
 * целиком, а следом ещё раз по предложениям.
 *
 * Если предложения не заданы ([bindSentences] не звали — так эту разметку
 * переиспользует окно «О программе»), поведение обычное: текст читается
 * целиком, как у любого TextView.
 */
class ParagraphView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.textViewStyle,
) : AppCompatTextView(context, attrs, defStyleAttr) {

    /** Начала предложений в [text] (смещения в символах). */
    private var starts = IntArray(0)

    /** Концы предложений в [text], [ends]\[i] — за последним символом. */
    private var ends = IntArray(0)

    /** Именованные действия узла предложения (msg6352). Диктор показывает их
     *  словами в меню «Действия» — на случай, когда жест «двойной тап с
     *  удержанием» не срабатывает или неудобен. */
    private val actRead = AccessibilityNodeInfoCompat.AccessibilityActionCompat(
        ACTION_ID_READ, context.getString(R.string.sel_action_read),
    )
    private val actMark = AccessibilityNodeInfoCompat.AccessibilityActionCompat(
        ACTION_ID_MARK, context.getString(R.string.sel_action_mark),
    )

    /** Действие «Добавить в словарь» (27.09.2026): из книги заводят правило
     *  произношения, не диктуя слово заново, — приложение показывает слова этого
     *  предложения флажками. */
    private val actDict = AccessibilityNodeInfoCompat.AccessibilityActionCompat(
        ACTION_ID_DICT, context.getString(R.string.sel_action_dict),
    )

    /** Действие «Убрать такие строки» (28.09.2026): приложение ищет по книге
     *  похожие строки и собирает правило, которое их убирает из чтения. */
    private val actDrop = AccessibilityNodeInfoCompat.AccessibilityActionCompat(
        ACTION_ID_DROP, context.getString(R.string.sel_action_drop),
    )

    /** Действие «Открыть ссылку» (29.09.2026, просьба Сержа). Появляется только у
     *  тех предложений, где есть адрес: диктор читает такое предложение со словом
     *  «ссылка», а этим пунктом меню её открывают — без точного касания по ней. */
    private val actLink = AccessibilityNodeInfoCompat.AccessibilityActionCompat(
        ACTION_ID_LINK, context.getString(R.string.sel_action_link),
    )

    /** Действие «Считать такие строки репликами» (30.09.2026, просьба Сержа).
     *  Знаки диктор не читает, а вслепую их не угадать: этим пунктом владелец
     *  показывает на строку, а приложение само берёт её ведущие знаки в свои
     *  знаки реплики. */
    private val actReply = AccessibilityNodeInfoCompat.AccessibilityActionCompat(
        ACTION_ID_REPLY, context.getString(R.string.sel_action_reply),
    )

    /** «Вернуть такие строки» (30.09.2026): снимает книжное правило, которое
     *  убирает показанную строку из чтения. Пункт появляется ТОЛЬКО у тех строк,
     *  которые сейчас правда убраны правилом ([canUndrop]) — у остальных его нет,
     *  иначе меню «Действия» пухло бы пунктом-пустышкой. */
    private val actUndrop = AccessibilityNodeInfoCompat.AccessibilityActionCompat(
        ACTION_ID_UNDROP, context.getString(R.string.sel_action_undrop),
    )

    /** Показывать ли у предложения пункт «Вернуть такие строки». */
    var canUndrop: ((Int) -> Boolean)? = null

    /** «Вернуть такие строки» из меню действий диктора: индекс предложения. */
    var onSentenceUndrop: ((Int) -> Unit)? = null

    /** «Считать такие строки репликами» из меню действий диктора: индекс
     *  предложения (30.09.2026). */
    var onSentenceReply: ((Int) -> Unit)? = null

    /** Как диктор называет строку-разделитель («* * *»). Слово, а не звёздочки:
     *  при обходе текста должно быть слышно, что это граница куска, а не мусор
     *  (26.09.2026, просьба Сержа). */
    private val sepLabel: CharSequence = context.getString(R.string.a11y_separator)

    /** Как диктор называет начало абзаца (28.09.2026, просьба Сержа: при обходе
     *  текста свайпами должно быть слышно, что это абзац, — как уже слышно
     *  «Заголовок» у названий глав и «Разделитель» у строк вроде «* * *»).
     *  Говорим только у ПЕРВОГО предложения абзаца: называть абзацем каждое
     *  предложение было бы неправдой и шумом.
     *
     *  29.09.2026, жалоба Сержа «в некоторых книгах на каждой строчке читается
     *  абзац»: в сборниках анекдотов, диалогах и стихах абзац часто состоит из
     *  одного предложения (в «500 неприличных анекдотов» таких 2127 из 3019), и
     *  слово звучало на каждой строке. У абзаца из одного предложения границу
     *  обозначать нечем — предложение и есть весь абзац, поэтому там слово не
     *  говорим вовсе (см. [sentenceCount]). */
    private val paraLabel: CharSequence = context.getString(R.string.a11y_para_word)

    /** Слова «Абзац» и «Разделитель» даются всегда. С 20.12.2026 (просьба Сержа)
     *  настройка «Названия строк в тексте» из настроек убрана: выключенная, она
     *  молча лишала человека ориентира при ходе по тексту свайпами, а включённой
     *  она была у всех, кто её не трогал. Правка не косметика: узлы ниже меняют
     *  подпись, поэтому проверено обходом диктора на книге со сборником. */

    /** Нажатие на предложение: индекс предложения внутри абзаца. */
    var onSentenceClick: ((Int) -> Unit)? = null

    /** Долгое нажатие на предложении: индекс предложения внутри абзаца. */
    var onSentenceLongClick: ((Int) -> Unit)? = null

    /** «Добавить в словарь» из меню действий диктора: индекс предложения. */
    var onSentenceDict: ((Int) -> Unit)? = null

    /** «Убрать такие строки» из меню действий диктора: индекс предложения. */
    var onSentenceDrop: ((Int) -> Unit)? = null

    /** Диктор просит показать предложение на экране (ACTION_SHOW_ON_SCREEN):
     *  индекс предложения внутри абзаца. Строку двигает читалка — сама она про
     *  виртуальные узлы ничего не знает (29.09.2026). */
    var onSentenceShow: ((Int) -> Unit)? = null

    private val helper = object : ExploreByTouchHelper(this) {

        /** Узел под точкой касания. Мимо предложений — сам хост. */
        override fun getVirtualViewAt(x: Float, y: Float): Int {
            val i = sentenceAtPoint(x, y)
            // msg6338: диктор спрашивает узел под точкой — видно в diag.log.
            seenAt++
            logSparse("касание", seenAt) { "y=${y.toInt()}, предложение $i" }
            return if (i >= 0) i else HOST_ID
        }

        override fun getVisibleVirtualViews(virtualViewIds: MutableList<Int>) {
            for (i in starts.indices) {
                // Пустые предложения (в книге бывает) пропускаем: узла без текста
                // диктору не отдаём. 12.12.2026: и «предложения» из одних точек
                // тоже — диктор вставал на узел «.» и молчал, человек думал, что
                // жест не сработал.
                if (hasWords(i)) virtualViewIds.add(i)
            }
            // msg6338: диктор обошёл абзац — видно в diag.log, кто именно.
            seenNodes++
            logSparse("абзац", seenNodes) { "у диктора: предложений ${virtualViewIds.size}" }
        }

        override fun onPopulateNodeForVirtualView(
            virtualViewId: Int,
            node: AccessibilityNodeInfoCompat,
        ) {
            val i = virtualViewId
            if (i !in starts.indices) {
                node.contentDescription = ""
                // 13.12.2026: границы задаём ШТАТНЫМ способом библиотеки —
                // setBoundsInScreenFromBoundsInParent. Он сам прибавит положение
                // абзаца на экране и выставит экранные координаты; устаревший
                // setBoundsInParent в нашем коде больше не зовётся.
                setBoundsInScreenFromBoundsInParent(node, guessBounds())
                return
            }
            node.text = text.subSequence(starts[i], ends[i])
            node.className = "android.widget.TextView"
            node.isFocusable = true
            node.isClickable = true
            // 26.09.2026 (просьба Сержа): строка-разделитель («* * *», «— — —»,
            // «...») объявляется СЛОВОМ и помечается заголовком. Так при обходе
            // диктором слышно, что это граница куска текста, а не мусор, и по
            // таким строкам диктор умеет ходить своим обходом заголовков.
            // 29.09.2026: при выключенных «Названиях строк в тексте» слова не
            // даём, а пометку заголовка оставляем — по ней диктор ходит между
            // кусками сборника, и без неё пропадёт навигация.
            if (Roles.looksSeparator(node.text?.toString().orEmpty())) {
                node.isHeading = true
                node.contentDescription = sepLabel
            } else if (i == firstSentence() && sentenceCount() > 1) {
                // 28.09.2026 (просьба Сержа): у первого предложения абзаца
                // называем тип — «Абзац». Так при обходе текста свайпами слышно,
                // где начинается новый кусок, ровно как слышно «Заголовок» у
                // названий глав и «Разделитель» у звёздочек. Только у первого:
                // называть абзацем каждое предложение было бы неправдой.
                // 29.09.2026: и только если в абзаце больше одного предложения —
                // иначе слово звучало бы на каждой строке коротких книг.
                node.contentDescription = "$paraLabel. ${node.text}"
            }
            // msg6348: без этого диктор не считает узел удерживаемым, и жест
            // «двойной тап с удержанием» не начинал выделение фрагмента —
            // раньше это свойство выставлял сам TextView со слушателем.
            node.isLongClickable = true
            node.addAction(AccessibilityNodeInfoCompat.ACTION_CLICK)
            node.addAction(AccessibilityNodeInfoCompat.ACTION_LONG_CLICK)
            // Именованные действия (msg6352): диктор показывает их словами в
            // своём меню «Действия», и тогда выделение доступно не только
            // жестом «двойной тап с удержанием».
            // В меню «Действия» — только то, что про МЕСТО в книге (0.4.86,
            // msg7021): «Читать отсюда» и «Выделить фрагмент отсюда». Пункт
            // «продолжить/пауза» отсюда убран: Сергей сказал, что рядом с
            // «Читать отсюда» он звучал похоже и только мешал.
            node.addAction(actRead)
            node.addAction(actMark)
            node.addAction(actDict)
            node.addAction(actReply)
            node.addAction(actDrop)
            // «Вернуть такие строки» — только у строки, которую сейчас убирает
            // книжное правило (30.09.2026).
            if (canUndrop?.invoke(i) == true) node.addAction(actUndrop)
            // Ссылка — только там, где она есть (29.09.2026). Текст узла приходит
            // из разметки абзаца, а пометки ссылок (URLSpan) в нём уже стоят —
            // диктор читает их как ссылки, этому пункту меню остаётся их открыть.
            if (urlsIn(i).isNotEmpty()) node.addAction(actLink)
            // 13.12.2026: оба вида координат выставляет библиотека. Прямоугольник
            // считаем в координатах абзаца (boundsOfSentence), а экранные
            // координаты ExploreByTouchHelper выводит сам — это и есть замена
            // устаревшему setBoundsInParent, без него узел терялся на границах.
            setBoundsInScreenFromBoundsInParent(node, boundsOfSentence(i))
            // Абзац только что привязан и ещё не измерен — границы сейчас
            // прикидка; после замера попросим диктора переспросить.
            if (layout == null) refreshBoundsSoon()
        }

        /** Абзац целиком диктору не читаем: его читают предложения. Узел хоста
         *  остаётся пустой ёмкостью, и диктор в него не встаёт. */
        override fun onPopulateNodeForHost(node: AccessibilityNodeInfoCompat) {
            if (starts.isEmpty()) return  // обычный TextView (окно «О программе»)
            node.text = null
            node.contentDescription = null
            node.isFocusable = false
            node.isClickable = false
        }

        override fun onPerformActionForVirtualView(
            virtualViewId: Int,
            action: Int,
            arguments: Bundle?,
        ): Boolean {
            val i = virtualViewId
            // msg6352/6354: видно в diag.log, доходит ли до нас действие диктора
            // (двойной тап по тексту не срабатывал).
            seenAct++
            // 30.09.2026: СВОИ действия пишем ВСЕГДА, а не по счётчику. Счётчик
            // («первые три и дальше каждый сотый») скрывал самые важные строки:
            // Серж нажал «Убрать такие строки», а в журнале не осталось ни следа
            // — четвёртое по счёту действие на этом абзаце диктор не записал.
            // Служебных действий диктора в журнале по-прежнему не видно (их
            // пишет только счётчик), а свои — видно, потому что их мало.
            if (actionName(action) != null) {
                Diag.log(
                    context, "a11y",
                    "действие диктора: предложение $i, ${actionName(action)}",
                )
            } else {
                logSparse("действие", seenAct) { "предложение $i, action=$action" }
            }
            if (i !in starts.indices) return false
            // msg6364: жест и действие на одно предложение — один и тот же
            // поступок, второй раз не повторяем.
            if (handledRecently(i)) {
                Diag.log(
                    context, "a11y",
                    "действие пропущено: предложение $i обработано только что (жест и меню — одно)",
                )
                return true
            }
            return when (action) {
                AccessibilityNodeInfoCompat.ACTION_CLICK -> {
                    markHandled(i)
                    onSentenceClick?.invoke(i)
                    true
                }
                AccessibilityNodeInfoCompat.ACTION_LONG_CLICK -> {
                    markHandled(i)
                    onSentenceLongClick?.invoke(i)
                    true
                }
                // Именованные действия из меню «Действия» (msg6352).
                ACTION_ID_READ -> {
                    markHandled(i)
                    onSentenceClick?.invoke(i)
                    true
                }
                ACTION_ID_MARK -> {
                    markHandled(i)
                    onSentenceLongClick?.invoke(i)
                    true
                }
                ACTION_ID_DICT -> {
                    markHandled(i)
                    onSentenceDict?.invoke(i)
                    true
                }
                ACTION_ID_DROP -> {
                    markHandled(i)
                    onSentenceDrop?.invoke(i)
                    true
                }
                ACTION_ID_UNDROP -> {
                    markHandled(i)
                    onSentenceUndrop?.invoke(i)
                    true
                }
                ACTION_ID_REPLY -> {
                    markHandled(i)
                    onSentenceReply?.invoke(i)
                    true
                }
                ACTION_ID_LINK -> {
                    markHandled(i)
                    urlsIn(i).firstOrNull()?.let { openLink(it) }
                    true
                }
                // Диктор подвёл узел к экрану (29.09.2026). Узел предложения —
                // виртуальный: платформа сама строку не прокрутит, потому что
                // «настоящего» представления у предложения нет. Просим читалку
                // показать это предложение; заодно это и есть ответ на жалобу
                // Сержа «иногда прокручивает, а иногда нет».
                // Число берём у действия: в публичном SDK константы-числа нет,
                // есть само действие (AccessibilityAction, API 21).
                ACT_SHOW_ON_SCREEN -> {
                    // 13.12.2026, проба 351: БОЛЬШЕ НЕ ПРОКРУЧИВАЕМ САМИ.
                    // Журнал показал, что диктор просит показать узел почти на
                    // каждом шаге («показываю, сдвиг 342/570/617»), и каждая
                    // такая подкрутка дёргала ленту — отсюда «притормаживает по
                    // объектам» и качели с прокруткой контейнера. Отдаём действие
                    // платформе: пусть показывает узел штатным способом, как в
                    // любом списке. Возврат false — это «я не взялся», и TalkBack
                    // сам делает прокрутку.
                    Diag.log(context, "a11y", "показ узла диктора (предл. $i): отдаю платформе")
                    false
                }
                else -> false
            }
        }
    }

    init {
        ViewCompat.setAccessibilityDelegate(this, helper)
        // Касание по тексту попадает в предложение под пальцем — как раньше
        // попадало в строку-предложение (msg6348).
        //
        // msg6364: обработчики ставятся ВСЕГДА, в том числе при включённом
        // обходе касанием. Лог показал, что настоящее касание до текста всё
        // равно доходит (`палец #1: обход касанием: true`), а диктор при этом
        // своих ACTION_CLICK/ACTION_LONG_CLICK узлу не шлёт вовсе — за всю
        // сессию пришло одно действие, и то служебное (ACTION_SHOW_ON_SCREEN,
        // 16908342: диктор подводит узел к экрану). То есть прежняя защита
        // «при дикторе обработчики не ставим, там жестом владеет диктор»
        // оставляла такого пользователя вообще без жестов: палец доходил,
        // слушателей не было. Двойного срабатывания тут не будет: если диктор
        // когда-нибудь и позовёт ACTION_CLICK сам, его отсекает [handledRecently]
        // — жест и действие на одно предложение считаются одним.
        setOnClickListener {
            // 29.09.2026: ссылка под пальцем важнее «читать отсюда» — зрячий
            // человек, ткнув в адрес, ждёт, что откроется адрес. Незрячему тот же
            // поступок даёт пункт «Открыть ссылку» в меню «Действия».
            linkAtPoint(downX, downY)?.let { link ->
                logSparse("ссылка", ++seenLink) { "касание: ${link.url}" }
                openLink(link)
                return@setOnClickListener
            }
            val i = sentenceAtPoint(downX, downY)
            if (i >= 0 && !handledRecently(i)) {
                logSparse("нажатие", ++seenTap) { "предложение $i (жест)" }
                onSentenceClick?.invoke(i)
            } else {
                // Тап прошёл, а предложение под ним не нашлось — видно в журнале,
                // почему «нажал на текст, а чтение не началось» (04.10.2026).
                logSparse("мимо", ++seenMiss) {
                    "тап мимо предложений: x=${downX.toInt()}, y=${downY.toInt()}"
                }
            }
        }
        setOnLongClickListener {
            val i = sentenceAtPoint(downX, downY)
            if (i >= 0 && !handledRecently(i)) {
                logSparse("удержание", ++seenHold) { "предложение $i (жест)" }
                onSentenceLongClick?.invoke(i)
            }
            true
        }
    }

    /** Какое предложение и когда мы в последний раз обработали — чтобы жест и
     *  действие диктора на одно и то же предложение не сработали дважды. */
    private var lastIndex = -1
    private var lastAt = 0L

    private fun handledRecently(index: Int): Boolean =
        index == lastIndex && SystemClock.uptimeMillis() - lastAt < DOUBLE_MS

    private fun markHandled(index: Int) {
        lastIndex = index
        lastAt = SystemClock.uptimeMillis()
    }

    /** Точка последнего касания: по ней видно, какое предложение нажали. */
    private var downX = 0f
    private var downY = 0f

    // Линт советует переопределить performClick: здесь это делает super — View при
    // ACTION_UP сам зовёт performClick, а куда именно ткнули (какое предложение)
    // считаем по сохранённым координатам. Жесты диктора по виртуальным узлам
    // разбирает ExploreByTouchHelper.
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                // msg6354: видно в diag.log, доходит ли до текста настоящее касание
                // (и включён ли обход касанием в этот момент).
                seenTouch++
                logSparse("палец", seenTouch) { "обход касанием: ${touchExploration()}" }
            }
            // 04.10.2026: координаты тапа брали только из ACTION_DOWN. Если диктор
            // теряет нажатие (журнал Сержа — после возврата из настроек тап по
            // тексту не начинал чтение), DOWN до нас не доходит, downX/downY
            // остаются нулевыми и «читать отсюда» не срабатывает. Обновляем их и
            // на движении, и на отпускании: к моменту клика (performClick после
            // ACTION_UP) координаты уже свежие.
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                downX = event.x
                downY = event.y
            }
        }
        return super.onTouchEvent(event)
    }

    /** Включён ли обход касанием (диктор ведёт палец по экрану). */
    private fun touchExploration(): Boolean {
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        return am?.isTouchExplorationEnabled == true
    }

    private companion object {
        /** «Покажи этот узел на экране» — так диктор просит прокрутить к тому,
         *  на что встал. В публичном SDK константа-число для этого действия не
         *  выставлена (есть только само AccessibilityAction), поэтому берём её
         *  у действия. */
        val ACT_SHOW_ON_SCREEN: Int =
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id
        // Свои действия узла нумеруются с 0x01000000 — как в платформе
        // (AccessibilityNodeInfo.ACTION_ID_FIRST_CUSTOM_ACTION).
        const val ACTION_ID_READ = 0x01000001
        const val ACTION_ID_MARK = 0x01000002

        /** «Добавить в словарь» (27.09.2026) — третье именованное действие. */
        const val ACTION_ID_DICT = 0x01000003

        /** «Убрать такие строки» (28.09.2026) — четвёртое: приложение ищет
         *  похожие строки по книге и собирает правило, которое их убирает. */
        const val ACTION_ID_DROP = 0x01000004

        /** «Открыть ссылку» (29.09.2026) — пятое: есть только у предложений с
         *  адресом. */
        const val ACTION_ID_LINK = 0x01000005

        /** «Считать такие строки репликами» (30.09.2026) — шестое: берёт ведущие
         *  знаки строки в свои знаки реплики. */
        const val ACTION_ID_REPLY = 0x01000006

        /** «Вернуть такие строки» (30.09.2026) — седьмое: снимает книжное
         *  правило, которое убирает показанную строку из чтения. */
        const val ACTION_ID_UNDROP = 0x01000007

        /** Окно, в котором жест и действие диктора считаются одним поступком. */
        const val DOUBLE_MS = 400L
    }

    /** Предложение под точкой (координаты представления); -1 — мимо.
     *  Счёт общий: им пользуется и диктор ([ExploreByTouchHelper.getVirtualViewAt]),
     *  и обычное нажатие без диктора. */
    fun sentenceAtPoint(x: Float, y: Float): Int {
        val l = layout ?: return -1
        val ly = y - totalPaddingTop
        if (ly < 0f || ly > l.height.toFloat()) return -1
        val line = l.getLineForVertical(ly.toInt())
        val offset = l.getOffsetForHorizontal(line, x - totalPaddingLeft)
        return sentenceAt(offset)
    }

    // ---------------- Ссылки в тексте (29.09.2026) ----------------

    /** Пометки ссылок внутри предложения [i] — их кладёт [SentenceAdapter]
     *  (Linkify). Пусто — предложение без адресов. */
    private fun urlsIn(i: Int): List<URLSpan> {
        if (i !in starts.indices) return emptyList()
        val sp = text as? Spanned ?: return emptyList()
        val from = starts[i].coerceIn(0, sp.length)
        val to = ends[i].coerceIn(from, sp.length)
        return sp.getSpans(from, to, URLSpan::class.java).orEmpty().toList()
    }

    /** Ссылка под точкой касания, если она там есть. */
    private fun linkAtPoint(x: Float, y: Float): URLSpan? {
        val sp = text as? Spanned ?: return null
        val l = layout ?: return null
        val ly = y - totalPaddingTop
        if (ly < 0f || ly > l.height.toFloat()) return null
        val line = l.getLineForVertical(ly.toInt())
        val offset = l.getOffsetForHorizontal(line, x - totalPaddingLeft).coerceIn(0, sp.length)
        return sp.getSpans(offset, offset, URLSpan::class.java).firstOrNull()
    }

    /** Открыть ссылку. Делает это сам URLSpan — он открывает адрес в браузере;
     *  свою работу не дублируем, но и падать не даём: браузера может не быть. */
    private fun openLink(link: URLSpan) {
        Diag.log(context, "a11y", "ссылка: ${link.url}")
        runCatching { link.onClick(this) }
    }

    // Штатная часть подключения ExploreByTouchHelper (так же — в образце Google
    // «custom view accessibility»), и её в 0.4.49 не было — отсюда msg6338:
    // TalkBack не читал абзацы вовсе, Jieshuo читал (он обходится деревом
    // узлов). Касание с обходом приходит в представление событием наведения, а
    // клавиатурный обход — нажатием клавиши; и то и другое обязано дойти до
    // помощника, иначе виртуальных узлов для диктора просто нет. Смену фокуса
    // помощнику сообщаем отдельно — по ней он синхронизирует свой узел.
    override fun dispatchHoverEvent(event: MotionEvent): Boolean {
        seenHover++
        logSparse("наведение", seenHover) { "action=${event.action}" }
        return helper.dispatchHoverEvent(event) || super.dispatchHoverEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        seenKeys++
        logSparse("клавиша", seenKeys) { "код ${event.keyCode}, action=${event.action}" }
        return helper.dispatchKeyEvent(event) || super.dispatchKeyEvent(event)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        helper.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
    }

    // Счётчики диагностики (msg6338): пишем в diag.log только первые три
    // вызова каждого вида и дальше каждый сотый — иначе лог забьётся касаниями.
    private var seenNodes = 0
    private var seenAt = 0
    private var seenHover = 0
    private var seenKeys = 0
    private var seenAct = 0
    private var seenTouch = 0
    private var seenTap = 0
    private var seenHold = 0
    private var seenLink = 0
    private var seenMiss = 0

    private fun logSparse(tag: String, n: Int, msg: () -> String) {
        if (n > 3 && n % 100 != 0) return
        Diag.log(context, "a11y", "$tag #$n: ${msg()}")
    }

    /** Как называется наше действие — для журнала (30.09.2026). Служебные
     *  действия диктора (их десятки за минуту) сюда не попадают: null значит
     *  «пиши по счётчику, как раньше». */
    private fun actionName(action: Int): String? = when (action) {
        ACTION_ID_READ -> "«Прочитать отсюда»"
        ACTION_ID_MARK -> "«Поставить закладку»"
        ACTION_ID_DICT -> "«Добавить в словарь»"
        ACTION_ID_DROP -> "«Убрать такие строки»"
        ACTION_ID_LINK -> "«Открыть ссылку»"
        ACTION_ID_REPLY -> "«Считать такие строки репликами»"
        ACTION_ID_UNDROP -> "«Вернуть такие строки»"
        else -> null
    }

    /** Первое непустое предложение абзаца — с него абзац и начинается. У него
     *  диктор называет тип («Абзац»). */
    private fun firstSentence(): Int {
        for (i in starts.indices) if (ends[i] > starts[i]) return i
        return 0
    }

    /** Сколько в абзаце непустых предложений (29.09.2026). Абзац из одного
     *  предложения «Абзацем» не называем: обозначать нечего, а звучало это на
     *  каждой строке коротких книг (анекдоты, диалоги, стихи). */
    private fun sentenceCount(): Int {
        var n = 0
        for (i in starts.indices) if (ends[i] > starts[i]) n++
        return n
    }

    /** Задать границы предложений внутри уже выставленного [text].
     *  Звать после `text = …` — смещения считаются по его длине.
     *
     *  12.12.2026 (жалоба Сержа: при обходе свайпами диктор останавливается на
     *  одном предложении дважды): adapter перерисовывает абзац на каждое
     *  обновление места и подсветки, а `invalidateRoot` каждый раз сбрасывал
     *  дерево виртуальных узлов — диктор терял узел и вставал на него заново.
     *  Та же разметка (те же границы при той же длине текста) ничего не меняет:
     *  дерево не трогаем, перерисовка проходит молча. */
    fun bindSentences(starts: IntArray, ends: IntArray) {
        if (text.length == boundTextLength &&
            this.starts.contentEquals(starts) && this.ends.contentEquals(ends)
        ) {
            return
        }
        this.starts = starts
        this.ends = ends
        boundTextLength = text.length
        helper.invalidateRoot()
    }

    /** Длина текста на момент последней раздачи границ: по ней видно, что текст
     *  заменили, даже если число предложений совпало. */
    private var boundTextLength = -1

    /** Признак того, что уже нарисовано в этом представлении (12.12.2026).
     *  Adapter не переставляет текст, если признак совпал: `setText` даже тем же
     *  текстом заставляет диктора переспрашивать узел. */
    internal var bindKey: String? = null

    /** Есть ли в предложении [i] хоть одна буква или цифра: только такие узлы
     *  отдаём диктору (12.12.2026). Предложение из одной точки — не текст. */
    private fun hasWords(i: Int): Boolean {
        if (i !in starts.indices || ends[i] <= starts[i]) return false
        val from = starts[i].coerceIn(0, text.length)
        val to = ends[i].coerceIn(from, text.length)
        for (k in from until to) if (text[k].isLetterOrDigit()) return true
        return false
    }

    /** Верх предложения внутри абзаца (для доводки прокрутки); -1 — не знаем
     *  такого предложения. */
    fun sentenceTop(index: Int): Int {
        if (index !in starts.indices) return -1
        return boundsOfSentence(index).top
    }

    /** Низ предложения внутри абзаца — для проверки «видно ли его целиком»;
     *  -1 — не знаем такого предложения. */
    fun sentenceBottom(index: Int): Int {
        if (index !in starts.indices) return -1
        return boundsOfSentence(index).bottom
    }

    /** Предложение, стоящее на этой высоте абзаца (координаты представления);
     *  диктор берёт им узел под пальцем, читалка — место книги по верхнему краю
     *  экрана: абзац выше экрана, и «верхняя строка» вовсе не начало абзаца.
     *  -1 — не нашли. */
    fun sentenceAtHeight(y: Float): Int {
        val l = layout ?: return -1
        val ly = y - totalPaddingTop
        if (ly < 0f || ly > l.height.toFloat()) return -1
        val line = l.getLineForVertical(ly.toInt())
        return sentenceAt(l.getLineStart(line))
    }

    /** Предложение по смещению в тексте; -1 — не нашли. Пробел между
     *  предложениями отдаём следующему: попадание в него (строка начинается с
     *  пробела после переноса) не должно оставлять диктора и читалку без места. */
    private fun sentenceAt(offset: Int): Int {
        for (i in starts.indices) {
            if (ends[i] <= starts[i]) continue
            if (offset < ends[i]) return i
        }
        return -1
    }

    /** Рамка предложения в координатах представления (для диктора). Считаем по
     *  разметке текста: предложение может занимать несколько строк, а строка —
     *  кончаться на середине соседнего предложения.
     *
     *  30.10.2026, жалоба Сержа: «рамка курсора не захватывает читаемое
     *  предложение — то маленький квадратик, то вообще где-то посередине».
     *  Прежний запасной ответ был `Rect(0, 0, 1, 1)` — квадрат в ОДИН пиксель, он
     *  и есть «маленький квадратик»: диктор спрашивает границы сразу после
     *  привязки абзаца, когда разметки ([layout]) ещё нет (её создаёт замер),
     *  получает пиксель и держит его, пока не тронет узел снова. Теперь вместо
     *  пикселя отдаём прикидку во всю ширину абзаца и в одну строку, а когда
     *  разметка появится, просим диктора переспросить границы
     *  ([refreshBoundsSoon]). */
    private fun boundsOfSentence(i: Int): Rect {
        val l = layout
        if (l == null || i !in starts.indices) return guessBounds()
        // Разметка может остаться от ПРЕЖНЕГО текста: строку ленты перепривязали
        // (подсветка переехала), а замер ещё не прошёл. Тогда смещения
        // предложений — чужие, и рамка встанет не туда. Сверяем содержимое.
        if (!TextUtils.equals(l.text, text)) {
            refreshBoundsSoon()
            return guessBounds()
        }
        // 30.10.2026, ТРЕТЬЯ жалоба Сержа («рамка схлопывается в вертикальную
        // черту»). Причина не в дикторе, а в арифметике: у предложения на
        // НЕСКОЛЬКИХ строках левый край брали с первой строки, а правый — с
        // последней. Если последняя строка короче, правый край оказывался ЛЕВЕЕ
        // левого, и рамка вырождалась в черту 1 px высотой в абзац. У однострочных
        // предложений такой беды нет — потому и «короткие нормально, а в абзаце
        // схлопывается».
        // Теперь у многострочного предложения рамка = ВЕСЬ блок: от левого края
        // первой строки до правого края последней.
        val len = l.text.length
        val s = starts[i].coerceIn(0, len)
        val e = ends[i].coerceIn(s, len)
        val firstLine = l.getLineForOffset(s)
        val lastLine = if (e > s) l.getLineForOffset(e - 1) else firstLine
        val left: Int
        val right: Int
        if (firstLine == lastLine) {
            left = l.getPrimaryHorizontal(s).toInt()
            right = if (e >= s) l.getPrimaryHorizontal(e).toInt() else left + 1
        } else {
            left = l.getLineLeft(firstLine).toInt()
            right = maxOf(l.getLineRight(firstLine).toInt(), l.getLineRight(lastLine).toInt())
        }
        val top = l.getLineTop(firstLine)
        val bottom = l.getLineBottom(lastLine)
        val r = Rect(left, top, maxOf(right, left + 1), maxOf(bottom, top + 1))
        r.offset(totalPaddingLeft, totalPaddingTop)
        return r
    }

    /** Прикидка рамки, пока разметки нет: одна строка во всю ширину абзаца. */
    private fun guessBounds(): Rect {
        val w = (width - totalPaddingLeft - totalPaddingRight).coerceAtLeast(1)
        val h = (paint.textSize * 1.4f).toInt().coerceAtLeast(1)
        return Rect(totalPaddingLeft, totalPaddingTop, totalPaddingLeft + w, totalPaddingTop + h)
    }

    /** Диктор спрашивал границы, когда разметки ещё не было: после замера просим
     *  переспросить узлы (один раз на привязку). Без этого он нарисует рамку по
     *  прикидке и будет держать её. */
    private var boundsRefreshPending = false

    private fun refreshBoundsSoon() {
        if (boundsRefreshPending) return
        boundsRefreshPending = true
        // Два раза: сразу (разметка уже новая) и через 60 мс — на случай, что
        // замер и раскладка пройдут позже первого сообщения. Диктор переспросит
        // узлы и перерисует рамку.
        post {
            helper.invalidateRoot()
            postDelayed({
                boundsRefreshPending = false
                helper.invalidateRoot()
            }, 60L)
        }
    }
}
