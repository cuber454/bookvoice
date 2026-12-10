package com.cuber.bookvoice

import android.content.Intent
import android.net.Uri
import android.widget.LinearLayout
import android.widget.TextView
import com.cuber.bookvoice.databinding.ActivityAboutBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.view.ViewGroup
import androidx.core.net.toUri

/** Окно «О программе» (msg2879-2934): короткая справка для всех — концепция,
 *  фишки, неочевидные нажатия, версия. Открывается ПОВЕРХ
 *  полки из меню «⋮» Библиотеки, как Каталог/Настройки; «назад»/кнопка в
 *  шапке закрывают окно на полку.
 *
 *  Текст живёт в about_strings.xml как секции (заголовок + абзацы). Каждый
 *  абзац на экране режется на предложения ([TextSplit.splitToSentences]), и
 *  каждое предложение становится ОТДЕЛЬНЫМ доступным элементом (item_sentence,
 *  как в читалке): скринридер ходит по справке свайпами от предложения к
 *  предложению — тот же жест, что по тексту книги. Заголовки секций — элементы
 *  с ролью «заголовок» (навигация по заголовкам).
 */
class AboutWindowActivity : SectionActivity() {

    private lateinit var binding: ActivityAboutBinding

    /** Счёт нажатий по строке версии и время последнего — вход в опытные
     *  настройки (см. [onVersionTap]). Живут в окне: ушли с экрана — счёт
     *  начался заново. */
    private var versionTaps = 0
    private var lastVersionTapAt = 0L

    override fun buildSection(intent: Intent?) {
        // msg1756-паттерн: имя окна = «О программе», фокус при появлении ляжет
        // на заголовок окна ниже (resumeSection), как у Каталога/Настроек.
        setTitle(getString(R.string.about_title))
        binding = ActivityAboutBinding.inflate(layoutInflater)
        binding.tvTitle.markAccessibilityHeading()
        container.addView(
            binding.root,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        )
        binding.tvTitle.text = getString(R.string.about_title)
        binding.btnBack.setOnClickListener { rootBack() }
        binding.btnMore.setOnClickListener { showMoreMenu() }
        buildContent(binding.content)
    }

    override fun resumeSection(arrival: Boolean) {
        // 28.09.2026, по документации: имя экрана даёт имя панели (см.
        // SectionActivity.setTitle), а фокус в новом окне ставит служба
        // доступности сама. Раньше мы уводили фокус на заголовок ради названия —
        // лишний перенос, от него и уезжал курсор.
    }

    override fun onSectionBackKey(): Boolean {
        rootBack()
        return true
    }

