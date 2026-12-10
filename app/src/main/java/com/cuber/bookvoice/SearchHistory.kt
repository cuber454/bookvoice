package com.cuber.bookvoice

import android.content.Context
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import androidx.core.content.edit

/**
 * История поиска для полей ввода (06.12.2026, просьба Сержа: «как в Android
 * обычно подкидывает, когда мы что-то ищем»).
 *
 * Своя история у каждого места: поиск по каталогу, по тексту книги и по файлам —
 * это разные запросы, и смешивать их в одном списке значит подкидывать человеку
 * не то. Последние [MAX] запросов; повтор поднимает запрос наверх, а не плодит
 * копии.
 *
 * Хранится в настройках приложения (файл «reader»), в облако и в резервную
 * копию не выносится — как и пароли (см. `BackupStore.secretKey`: ключи
 * `search_history_*` тоже не копируются).
 *
 * Показ — штатными подсказками Android: как только человек встаёт в поле,
 * выпадает список прежних запросов, диктор читает его как список; при наборе
 * список сужается. Последней строкой всегда идёт «Очистить историю поиска» —
 * там же, где видна сама история, без отдельных экранов.
 */
object SearchHistory {

    /** Где искали: каталог, книга, файлы. */
    const val CATALOG = "catalog"
    const val BOOK = "book"
    const val FILES = "files"

    private const val MAX = 15
    private const val KEY_PREFIX = "search_history_"

    /** Запросы разделяем символом, который в поисковых строках не встречается. */
    private const val SEP = "\u0001"

    private fun prefs(c: Context) = c.getSharedPreferences("reader", Context.MODE_PRIVATE)

    fun list(c: Context, scope: String): List<String> =
        prefs(c).getString(KEY_PREFIX + scope, "").orEmpty()
            .split(SEP)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX)

    fun has(c: Context, scope: String): Boolean = list(c, scope).isNotEmpty()

    /** Запомнить запрос: повтор поднимает его наверх, список обрезается до [MAX]. */
    @Synchronized
    fun remember(c: Context, scope: String, query: String) {
        val q = query.trim()
        if (q.isEmpty()) return
        val next = ArrayList<String>(MAX)
        next.add(q)
        list(c, scope).forEach { if (!it.equals(q, ignoreCase = true) && next.size < MAX) next.add(it) }
        prefs(c).edit { putString(KEY_PREFIX + scope, next.joinToString(SEP)) }
    }

    @Synchronized
    fun clear(c: Context, scope: String) {
        prefs(c).edit { remove(KEY_PREFIX + scope) }
    }

    /**
     * Подключить подсказки к полю поиска.
     *
     * [onPick] — что делать, когда человек выбрал подсказку (обычно сразу искать
     * этим же словом), [onCleared] — сказать вслух, что история стёрта.
     * Вызывать при каждом открытии панели: список мог измениться.
     */
    fun attach(
        field: AutoCompleteTextView,
        c: Context,
        scope: String,
        onPick: (String) -> Unit,
        onCleared: () -> Unit = {},
    ) {
        val items = list(c, scope)
        val clearLabel = c.getString(R.string.search_history_clear)
        val shown = if (items.isEmpty()) items else items + clearLabel
        // threshold = 0: список показывается сразу, как только поле в фокусе, а не
        // после первого набранного знака. Для незрячего это и есть «подсказка».
        // Одного threshold мало: AutoCompleteTextView показывает список только
        // когда меняется текст, поэтому пустое поле раскрываем сами — по касанию и
        // по получению фокуса.
        field.threshold = 0
        field.setAdapter(ArrayAdapter(c, android.R.layout.simple_dropdown_item_1line, shown))
        field.setOnClickListener {
            if (shown.isNotEmpty() && field.text.isEmpty()) field.showDropDown()
        }
        field.onFocusChangeListener = newFocusListener(field, shown)
        field.setOnItemClickListener { _, _, position, _ ->
            val pick = (field.adapter.getItem(position) as? String) ?: return@setOnItemClickListener
            if (pick == clearLabel) {
                clear(c, scope)
                field.setText("")
                attach(field, c, scope, onPick, onCleared)
                onCleared()
            } else {
                field.setText(pick)
                field.setSelection(pick.length)
                onPick(pick)
            }
        }
    }

    /** Показать подсказки в уже открытом поле (06.12.2026). Зовём при открытии
     *  панели поиска: пока панель была скрыта, поле могло уже держать фокус, и
     *  события «фокус пришёл» не будет — тогда список так и не появился бы. */
    fun reveal(field: AutoCompleteTextView) {
        if (field.text.isNotEmpty()) return
        val count = field.adapter?.count ?: 0
        if (count <= 0) return
        field.post { runCatching { field.showDropDown() } }
    }

    /** Показать список при входе в поле — с сохранением чужого обработчика фокуса
     *  (у полей он бывает свой). */
    private fun newFocusListener(
        field: AutoCompleteTextView,
        shown: List<String>,
    ): android.view.View.OnFocusChangeListener? {
        val had = field.onFocusChangeListener
        return android.view.View.OnFocusChangeListener { v, hasFocus ->
            had?.onFocusChange(v, hasFocus)
            if (hasFocus && shown.isNotEmpty() && field.text.isEmpty()) {
                field.post { runCatching { field.showDropDown() } }
            }
        }
    }
}
