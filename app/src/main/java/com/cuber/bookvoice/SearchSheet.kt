package com.cuber.bookvoice

import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/**
 * Окно поиска (06.12.2026, просьба Сержа: «надо как в Google, чтобы поле
 * открывалось поверх окошка»).
 *
 * Что было не так со всплывающими подсказками: список AutoCompleteTextView ложится
 * ПОВЕРХ поля и клавиатуры, диктор уходит в него, и до набора дело не доходит —
 * Серж не мог ввести слово вообще.
 *
 * Теперь всё в одном окне, поверх текущего экрана: сверху поле ввода с клавиатурой,
 * под ним обычным списком история поиска (если она есть) и последней строкой
 * «Очистить историю поиска». Пока поле пустое, список — это история; как только
 * человек начал печатать, первой строкой встаёт «Искать: <набранное>», а история
 * сужается до похожих. Пустая история — списка нет вовсе, только подсказка.
 *
 * Выбор строки запускает поиск и закрывает окно. Никаких всплывающих списков:
 * диктор читает поле, потом «история поиска, N записей», потом строки — привычный
 * порядок обхода сверху вниз.
 *
 * Одно и то же окно на три места: книга, каталог, файловый менеджер.
 */
class SearchSheet(
    private val act: android.app.Activity,
    /** Чья история: [SearchHistory.BOOK], [SearchHistory.CATALOG], [SearchHistory.FILES]. */
    private val scope: String,
    private val hint: String,
    private val onSearch: (String) -> Unit,
    /** Голосовой ввод: если null — кнопки микрофона в окне нет. */
    private val onVoice: (() -> Unit)? = null,
    /** Окно закрылось любым путём (поиск, отмена, «назад»). Нужен читалке,
     *  чтобы решить, возвращать ли чтение после отмены (07.12.2026). */
    private val onDismiss: (() -> Unit)? = null,
) {

    private var dialog: androidx.appcompat.app.AlertDialog? = null
    private var field: EditText? = null
    private var list: ListView? = null
    private var emptyHint: TextView? = null
    private var rows: List<Pair<String, () -> Unit>> = emptyList()

    fun show() {
        if (dialog?.isShowing == true) return
        val c = act
        val root = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(8))
        }

        val row = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val et = EditText(c).apply {
            hint = this@SearchSheet.hint
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setText("")
            contentDescription = this@SearchSheet.hint
        }
        row.addView(
            et,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        if (onVoice != null) {
            val mic = Button(c).apply {
                text = c.getString(R.string.search_sheet_voice_short)
                contentDescription = c.getString(R.string.search_sheet_voice)
                isAllCaps = false
            }
            mic.setOnClickListener {
                dismiss()
                onVoice.invoke()
            }
            row.addView(mic)
        }
        root.addView(row)

        val empty = TextView(c).apply {
            text = c.getString(R.string.search_sheet_empty)
            setPadding(0, dp(12), 0, dp(12))
        }
        root.addView(empty)

        val lv = ListView(c)
        root.addView(lv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val close = Button(c).apply {
            text = c.getString(R.string.dialog_close)
            isAllCaps = false
        }
        close.setOnClickListener { dismiss() }
        root.addView(close)

        field = et
        list = lv
        emptyHint = empty

        et.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c2: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c2: Int) = Unit
            override fun afterTextChanged(s: Editable?) = rebuild()
        })
        et.setOnEditorActionListener { _, _, _ ->
            submit()
            true
        }
        // Аппаратная клавиатура (брайлевский дисплей, Bluetooth): Enter — искать.
        et.setOnKeyListener { _, code, ev ->
            if (ev.action == KeyEvent.ACTION_DOWN &&
                (code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER)
            ) {
                submit()
                true
            } else {
                false
            }
        }

        // Окно на теме приложения (материал), а не белым прямоугольником: в
        // прошлой попытке светлые цвета текста легли на белый фон и надписи
        // выцвели. Тема даёт и фон, и цвет текста, и цвет подсказки.
        val d = androidx.appcompat.app.AlertDialog.Builder(c)
            .setView(root)
            .create()
        d.setCanceledOnTouchOutside(true)
        d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        d.setOnDismissListener {
            dialog = null
            field = null
            list = null
            onDismiss?.invoke()
        }
        dialog = d
        d.show()
        et.requestFocus()
        et.post {
            val imm = c.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(et, 0)
        }
        rebuild()
    }

    fun dismiss() {
        runCatching { dialog?.dismiss() }
        dialog = null
    }

    /** Собрать строки списка под текущее содержимое поля. */
    private fun rebuild() {
        val c = act
        val lv = list ?: return
        val q = field?.text?.toString()?.trim().orEmpty()
        val hist = SearchHistory.list(c, scope)
        val out = ArrayList<Pair<String, () -> Unit>>()
        if (q.isNotEmpty()) {
            out.add(c.getString(R.string.search_sheet_go, q) to { run(q) })
            hist.filter { it.contains(q, ignoreCase = true) && !it.equals(q, ignoreCase = true) }
                .forEach { h -> out.add(h to { run(h) }) }
        } else {
            hist.forEach { h -> out.add(h to { run(h) }) }
        }
        if (hist.isNotEmpty()) {
            out.add(c.getString(R.string.search_history_clear) to { askClear() })
        }
        rows = out
        lv.adapter = RowAdapter(c, out.map { it.first })
        lv.setOnItemClickListener { _, _, position, _ ->
            rows.getOrNull(position)?.second?.invoke()
        }
        val has = out.isNotEmpty()
        lv.visibility = if (has) View.VISIBLE else View.GONE
        emptyHint?.visibility = if (has) View.GONE else View.VISIBLE
        if (has && q.isEmpty()) {
            lv.announceForAccessibility(
                c.getString(R.string.search_sheet_history_count, hist.size)
            )
        }
    }

    private fun submit() {
        val q = field?.text?.toString()?.trim().orEmpty()
        if (q.isEmpty()) {
            // Молчать нельзя: человек нажал «Искать» с пустым полем.
            field?.announceForAccessibility(act.getString(R.string.search_sheet_empty))
            rebuild()
            return
        }
        run(q)
    }

    private fun run(q: String) {
        val text = q.trim()
        if (text.isEmpty()) return
        hideKeyboard()
        dismiss()
        SearchHistory.remember(act, scope, text)
        onSearch(text)
    }

    private fun askClear() {
        androidx.appcompat.app.AlertDialog.Builder(act)
            .setTitle(R.string.search_history_clear_ask_title)
            .setMessage(R.string.search_history_clear_ask_msg)
            .setPositiveButton(R.string.search_history_clear_yes) { _, _ ->
                SearchHistory.clear(act, scope)
                rebuild()
                field?.announceForAccessibility(act.getString(R.string.search_history_cleared))
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun hideKeyboard() {
        val f = field ?: return
        (act.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(f.windowToken, 0)
    }

    private fun dp(v: Int): Int =
        (v * act.resources.displayMetrics.density + 0.5f).toInt()

    /** Строки списка: каждая получает текст, диктор читает её как пункт списка. */
    private class RowAdapter(private val c: Context, private val items: List<String>) : BaseAdapter() {
        override fun getCount(): Int = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val tv = (convertView as? TextView) ?: TextView(c).apply {
                setPadding(dp(12), dp(14), dp(12), dp(14))
                textSize = 17f
            }
            tv.text = items[position]
            return tv
        }

        private fun dp(v: Int): Int =
            (v * c.resources.displayMetrics.density + 0.5f).toInt()
    }
}