    /** Уход на полку-дом — окно закрывается, полка внизу не должна прыгать в
     *  последнюю книгу (тот же фикс, что у окна Каталога, msg1695). */
    override fun rootBack() {
        LibraryActivity.suppressNextAutoOpen = true
        Diag.log(this, "nav", "окно «О программе» уходит на полку — авто-открытие погашено")
        super.rootBack()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) LibraryActivity.suppressNextAutoOpen = true
    }

    // ---------------- Меню «⋮» (msg4669) ----------------

    /** «⋮» окна «О программе»: у самой справки действий нет, но настроек
     *  программы отсюда не было — а окно открывается из «⋮» полки, и за
     *  настройками приходилось его закрывать. Пункты как у остальных окон;
     *  «Выход из приложения» — всегда последним (msg1278). */
    private fun showMoreMenu() {
        MaterialAlertDialogBuilder(this)
            .setItems(arrayOf(
                getString(R.string.settings_program),
                getString(R.string.app_exit),
            )) { _, which ->
                when (which) {
                    0 -> startActivity(Intent(this, SettingsWindowActivity::class.java))
                    1 -> TabNav.exitApp(this)
                }
            }
            .show()  // msg1687: без «Закрыть» — меню гасит системный «назад».
    }

    // ---------------- Сборка справки ----------------

    /** Секция справки: заголовок + абзацы/пункты (каждый — строковый ресурс). */
    private class Section(val titleRes: Int, val bodies: List<Int>)

    private fun buildContent(root: LinearLayout) {
        val sections = listOf(
            // 30.09.2026, просьба Сержа: справку открывают в первую очередь с
            // вопросом «а что мне делать-то» — так пусть ответ будет первым, а не
            // после рассказа про автора. Пять коротких строк, в каждой одно
            // действие; подробности — в самих окнах настроек, а не здесь.
            Section(
                R.string.about_start_title,
                listOf(
                    R.string.about_start_book,
                    R.string.about_start_read,
                    R.string.about_start_place,
                    R.string.about_start_silent,
                    R.string.about_start_settings,
                ),
            ),
            Section(R.string.about_what_title, listOf(R.string.about_what_body)),
            Section(
                R.string.about_features_title,
                listOf(
                    R.string.about_feature_walk,
                    R.string.about_feature_quotes,
                    R.string.about_feature_voice,
                    R.string.about_feature_buttons,
                ),
            ),
            Section(
                R.string.about_press_title,
                listOf(
                    R.string.about_press_intro,
                    R.string.about_press_play,
                    R.string.about_press_bookmark,
                    R.string.about_press_reader_buttons,
                    R.string.about_press_search,
                    R.string.about_press_recent,
                    R.string.about_press_voice_search,
                    R.string.about_press_tab,
                    R.string.about_press_book,
                ),
            ),
        )
        for (section in sections) addSection(root, section)

        // msg4133: «Что нового» — постоянный вход. Окошко на полке одноразовое
        // (показали и пометили), а переслушать список человеку может захотеться
        // в любой момент — здесь он под рукой. Строки нет, если для этой версии
        // новостей не заведено: пустая кнопка хуже её отсутствия.
        if (WhatsNew.hasNotes(this)) {
            val link = layoutInflater.inflate(R.layout.item_about_link, root, false) as TextView
            link.text = getString(R.string.whats_new_title)
            link.setOnClickListener { WhatsNew.showForAbout(this) }
            root.addView(link)
        }

        // Ссылки-действия (2026-10): код на GitHub и группа в Telegram. Раньше
        // GitHub человеку не показывали — по нему только шла проверка обновлений.
        // Группа осталась и в корне настроек (там она в один шаг от входа), а
        // здесь обе ссылки собраны в одном месте — справка отвечает и на вопрос
        // «как связаться».
        val gh = layoutInflater.inflate(R.layout.item_about_link, root, false) as TextView
        gh.text = getString(R.string.about_github)
        gh.setOnClickListener {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, GITHUB_URL.toUri())) }
        }
        root.addView(gh)

        val tg = layoutInflater.inflate(R.layout.item_about_link, root, false) as TextView
        tg.text = getString(R.string.settings_chat)
        tg.setOnClickListener { AuthorContact.open(this) }
        root.addView(tg)

        // Версия — спокойной строкой в самом низу. Не клик и не элемент
        // навигации: это подпись, а не содержимое.
        val version = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        }.getOrElse { "?" }
        val tv = TextView(this)
        tv.text = getString(R.string.about_version, version)
        tv.setTextColor(Palette.DIM)
        tv.textSize = 14f
        tv.setPadding(4.dp(), 16.dp(), 4.dp(), 4.dp())
        // 06.10.2026: строка версии стала нажимаемой — на ней спрятан вход в
        // опытные настройки (семь нажатий подряд, см. [onVersionTap]). Ради этого
        // она теперь ЦЕЛЬ навигации свайпами: иначе TalkBack до неё не доберётся
        // и нажать было бы нечем. Других действий у строки нет, случайное
        // касание ничего не делает — счёт обнуляется паузой больше пяти секунд.
        tv.isFocusable = true
        tv.isClickable = true
        tv.setOnClickListener { onVersionTap(tv) }
        root.addView(tv)
    }

    /** Секретный вход в экспериментальные настройки (см. [ExpertPrefs]): семь
     *  нажатий по строке версии, пауза больше [TAP_WINDOW_MS] сбрасывает счёт.
     *  Столько же нажатий выключают режим обратно.
     *
     *  Голосом подтверждаем только ИТОГ: на каждом нажатии болтать нельзя — это
     *  раздражает и мешает считать. А вот без итогового слова человек не поймёт,
     *  получилось ли: незрячий не видит, что раздел появился. */
    private fun onVersionTap(tv: TextView) {
        val now = android.os.SystemClock.elapsedRealtime()
        versionTaps = if (now - lastVersionTapAt > TAP_WINDOW_MS) 1 else versionTaps + 1
        lastVersionTapAt = now
        if (versionTaps < TAPS_TO_UNLOCK) return
        versionTaps = 0
        val on = !ExpertPrefs.isOn(this)
        ExpertPrefs.setOn(this, on)
        val word = if (on) {
            "Экспериментальные настройки включены. Раздел «Экспериментальные " +
                "настройки» появился в конце списка настроек."
        } else {
            "Экспериментальные настройки выключены."
        }
        Diag.log(
            this, "ui",
            if (on) "экспериментальные настройки: включены (семь нажатий по строке версии)"
            else "экспериментальные настройки: выключены (семь нажатий по строке версии)"
        )
        tv.showStatus(word)
    }

    private fun addSection(root: LinearLayout, section: Section) {
        val header = layoutInflater.inflate(R.layout.item_about_header, root, false) as TextView
        header.markAccessibilityHeading()
        header.text = getString(section.titleRes)
        root.addView(header)
        for (bodyRes in section.bodies) {
            val sentences = TextSplit.splitToSentences(getString(bodyRes))
            for ((idx, s) in sentences.withIndex()) {
                val item = layoutInflater.inflate(R.layout.item_sentence, root, false) as TextView
                item.text = s
                // Первое предложение абзаца/пункта — воздух сверху, чтобы списки
                // визуально отделялись и для зрячего (в книжке — то же отделение
                // абзацев, SentenceAdapter.paragraphStart). item_sentence кладёт
                // собственные паддинги внутрь, внешний margin выставляем здесь.
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                lp.topMargin = (if (idx == 0) 8 else 0).dp()
                item.layoutParams = lp
                root.addView(item)
            }
        }
    }

    private fun Int.dp(): Int = (this * resources.displayMetrics.density).toInt()

    private companion object {
        /** Ссылка на репозиторий — та, что человек открывает из «О программе». */
        const val GITHUB_URL = "https://github.com/cuber454/bookvoice"

        /** Сколько нажатий по строке версии открывают опытные настройки — как
         *  семь нажатий по номеру сборки в самом Android. */
        const val TAPS_TO_UNLOCK = 7

        /** Пауза, после которой счёт нажатий начинается заново. Пять секунд —
         *  чтобы нажать семь раз спокойно, но чтобы случайные касания по строке
         *  за сеанс ничего не открыли. */
        const val TAP_WINDOW_MS = 5_000L
    }
}
